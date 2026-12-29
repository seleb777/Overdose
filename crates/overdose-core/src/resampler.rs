use crate::types::{AudioBuffer, AudioFormat, Error, Result};
use rubato::audioadapter_buffers::direct::InterleavedSlice;
use rubato::{
    Async, Fft, FixedAsync, FixedSync, Indexing, Resampler as RubatoResampler,
    SincInterpolationParameters, SincInterpolationType, WindowFunction,
};
use rustfft::num_complex::Complex;
use rustfft::FftPlanner;
use std::f64::consts::PI;

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ResamplerQuality {
    FastLinear,
    HighCubic,
    /// Studio-reference pure-Rust f64 resampler (Rubato VHQ linear-phase FFT/Sinc
    /// or cepstral minimum-phase Blackman-Harris2 polyphase FIR).
    HighPrecision,
}

#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum ResamplerPhase {
    /// Linear-phase Blackman-Harris2 FFT (Rubato VHQ f64, symmetric impulse).
    #[default]
    LinearPhase = 0,
    /// Minimum-phase Blackman-Harris2 polyphase FIR (cepstral conversion, zero pre-ringing).
    MinimumPhase = 1,
}

impl ResamplerPhase {
    pub fn from_i32(v: i32) -> Option<Self> {
        match v {
            0 => Some(Self::LinearPhase),
            1 => Some(Self::MinimumPhase),
            _ => None,
        }
    }
}

#[inline]
fn cubic_hermite(y0: f32, y1: f32, y2: f32, y3: f32, t: f32) -> f32 {
    let c0 = y1;
    let c1 = 0.5 * (y2 - y0);
    let c2 = y0 - 2.5 * y1 + 2.0 * y2 - 0.5 * y3;
    let c3 = 0.5 * (y3 - y0) + 1.5 * (y1 - y2);
    ((c3 * t + c2) * t + c1) * t + c0
}

#[inline]
fn sample_at_clamped(buf: &AudioBuffer, frame: isize, ch: usize) -> f32 {
    let max_frame = buf.frame_count().saturating_sub(1) as isize;
    let clamped = frame.clamp(0, max_frame) as usize;
    buf.samples[clamped * buf.format.channels as usize + ch]
}

#[inline]
pub(crate) fn interpolate_frame(
    input: &AudioBuffer,
    base_frame: isize,
    frac: f32,
    use_cubic: bool,
    output: &mut [f32],
) {
    let channels = input.format.channels as usize;
    for (ch, slot) in output.iter_mut().enumerate().take(channels) {
        *slot = if use_cubic {
            let y0 = sample_at_clamped(input, base_frame - 1, ch);
            let y1 = sample_at_clamped(input, base_frame, ch);
            let y2 = sample_at_clamped(input, base_frame + 1, ch);
            let y3 = sample_at_clamped(input, base_frame + 2, ch);
            cubic_hermite(y0, y1, y2, y3, frac)
        } else {
            let y1 = sample_at_clamped(input, base_frame, ch);
            let y2 = sample_at_clamped(input, base_frame + 1, ch);
            y1 + (y2 - y1) * frac
        };
    }
}

fn gcd(mut a: usize, mut b: usize) -> usize {
    while b != 0 {
        let t = a % b;
        a = b;
        b = t;
    }
    a.max(1)
}

fn build_rubato_backend(
    src_rate: u32,
    dst_rate: u32,
    channels: usize,
) -> Result<Box<dyn RubatoResampler<f64>>> {
    let sr_in = src_rate as usize;
    let sr_out = dst_rate as usize;
    let g = gcd(sr_in, sr_out);
    let min_in = sr_in / g;
    let min_out = sr_out / g;

    // Prefer the synchronous f64 FFT resampler for all standard rational sample-rate ratios.
    // Size the single FFT block so BOTH fft_size_in and fft_size_out are >= 1024 frames
    // (capped at 8192 input frames for extreme 8:1 downsampling like 384k -> 48k).
    // With WindowFunction::BlackmanHarris2 in f64 this yields linear phase,
    // >98.5% Nyquist passband (>21.7 kHz @ 44.1 kHz), and >175 dB stopband attenuation.
    if min_in <= 2048 && min_out <= 2048 {
        let target_in = if sr_in > sr_out {
            (1024usize.saturating_mul(sr_in).div_ceil(sr_out)).clamp(1024, 8192)
        } else {
            1024
        };
        let fft = Fft::<f64>::new_custom(
            sr_in,
            sr_out,
            target_in,
            1,
            channels,
            WindowFunction::BlackmanHarris2,
            FixedSync::Input,
        )
        .map_err(|e| Error::new(format!("Rubato VHQ FFT resampler init failed: {e}")))?;
        return Ok(Box::new(fft));
    }

    // Fallback for exotic prime/non-standard ratios: f64 512-tap BlackmanHarris2 cubic Sinc.
    let params = SincInterpolationParameters {
        sinc_len: 512,
        f_cutoff: None,
        oversampling_factor: 256,
        interpolation: SincInterpolationType::Cubic,
        window: WindowFunction::BlackmanHarris2,
    };
    let ratio = dst_rate as f64 / src_rate as f64;
    let sinc = Async::<f64>::new_sinc(ratio, 1.0, &params, 1024, channels, FixedAsync::Input)
        .map_err(|e| Error::new(format!("Rubato VHQ Sinc resampler init failed: {e}")))?;
    Ok(Box::new(sinc))
}

#[derive(Debug, Clone, Copy)]
pub struct Resampler {
    quality: ResamplerQuality,
    phase: ResamplerPhase,
}

impl Default for Resampler {
    fn default() -> Self {
        Self::new(ResamplerQuality::HighPrecision)
    }
}

impl Resampler {
    pub const fn new(quality: ResamplerQuality) -> Self {
        Self {
            quality,
            phase: ResamplerPhase::LinearPhase,
        }
    }

    pub const fn with_phase(quality: ResamplerQuality, phase: ResamplerPhase) -> Self {
        Self { quality, phase }
    }

    #[inline]
    pub const fn quality(&self) -> ResamplerQuality {
        self.quality
    }

    #[inline]
    pub fn set_quality(&mut self, quality: ResamplerQuality) {
        self.quality = quality;
    }

    #[inline]
    pub const fn phase(&self) -> ResamplerPhase {
        self.phase
    }

    #[inline]
    pub fn set_phase(&mut self, phase: ResamplerPhase) {
        self.phase = phase;
    }

    /// True because the pure-Rust Rubato VHQ / Minimum-Phase f64 backend is always compiled in.
    #[inline]
    pub const fn has_hq_backend(&self) -> bool {
        true
    }

    /// Resamples interleaved float32 PCM to `target_sample_rate` using internal f64 precision.
    pub fn process(&self, input: &AudioBuffer, target_sample_rate: u32) -> Result<AudioBuffer> {
        if input.is_empty() {
            return Err(Error::new("Cannot resample empty audio buffer"));
        }
        if target_sample_rate == 0 {
            return Err(Error::new("Invalid target sample rate (0)"));
        }
        if input.format.sample_rate == target_sample_rate {
            return Ok(input.clone());
        }

        let in_frames = input.frame_count();
        let channels = input.format.channels as usize;
        let ratio = target_sample_rate as f64 / input.format.sample_rate as f64;
        let expected_out_frames = ((in_frames as f64) * ratio).round().max(1.0) as usize;

        if self.quality != ResamplerQuality::FastLinear {
            let mut src = StreamingResampler::new_with_phase(
                input.format.sample_rate,
                target_sample_rate,
                channels,
                self.phase,
            )?;
            let mut out_samples = Vec::with_capacity(expected_out_frames * channels);
            const CHUNK_FRAMES: usize = 8192;
            let chunk_samples = CHUNK_FRAMES * channels;
            for slice in input.samples.chunks(chunk_samples) {
                src.push(slice, &mut out_samples)?;
            }
            src.flush(&mut out_samples)?;

            return Ok(AudioBuffer {
                format: AudioFormat {
                    sample_rate: target_sample_rate,
                    channels: input.format.channels,
                    bits_per_sample: 32,
                },
                samples: out_samples,
            });
        }

        // Fast linear fallback
        let mut out_samples = vec![0.0_f32; expected_out_frames * channels];
        let step = input.format.sample_rate as f64 / target_sample_rate as f64;
        let use_cubic = self.quality != ResamplerQuality::FastLinear && in_frames >= 4;

        for out_idx in 0..expected_out_frames {
            let src_pos = out_idx as f64 * step;
            let base_frame = src_pos.floor() as isize;
            let frac = (src_pos - base_frame as f64) as f32;
            interpolate_frame(
                input,
                base_frame,
                frac,
                use_cubic,
                &mut out_samples[out_idx * channels..(out_idx + 1) * channels],
            );
        }

        Ok(AudioBuffer {
            format: AudioFormat {
                sample_rate: target_sample_rate,
                channels: input.format.channels,
                bits_per_sample: 32,
            },
            samples: out_samples,
        })
    }
}

struct LinearRubato {
    backend: Box<dyn RubatoResampler<f64>>,
    src_rate: u32,
    dst_rate: u32,
    channels: usize,
    pending_in: Vec<f64>,
    chunk_out_buf: Vec<f64>,
    delay_to_trim: usize,
    total_in_frames: u64,
    total_out_emitted: u64,
}

impl LinearRubato {
    fn new(src_rate: u32, dst_rate: u32, channels: usize) -> Result<Self> {
        let backend = build_rubato_backend(src_rate, dst_rate, channels)?;
        let delay_to_trim = backend.output_delay();
        let max_in = backend.input_frames_max().max(2048);
        let max_out = backend.output_frames_max().max(1024);
        Ok(Self {
            backend,
            src_rate,
            dst_rate,
            channels,
            pending_in: Vec::with_capacity(max_in * 2 * channels),
            chunk_out_buf: vec![0.0_f64; max_out * channels],
            delay_to_trim,
            total_in_frames: 0,
            total_out_emitted: 0,
        })
    }

    fn reset(&mut self) {
        self.backend.reset();
        self.pending_in.clear();
        self.delay_to_trim = self.backend.output_delay();
        self.total_in_frames = 0;
        self.total_out_emitted = 0;
    }

    fn emit_trimmed(&mut self, produced_frames: usize, out: &mut Vec<f32>) {
        if produced_frames == 0 {
            return;
        }
        let skip = self.delay_to_trim.min(produced_frames);
        self.delay_to_trim -= skip;
        let keep = produced_frames - skip;
        if keep > 0 {
            let start = skip * self.channels;
            let end = (skip + keep) * self.channels;
            out.reserve(end - start);
            for &s in &self.chunk_out_buf[start..end] {
                out.push(s as f32);
            }
            self.total_out_emitted += keep as u64;
        }
    }

    fn push(&mut self, interleaved_in: &[f32], out: &mut Vec<f32>) -> Result<()> {
        if interleaved_in.is_empty() {
            return Ok(());
        }
        let in_frames = interleaved_in.len() / self.channels;
        self.total_in_frames += in_frames as u64;
        self.pending_in.reserve(in_frames * self.channels);
        for &s in &interleaved_in[..in_frames * self.channels] {
            self.pending_in.push(s as f64);
        }

        let mut consumed_total_frames = 0usize;
        let total_pending_frames = self.pending_in.len() / self.channels;

        while total_pending_frames - consumed_total_frames >= self.backend.input_frames_next() {
            let needed_in = self.backend.input_frames_next();
            let needed_out = self.backend.output_frames_next();
            if self.chunk_out_buf.len() < needed_out * self.channels {
                self.chunk_out_buf.resize(needed_out * self.channels, 0.0);
            }

            let slice_start = consumed_total_frames * self.channels;
            let slice_end = (consumed_total_frames + needed_in) * self.channels;
            let in_adapter = InterleavedSlice::new(
                &self.pending_in[slice_start..slice_end],
                self.channels,
                needed_in,
            )
            .map_err(|e| Error::new(format!("Streaming SRC input adapter error: {e}")))?;

            let mut out_adapter = InterleavedSlice::new_mut(
                &mut self.chunk_out_buf[..needed_out * self.channels],
                self.channels,
                needed_out,
            )
            .map_err(|e| Error::new(format!("Streaming SRC output adapter error: {e}")))?;

            let (nbr_in, nbr_out) = self
                .backend
                .process_into_buffer(&in_adapter, &mut out_adapter, None)
                .map_err(|e| Error::new(format!("Streaming SRC process failed: {e}")))?;

            consumed_total_frames += nbr_in;
            self.emit_trimmed(nbr_out, out);
        }

        if consumed_total_frames > 0 {
            self.pending_in
                .drain(..consumed_total_frames * self.channels);
        }
        Ok(())
    }

    fn flush(&mut self, out: &mut Vec<f32>) -> Result<()> {
        let expected_total =
            ((self.total_in_frames as f64) * (self.dst_rate as f64) / (self.src_rate as f64))
                .round() as u64;

        let mut drained = Vec::new();

        let rem_frames = self.pending_in.len() / self.channels;
        if rem_frames > 0 {
            let needed_in = self.backend.input_frames_next();
            let needed_out = self.backend.output_frames_next();
            if self.chunk_out_buf.len() < needed_out * self.channels {
                self.chunk_out_buf.resize(needed_out * self.channels, 0.0);
            }
            self.pending_in.resize(needed_in * self.channels, 0.0);
            let in_adapter = InterleavedSlice::new(&self.pending_in, self.channels, needed_in)
                .map_err(|e| Error::new(format!("Streaming SRC partial adapter error: {e}")))?;
            let mut out_adapter = InterleavedSlice::new_mut(
                &mut self.chunk_out_buf[..needed_out * self.channels],
                self.channels,
                needed_out,
            )
            .map_err(|e| Error::new(format!("Streaming SRC partial out error: {e}")))?;
            let indexing = Indexing::new().partial_len(rem_frames);
            let (_nbr_in, nbr_out) = self
                .backend
                .process_into_buffer(&in_adapter, &mut out_adapter, Some(&indexing))
                .map_err(|e| Error::new(format!("Streaming SRC partial flush failed: {e}")))?;
            self.pending_in.clear();
            self.emit_trimmed(nbr_out, &mut drained);
        }

        let zero_in_frames = self.backend.input_frames_max().max(256);
        let zeros = vec![0.0_f64; zero_in_frames * self.channels];
        while self.total_out_emitted < expected_total {
            let needed_in = self.backend.input_frames_next();
            let needed_out = self.backend.output_frames_next();
            if self.chunk_out_buf.len() < needed_out * self.channels {
                self.chunk_out_buf.resize(needed_out * self.channels, 0.0);
            }
            let in_adapter = InterleavedSlice::new(
                &zeros[..needed_in * self.channels],
                self.channels,
                needed_in,
            )
            .map_err(|e| Error::new(format!("Streaming SRC drain adapter error: {e}")))?;
            let mut out_adapter = InterleavedSlice::new_mut(
                &mut self.chunk_out_buf[..needed_out * self.channels],
                self.channels,
                needed_out,
            )
            .map_err(|e| Error::new(format!("Streaming SRC drain out error: {e}")))?;
            let indexing = Indexing::new().partial_len(0);
            let (_nbr_in, nbr_out) = self
                .backend
                .process_into_buffer(&in_adapter, &mut out_adapter, Some(&indexing))
                .map_err(|e| Error::new(format!("Streaming SRC drain failed: {e}")))?;
            if nbr_out == 0 {
                break;
            }
            self.emit_trimmed(nbr_out, &mut drained);
        }

        if self.total_out_emitted > expected_total {
            let overshoot = (self.total_out_emitted - expected_total) as usize;
            let keep_samples = drained.len().saturating_sub(overshoot * self.channels);
            drained.truncate(keep_samples);
            self.total_out_emitted = expected_total;
        }

        out.extend_from_slice(&drained);
        Ok(())
    }
}

/// Genuine cepstral minimum-phase Blackman-Harris2 polyphase FIR resampler (`f64`, zero pre-ringing).
struct MinPhasePolyphase {
    table: Vec<f64>,
    src_rate: u32,
    dst_rate: u32,
    channels: usize,
    history: Vec<f64>,
    dropped_frames: u64,
    total_in_frames: u64,
    total_out_emitted: u64,
}

impl MinPhasePolyphase {
    const TAPS: usize = 128;
    const OVERSAMPLING: usize = 128;
    const KERNEL_LEN: usize = Self::TAPS * Self::OVERSAMPLING + 1;
    const FFT_LEN: usize = 65_536;

    fn build_min_phase_table(src_rate: u32, dst_rate: u32) -> Vec<f64> {
        let ratio = dst_rate as f64 / src_rate as f64;
        let fc = 0.94 * ratio.min(1.0);
        let fc_over = fc / (2.0 * Self::OVERSAMPLING as f64);
        let half = (Self::KERNEL_LEN - 1) as f64 * 0.5;
        let inv_span = 2.0 * PI / (Self::KERNEL_LEN - 1) as f64;

        // 1. Build linear-phase Blackman-Harris2 windowed sinc prototype.
        let mut h = vec![0.0_f64; Self::KERNEL_LEN];
        let mut sum = 0.0_f64;
        for (n, slot) in h.iter_mut().enumerate() {
            let t = n as f64 - half;
            let sinc = if t.abs() < 1e-12 {
                2.0 * fc_over
            } else {
                (2.0 * PI * fc_over * t).sin() / (PI * t)
            };
            let u = inv_span * n as f64;
            let w = 0.35875 - 0.48829 * u.cos() + 0.14128 * (2.0 * u).cos()
                - 0.01168 * (3.0 * u).cos();
            let val = sinc * (w * w);
            *slot = val;
            sum += val;
        }
        let norm_h = Self::OVERSAMPLING as f64 / sum.max(1e-18);
        for v in &mut h {
            *v *= norm_h;
        }

        // 2. Real cepstrum minimum-phase conversion (Oppenheim & Schafer / SoX -M method).
        let mut planner = FftPlanner::<f64>::new();
        let fft_fwd = planner.plan_fft_forward(Self::FFT_LEN);
        let fft_inv = planner.plan_fft_inverse(Self::FFT_LEN);
        let inv_n = 1.0 / Self::FFT_LEN as f64;

        let mut buf = vec![Complex::new(0.0_f64, 0.0_f64); Self::FFT_LEN];
        for (i, &v) in h.iter().enumerate() {
            buf[i] = Complex::new(v, 0.0);
        }

        fft_fwd.process(&mut buf);
        for c in &mut buf {
            // -160 dB floor avoids -inf at stopband zeros while preserving >140 dB stopband.
            *c = Complex::new(c.norm().max(1e-8).ln(), 0.0);
        }
        fft_inv.process(&mut buf);
        for c in &mut buf {
            *c *= inv_n;
        }

        // Causal cepstral liftering: double strictly causal quefrencies, zero anti-causal half.
        for c in &mut buf[1..Self::FFT_LEN / 2] {
            *c *= 2.0;
        }
        for c in &mut buf[Self::FFT_LEN / 2 + 1..Self::FFT_LEN] {
            *c = Complex::new(0.0, 0.0);
        }

        fft_fwd.process(&mut buf);
        for c in &mut buf {
            *c = c.exp();
        }
        fft_inv.process(&mut buf);

        let mut h_min = vec![0.0_f64; Self::KERNEL_LEN];
        let mut min_sum = 0.0_f64;
        for i in 0..Self::KERNEL_LEN {
            let v = buf[i].re * inv_n;
            h_min[i] = v;
            if i < Self::TAPS * Self::OVERSAMPLING {
                min_sum += v;
            }
        }
        let scale = Self::OVERSAMPLING as f64 / min_sum.max(1e-18);

        // Guard zeros (+2 leading, +5 trailing) for branchless cubic Hermite interpolation.
        let mut table = vec![0.0_f64; Self::TAPS * Self::OVERSAMPLING + 8];
        for (i, &v) in h_min.iter().enumerate() {
            table[2 + i] = v * scale;
        }
        table
    }

    fn new(src_rate: u32, dst_rate: u32, channels: usize) -> Result<Self> {
        if src_rate == 0 || dst_rate == 0 || channels == 0 || channels > 8 {
            return Err(Error::new("Invalid minimum-phase resampler parameters"));
        }
        let table = Self::build_min_phase_table(src_rate, dst_rate);
        Ok(Self {
            table,
            src_rate,
            dst_rate,
            channels,
            history: vec![0.0_f64; Self::TAPS * channels],
            dropped_frames: 0,
            total_in_frames: 0,
            total_out_emitted: 0,
        })
    }

    fn reset(&mut self) {
        self.history.clear();
        self.history.resize(Self::TAPS * self.channels, 0.0);
        self.dropped_frames = 0;
        self.total_in_frames = 0;
        self.total_out_emitted = 0;
    }

    fn process_available(&mut self, out: &mut Vec<f32>, limit_total: Option<u64>) {
        let ch = self.channels;
        let avail_real = (self.history.len() / ch).saturating_sub(Self::TAPS);
        if avail_real == 0 {
            return;
        }

        let mut acc = [0.0_f64; 8];
        loop {
            if let Some(limit) = limit_total
                && self.total_out_emitted >= limit
            {
                break;
            }
            let abs_pos =
                (self.total_out_emitted as f64) * (self.src_rate as f64) / (self.dst_rate as f64);
            let local_pos = abs_pos - self.dropped_frames as f64;
            if local_pos < 0.0 {
                break;
            }
            let base_real = local_pos.floor() as usize;
            if base_real >= avail_real {
                break;
            }
            let base_in = Self::TAPS + base_real;
            let frac = local_pos - base_real as f64;
            let phase_f = frac * Self::OVERSAMPLING as f64;
            let p = (phase_f.floor() as usize).min(Self::OVERSAMPLING - 1);
            let mu = phase_f - p as f64;
            let mu2 = mu * mu;
            let mu3 = mu2 * mu;
            let w0 = -0.5 * mu3 + mu2 - 0.5 * mu;
            let w1 = 1.5 * mu3 - 2.5 * mu2 + 1.0;
            let w2 = -1.5 * mu3 + 2.0 * mu2 + 0.5 * mu;
            let w3 = 0.5 * mu3 - 0.5 * mu2;

            acc[..ch].fill(0.0);
            for k in 0..Self::TAPS {
                let off = 2 + k * Self::OVERSAMPLING + p;
                let coeff = w0 * self.table[off - 1]
                    + w1 * self.table[off]
                    + w2 * self.table[off + 1]
                    + w3 * self.table[off + 2];
                let s_base = (base_in - k) * ch;
                for c in 0..ch {
                    acc[c] += self.history[s_base + c] * coeff;
                }
            }
            for &v in &acc[..ch] {
                out.push(v as f32);
            }
            self.total_out_emitted += 1;
        }

        let next_abs =
            (self.total_out_emitted as f64) * (self.src_rate as f64) / (self.dst_rate as f64);
        let consumed = (next_abs - self.dropped_frames as f64).floor().max(0.0) as usize;
        if consumed >= 4096 {
            self.history.drain(..consumed * ch);
            self.dropped_frames += consumed as u64;
        }
    }

    fn push(&mut self, interleaved_in: &[f32], out: &mut Vec<f32>) -> Result<()> {
        if interleaved_in.is_empty() {
            return Ok(());
        }
        let in_frames = interleaved_in.len() / self.channels;
        if in_frames == 0 {
            return Ok(());
        }
        self.total_in_frames += in_frames as u64;
        self.history.reserve(in_frames * self.channels);
        for &s in &interleaved_in[..in_frames * self.channels] {
            self.history.push(s as f64);
        }
        self.process_available(out, None);
        Ok(())
    }

    fn flush(&mut self, out: &mut Vec<f32>) -> Result<()> {
        let expected_total =
            ((self.total_in_frames as f64) * (self.dst_rate as f64) / (self.src_rate as f64))
                .round() as u64;

        if self.total_out_emitted < expected_total {
            let step = self.src_rate as f64 / self.dst_rate as f64;
            let pad_frames = Self::TAPS
                + ((expected_total - self.total_out_emitted) as f64 * step).ceil() as usize
                + 16;
            self.history
                .resize(self.history.len() + pad_frames * self.channels, 0.0);
            self.process_available(out, Some(expected_total));
        }

        if self.total_out_emitted > expected_total {
            let overshoot = (self.total_out_emitted - expected_total) as usize;
            let keep_samples = out.len().saturating_sub(overshoot * self.channels);
            out.truncate(keep_samples);
            self.total_out_emitted = expected_total;
        }
        Ok(())
    }
}

enum StreamingBackend {
    Linear(LinearRubato),
    MinPhase(MinPhasePolyphase),
}

/// Streaming studio-reference f64 sample-rate converter with selectable phase mode
/// (`LinearPhase` Rubato VHQ FFT/Sinc or `MinimumPhase` cepstral Blackman-Harris2 FIR).
pub struct StreamingResampler {
    backend: StreamingBackend,
}

impl StreamingResampler {
    pub fn new(src_rate: u32, dst_rate: u32, channels: usize) -> Result<Self> {
        Self::new_with_phase(src_rate, dst_rate, channels, ResamplerPhase::LinearPhase)
    }

    pub fn new_with_phase(
        src_rate: u32,
        dst_rate: u32,
        channels: usize,
        phase: ResamplerPhase,
    ) -> Result<Self> {
        let backend = match phase {
            ResamplerPhase::LinearPhase => {
                StreamingBackend::Linear(LinearRubato::new(src_rate, dst_rate, channels)?)
            }
            ResamplerPhase::MinimumPhase => {
                StreamingBackend::MinPhase(MinPhasePolyphase::new(src_rate, dst_rate, channels)?)
            }
        };
        Ok(Self { backend })
    }

    pub fn reset(&mut self) {
        match &mut self.backend {
            StreamingBackend::Linear(b) => b.reset(),
            StreamingBackend::MinPhase(b) => b.reset(),
        }
    }

    pub fn push(&mut self, interleaved_in: &[f32], out: &mut Vec<f32>) -> Result<()> {
        match &mut self.backend {
            StreamingBackend::Linear(b) => b.push(interleaved_in, out),
            StreamingBackend::MinPhase(b) => b.push(interleaved_in, out),
        }
    }

    pub fn flush(&mut self, out: &mut Vec<f32>) -> Result<()> {
        match &mut self.backend {
            StreamingBackend::Linear(b) => b.flush(out),
            StreamingBackend::MinPhase(b) => b.flush(out),
        }
    }
}
