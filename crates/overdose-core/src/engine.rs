use crate::crossfeed::{Crossfeed, CrossfeedPreset, CrossfeedSettings};
use crate::decoder::{AudioDecoder, SymphoniaStream};
use crate::equalizer::{EqGains, Equalizer, PeqBand};
use crate::resampler::{Resampler, ResamplerPhase, ResamplerQuality, StreamingResampler};
use crate::stem_mixer::StemMixer;
use crate::stem_separator::{
    ProgressCallback, StemPack, StemSeparationConfig, StemSeparator,
};
use crate::types::{
    sanitize_pcm, soft_limit, AudioBuffer, AudioFormat, Error, PlaybackState, Result, StemId,
    StemQualityTier, STEM_COUNT,
};
use std::cell::UnsafeCell;
use std::f64::consts::TAU;
use std::path::{Path, PathBuf};
use std::sync::atomic::{AtomicBool, AtomicU16, AtomicU32, AtomicU8, AtomicUsize, Ordering};
use std::sync::{Arc, Condvar, Mutex};
use std::thread::{self, JoinHandle};
use std::time::{Duration, Instant};

const RING_CAPACITY_FRAMES: usize = 131_072; // ~2.73s @ 48 kHz (1 MB stereo float32)
const WORK_WINDOW_FRAMES: usize = 65_536; // Working window for variable-speed OLA in streaming mode

#[inline]
fn hann_window(phase01: f64) -> f32 {
    (0.5 * (1.0 - (TAU * phase01.clamp(0.0, 1.0)).cos())) as f32
}

fn ai_cache_dir_for(cache_dir: &Path, track_key: &str) -> PathBuf {
    cache_dir.join(format!("{track_key}_htdemucs"))
}

/// Lock-free single-producer single-consumer ring buffer of interleaved f32 audio frames.
///
/// Safety invariant:
/// - Only the background streaming thread calls `write_frames`.
/// - Only the audio consumer (holding `data_mutex`) calls `read_frames`.
/// - `clear` is only called while holding `data_mutex` (or when no stream thread is running).
struct SpscRing {
    buf: Box<[UnsafeCell<f32>]>,
    channels: usize,
    read_frame: AtomicUsize,
    write_frame: AtomicUsize,
}

unsafe impl Send for SpscRing {}
unsafe impl Sync for SpscRing {}

impl SpscRing {
    fn new(channels: usize) -> Self {
        let len = RING_CAPACITY_FRAMES * channels.max(1);
        let vec: Vec<UnsafeCell<f32>> = (0..len).map(|_| UnsafeCell::new(0.0)).collect();
        Self {
            buf: vec.into_boxed_slice(),
            channels: channels.max(1),
            read_frame: AtomicUsize::new(0),
            write_frame: AtomicUsize::new(0),
        }
    }

    fn clear(&self) {
        self.read_frame.store(0, Ordering::Release);
        self.write_frame.store(0, Ordering::Release);
    }

    #[inline]
    fn available_read_frames(&self) -> usize {
        let w = self.write_frame.load(Ordering::Acquire);
        let r = self.read_frame.load(Ordering::Acquire);
        if w >= r {
            w - r
        } else {
            RING_CAPACITY_FRAMES - r + w
        }
    }

    #[inline]
    fn available_write_frames(&self) -> usize {
        let used = self.available_read_frames();
        RING_CAPACITY_FRAMES.saturating_sub(1 + used)
    }

    fn write_frames(&self, src: &[f32], frames: usize) -> usize {
        let avail = self.available_write_frames();
        let to_write = frames.min(avail);
        if to_write == 0 || self.channels == 0 {
            return 0;
        }

        let w = self.write_frame.load(Ordering::Relaxed);
        let first = to_write.min(RING_CAPACITY_FRAMES - w);
        let second = to_write - first;
        let ch = self.channels;

        unsafe {
            let base_ptr = self.buf.as_ptr() as *mut f32;
            std::ptr::copy_nonoverlapping(src.as_ptr(), base_ptr.add(w * ch), first * ch);
            if second > 0 {
                std::ptr::copy_nonoverlapping(
                    src.as_ptr().add(first * ch),
                    base_ptr,
                    second * ch,
                );
            }
        }

        self.write_frame
            .store((w + to_write) % RING_CAPACITY_FRAMES, Ordering::Release);
        to_write
    }

    fn read_frames(&self, dst: &mut [f32], frames: usize) -> usize {
        let avail = self.available_read_frames();
        let to_read = frames.min(avail);
        if to_read == 0 || self.channels == 0 {
            return 0;
        }

        let r = self.read_frame.load(Ordering::Acquire);
        let first = to_read.min(RING_CAPACITY_FRAMES - r);
        let second = to_read - first;
        let ch = self.channels;

        unsafe {
            let base_ptr = self.buf.as_ptr() as *const f32;
            std::ptr::copy_nonoverlapping(base_ptr.add(r * ch), dst.as_mut_ptr(), first * ch);
            if second > 0 {
                std::ptr::copy_nonoverlapping(
                    base_ptr,
                    dst.as_mut_ptr().add(first * ch),
                    second * ch,
                );
            }
        }

        self.read_frame
            .store((r + to_read) % RING_CAPACITY_FRAMES, Ordering::Release);
        to_read
    }
}

struct EngineData {
    loaded_track_path: PathBuf,
    track_buffer: AudioBuffer,
    stem_pack: StemPack,

    // Lock-free ring buffer (shared with active stream thread)
    ring: Arc<SpscRing>,

    // Variable-speed working window (used only on audio thread during streaming != 1.0x)
    work_window: Vec<f32>,
    work_valid_frames: usize,
    work_cursor: f64,

    equalizer: Equalizer,
    crossfeed: Crossfeed,

    cursor_frame_frac: f64,

    // OLA pitch-preserving time-stretch state
    grain_phase: f64,
    grain_a_start: f64,
    grain_b_start: f64,
    grains_initialized: bool,

    // De-click envelope
    fade_gain: f32,
}

impl EngineData {
    fn new() -> Self {
        Self {
            loaded_track_path: PathBuf::new(),
            track_buffer: AudioBuffer::default(),
            stem_pack: StemPack::default(),
            ring: Arc::new(SpscRing::new(2)),
            work_window: vec![0.0; WORK_WINDOW_FRAMES * 2],
            work_valid_frames: 0,
            work_cursor: 0.0,
            equalizer: Equalizer::new(),
            crossfeed: Crossfeed::new(),
            cursor_frame_frac: 0.0,
            grain_phase: 0.0,
            grain_a_start: 0.0,
            grain_b_start: 0.0,
            grains_initialized: false,
            fade_gain: 0.0,
        }
    }
}

#[derive(Default)]
struct AiStaging {
    total_frames: usize,
    mix_44100: Vec<f32>,
    accum: [Vec<f32>; STEM_COUNT],
    weights: Vec<f32>,
}

struct SharedState {
    output_sample_rate: AtomicU32,
    output_channels: AtomicU16,
    source_sample_rate: AtomicU32,
    source_bits_per_sample: AtomicU16,
    source_bitrate_kbps: AtomicU32,
    resampler_phase: AtomicU8,

    data: Mutex<EngineData>,

    feeder_mutex: Mutex<()>,
    feeder_cv: Condvar,
    stream_stop_flag: AtomicBool,
    streaming_active: AtomicBool,
    stream_eof: AtomicBool,
    stream_total_frames: AtomicUsize,
    stream_seek_requested: AtomicBool,
    stream_seek_target_frame: AtomicUsize,

    peak_bits: AtomicU32,
    stream_failed: AtomicBool,

    state: AtomicU8,
    stem_mode_active: AtomicBool,
    cursor_frame: AtomicUsize,

    playback_speed_bits: AtomicU32,
    preserve_pitch: AtomicBool,

    has_pending_seek: AtomicBool,
    pending_seek_frame: AtomicUsize,
    needs_fade_in: AtomicBool,
}

impl SharedState {
    fn new(output_sample_rate: u32) -> Self {
        let rate = if (8000..=384_000).contains(&output_sample_rate) {
            output_sample_rate
        } else {
            48_000
        };
        Self {
            output_sample_rate: AtomicU32::new(rate),
            output_channels: AtomicU16::new(2),
            source_sample_rate: AtomicU32::new(0),
            source_bits_per_sample: AtomicU16::new(0),
            source_bitrate_kbps: AtomicU32::new(0),
            resampler_phase: AtomicU8::new(ResamplerPhase::LinearPhase as u8),
            data: Mutex::new(EngineData::new()),
            feeder_mutex: Mutex::new(()),
            feeder_cv: Condvar::new(),
            stream_stop_flag: AtomicBool::new(false),
            streaming_active: AtomicBool::new(false),
            stream_eof: AtomicBool::new(false),
            stream_total_frames: AtomicUsize::new(0),
            stream_seek_requested: AtomicBool::new(false),
            stream_seek_target_frame: AtomicUsize::new(0),
            peak_bits: AtomicU32::new(0.0_f32.to_bits()),
            stream_failed: AtomicBool::new(false),
            state: AtomicU8::new(PlaybackState::Stopped as u8),
            stem_mode_active: AtomicBool::new(false),
            cursor_frame: AtomicUsize::new(0),
            playback_speed_bits: AtomicU32::new(1.0_f32.to_bits()),
            preserve_pitch: AtomicBool::new(true),
            has_pending_seek: AtomicBool::new(false),
            pending_seek_frame: AtomicUsize::new(0),
            needs_fade_in: AtomicBool::new(true),
        }
    }

    #[inline]
    fn state(&self) -> PlaybackState {
        PlaybackState::from_u8(self.state.load(Ordering::Acquire))
    }

    #[inline]
    fn wake_feeder(&self) {
        let _lock = self.feeder_mutex.lock().unwrap();
        self.feeder_cv.notify_one();
    }
}

pub struct AudioEngine {
    shared: Arc<SharedState>,
    stream_thread: Mutex<Option<JoinHandle<()>>>,
    ai: Mutex<AiStaging>,
    resampler: Resampler,
    stem_mixer: StemMixer,
}

impl Drop for AudioEngine {
    fn drop(&mut self) {
        self.stop_stream_thread();
        self.release_ai_staging_buffers();
    }
}

impl Default for AudioEngine {
    fn default() -> Self {
        Self::new(48_000)
    }
}

impl AudioEngine {
    pub fn new(output_sample_rate: u32) -> Self {
        Self {
            shared: Arc::new(SharedState::new(output_sample_rate)),
            stream_thread: Mutex::new(None),
            ai: Mutex::new(AiStaging::default()),
            resampler: Resampler::new(ResamplerQuality::HighPrecision),
            stem_mixer: StemMixer::new(),
        }
    }

    pub fn set_output_sample_rate(&self, sample_rate: u32) {
        if (8000..=384_000).contains(&sample_rate) {
            self.shared
                .output_sample_rate
                .store(sample_rate, Ordering::Release);
        }
    }

    #[inline]
    pub fn output_sample_rate(&self) -> u32 {
        self.shared.output_sample_rate.load(Ordering::Acquire)
    }

    #[inline]
    pub fn output_channels(&self) -> u16 {
        self.shared.output_channels.load(Ordering::Acquire)
    }

    #[inline]
    pub fn source_sample_rate(&self) -> u32 {
        self.shared.source_sample_rate.load(Ordering::Acquire)
    }

    #[inline]
    pub fn source_bits_per_sample(&self) -> u16 {
        self.shared.source_bits_per_sample.load(Ordering::Acquire)
    }

    #[inline]
    pub fn source_bitrate_kbps(&self) -> u32 {
        self.shared.source_bitrate_kbps.load(Ordering::Acquire)
    }

    #[inline]
    pub fn resampler_phase(&self) -> ResamplerPhase {
        ResamplerPhase::from_i32(self.shared.resampler_phase.load(Ordering::Acquire) as i32)
            .unwrap_or(ResamplerPhase::LinearPhase)
    }

    #[inline]
    pub fn set_resampler_phase(&self, phase: ResamplerPhase) {
        self.shared
            .resampler_phase
            .store(phase as u8, Ordering::Release);
    }

    #[inline]
    pub fn state(&self) -> PlaybackState {
        self.shared.state()
    }

    #[inline]
    pub fn is_stem_mode_active(&self) -> bool {
        self.shared.stem_mode_active.load(Ordering::Acquire)
    }

    #[inline]
    pub fn is_streaming_mode(&self) -> bool {
        self.shared.streaming_active.load(Ordering::Acquire)
    }

    #[inline]
    pub fn cursor_frame(&self) -> usize {
        self.shared.cursor_frame.load(Ordering::Acquire)
    }

    #[inline]
    pub fn peak(&self) -> f32 {
        f32::from_bits(self.shared.peak_bits.load(Ordering::Relaxed))
    }

    #[inline]
    pub fn stream_failed(&self) -> bool {
        self.shared.stream_failed.load(Ordering::Acquire)
    }

    #[inline]
    pub fn playback_speed(&self) -> f32 {
        f32::from_bits(self.shared.playback_speed_bits.load(Ordering::Acquire))
    }

    #[inline]
    pub fn preserve_pitch(&self) -> bool {
        self.shared.preserve_pitch.load(Ordering::Acquire)
    }

    #[inline]
    pub fn resampler(&self) -> &Resampler {
        &self.resampler
    }

    #[inline]
    pub fn stem_mixer(&self) -> &StemMixer {
        &self.stem_mixer
    }

    pub fn total_frames(&self) -> usize {
        if self.shared.stem_mode_active.load(Ordering::Acquire) {
            let data = self.shared.data.lock().unwrap();
            if data.stem_pack.ready {
                return data.stem_pack.frame_count();
            }
        }
        if self.shared.streaming_active.load(Ordering::Acquire) {
            return self.shared.stream_total_frames.load(Ordering::Acquire);
        }
        let data = self.shared.data.lock().unwrap();
        data.track_buffer.frame_count()
    }

    pub(crate) fn ring_available_read_frames(&self) -> usize {
        let data = self.shared.data.lock().unwrap();
        data.ring.available_read_frames()
    }

    pub(crate) fn stop_stream_thread(&self) {
        self.shared.stream_stop_flag.store(true, Ordering::Release);
        self.shared.wake_feeder();
        if let Some(handle) = self.stream_thread.lock().unwrap().take() {
            let _ = handle.join();
        }
        self.shared.streaming_active.store(false, Ordering::Release);
    }

    pub(crate) fn reset_idle_standby(&self) {
        self.stop_stream_thread();
        let mut data = self.shared.data.lock().unwrap();
        self.shared
            .state
            .store(PlaybackState::Stopped as u8, Ordering::Release);
        data.track_buffer = AudioBuffer::default();
        data.stem_pack = StemPack::default();
    }

    pub(crate) fn set_eq_settings(&self, settings: crate::equalizer::EqSettings) {
        let mut data = self.shared.data.lock().unwrap();
        data.equalizer.set(settings);
    }

    pub(crate) fn set_crossfeed_settings(&self, settings: CrossfeedSettings) {
        let mut data = self.shared.data.lock().unwrap();
        data.crossfeed.set(settings);
    }

    pub(crate) fn snapshot_handoff(&self) -> Option<(Equalizer, Crossfeed, f32)> {
        let data = self.shared.data.try_lock().ok()?;
        Some((data.equalizer.clone(), data.crossfeed.clone(), data.fade_gain))
    }

    pub(crate) fn apply_handoff(
        &self,
        equalizer: Equalizer,
        crossfeed: Crossfeed,
        fade_gain: f32,
        speed: f32,
        preserve_pitch: bool,
    ) {
        if let Ok(mut data) = self.shared.data.try_lock() {
            data.equalizer = equalizer;
            data.crossfeed = crossfeed;
            data.fade_gain = fade_gain;
        }
        self.set_playback_speed(speed);
        self.set_preserve_pitch(preserve_pitch);
        self.shared.needs_fade_in.store(false, Ordering::Release);
    }

    /// Instant streaming load using background Symphonia decoder + streaming Rubato SRC + lock-free SPSC ring.
    pub fn load_track(&self, file_path: &Path, follow_source_rate: bool) -> Result<()> {
        let probe = SymphoniaStream::open(file_path, 2)?;
        let native_rate = probe.sample_rate();
        let channels = probe.output_channels();
        let src_bits = probe.bits_per_sample();
        let src_bitrate = probe.bitrate_kbps();
        let src_length_frames = probe.total_frames();
        drop(probe);

        if !(8000..=768_000).contains(&native_rate) || channels != 2 {
            return Err(Error::new(format!(
                "Unsupported sample rate or channels: {}",
                file_path.display()
            )));
        }

        self.stop_stream_thread();

        // Only the first item selects the DAC clock. A prepared successor keeps
        // this output rate so a gapless handoff never has to reopen the USB pipe.
        if follow_source_rate {
            self.set_output_sample_rate(native_rate.min(384_000));
        }

        let target_rate = self.output_sample_rate();
        let est_out_frames = if src_length_frames > 0 {
            ((src_length_frames as f64) * (target_rate as f64) / (native_rate as f64)).round()
                as usize
        } else {
            0
        };

        let ring = Arc::new(SpscRing::new(channels as usize));

        {
            let mut data = self.shared.data.lock().unwrap();
            data.loaded_track_path = file_path.to_path_buf();
            data.track_buffer = AudioBuffer::default();
            data.stem_pack = StemPack::default();
            self.shared.stem_mode_active.store(false, Ordering::Release);
            self.shared
                .source_sample_rate
                .store(native_rate, Ordering::Release);
            self.shared
                .source_bits_per_sample
                .store(src_bits, Ordering::Release);
            self.shared
                .source_bitrate_kbps
                .store(src_bitrate, Ordering::Release);
            self.shared
                .output_channels
                .store(channels, Ordering::Release);
            self.shared
                .stream_total_frames
                .store(est_out_frames, Ordering::Release);

            data.ring = Arc::clone(&ring);
            data.work_window
                .resize(WORK_WINDOW_FRAMES * channels as usize, 0.0);
            data.work_window.fill(0.0);
            data.work_valid_frames = 0;
            data.work_cursor = 0.0;

            self.shared.cursor_frame.store(0, Ordering::Release);
            data.cursor_frame_frac = 0.0;
            self.shared.has_pending_seek.store(false, Ordering::Release);
            self.shared
                .stream_seek_requested
                .store(false, Ordering::Release);
            self.shared.stream_eof.store(false, Ordering::Release);
            data.grains_initialized = false;
            data.fade_gain = 0.0;
            self.shared.needs_fade_in.store(true, Ordering::Release);
            self.shared
                .state
                .store(PlaybackState::Stopped as u8, Ordering::Release);
        }

        self.shared.stream_failed.store(false, Ordering::Release);
        self.shared.stream_stop_flag.store(false, Ordering::Release);
        self.shared.streaming_active.store(true, Ordering::Release);

        let shared_clone = Arc::clone(&self.shared);
        let path_owned = file_path.to_path_buf();
        let ring_clone = Arc::clone(&ring);
        let phase = self.resampler_phase();

        let handle = thread::Builder::new()
            .name("overdose-stream".to_owned())
            .spawn(move || {
                stream_thread_main(
                    shared_clone,
                    ring_clone,
                    path_owned,
                    target_rate,
                    channels,
                    phase,
                );
            })
            .map_err(|e| Error::new(format!("Failed to spawn stream thread: {e}")))?;

        *self.stream_thread.lock().unwrap() = Some(handle);

        // Bound startup wait even if the decoder has not filled the prebuffer yet.
        let deadline = Instant::now() + Duration::from_millis(100);
        while !self.shared.stream_failed.load(Ordering::Acquire)
            && ring.available_read_frames() < 8192
            && !self.shared.stream_eof.load(Ordering::Acquire)
        {
            if Instant::now() >= deadline {
                break;
            }
            thread::sleep(Duration::from_millis(2));
        }

        if self.shared.stream_failed.load(Ordering::Acquire) {
            self.stop_stream_thread();
            return Err(Error::new("Streaming decoder or SRC failed"));
        }

        Ok(())
    }

    pub fn load_buffer(&self, mut buffer: AudioBuffer) -> Result<()> {
        if buffer.is_empty()
            || buffer.format.channels > 8
            || !buffer.samples.len().is_multiple_of(buffer.format.channels as usize)
        {
            return Err(Error::new("Invalid audio buffer format or frame alignment"));
        }

        sanitize_pcm(&mut buffer.samples);
        let native_rate = buffer.format.sample_rate;
        let native_bits = buffer.format.bits_per_sample;
        let target_rate = self.output_sample_rate();
        let resampler = Resampler::with_phase(self.resampler.quality(), self.resampler_phase());
        let resampled = resampler.process(&buffer, target_rate)?;

        self.stop_stream_thread();
        let mut data = self.shared.data.lock().unwrap();
        data.loaded_track_path.clear();
        self.shared
            .source_sample_rate
            .store(native_rate, Ordering::Release);
        self.shared
            .source_bits_per_sample
            .store(native_bits, Ordering::Release);
        self.shared
            .source_bitrate_kbps
            .store(0, Ordering::Release);
        self.shared
            .output_channels
            .store(resampled.format.channels, Ordering::Release);
        self.shared.stream_failed.store(false, Ordering::Release);
        data.track_buffer = resampled;
        data.stem_pack = StemPack::default();
        self.shared.stem_mode_active.store(false, Ordering::Release);
        self.shared.cursor_frame.store(0, Ordering::Release);
        data.cursor_frame_frac = 0.0;
        self.shared.has_pending_seek.store(false, Ordering::Release);
        data.grains_initialized = false;
        data.fade_gain = 0.0;
        self.shared.needs_fade_in.store(true, Ordering::Release);
        self.shared
            .state
            .store(PlaybackState::Stopped as u8, Ordering::Release);
        Ok(())
    }

    pub fn load_stem_pack(&self, mut pack: StemPack) -> Result<()> {
        let expected = pack.frame_count();
        if !pack.ready || expected == 0 {
            return Err(Error::new("Cannot load empty or unready StemPack"));
        }

        let target_rate = self.output_sample_rate();
        let mut resampled_pack = StemPack {
            format: pack.format,
            stems: std::array::from_fn(|_| AudioBuffer::default()),
            ready: true,
        };
        let mut native_rate = pack.format.sample_rate;

        for i in 0..STEM_COUNT {
            if pack.stems[i].is_empty() {
                continue;
            }
            let channels = pack.stems[i].format.channels;
            if channels > 8
                || channels != pack.format.channels
                || !pack.stems[i].samples.len().is_multiple_of(channels as usize)
                || pack.stems[i].frame_count() != expected
                || pack.stems[i].format.sample_rate != pack.format.sample_rate
            {
                return Err(Error::new("Inconsistent stem format"));
            }
            sanitize_pcm(&mut pack.stems[i].samples);
            native_rate = pack.stems[i].format.sample_rate;
            if native_rate == target_rate {
                resampled_pack.stems[i] = std::mem::take(&mut pack.stems[i]);
            } else {
                resampled_pack.stems[i] = self.resampler.process(&pack.stems[i], target_rate)?;
                pack.stems[i] = AudioBuffer::default();
            }
            resampled_pack.format = resampled_pack.stems[i].format;
        }

        let mut data = self.shared.data.lock().unwrap();
        if self.shared.source_sample_rate.load(Ordering::Acquire) == 0 {
            self.shared
                .source_sample_rate
                .store(native_rate, Ordering::Release);
        }
        let streaming = self.shared.streaming_active.load(Ordering::Acquire);
        if (streaming || !data.track_buffer.is_empty())
            && self.output_channels() != resampled_pack.format.channels
        {
            return Err(Error::new("Stem channels differ from source"));
        }
        self.shared
            .output_channels
            .store(resampled_pack.format.channels, Ordering::Release);
        data.stem_pack = resampled_pack;
        self.shared.stem_mode_active.store(true, Ordering::Release);
        data.grains_initialized = false;
        self.shared.needs_fade_in.store(true, Ordering::Release);
        Ok(())
    }

    pub fn separate_loaded_track(
        &self,
        quality: StemQualityTier,
        cache_dir: &Path,
        track_cache_key: &str,
        on_progress: Option<ProgressCallback<'_>>,
    ) -> Result<()> {
        let (mut snapshot, file_path) = {
            let data = self.shared.data.lock().unwrap();
            (data.track_buffer.clone(), data.loaded_track_path.clone())
        };

        let cfg = StemSeparationConfig {
            quality,
            cache_dir: cache_dir.to_path_buf(),
            ..Default::default()
        };
        let separator = StemSeparator::new(cfg);

        if !cache_dir.as_os_str().is_empty()
            && !track_cache_key.is_empty()
            && let Ok(pack) = separator.load_from_cache(track_cache_key)
            && pack.stems.iter().all(|s| !s.is_empty())
        {
            if let Some(cb) = on_progress {
                cb(1.0, "Загружено из кэша");
            }
            return self.load_stem_pack(pack);
        }

        if snapshot.is_empty() {
            if file_path.as_os_str().is_empty() {
                return Err(Error::new("No track loaded to separate"));
            }
            if let Some(cb) = on_progress {
                cb(0.03, "Декодирование трека");
            }
            let decoded = AudioDecoder::decode_file(&file_path, 2)?;
            let target_rate = self.output_sample_rate();
            snapshot = self.resampler.process(&decoded, target_rate)?;
        }

        let pack = separator.separate(&snapshot, on_progress)?;

        if !cache_dir.as_os_str().is_empty() && !track_cache_key.is_empty() {
            let _ = separator.save_to_cache(track_cache_key, &pack);
        }

        self.load_stem_pack(pack)
    }

    // --- Native staging helpers for Meta HTDemucs v4 ONNX Runtime ---

    pub fn prepare_ai_mix_44100(&self, path: &Path) -> Result<usize> {
        let decoded = AudioDecoder::decode_file(path, 2)?;
        const MODEL_RATE: u32 = 44_100;
        let resampled = self.resampler.process(&decoded, MODEL_RATE)?;
        let frames = resampled.frame_count();
        drop(decoded);

        let mut ai = self.ai.lock().unwrap();
        ai.total_frames = frames;
        ai.mix_44100 = resampled.samples;
        for buf in &mut ai.accum {
            *buf = vec![0.0; frames * 2];
        }
        ai.weights = vec![0.0; frames];
        Ok(frames)
    }

    pub fn read_ai_chunk_planar(
        &self,
        start_frame: usize,
        chunk_frames: usize,
        out_planar: &mut [f32],
    ) -> bool {
        if chunk_frames == 0 || out_planar.len() < chunk_frames * 2 {
            return false;
        }
        let ai = self.ai.lock().unwrap();
        if ai.mix_44100.is_empty() || start_frame >= ai.total_frames {
            return false;
        }

        let copy_frames = chunk_frames.min(ai.total_frames - start_frame);
        let (out_l, out_r_rest) = out_planar.split_at_mut(chunk_frames);
        let out_r = &mut out_r_rest[..chunk_frames];

        for i in 0..copy_frames {
            let idx = (start_frame + i) * 2;
            out_l[i] = ai.mix_44100[idx];
            out_r[i] = ai.mix_44100[idx + 1];
        }
        if copy_frames < chunk_frames {
            out_l[copy_frames..chunk_frames].fill(0.0);
            out_r[copy_frames..chunk_frames].fill(0.0);
        }
        true
    }

    pub fn accumulate_ai_chunk_planar(
        &self,
        start_frame: usize,
        chunk_frames: usize,
        overlap_frames: usize,
        stems_planar: &[f32],
    ) -> bool {
        if chunk_frames == 0 || stems_planar.len() < STEM_COUNT * 2 * chunk_frames {
            return false;
        }
        let mut ai = self.ai.lock().unwrap();
        if ai.weights.is_empty() || start_frame >= ai.total_frames {
            return false;
        }

        let copy_frames = chunk_frames.min(ai.total_frames - start_frame);
        let safe_overlap = overlap_frames.min(chunk_frames / 2);

        // HTDemucs ONNX output stem order: 0=drums, 1=bass, 2=other, 3=vocals
        // Overdose StemId enum order:      0=Vocals, 1=Drums, 2=Bass, 3=Other
        const ONNX_TO_OVERDOSE: [usize; STEM_COUNT] = [
            StemId::Drums.index(),
            StemId::Bass.index(),
            StemId::Other.index(),
            StemId::Vocals.index(),
        ];

        let stem_stride = 2 * chunk_frames;
        for i in 0..copy_frames {
            let mut w = 1.0_f32;
            if safe_overlap > 0 {
                if i < safe_overlap {
                    w = i as f32 / safe_overlap as f32;
                } else if i >= chunk_frames - safe_overlap {
                    w = (chunk_frames - 1 - i) as f32 / safe_overlap as f32;
                }
            }
            w = w.max(1e-4);

            let dst_frame = start_frame + i;
            ai.weights[dst_frame] += w;
            let dst_idx = dst_frame * 2;

            for onnx_idx in 0..STEM_COUNT {
                let src_l = &stems_planar[onnx_idx * stem_stride..];
                let src_r = &src_l[chunk_frames..];
                let dst = &mut ai.accum[ONNX_TO_OVERDOSE[onnx_idx]];
                dst[dst_idx] += src_l[i] * w;
                dst[dst_idx + 1] += src_r[i] * w;
            }
        }
        true
    }

    pub fn finalize_ai_stems(&self, cache_dir: &Path, track_key: &str) -> Result<()> {
        let pack = {
            let mut ai = self.ai.lock().unwrap();
            if ai.total_frames == 0 || ai.weights.is_empty() {
                return Err(Error::new("No AI staging stems to finalize"));
            }

            let format = AudioFormat {
                sample_rate: 44_100,
                channels: 2,
                bits_per_sample: 32,
            };
            let total_frames = ai.total_frames;
            let mut stems: [AudioBuffer; STEM_COUNT] =
                std::array::from_fn(|_| AudioBuffer::default());

            for s in 0..STEM_COUNT {
                let mut samples = std::mem::take(&mut ai.accum[s]);
                for f in 0..total_frames {
                    let inv_w = 1.0 / ai.weights[f].max(1e-8);
                    samples[f * 2] *= inv_w;
                    samples[f * 2 + 1] *= inv_w;
                }
                stems[s] = AudioBuffer::new(format, samples);
            }

            StemPack {
                format,
                stems,
                ready: true,
            }
        };

        self.release_ai_staging_buffers();

        if !cache_dir.as_os_str().is_empty() && !track_key.is_empty() {
            let dir = ai_cache_dir_for(cache_dir, track_key);
            if std::fs::create_dir_all(&dir).is_ok() {
                for stem_id in StemId::ALL {
                    let stem_path = dir.join(format!("{}.wav", stem_id.name()));
                    let _ = AudioDecoder::write_wav_file(&stem_path, &pack.stems[stem_id.index()]);
                }
            }
        }

        self.load_stem_pack(pack)
    }

    pub fn load_cached_ai_stems(&self, cache_dir: &Path, track_key: &str) -> Result<()> {
        if cache_dir.as_os_str().is_empty() || track_key.is_empty() {
            return Err(Error::new("Cache path or key is empty"));
        }

        let dir = ai_cache_dir_for(cache_dir, track_key);
        if !dir.exists() {
            return Err(Error::new("No cached HTDemucs stems found"));
        }

        let mut pack = StemPack::default();
        for stem_id in StemId::ALL {
            let stem_path = dir.join(format!("{}.wav", stem_id.name()));
            if !stem_path.exists() {
                return Err(Error::new("Incomplete HTDemucs cache"));
            }
            let buf = AudioDecoder::decode_wav_file(&stem_path)?;
            pack.format = buf.format;
            pack.stems[stem_id.index()] = buf;
        }
        pack.ready = true;
        self.load_stem_pack(pack)
    }

    pub fn release_ai_staging_buffers(&self) {
        let mut ai = self.ai.lock().unwrap();
        ai.total_frames = 0;
        ai.mix_44100 = Vec::new();
        for buf in &mut ai.accum {
            *buf = Vec::new();
        }
        ai.weights = Vec::new();
    }

    // --- Transport & DSP controls ---

    pub fn play(&self) {
        self.shared.needs_fade_in.store(true, Ordering::Release);
        self.shared
            .state
            .store(PlaybackState::Playing as u8, Ordering::Release);
        self.shared.wake_feeder();
    }

    pub fn pause(&self) {
        if self.shared.state() == PlaybackState::Playing {
            self.shared
                .state
                .store(PlaybackState::Paused as u8, Ordering::Release);
            self.shared.needs_fade_in.store(true, Ordering::Release);
        }
    }

    pub fn configure_eq(&self, enabled: bool, preamp: f32, gains: EqGains) {
        let settings = Equalizer::design(self.output_sample_rate(), enabled, preamp, gains);
        self.set_eq_settings(settings);
    }

    pub fn configure_peq(&self, enabled: bool, preamp: f32, bands: &[PeqBand]) {
        let settings = Equalizer::design_peq(self.output_sample_rate(), enabled, preamp, bands);
        self.set_eq_settings(settings);
    }

    pub fn configure_crossfeed(&self, preset: CrossfeedPreset) {
        let settings = Crossfeed::design(self.output_sample_rate(), preset);
        self.set_crossfeed_settings(settings);
    }

    pub fn stop(&self) {
        let _lock = self.shared.data.lock().unwrap();
        self.shared
            .state
            .store(PlaybackState::Stopped as u8, Ordering::Release);
        self.shared.cursor_frame.store(0, Ordering::Release);
        self.shared.pending_seek_frame.store(0, Ordering::Release);
        self.shared.has_pending_seek.store(true, Ordering::Release);
        if self.shared.streaming_active.load(Ordering::Acquire) {
            self.shared
                .stream_seek_target_frame
                .store(0, Ordering::Release);
            self.shared
                .stream_seek_requested
                .store(true, Ordering::Release);
            self.shared.wake_feeder();
        }
        self.shared.needs_fade_in.store(true, Ordering::Release);
    }

    pub fn seek_frame(&self, frame_index: usize) {
        let limit = self.total_frames();
        let clamped = if limit > 0 {
            frame_index.min(limit)
        } else {
            frame_index
        };
        let _lock = self.shared.data.lock().unwrap();
        self.shared
            .pending_seek_frame
            .store(clamped, Ordering::Release);
        self.shared.has_pending_seek.store(true, Ordering::Release);
        self.shared.cursor_frame.store(clamped, Ordering::Release);
        if self.shared.streaming_active.load(Ordering::Acquire)
            && !self.shared.stem_mode_active.load(Ordering::Acquire)
        {
            self.shared
                .stream_seek_target_frame
                .store(clamped, Ordering::Release);
            self.shared
                .stream_seek_requested
                .store(true, Ordering::Release);
            self.shared.wake_feeder();
        }
        self.shared.needs_fade_in.store(true, Ordering::Release);
    }

    pub fn set_playback_speed(&self, speed: f32) {
        if !speed.is_finite() {
            return;
        }
        let clamped = speed.clamp(0.5, 2.0);
        self.shared
            .playback_speed_bits
            .store(clamped.to_bits(), Ordering::Release);
    }

    pub fn set_preserve_pitch(&self, preserve: bool) {
        self.shared.preserve_pitch.store(preserve, Ordering::Release);
    }

    pub fn set_stem_mode_active(&self, enabled: bool) {
        let mut data = self.shared.data.lock().unwrap();
        if enabled && !data.stem_pack.ready {
            self.shared.stem_mode_active.store(false, Ordering::Release);
            return;
        }
        data.grains_initialized = false;
        self.shared
            .stem_mode_active
            .store(enabled, Ordering::Release);
        if !enabled && self.shared.streaming_active.load(Ordering::Acquire) {
            data.work_valid_frames = 0;
            data.work_cursor = 0.0;
            data.grains_initialized = false;
            self.shared.stream_seek_target_frame.store(
                self.shared.cursor_frame.load(Ordering::Acquire),
                Ordering::Release,
            );
            self.shared
                .stream_seek_requested
                .store(true, Ordering::Release);
            self.shared.wake_feeder();
        }
        self.shared.needs_fade_in.store(true, Ordering::Release);
    }

    /// Real-time safe audio callback render (`try_lock` + lock-free ring buffer + 6 ms de-click + speed/pitch-lock + EQ).
    /// Pass `device_channels = 0` to use `output_channels()`.
    pub fn render(
        &self,
        out_interleaved: &mut [f32],
        requested_frames: usize,
        device_channels: usize,
    ) -> usize {
        if requested_frames == 0 {
            return 0;
        }

        let channels = self.shared.output_channels.load(Ordering::Acquire) as usize;
        let out_ch = if device_channels != 0 {
            device_channels
        } else {
            channels
        };
        let total_out_samples = requested_frames * out_ch;
        if out_interleaved.len() < total_out_samples {
            return 0;
        }

        let Ok(mut data) = self.shared.data.try_lock() else {
            out_interleaved[..total_out_samples].fill(0.0);
            self.shared
                .peak_bits
                .store(0.0_f32.to_bits(), Ordering::Relaxed);
            return 0;
        };

        if (device_channels != 0 && device_channels != channels)
            || self.shared.state() != PlaybackState::Playing
        {
            out_interleaved[..total_out_samples].fill(0.0);
            self.shared
                .peak_bits
                .store(0.0_f32.to_bits(), Ordering::Relaxed);
            return 0;
        }

        let use_stems =
            self.shared.stem_mode_active.load(Ordering::Acquire) && data.stem_pack.ready;
        let use_stream = !use_stems && self.shared.streaming_active.load(Ordering::Acquire);

        if use_stream
            && (self.shared.stream_seek_requested.load(Ordering::Acquire)
                || self.shared.stream_failed.load(Ordering::Acquire))
        {
            self.shared
                .peak_bits
                .store(0.0_f32.to_bits(), Ordering::Relaxed);
            if self.shared.stream_failed.load(Ordering::Acquire) {
                self.shared
                    .state
                    .store(PlaybackState::Stopped as u8, Ordering::Release);
            }
            out_interleaved[..total_out_samples].fill(0.0);
            return 0;
        }

        if self.shared.has_pending_seek.swap(false, Ordering::AcqRel) {
            let seek_pos = self.shared.pending_seek_frame.load(Ordering::Acquire);
            data.cursor_frame_frac = seek_pos as f64;
            data.work_valid_frames = 0;
            data.work_cursor = 0.0;
            data.grains_initialized = false;
            data.fade_gain = 0.0;
        }
        if self.shared.needs_fade_in.swap(false, Ordering::AcqRel) {
            data.fade_gain = 0.0;
        }

        if data.fade_gain == 0.0 {
            data.equalizer.reset();
            data.crossfeed.reset();
        }

        let speed = self.playback_speed();
        let keep_pitch = self.preserve_pitch();
        let unity_speed = (speed - 1.0).abs() < 0.002;
        let sr = self.output_sample_rate() as f32;
        let fade_step = 1.0 / (0.006 * sr).max(1.0);

        if unity_speed || !keep_pitch {
            data.grains_initialized = false;
        }

        let mut rendered_frames = 0usize;

        if use_stream {
            let max_frames = self.shared.stream_total_frames.load(Ordering::Acquire);
            let producer_done = self.shared.stream_eof.load(Ordering::Acquire);
            const SLICE: usize = 4096;

            if unity_speed {
                let used = data.work_cursor as usize;
                if used < data.work_valid_frames {
                    rendered_frames = requested_frames.min(data.work_valid_frames - used);
                    let count = rendered_frames * channels;
                    out_interleaved[..count].copy_from_slice(
                        &data.work_window[used * channels..used * channels + count],
                    );
                    data.work_cursor += rendered_frames as f64;
                }
                if data.work_cursor >= data.work_valid_frames as f64 {
                    data.work_cursor = 0.0;
                    data.work_valid_frames = 0;
                    let rem = requested_frames - rendered_frames;
                    if rem > 0 {
                        rendered_frames += data.ring.read_frames(
                            &mut out_interleaved[rendered_frames * channels..],
                            rem,
                        );
                    }
                }
                if rendered_frames > 0 && data.fade_gain < 1.0 {
                    for f in 0..rendered_frames {
                        data.fade_gain = (data.fade_gain + fade_step).min(1.0);
                        let base = f * channels;
                        for ch in 0..channels {
                            out_interleaved[base + ch] *= data.fade_gain;
                        }
                        if data.fade_gain >= 1.0 {
                            break;
                        }
                    }
                }
                data.cursor_frame_frac += rendered_frames as f64;
                if rendered_frames < requested_frames
                    && producer_done
                    && data.ring.available_read_frames() == 0
                {
                    self.shared
                        .state
                        .store(PlaybackState::Stopped as u8, Ordering::Release);
                }
            } else if !keep_pitch {
                let need = ((requested_frames.min(SLICE) as f64) * speed as f64).ceil() as usize + 8;
                fill_stream_work_window(&mut data, channels, sr, need);
                let mut sample = [0.0_f32; 8];
                for f in 0..requested_frames {
                    if f != 0 && f % SLICE == 0 {
                        fill_stream_work_window(&mut data, channels, sr, need);
                    }
                    if data.work_cursor >= data.work_valid_frames as f64 {
                        if producer_done && data.ring.available_read_frames() == 0 {
                            self.shared
                                .state
                                .store(PlaybackState::Stopped as u8, Ordering::Release);
                        }
                        break;
                    }
                    if !producer_done && data.work_cursor + 1.0 >= data.work_valid_frames as f64 {
                        break;
                    }
                    sample_work_window(&data, channels, data.work_cursor, &mut sample[..channels]);
                    data.fade_gain = (data.fade_gain + fade_step).min(1.0);
                    let base = f * channels;
                    for ch in 0..channels {
                        out_interleaved[base + ch] = sample[ch] * data.fade_gain;
                    }
                    data.work_cursor += speed as f64;
                    data.cursor_frame_frac += speed as f64;
                    rendered_frames += 1;
                }
            } else {
                let grain_size = (0.045 * sr as f64).max(512.0);
                let half_grain = grain_size * 0.5;
                let need = ((requested_frames.min(SLICE) as f64) * speed as f64 + grain_size).ceil()
                    as usize
                    + 16;
                fill_stream_work_window(&mut data, channels, sr, need);

                if !data.grains_initialized {
                    data.grain_phase = 0.0;
                    data.grain_a_start = data.work_cursor;
                    data.grain_b_start = data.work_cursor - half_grain;
                    data.grains_initialized = true;
                }

                let mut sample_a = [0.0_f32; 8];
                let mut sample_b = [0.0_f32; 8];
                for f in 0..requested_frames {
                    if f != 0 && f % SLICE == 0 {
                        fill_stream_work_window(&mut data, channels, sr, need);
                    }
                    if data.work_cursor >= data.work_valid_frames as f64 {
                        if producer_done && data.ring.available_read_frames() == 0 {
                            self.shared
                                .state
                                .store(PlaybackState::Stopped as u8, Ordering::Release);
                        }
                        break;
                    }
                    if !producer_done
                        && data.work_cursor + grain_size >= data.work_valid_frames as f64
                    {
                        break;
                    }
                    let phase_a = data.grain_phase;
                    let phase_b = (data.grain_phase + half_grain) % grain_size;
                    if phase_a < 1.0 {
                        data.grain_a_start = aligned_grain_start(
                            &data,
                            &self.stem_mixer,
                            channels,
                            true,
                            false,
                            data.work_cursor,
                            data.grain_b_start + phase_b - phase_a,
                            half_grain,
                        );
                    }
                    if phase_b < 1.0 {
                        data.grain_b_start = aligned_grain_start(
                            &data,
                            &self.stem_mixer,
                            channels,
                            true,
                            false,
                            data.work_cursor,
                            data.grain_a_start + phase_a - phase_b,
                            half_grain,
                        );
                    }

                    let w_a = hann_window(phase_a / grain_size);
                    let w_b = hann_window(phase_b / grain_size);
                    sample_work_window(
                        &data,
                        channels,
                        data.grain_a_start + phase_a,
                        &mut sample_a[..channels],
                    );
                    sample_work_window(
                        &data,
                        channels,
                        data.grain_b_start + phase_b,
                        &mut sample_b[..channels],
                    );

                    data.fade_gain = (data.fade_gain + fade_step).min(1.0);
                    let base = f * channels;
                    for ch in 0..channels {
                        out_interleaved[base + ch] =
                            (sample_a[ch] * w_a + sample_b[ch] * w_b) * data.fade_gain;
                    }

                    data.grain_phase += 1.0;
                    if data.grain_phase >= grain_size {
                        data.grain_phase -= grain_size;
                    }
                    data.work_cursor += speed as f64;
                    data.cursor_frame_frac += speed as f64;
                    rendered_frames += 1;
                }
            }

            if rendered_frames < requested_frames {
                out_interleaved[rendered_frames * channels..total_out_samples].fill(0.0);
            }
            let raw_cursor = data.cursor_frame_frac.max(0.0) as usize;
            let clamped_cursor = if max_frames > 0 {
                raw_cursor.min(max_frames)
            } else {
                raw_cursor
            };
            self.shared
                .cursor_frame
                .store(clamped_cursor, Ordering::Release);

            return finish_render(
                &mut data,
                &self.shared.peak_bits,
                out_interleaved,
                rendered_frames,
                channels,
            );
        }

        // Buffered / Stems mode
        let max_frames = if use_stems {
            data.stem_pack.frame_count()
        } else {
            data.track_buffer.frame_count()
        };
        if max_frames == 0 {
            out_interleaved[..total_out_samples].fill(0.0);
            return 0;
        }

        if unity_speed {
            let cursor = data.cursor_frame_frac.max(0.0) as usize;
            if cursor >= max_frames {
                out_interleaved[..total_out_samples].fill(0.0);
                self.shared
                    .state
                    .store(PlaybackState::Stopped as u8, Ordering::Release);
                return 0;
            }

            let frames_to_render = requested_frames.min(max_frames - cursor);
            if use_stems {
                let mut slices: [Option<&[f32]>; STEM_COUNT] = [None; STEM_COUNT];
                for s in 0..STEM_COUNT {
                    let stem_buf = &data.stem_pack.stems[s];
                    if !stem_buf.is_empty() && (cursor + frames_to_render) <= stem_buf.frame_count()
                    {
                        let ch = stem_buf.format.channels as usize;
                        slices[s] = Some(&stem_buf.samples[cursor * ch..]);
                    }
                }
                self.stem_mixer.mix_interleaved(
                    slices,
                    frames_to_render,
                    channels as u16,
                    out_interleaved,
                );
            } else {
                let count = frames_to_render * channels;
                out_interleaved[..count].copy_from_slice(
                    &data.track_buffer.samples[cursor * channels..cursor * channels + count],
                );
            }

            if data.fade_gain < 1.0 {
                for f in 0..frames_to_render {
                    data.fade_gain = (data.fade_gain + fade_step).min(1.0);
                    let base = f * channels;
                    for ch in 0..channels {
                        out_interleaved[base + ch] *= data.fade_gain;
                    }
                    if data.fade_gain >= 1.0 {
                        break;
                    }
                }
            }

            data.cursor_frame_frac = (cursor + frames_to_render) as f64;
            rendered_frames = frames_to_render;
            if frames_to_render < requested_frames {
                self.shared
                    .state
                    .store(PlaybackState::Stopped as u8, Ordering::Release);
            }
        } else if !keep_pitch {
            let mut frame_sample = [0.0_f32; 8];
            for f in 0..requested_frames {
                if data.cursor_frame_frac >= max_frames as f64 {
                    self.shared
                        .state
                        .store(PlaybackState::Stopped as u8, Ordering::Release);
                    break;
                }
                sample_frame_locked(
                    &data,
                    &self.stem_mixer,
                    channels,
                    use_stems,
                    data.cursor_frame_frac,
                    max_frames,
                    &mut frame_sample[..channels],
                );
                data.fade_gain = (data.fade_gain + fade_step).min(1.0);
                let base = f * channels;
                for ch in 0..channels {
                    out_interleaved[base + ch] = frame_sample[ch] * data.fade_gain;
                }
                data.cursor_frame_frac += speed as f64;
                rendered_frames += 1;
            }
        } else {
            let grain_size = (0.045 * sr as f64).max(512.0);
            let half_grain = grain_size * 0.5;
            if !data.grains_initialized {
                data.grain_phase = 0.0;
                data.grain_a_start = data.cursor_frame_frac;
                data.grain_b_start = data.cursor_frame_frac - half_grain;
                data.grains_initialized = true;
            }

            let mut sample_a = [0.0_f32; 8];
            let mut sample_b = [0.0_f32; 8];
            for f in 0..requested_frames {
                if data.cursor_frame_frac >= max_frames as f64 {
                    self.shared
                        .state
                        .store(PlaybackState::Stopped as u8, Ordering::Release);
                    break;
                }
                let phase_a = data.grain_phase;
                let phase_b = (data.grain_phase + half_grain) % grain_size;
                if phase_a < 1.0 {
                    data.grain_a_start = aligned_grain_start(
                        &data,
                        &self.stem_mixer,
                        channels,
                        false,
                        use_stems,
                        data.cursor_frame_frac,
                        data.grain_b_start + phase_b - phase_a,
                        half_grain,
                    );
                }
                if phase_b < 1.0 {
                    data.grain_b_start = aligned_grain_start(
                        &data,
                        &self.stem_mixer,
                        channels,
                        false,
                        use_stems,
                        data.cursor_frame_frac,
                        data.grain_a_start + phase_a - phase_b,
                        half_grain,
                    );
                }

                let w_a = hann_window(phase_a / grain_size);
                let w_b = hann_window(phase_b / grain_size);
                sample_frame_locked(
                    &data,
                    &self.stem_mixer,
                    channels,
                    use_stems,
                    data.grain_a_start + phase_a,
                    max_frames,
                    &mut sample_a[..channels],
                );
                sample_frame_locked(
                    &data,
                    &self.stem_mixer,
                    channels,
                    use_stems,
                    data.grain_b_start + phase_b,
                    max_frames,
                    &mut sample_b[..channels],
                );

                data.fade_gain = (data.fade_gain + fade_step).min(1.0);
                let base = f * channels;
                for ch in 0..channels {
                    out_interleaved[base + ch] =
                        (sample_a[ch] * w_a + sample_b[ch] * w_b) * data.fade_gain;
                }

                data.grain_phase += 1.0;
                if data.grain_phase >= grain_size {
                    data.grain_phase -= grain_size;
                }
                data.cursor_frame_frac += speed as f64;
                rendered_frames += 1;
            }
        }

        if rendered_frames < requested_frames {
            out_interleaved[rendered_frames * channels..total_out_samples].fill(0.0);
        }

        self.shared.cursor_frame.store(
            (data.cursor_frame_frac.max(0.0) as usize).min(max_frames),
            Ordering::Release,
        );

        finish_render(
            &mut data,
            &self.shared.peak_bits,
            out_interleaved,
            rendered_frames,
            channels,
        )
    }
}

fn finish_render(
    data: &mut EngineData,
    peak_bits: &AtomicU32,
    out_interleaved: &mut [f32],
    frames: usize,
    channels: usize,
) -> usize {
    data.equalizer.process(out_interleaved, frames, channels);
    data.crossfeed.process(out_interleaved, frames, channels);
    let mut peak = 0.0_f32;
    for x in &mut out_interleaved[..frames * channels] {
        if !x.is_finite() {
            *x = 0.0;
        }
        let a = x.abs();
        if a > peak {
            peak = a;
        }
    }
    peak_bits.store(peak.to_bits(), Ordering::Relaxed);
    frames
}

/// Match overlapping waveforms before crossfading so overlapping OLA grains stay phase-locked
/// across all channels and stems without shifting the transport clock.
#[allow(clippy::too_many_arguments)]
fn aligned_grain_start(
    data: &EngineData,
    stem_mixer: &StemMixer,
    channels: usize,
    stream: bool,
    stems: bool,
    cursor: f64,
    reference: f64,
    half_grain: f64,
) -> f64 {
    let frames = if stream {
        data.work_valid_frames
    } else if stems {
        data.stem_pack.frame_count()
    } else {
        data.track_buffer.frame_count()
    };

    let radius = (half_grain / 5.0) as i32;
    let stride = (radius / 48).max(1);
    let center = (half_grain / 8.0) as usize;

    if radius <= 0
        || cursor < (radius + 1) as f64
        || reference < 0.0
        || (cursor + radius as f64).max(reference) + half_grain * 0.55 >= frames as f64
    {
        return cursor;
    }

    let origin = cursor as isize + center as isize;
    let ref_pos = reference as usize + center;
    let pcm: &[f32] = if stream {
        &data.work_window
    } else {
        &data.track_buffer.samples
    };

    let mut gains = [0.0_f32; STEM_COUNT];
    if stems {
        for i in 0..STEM_COUNT {
            if !data.stem_pack.stems[i].is_empty() {
                gains[i] = stem_mixer.effective_gain(StemId::ALL[i]);
            }
        }
    }

    let sample_at = |index: usize| -> f32 {
        if !stems {
            return pcm[index];
        }
        let mut mix = 0.0_f32;
        for i in 0..STEM_COUNT {
            if gains[i] > 0.0 {
                mix += gains[i] * data.stem_pack.stems[i].samples[index];
            }
        }
        mix
    };

    let mut taps = [0usize; 32];
    for (i, tap) in taps.iter_mut().enumerate() {
        *tap = ((i as f64 * half_grain) / 80.0) as usize + (i % 3);
    }

    let error_at = |offset: i32| -> f32 {
        let mut sum = 0.0_f32;
        for &tap in &taps {
            let a = ((origin + offset as isize) as usize + tap) * channels;
            let b = (ref_pos + tap) * channels;
            for ch in 0..channels {
                let d = sample_at(a + ch) - sample_at(b + ch);
                sum += d * d;
            }
        }
        sum
    };

    let mut best = 0i32;
    let mut score = error_at(0);
    if score < 1e-12 {
        return cursor;
    }
    let penalty = score * 0.02 / (radius * radius) as f32;

    let mut i = stride;
    while i <= radius {
        for off in [i, -i] {
            let candidate = error_at(off) + penalty * (off * off) as f32;
            if candidate < score {
                best = off;
                score = candidate;
            }
        }
        i += stride;
    }
    let coarse = best;
    let lo = (-radius).max(coarse - stride + 1);
    let hi = radius.min(coarse + stride - 1);
    for off in lo..=hi {
        let candidate = error_at(off) + penalty * (off * off) as f32;
        if candidate < score {
            best = off;
            score = candidate;
        }
    }

    cursor.floor() + best as f64 + (reference - reference.floor())
}

fn sample_frame_locked(
    data: &EngineData,
    stem_mixer: &StemMixer,
    channels: usize,
    use_stems: bool,
    frame_pos: f64,
    max_frames: usize,
    out_frame: &mut [f32],
) {
    if max_frames == 0 || frame_pos < 0.0 || frame_pos >= max_frames as f64 {
        out_frame.fill(0.0);
        return;
    }

    let i0 = frame_pos as usize;
    let i1 = (i0 + 1).min(max_frames - 1);
    let frac = (frame_pos - i0 as f64) as f32;

    if use_stems {
        let mut gains = [0.0_f32; STEM_COUNT];
        for s in 0..STEM_COUNT {
            if !data.stem_pack.stems[s].is_empty() {
                gains[s] = stem_mixer.effective_gain(StemId::ALL[s]);
            }
        }
        for ch in 0..channels {
            let mut sum = 0.0_f32;
            for s in 0..STEM_COUNT {
                if gains[s] <= 0.0 {
                    continue;
                }
                let buf = &data.stem_pack.stems[s];
                if i1 >= buf.frame_count() {
                    continue;
                }
                let s0 = buf.samples[i0 * channels + ch];
                let s1 = buf.samples[i1 * channels + ch];
                sum += (s0 + (s1 - s0) * frac) * gains[s];
            }
            out_frame[ch] = soft_limit(sum);
        }
    } else {
        for ch in 0..channels {
            let s0 = data.track_buffer.samples[i0 * channels + ch];
            let s1 = data.track_buffer.samples[i1 * channels + ch];
            out_frame[ch] = s0 + (s1 - s0) * frac;
        }
    }
}

fn fill_stream_work_window(
    data: &mut EngineData,
    channels: usize,
    sample_rate: f32,
    needed_frames: usize,
) {
    let history = (0.050 * sample_rate as f64).ceil() + 512.0;
    if data.work_cursor >= history + 4096.0 {
        let drop = (data.work_cursor - history) as usize;
        if drop >= data.work_valid_frames {
            data.work_valid_frames = 0;
            data.work_cursor = 0.0;
        } else {
            let remain = data.work_valid_frames - drop;
            data.work_window
                .copy_within(drop * channels..(drop + remain) * channels, 0);
            data.work_valid_frames = remain;
            data.work_cursor -= drop as f64;
            data.grain_a_start -= drop as f64;
            data.grain_b_start -= drop as f64;
        }
    }

    let want_total = WORK_WINDOW_FRAMES.min(data.work_cursor as usize + needed_frames);
    if data.work_valid_frames < want_total {
        let to_pull = want_total - data.work_valid_frames;
        let pulled = data.ring.read_frames(
            &mut data.work_window[data.work_valid_frames * channels..],
            to_pull,
        );
        data.work_valid_frames += pulled;
    }
}

fn sample_work_window(data: &EngineData, channels: usize, local_pos: f64, out_frame: &mut [f32]) {
    if data.work_valid_frames == 0 || local_pos < 0.0 || local_pos >= data.work_valid_frames as f64
    {
        out_frame.fill(0.0);
        return;
    }
    let i0 = local_pos as usize;
    let i1 = (i0 + 1).min(data.work_valid_frames - 1);
    let frac = (local_pos - i0 as f64) as f32;
    for ch in 0..channels {
        let s0 = data.work_window[i0 * channels + ch];
        let s1 = data.work_window[i1 * channels + ch];
        out_frame[ch] = s0 + (s1 - s0) * frac;
    }
}

fn stream_thread_main(
    shared: Arc<SharedState>,
    ring: Arc<SpscRing>,
    path: PathBuf,
    target_rate: u32,
    channels: u16,
    phase: ResamplerPhase,
) {
    let mut decoder = match SymphoniaStream::open(&path, channels) {
        Ok(d) => d,
        Err(_) => {
            shared.stream_failed.store(true, Ordering::Release);
            shared.stream_eof.store(true, Ordering::Release);
            return;
        }
    };

    let src_rate = decoder.sample_rate();
    if decoder.output_channels() != channels || !(8000..=768_000).contains(&src_rate) {
        shared.stream_failed.store(true, Ordering::Release);
        shared.stream_eof.store(true, Ordering::Release);
        return;
    }

    let need_resample = src_rate != target_rate && src_rate > 0;
    let mut src = if need_resample {
        match StreamingResampler::new_with_phase(src_rate, target_rate, channels as usize, phase) {
            Ok(r) => Some(r),
            Err(_) => {
                shared.stream_failed.store(true, Ordering::Release);
                shared.stream_eof.store(true, Ordering::Release);
                return;
            }
        }
    } else {
        None
    };

    let ch = channels as usize;
    const IN_CHUNK_FRAMES: usize = 2048;
    let mut in_chunk = vec![0.0_f32; IN_CHUNK_FRAMES * ch];
    let mut out_chunk: Vec<f32> = Vec::with_capacity(8192 * ch);
    let mut pending_offset_frames = 0usize;
    let mut pending_frames = 0usize;
    let mut decoder_done = false;
    let mut flushed = false;

    while !shared.stream_stop_flag.load(Ordering::Acquire) {
        // Handle seeks immediately on the feeder thread so the audio callback stays wait-free.
        if shared.stream_seek_requested.load(Ordering::Acquire) {
            let target_out_frame = shared.stream_seek_target_frame.load(Ordering::Acquire);
            let target_src_frame = if need_resample {
                ((target_out_frame as f64) * (src_rate as f64) / (target_rate as f64)).round()
                    as u64
            } else {
                target_out_frame as u64
            };

            if decoder.seek_to_frame(target_src_frame).is_err() {
                shared.stream_failed.store(true, Ordering::Release);
                break;
            }
            if let Some(ref mut r) = src {
                r.reset();
            }

            // Producer cannot reset consumer index during a read -> hold data lock briefly.
            let _data_lock = shared.data.lock().unwrap();
            if shared.stream_seek_target_frame.load(Ordering::Acquire) != target_out_frame {
                continue;
            }
            ring.clear();
            shared.stream_seek_requested.store(false, Ordering::Release);
            out_chunk.clear();
            pending_offset_frames = 0;
            pending_frames = 0;
            decoder_done = false;
            flushed = false;
            shared.stream_eof.store(false, Ordering::Release);
        }

        let at_end = decoder_done && flushed && pending_frames == 0;
        if at_end || (shared.state() != PlaybackState::Playing && ring.available_read_frames() >= 8192)
        {
            if at_end {
                shared.stream_eof.store(true, Ordering::Release);
            }
            let mut guard = shared.feeder_mutex.lock().unwrap();
            while !(shared.stream_stop_flag.load(Ordering::Acquire)
                || shared.stream_seek_requested.load(Ordering::Acquire)
                || (!at_end && shared.state() == PlaybackState::Playing))
            {
                guard = shared.feeder_cv.wait(guard).unwrap();
            }
            continue;
        }

        // Flush leftover frames into the ring buffer first.
        if pending_frames > 0 {
            let written = ring.write_frames(
                &out_chunk[pending_offset_frames * ch..],
                pending_frames,
            );
            pending_offset_frames += written;
            pending_frames -= written;
            if pending_frames > 0 {
                thread::sleep(Duration::from_millis(4));
                continue;
            }
            out_chunk.clear();
            pending_offset_frames = 0;
        }

        let reserve_need = if need_resample {
            ((IN_CHUNK_FRAMES as f64) * (target_rate as f64) / (src_rate as f64)).ceil() as usize
                + 512
        } else {
            IN_CHUNK_FRAMES
        };
        if ring.available_write_frames() < reserve_need.min(RING_CAPACITY_FRAMES / 2) {
            thread::sleep(Duration::from_millis(5));
            continue;
        }

        let mut frames_read = 0usize;
        if !decoder_done {
            match decoder.read_frames(&mut in_chunk, IN_CHUNK_FRAMES) {
                Ok(n) => {
                    frames_read = n;
                    if n == 0 {
                        decoder_done = true;
                    }
                }
                Err(_) => {
                    shared.stream_failed.store(true, Ordering::Release);
                    break;
                }
            }
        }

        out_chunk.clear();
        if let Some(ref mut r) = src {
            if frames_read > 0 && r.push(&in_chunk[..frames_read * ch], &mut out_chunk).is_err() {
                shared.stream_failed.store(true, Ordering::Release);
                break;
            }
            if decoder_done && !flushed {
                if r.flush(&mut out_chunk).is_err() {
                    shared.stream_failed.store(true, Ordering::Release);
                    break;
                }
                flushed = true;
            }
        } else {
            if frames_read > 0 {
                out_chunk.extend_from_slice(&in_chunk[..frames_read * ch]);
            }
            if decoder_done {
                flushed = true;
            }
        }

        let out_produced = out_chunk.len() / ch;
        if out_produced > 0 {
            let written = ring.write_frames(&out_chunk, out_produced);
            pending_offset_frames = written;
            pending_frames = out_produced - written;
            if pending_frames == 0 {
                out_chunk.clear();
                pending_offset_frames = 0;
            }
        }
    }
}
