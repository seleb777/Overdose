use crate::types::{sanitize_pcm, AudioBuffer, AudioFormat, Error, Result};
use std::fs::File;
use std::io::{BufWriter, Read, Seek, SeekFrom, Write};
use std::path::Path;
use std::sync::OnceLock;

use symphonia::core::audio::sample::Sample;
use symphonia::core::codecs::audio::well_known::{
    CODEC_ID_OPUS, CODEC_ID_PCM_F32BE, CODEC_ID_PCM_F32LE, CODEC_ID_PCM_F64BE, CODEC_ID_PCM_F64LE,
    CODEC_ID_PCM_S16BE, CODEC_ID_PCM_S16LE, CODEC_ID_PCM_S24BE, CODEC_ID_PCM_S24LE,
    CODEC_ID_PCM_S32BE, CODEC_ID_PCM_S32LE, CODEC_ID_PCM_U8,
};
use symphonia::core::codecs::audio::{AudioDecoder as SymphoniaAudioDecoder, AudioDecoderOptions};
use symphonia::core::codecs::registry::CodecRegistry;
use symphonia::core::common::Tier;
use symphonia::core::errors::Error as SymphoniaError;
use symphonia::core::formats::probe::Hint;
use symphonia::core::formats::{FormatOptions, FormatReader, SeekMode, SeekTo, TrackType};
use symphonia::core::io::MediaSourceStream;
use symphonia::core::meta::MetadataOptions;
use symphonia::core::units::{Time, TimeBase, Timestamp};

static CODEC_REGISTRY: OnceLock<CodecRegistry> = OnceLock::new();

fn codec_registry() -> &'static CodecRegistry {
    CODEC_REGISTRY.get_or_init(|| {
        let mut registry = CodecRegistry::new();
        symphonia::default::register_enabled_codecs(&mut registry);
        registry.register_audio_decoder_at_tier::<symphonia_opus::OpusDecoder>(Tier::Fallback);
        registry
    })
}

fn read_u16_le(p: &[u8]) -> u16 {
    u16::from_le_bytes([p[0], p[1]])
}

fn read_u32_le(p: &[u8]) -> u32 {
    u32::from_le_bytes([p[0], p[1], p[2], p[3]])
}

/// Streaming pure-Rust audio decoder powered by Symphonia + symphonia-opus
/// (FLAC, MP3, WAV, OGG Vorbis, Opus, AAC, ALAC, AIFF, MKV/WebM/MP4).
pub struct SymphoniaStream {
    format: Box<dyn FormatReader>,
    decoder: Box<dyn SymphoniaAudioDecoder>,
    track_id: u32,
    sample_rate: u32,
    native_channels: u16,
    output_channels: u16,
    bits_per_sample: u16,
    bitrate_kbps: u32,
    total_frames: u64,
    start_ts: i64,
    time_base: Option<TimeBase>,
    raw_scratch: Vec<f32>,
    leftover: Vec<f32>,
    leftover_pos: usize,
    opus_delay: u64,
    opus_delay_pending: u64,
    skip_frames: u64,
    eof: bool,
}

impl SymphoniaStream {
    /// Opens an audio file for streaming decode.
    /// If `requested_channels == 0`, preserves native channel count.
    /// Otherwise adapts decoded frames to `requested_channels` (e.g., mono -> stereo duplication).
    pub fn open(path: &Path, requested_channels: u16) -> Result<Self> {
        let file = File::open(path)
            .map_err(|e| Error::new(format!("Failed to open audio file '{}': {e}", path.display())))?;
        let file_size_bytes = file.metadata().ok().map(|m| m.len()).unwrap_or(0);
        let mss = MediaSourceStream::new(Box::new(file), Default::default());

        let mut hint = Hint::new();
        if let Some(ext) = path.extension().and_then(|e| e.to_str()) {
            hint.with_extension(ext);
        }

        let fmt_opts = FormatOptions::default();
        let meta_opts = MetadataOptions::default();
        let dec_opts = AudioDecoderOptions::default();

        let format = symphonia::default::get_probe()
            .probe(&hint, mss, fmt_opts, meta_opts)
            .map_err(|e| {
                Error::new(format!(
                    "Failed to probe audio file '{}' (supported: FLAC, MP3, WAV, OGG Vorbis, Opus, AAC, ALAC, AIFF): {e}",
                    path.display()
                ))
            })?;

        let track = format
            .default_track(TrackType::Audio)
            .ok_or_else(|| Error::new(format!("No audio track found in '{}'", path.display())))?;

        let audio_params = track
            .codec_params
            .as_ref()
            .and_then(|p| p.audio())
            .ok_or_else(|| {
                Error::new(format!(
                    "Missing audio codec parameters in '{}'",
                    path.display()
                ))
            })?;

        let track_id = track.id;
        let start_ts = track.start_ts.get();
        let time_base = track.time_base;
        let track_num_frames = track.num_frames;
        let track_duration = track.duration;
        let track_delay = track.delay.unwrap_or(0) as u64;
        let is_opus = audio_params.codec == CODEC_ID_OPUS;

        let decoder = codec_registry()
            .make_audio_decoder(audio_params, &dec_opts)
            .map_err(|e| {
                Error::new(format!(
                    "Failed to initialize audio decoder for '{}': {e}",
                    path.display()
                ))
            })?;

        // Prefer the decoder's resolved parameters (e.g. Opus always outputs 48 kHz
        // even when a container omits sample_rate or stores the original input rate).
        let resolved_params = decoder.codec_params();
        let sample_rate = resolved_params
            .sample_rate
            .or(audio_params.sample_rate)
            .ok_or_else(|| {
                Error::new(format!(
                    "Audio file '{}' has unknown sample rate",
                    path.display()
                ))
            })?;
        let native_channels = resolved_params
            .channels
            .as_ref()
            .or(audio_params.channels.as_ref())
            .map(|c| c.count() as u16)
            .unwrap_or(0);
        let bits_per_sample = resolved_params
            .bits_per_sample
            .or(audio_params.bits_per_sample)
            .or(resolved_params.bits_per_coded_sample)
            .or(audio_params.bits_per_coded_sample)
            .map(|b| b as u16)
            .unwrap_or_else(|| match audio_params.codec {
                CODEC_ID_PCM_U8 => 8,
                CODEC_ID_PCM_S16LE | CODEC_ID_PCM_S16BE => 16,
                CODEC_ID_PCM_S24LE | CODEC_ID_PCM_S24BE => 24,
                CODEC_ID_PCM_S32LE
                | CODEC_ID_PCM_S32BE
                | CODEC_ID_PCM_F32LE
                | CODEC_ID_PCM_F32BE => 32,
                CODEC_ID_PCM_F64LE | CODEC_ID_PCM_F64BE => 64,
                _ => 0,
            });

        if sample_rate == 0 || native_channels == 0 {
            return Err(Error::new(format!(
                "Decoded audio file '{}' has invalid format (0 channels or 0 Hz)",
                path.display()
            )));
        }

        let output_channels = if requested_channels == 0 {
            native_channels
        } else {
            requested_channels
        };

        let opus_delay = if is_opus && track_delay > 0 {
            if sample_rate == 48_000 {
                track_delay
            } else {
                (track_delay * sample_rate as u64) / 48_000
            }
        } else {
            0
        };

        let raw_total_frames = if let Some(n) = track_num_frames {
            n
        } else if let (Some(dur), Some(tb)) = (track_duration, time_base) {
            if tb.numer.get() == 1 && tb.denom.get() == sample_rate {
                dur.get()
            } else {
                let secs = dur.get() as f64 * tb.numer.get() as f64 / tb.denom.get() as f64;
                (secs * sample_rate as f64).round().max(0.0) as u64
            }
        } else {
            0
        };
        let total_frames = raw_total_frames.saturating_sub(opus_delay);
        let bitrate_kbps = if file_size_bytes > 0 && total_frames > 0 && sample_rate > 0 {
            ((file_size_bytes as f64 * 8.0 * sample_rate as f64) / (total_frames as f64 * 1000.0))
                .round()
                .clamp(0.0, 99_999.0) as u32
        } else {
            0
        };

        Ok(Self {
            format,
            decoder,
            track_id,
            sample_rate,
            native_channels,
            output_channels,
            bits_per_sample,
            bitrate_kbps,
            total_frames,
            start_ts,
            time_base,
            raw_scratch: Vec::new(),
            leftover: Vec::new(),
            leftover_pos: 0,
            opus_delay,
            opus_delay_pending: opus_delay,
            skip_frames: 0,
            eof: false,
        })
    }

    #[inline]
    pub fn sample_rate(&self) -> u32 {
        self.sample_rate
    }

    #[inline]
    pub fn native_channels(&self) -> u16 {
        self.native_channels
    }

    #[inline]
    pub fn output_channels(&self) -> u16 {
        self.output_channels
    }

    #[inline]
    pub fn bits_per_sample(&self) -> u16 {
        self.bits_per_sample
    }

    #[inline]
    pub fn bitrate_kbps(&self) -> u32 {
        self.bitrate_kbps
    }

    #[inline]
    pub fn total_frames(&self) -> u64 {
        self.total_frames
    }

    pub fn seek_to_frame(&mut self, target_frame: u64) -> Result<()> {
        let clamped_frame = if self.total_frames > 0 {
            target_frame.min(self.total_frames)
        } else {
            target_frame
        };
        let raw_target_frame = clamped_frame.saturating_add(self.opus_delay);

        let is_frame_timebase = matches!(
            self.time_base,
            Some(tb) if tb.numer.get() == 1 && tb.denom.get() == self.sample_rate
        );

        let seek_to = if is_frame_timebase || self.time_base.is_none() {
            let ts = Timestamp::new(self.start_ts.saturating_add(raw_target_frame as i64));
            SeekTo::Timestamp {
                ts,
                track_id: self.track_id,
            }
        } else {
            let secs = raw_target_frame as f64 / self.sample_rate as f64;
            let whole = secs.floor() as i64;
            let nanos = ((secs - whole as f64) * 1_000_000_000.0).clamp(0.0, 999_999_999.0) as u32;
            SeekTo::Time {
                time: Time::try_new(whole, nanos).unwrap_or(Time::ZERO),
                track_id: Some(self.track_id),
            }
        };

        let seeked = self
            .format
            .seek(SeekMode::Accurate, seek_to)
            .map_err(|e| Error::new(format!("Seek failed: {e}")))?;

        self.decoder.reset();
        self.leftover.clear();
        self.leftover_pos = 0;
        self.opus_delay_pending = 0;
        self.eof = false;

        let delta_ticks = seeked.required_ts.get().saturating_sub(seeked.actual_ts.get());
        self.skip_frames = if delta_ticks <= 0 {
            0
        } else if is_frame_timebase || self.time_base.is_none() {
            delta_ticks as u64
        } else if let Some(tb) = self.time_base {
            let secs = delta_ticks as f64 * tb.numer.get() as f64 / tb.denom.get() as f64;
            (secs * self.sample_rate as f64).round().max(0.0) as u64
        } else {
            0
        };

        Ok(())
    }

    /// Reads up to `max_frames` interleaved float32 frames into `out` (length >= max_frames * output_channels).
    /// Returns number of frames actually written (`0` indicates EOF).
    pub fn read_frames(&mut self, out: &mut [f32], max_frames: usize) -> Result<usize> {
        let out_ch = self.output_channels as usize;
        if max_frames == 0 || out_ch == 0 {
            return Ok(0);
        }
        debug_assert!(out.len() >= max_frames * out_ch);

        let mut written_frames = 0usize;

        while written_frames < max_frames {
            // Drain leftover buffer first.
            let leftover_samples = self.leftover.len().saturating_sub(self.leftover_pos);
            if leftover_samples >= out_ch {
                let avail_frames = leftover_samples / out_ch;
                let take = avail_frames.min(max_frames - written_frames);
                let src_start = self.leftover_pos;
                let src_end = src_start + take * out_ch;
                let dst_start = written_frames * out_ch;
                out[dst_start..dst_start + take * out_ch]
                    .copy_from_slice(&self.leftover[src_start..src_end]);
                self.leftover_pos = src_end;
                written_frames += take;
                if self.leftover_pos >= self.leftover.len() {
                    self.leftover.clear();
                    self.leftover_pos = 0;
                }
                continue;
            }

            if self.eof {
                break;
            }

            // Pull next packet from demuxer.
            let packet = match self.format.next_packet() {
                Ok(Some(p)) => p,
                Ok(None) => {
                    self.eof = true;
                    break;
                }
                Err(SymphoniaError::IoError(ref e))
                    if e.kind() == std::io::ErrorKind::UnexpectedEof =>
                {
                    self.eof = true;
                    break;
                }
                Err(e) => return Err(Error::new(format!("Demux error: {e}"))),
            };

            if packet.track_id != self.track_id {
                continue;
            }

            let audio_buf = match self.decoder.decode(&packet) {
                Ok(buf) => buf,
                Err(SymphoniaError::DecodeError(_)) => continue,
                Err(e) => return Err(Error::new(format!("Decode error: {e}"))),
            };

            let frames = audio_buf.frames();
            if frames == 0 {
                continue;
            }

            let total_in_samples = audio_buf.samples_interleaved();
            let in_ch = total_in_samples
                .checked_div(frames)
                .unwrap_or(self.native_channels as usize);
            if in_ch == 0 {
                continue;
            }

            self.raw_scratch.resize(total_in_samples, f32::MID);
            audio_buf.copy_to_slice_interleaved(&mut self.raw_scratch);
            sanitize_pcm(&mut self.raw_scratch);

            // Apply packet gapless trimming (encoder delay / EOF padding) for decoders
            // such as symphonia-opus that return the full untrimmed frame block.
            let mut start_frame = 0usize;
            let mut end_frame = frames;
            let trim_start = packet.trim_start.get() as usize;
            let trim_end = packet.trim_end.get() as usize;
            let expected_untrimmed = (packet.dur.get() as usize)
                .saturating_add(trim_start)
                .saturating_add(trim_end);
            if (trim_start > 0 || trim_end > 0) && expected_untrimmed == frames {
                start_frame = trim_start.min(frames);
                end_frame = frames.saturating_sub(trim_end).max(start_frame);
                if trim_start > 0 && self.opus_delay_pending > 0 {
                    self.opus_delay_pending =
                        self.opus_delay_pending.saturating_sub(trim_start as u64);
                }
            }

            // Trim RFC 7845 OpusHead pre_skip if the container exposed track.delay without packet.trim_start.
            if self.opus_delay_pending > 0 {
                let avail = end_frame - start_frame;
                let to_skip = (self.opus_delay_pending as usize).min(avail);
                self.opus_delay_pending -= to_skip as u64;
                start_frame += to_skip;
            }

            // Skip leading frames after coarse packet seek.
            if self.skip_frames > 0 {
                let avail = end_frame - start_frame;
                let to_skip = (self.skip_frames as usize).min(avail);
                self.skip_frames -= to_skip as u64;
                start_frame += to_skip;
            }
            if start_frame >= end_frame {
                continue;
            }

            let valid_frames = end_frame - start_frame;
            self.leftover.clear();
            self.leftover_pos = 0;
            self.leftover.reserve(valid_frames * out_ch);

            if in_ch == out_ch {
                self.leftover
                    .extend_from_slice(&self.raw_scratch[start_frame * in_ch..end_frame * in_ch]);
            } else if in_ch == 1 && out_ch == 2 {
                for f in start_frame..end_frame {
                    let s = self.raw_scratch[f];
                    self.leftover.push(s);
                    self.leftover.push(s);
                }
            } else if in_ch > 2 && out_ch == 2 {
                // Standard stereo downmix preserving front L/R + center/surround balance.
                for f in start_frame..end_frame {
                    let base = f * in_ch;
                    let mut l = self.raw_scratch[base];
                    let mut r = self.raw_scratch[base + 1];
                    if in_ch >= 3 {
                        let center = self.raw_scratch[base + 2] * std::f32::consts::FRAC_1_SQRT_2;
                        l += center;
                        r += center;
                    }
                    if in_ch >= 5 {
                        // Surround L/R (skip LFE at index 3 for 5.1)
                        let s_idx = if in_ch >= 6 { 4 } else { 3 };
                        l += self.raw_scratch[base + s_idx] * std::f32::consts::FRAC_1_SQRT_2;
                        r += self.raw_scratch[base + s_idx + 1] * std::f32::consts::FRAC_1_SQRT_2;
                    }
                    let scale = if in_ch >= 5 {
                        0.5
                    } else {
                        std::f32::consts::FRAC_1_SQRT_2
                    };
                    self.leftover.push((l * scale).clamp(-1.0, 1.0));
                    self.leftover.push((r * scale).clamp(-1.0, 1.0));
                }
            } else {
                // General fallback: copy overlapping channels, pad extras with ch 0 or 0.0.
                for f in start_frame..end_frame {
                    let base = f * in_ch;
                    for ch in 0..out_ch {
                        let v = if ch < in_ch {
                            self.raw_scratch[base + ch]
                        } else {
                            self.raw_scratch[base]
                        };
                        self.leftover.push(v);
                    }
                }
            }
        }

        Ok(written_frames)
    }
}

pub struct AudioDecoder;

impl AudioDecoder {
    /// Decodes a local WAV file (PCM 16/24/32-bit int or 32-bit IEEE float) into interleaved float32 PCM.
    pub fn decode_wav_file(path: &Path) -> Result<AudioBuffer> {
        let mut file = File::open(path)
            .map_err(|_| Error::new(format!("Failed to open WAV file: {}", path.display())))?;

        let file_size = file
            .metadata()
            .map_err(|_| Error::new("Cannot determine WAV size"))?
            .len();

        let mut riff_header = [0u8; 12];
        file.read_exact(&mut riff_header)
            .map_err(|_| Error::new("WAV file is truncated (missing RIFF header)"))?;

        if &riff_header[0..4] != b"RIFF" || &riff_header[8..12] != b"WAVE" {
            return Err(Error::new("Invalid WAV header (expected RIFF/WAVE)"));
        }

        let mut has_fmt = false;
        let mut has_data = false;
        let mut audio_format = 0u16;
        let mut channels = 0u16;
        let mut sample_rate = 0u32;
        let mut bits_per_sample = 0u16;
        let mut data_offset = 0u64;
        let mut data_size = 0usize;
        let mut offset = 12u64;

        while offset + 8 <= file_size {
            let mut chunk_header = [0u8; 8];
            if file.read_exact(&mut chunk_header).is_err() {
                break;
            }
            offset += 8;
            let chunk_size = read_u32_le(&chunk_header[4..8]) as u64;

            if offset > file_size || chunk_size > file_size - offset {
                return Err(Error::new("Truncated WAV chunk"));
            }

            if &chunk_header[0..4] == b"fmt " {
                if !(16..=65536).contains(&chunk_size) {
                    return Err(Error::new("Invalid WAV fmt chunk size"));
                }
                let mut fmt = vec![0u8; chunk_size as usize];
                file.read_exact(&mut fmt)
                    .map_err(|_| Error::new("Truncated WAV fmt chunk"))?;
                audio_format = read_u16_le(&fmt[0..2]);
                channels = read_u16_le(&fmt[2..4]);
                sample_rate = read_u32_le(&fmt[4..8]);
                bits_per_sample = read_u16_le(&fmt[14..16]);

                if audio_format == 0xFFFE && chunk_size >= 40 {
                    audio_format = read_u16_le(&fmt[24..26]);
                }
                has_fmt = true;
            } else if &chunk_header[0..4] == b"data" {
                data_offset = offset;
                data_size = chunk_size as usize;
                file.seek(SeekFrom::Current(chunk_size as i64))
                    .map_err(|_| Error::new("Failed to advance past WAV data chunk"))?;
                has_data = true;
            } else {
                file.seek(SeekFrom::Current(chunk_size as i64))
                    .map_err(|_| Error::new("Failed to skip WAV chunk"))?;
            }
            offset += chunk_size;

            if (chunk_size & 1) != 0 && offset < file_size {
                file.seek(SeekFrom::Current(1)).ok();
                offset += 1;
            }

            if has_fmt && has_data {
                break;
            }
        }

        if !has_fmt || !has_data {
            return Err(Error::new("WAV file missing fmt or data chunk"));
        }
        if channels == 0 || sample_rate == 0 {
            return Err(Error::new("Invalid WAV channel count or sample rate"));
        }

        let bytes_per_sample = (bits_per_sample / 8) as usize;
        if bytes_per_sample == 0
            || data_size == 0
            || !data_size.is_multiple_of(bytes_per_sample * channels as usize)
        {
            return Err(Error::new("Invalid WAV sample bit depth or alignment"));
        }

        match (audio_format, bits_per_sample) {
            (1, 16) | (1, 24) | (1, 32) | (3, 32) => {}
            _ => {
                return Err(Error::new(format!(
                    "Unsupported WAV format (format={audio_format}, bits={bits_per_sample})"
                )));
            }
        }

        file.seek(SeekFrom::Start(data_offset))
            .map_err(|_| Error::new("Failed to seek to WAV data chunk"))?;

        // Stream-decode in 65532-byte chunks (multiple of LCM(2, 3, 4) = 12) so peak RAM
        // stays at 1x instead of holding both raw bytes and decoded f32 samples simultaneously.
        const IO_CHUNK_BYTES: usize = 65_532;
        let total_samples = data_size / bytes_per_sample;
        let mut samples = Vec::with_capacity(total_samples);
        let mut io_buf = vec![0u8; IO_CHUNK_BYTES.min(data_size)];
        let mut remaining_bytes = data_size;

        while remaining_bytes > 0 {
            let chunk_bytes = remaining_bytes.min(io_buf.len());
            file.read_exact(&mut io_buf[..chunk_bytes])
                .map_err(|_| Error::new("Truncated WAV data chunk"))?;
            let chunk = &io_buf[..chunk_bytes];

            match (audio_format, bits_per_sample) {
                (1, 16) => {
                    const SCALE: f32 = 1.0 / 32768.0;
                    for &p in chunk.as_chunks::<2>().0 {
                        samples.push(i16::from_le_bytes(p) as f32 * SCALE);
                    }
                }
                (1, 24) => {
                    const SCALE: f32 = 1.0 / 8_388_608.0;
                    for &p in chunk.as_chunks::<3>().0 {
                        let mut v =
                            (p[0] as i32) | ((p[1] as i32) << 8) | ((p[2] as i32) << 16);
                        if (v & 0x800000) != 0 {
                            v |= !0xFFFFFF;
                        }
                        samples.push(v as f32 * SCALE);
                    }
                }
                (1, 32) => {
                    const SCALE: f32 = 1.0 / 2_147_483_648.0;
                    for &p in chunk.as_chunks::<4>().0 {
                        samples.push(i32::from_le_bytes(p) as f32 * SCALE);
                    }
                }
                (3, 32) => {
                    let start = samples.len();
                    for &p in chunk.as_chunks::<4>().0 {
                        samples.push(f32::from_le_bytes(p));
                    }
                    sanitize_pcm(&mut samples[start..]);
                }
                _ => unreachable!(),
            }
            remaining_bytes -= chunk_bytes;
        }

        Ok(AudioBuffer {
            format: AudioFormat {
                sample_rate,
                channels,
                bits_per_sample: 32,
            },
            samples,
        })
    }

    /// Writes interleaved float32 PCM to a standard 32-bit IEEE float WAV file in 64 KB chunks.
    pub fn write_wav_file(path: &Path, buffer: &AudioBuffer) -> Result<()> {
        if buffer.is_empty() {
            return Err(Error::new("Cannot write empty AudioBuffer to WAV"));
        }

        if let Some(parent) = path.parent()
            && !parent.as_os_str().is_empty()
        {
            std::fs::create_dir_all(parent).ok();
        }

        let file = File::create(path).map_err(|e| {
            Error::new(format!(
                "Failed to open output WAV file '{}': {e}",
                path.display()
            ))
        })?;
        let mut out = BufWriter::with_capacity(65_536, file);

        let channels = buffer.format.channels;
        let sample_rate = buffer.format.sample_rate;
        let bits_per_sample = 32u16;
        let block_align = channels * (bits_per_sample / 8);
        let byte_rate = sample_rate * block_align as u32;
        let data_size = (buffer.samples.len() * std::mem::size_of::<f32>()) as u32;
        let riff_size = 36u32.wrapping_add(data_size);

        let mut header = [0u8; 44];
        header[0..4].copy_from_slice(b"RIFF");
        header[4..8].copy_from_slice(&riff_size.to_le_bytes());
        header[8..12].copy_from_slice(b"WAVE");
        header[12..16].copy_from_slice(b"fmt ");
        header[16..20].copy_from_slice(&16u32.to_le_bytes());
        header[20..22].copy_from_slice(&3u16.to_le_bytes()); // IEEE float
        header[22..24].copy_from_slice(&channels.to_le_bytes());
        header[24..28].copy_from_slice(&sample_rate.to_le_bytes());
        header[28..32].copy_from_slice(&byte_rate.to_le_bytes());
        header[32..34].copy_from_slice(&block_align.to_le_bytes());
        header[34..36].copy_from_slice(&bits_per_sample.to_le_bytes());
        header[36..40].copy_from_slice(b"data");
        header[40..44].copy_from_slice(&data_size.to_le_bytes());
        out.write_all(&header)?;

        // Stream samples in 64 KB chunks without allocating a full-track byte buffer.
        let mut chunk_bytes = [0u8; 65_536];
        for sample_chunk in buffer.samples.chunks(16_384) {
            let n_bytes = sample_chunk.len() * 4;
            for (dst, &s) in chunk_bytes[..n_bytes]
                .as_chunks_mut::<4>()
                .0
                .iter_mut()
                .zip(sample_chunk.iter())
            {
                *dst = s.to_le_bytes();
            }
            out.write_all(&chunk_bytes[..n_bytes])?;
        }
        out.flush()?;
        Ok(())
    }

    /// Decodes FLAC, MP3, WAV, OGG Vorbis, Opus, AAC, ALAC, AIFF preserving native sample rate.
    /// Pass `requested_channels = 0` to keep native channels, or e.g. `2` for stereo.
    pub fn decode_file(path: &Path, requested_channels: u16) -> Result<AudioBuffer> {
        let mut stream = SymphoniaStream::open(path, requested_channels)?;
        let channels = stream.output_channels();
        let sample_rate = stream.sample_rate();

        let mut samples = Vec::new();
        let hint_frames = stream.total_frames();
        if hint_frames > 0 {
            let cap_frames = (hint_frames as usize).min(1 << 20);
            samples.reserve(cap_frames * channels as usize);
        }

        const CHUNK_FRAMES: usize = 8192;
        let mut chunk = vec![0.0_f32; CHUNK_FRAMES * channels as usize];

        loop {
            let frames_read = stream.read_frames(&mut chunk, CHUNK_FRAMES)?;
            if frames_read == 0 {
                break;
            }
            samples.extend_from_slice(&chunk[..frames_read * channels as usize]);
        }

        if samples.is_empty() {
            return Err(Error::new(format!(
                "Decoded audio file contains 0 PCM frames: {}",
                path.display()
            )));
        }

        Ok(AudioBuffer {
            format: AudioFormat {
                sample_rate,
                channels,
                bits_per_sample: 32,
            },
            samples,
        })
    }

    /// Streams an audio file in small chunks to extract normalized waveform peaks `[0.08, 1.0]`.
    pub fn extract_waveform_peaks(path: &Path, bar_count: usize) -> Result<Vec<f32>> {
        if bar_count == 0 {
            return Ok(Vec::new());
        }

        let mut stream = SymphoniaStream::open(path, 0)?;
        let channels = stream.output_channels() as usize;
        if channels == 0 {
            return Err(Error::new(
                "Invalid channel count (0) during waveform extraction",
            ));
        }

        let total_frames = stream.total_frames();
        if total_frames == 0 {
            return Err(Error::new("Unknown duration"));
        }

        let mut sum_sq = vec![0.0_f64; bar_count];
        let mut counts = vec![0usize; bar_count];

        const CHUNK_FRAMES: usize = 4096;
        let mut chunk = vec![0.0_f32; CHUNK_FRAMES * channels];
        let stride: usize = if total_frames > 200_000 { 8 } else { 1 };
        let mut frame_cursor = 0u64;

        loop {
            let frames_read = stream.read_frames(&mut chunk, CHUNK_FRAMES)?;
            if frames_read == 0 {
                break;
            }
            let mut f = 0usize;
            while f < frames_read {
                let abs_frame = frame_cursor + f as u64;
                let mut bar = ((abs_frame as u128 * bar_count as u128) / total_frames as u128) as usize;
                if bar >= bar_count {
                    bar = bar_count - 1;
                }

                let base = f * channels;
                let mut peak = 0.0_f32;
                for ch in 0..channels {
                    let v = chunk[base + ch].abs();
                    if v.is_finite() && v > peak {
                        peak = v;
                    }
                }
                sum_sq[bar] += (peak as f64) * (peak as f64);
                counts[bar] += 1;
                f += stride;
            }
            frame_cursor += frames_read as u64;
        }

        let mut peaks = vec![0.0_f32; bar_count];
        let mut max_val = 0.0_f32;
        for i in 0..bar_count {
            if counts[i] > 0 {
                peaks[i] = (sum_sq[i] / counts[i] as f64).sqrt() as f32;
                if peaks[i] > max_val {
                    max_val = peaks[i];
                }
            }
        }

        if max_val > 1e-5 {
            for p in &mut peaks {
                *p = (0.08 + 0.92 * (*p / max_val)).clamp(0.08, 1.0);
            }
        } else {
            peaks.fill(0.0);
        }

        Ok(peaks)
    }
}
