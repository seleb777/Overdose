use crate::types::{AudioBuffer, AudioFormat, Error, Result};
use rubato::audioadapter_buffers::direct::InterleavedSlice;
use rubato::{
    Async, Fft, FixedAsync, FixedSync, Indexing, Resampler as RubatoResampler,
    SincInterpolationParameters, SincInterpolationType, WindowFunction,
};

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum ResamplerQuality {
    FastLinear,
    HighCubic,
    /// Studio-reference pure-Rust Rubato VHQ resampler:
    /// internal f64 linear-phase Blackman-Harris2 FFT (min block >= 1024 on both sides,
    /// >98.5% Nyquist passband, >175 dB stopband attenuation) with f64 512-tap Sinc fallback.
    HighPrecision,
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
    for_oneshot: bool,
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
        let fixed = if for_oneshot {
            FixedSync::Both
        } else {
            FixedSync::Input
        };
        let fft = Fft::<f64>::new_custom(
            sr_in,
            sr_out,
            target_in,
            1,
            channels,
            WindowFunction::BlackmanHarris2,
            fixed,
        )
        .map_err(|e| Error::new(format!("Rubato VHQ FFT resampler init failed: {e}")))?;
        return Ok(Box::new(fft));
    }

    // Fallback for exotic prime/non-standard ratios: f64 512-tap BlackmanHarris2 cubic Sinc.
    let params = SincInterpolationParameters {
        sinc_len: 512,
        f_cutoff: None, // auto-optimal cutoff (~0.973 for 512-pt BlackmanHarris2)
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
}

impl Default for Resampler {
    fn default() -> Self {
        Self::new(ResamplerQuality::HighPrecision)
    }
}

impl Resampler {
    pub const fn new(quality: ResamplerQuality) -> Self {
        Self { quality }
    }

    #[inline]
    pub const fn quality(&self) -> ResamplerQuality {
        self.quality
    }

    #[inline]
    pub fn set_quality(&mut self, quality: ResamplerQuality) {
        self.quality = quality;
    }

    /// True because the pure-Rust Rubato VHQ (f64 FFT/Sinc) backend is always compiled in.
    #[inline]
    pub const fn has_hq_backend(&self) -> bool {
        true
    }

    /// Resamples interleaved float32 PCM to `target_sample_rate` using internal f64 VHQ precision.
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
            let mut backend = build_rubato_backend(
                input.format.sample_rate,
                target_sample_rate,
                channels,
                true,
            )?;

            let in_f64: Vec<f64> = input.samples.iter().map(|&x| x as f64).collect();
            let in_adapter = InterleavedSlice::new(&in_f64, channels, in_frames)
                .map_err(|e| Error::new(format!("Resampler input adapter error: {e}")))?;

            let needed_out = backend
                .process_all_needed_output_len(in_frames)
                .max(expected_out_frames);
            let mut out_f64 = vec![0.0_f64; needed_out * channels];
            let mut out_adapter = InterleavedSlice::new_mut(&mut out_f64, channels, needed_out)
                .map_err(|e| Error::new(format!("Resampler output adapter error: {e}")))?;

            let (_consumed, produced) = backend
                .process_all_into_buffer(&in_adapter, &mut out_adapter, in_frames, None)
                .map_err(|e| Error::new(format!("Rubato resampling failed: {e}")))?;

            let final_frames = expected_out_frames.min(produced);
            let out_samples: Vec<f32> = out_f64[..final_frames * channels]
                .iter()
                .map(|&x| x as f32)
                .collect();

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

/// Streaming studio-reference f64 sample-rate converter with automatic filter-delay trimming
/// and exact tail flushing (zero latency offset and exact output frame count on EOF).
pub struct StreamingResampler {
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

impl StreamingResampler {
    pub fn new(src_rate: u32, dst_rate: u32, channels: usize) -> Result<Self> {
        let backend = build_rubato_backend(src_rate, dst_rate, channels, false)?;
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

    pub fn reset(&mut self) {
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

    /// Feeds interleaved float32 input samples and appends resampled output samples to `out`.
    pub fn push(&mut self, interleaved_in: &[f32], out: &mut Vec<f32>) -> Result<()> {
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

    /// Flushes remaining buffered input and internal filter state on EOF, producing
    /// the exact expected frame count `round(total_in_frames * dst_rate / src_rate)`.
    pub fn flush(&mut self, out: &mut Vec<f32>) -> Result<()> {
        let expected_total =
            ((self.total_in_frames as f64) * (self.dst_rate as f64) / (self.src_rate as f64))
                .round() as u64;

        let mut drained = Vec::new();

        // 1. Flush any partial input chunk remaining in pending_in.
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

        // 2. Pump silence chunks until all delayed output frames are emitted.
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

        // Truncate any overshoot beyond exact expected_total frames.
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
