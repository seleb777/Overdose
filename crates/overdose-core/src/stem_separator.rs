use crate::decoder::AudioDecoder;
use crate::types::{AudioBuffer, AudioFormat, Error, Result, StemId, StemQualityTier, STEM_COUNT};
use std::f32::consts::PI;
use std::path::{Path, PathBuf};

#[derive(Debug, Clone)]
pub struct StemSeparationConfig {
    pub model_path: PathBuf,
    pub cache_dir: PathBuf,
    pub quality: StemQualityTier,
    pub intra_op_threads: i32,
}

impl Default for StemSeparationConfig {
    fn default() -> Self {
        Self {
            model_path: PathBuf::new(),
            cache_dir: PathBuf::new(),
            quality: StemQualityTier::Balanced,
            intra_op_threads: 4,
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct StemPack {
    pub format: AudioFormat,
    pub stems: [AudioBuffer; STEM_COUNT],
    pub ready: bool,
}

impl StemPack {
    pub fn frame_count(&self) -> usize {
        self.stems
            .iter()
            .map(AudioBuffer::frame_count)
            .max()
            .unwrap_or(0)
    }
}

pub type ProgressCallback<'a> = &'a dyn Fn(f32, &str);

#[derive(Clone, Copy, Default)]
struct Complex {
    re: f32,
    im: f32,
}

impl Complex {
    #[inline]
    const fn new(re: f32, im: f32) -> Self {
        Self { re, im }
    }

    #[inline]
    fn abs(self) -> f32 {
        self.re.hypot(self.im)
    }

    #[inline]
    fn conj(self) -> Self {
        Self {
            re: self.re,
            im: -self.im,
        }
    }
}

impl std::ops::Add for Complex {
    type Output = Self;
    #[inline]
    fn add(self, rhs: Self) -> Self {
        Self::new(self.re + rhs.re, self.im + rhs.im)
    }
}

impl std::ops::Sub for Complex {
    type Output = Self;
    #[inline]
    fn sub(self, rhs: Self) -> Self {
        Self::new(self.re - rhs.re, self.im - rhs.im)
    }
}

impl std::ops::Mul for Complex {
    type Output = Self;
    #[inline]
    fn mul(self, rhs: Self) -> Self {
        Self::new(
            self.re * rhs.re - self.im * rhs.im,
            self.re * rhs.im + self.im * rhs.re,
        )
    }
}

impl std::ops::Mul<f32> for Complex {
    type Output = Self;
    #[inline]
    fn mul(self, rhs: f32) -> Self {
        Self::new(self.re * rhs, self.im * rhs)
    }
}

/// In-place radix-2 Cooley-Tukey FFT (power-of-two length).
fn fft(a: &mut [Complex], inverse: bool) {
    let n = a.len();
    let mut j = 0usize;
    for i in 1..n {
        let mut bit = n >> 1;
        while j & bit != 0 {
            j ^= bit;
            bit >>= 1;
        }
        j ^= bit;
        if i < j {
            a.swap(i, j);
        }
    }

    let mut len = 2;
    while len <= n {
        let angle = (if inverse { 2.0 } else { -2.0 }) * PI / len as f32;
        let wlen = Complex::new(angle.cos(), angle.sin());
        let half = len / 2;
        let mut i = 0;
        while i < n {
            let mut w = Complex::new(1.0, 0.0);
            for k in 0..half {
                let u = a[i + k];
                let v = a[i + k + half] * w;
                a[i + k] = u + v;
                a[i + k + half] = u - v;
                w = w * wlen;
            }
            i += len;
        }
        len <<= 1;
    }

    if inverse {
        let inv_n = 1.0 / n as f32;
        for x in a.iter_mut() {
            *x = *x * inv_n;
        }
    }
}

#[derive(Clone, Copy)]
struct Biquad {
    b0: f32,
    b1: f32,
    b2: f32,
    a1: f32,
    a2: f32,
    z1: f32,
    z2: f32,
}

impl Biquad {
    #[inline]
    fn process(&mut self, x: f32) -> f32 {
        let y = self.b0 * x + self.z1;
        self.z1 = self.b1 * x - self.a1 * y + self.z2;
        self.z2 = self.b2 * x - self.a2 * y;
        y
    }

    fn low_pass(sample_rate: f32, cutoff_hz: f32, q: f32) -> Self {
        let w0 = 2.0 * PI * cutoff_hz.clamp(20.0, sample_rate * 0.45) / sample_rate;
        let c = w0.cos();
        let s = w0.sin();
        let alpha = s / (2.0 * q);
        let a0 = 1.0 + alpha;
        Self {
            b0: ((1.0 - c) * 0.5) / a0,
            b1: (1.0 - c) / a0,
            b2: ((1.0 - c) * 0.5) / a0,
            a1: (-2.0 * c) / a0,
            a2: (1.0 - alpha) / a0,
            z1: 0.0,
            z2: 0.0,
        }
    }

    fn band_pass(sample_rate: f32, center_hz: f32, q: f32) -> Self {
        let w0 = 2.0 * PI * center_hz.clamp(20.0, sample_rate * 0.45) / sample_rate;
        let c = w0.cos();
        let s = w0.sin();
        let alpha = s / (2.0 * q);
        let a0 = 1.0 + alpha;
        Self {
            b0: alpha / a0,
            b1: 0.0,
            b2: -alpha / a0,
            a1: (-2.0 * c) / a0,
            a2: (1.0 - alpha) / a0,
            z1: 0.0,
            z2: 0.0,
        }
    }
}

/// Eco tier: Ultra-fast time-domain 4-stem splitter (low RAM, exact sum reconstruction).
fn separate_eco_dsp(
    input: &AudioBuffer,
    on_progress: Option<ProgressCallback<'_>>,
) -> Result<StemPack> {
    let frames = input.frame_count();
    let channels = input.format.channels as usize;
    let sr = input.format.sample_rate as f32;

    if let Some(cb) = on_progress {
        cb(0.10, "Eco DSP: инициализация буферов");
    }

    let mut vocals = vec![0.0_f32; frames * channels];
    let mut drums = vec![0.0_f32; frames * channels];
    let mut bass = vec![0.0_f32; frames * channels];
    let mut other = vec![0.0_f32; frames * channels];

    let mut bass_lp1 = vec![
        Biquad::low_pass(sr, 175.0, std::f32::consts::FRAC_1_SQRT_2);
        channels
    ];
    let mut bass_lp2 = vec![
        Biquad::low_pass(sr, 175.0, std::f32::consts::FRAC_1_SQRT_2);
        channels
    ];
    let mut vocal_bp = Biquad::band_pass(sr, 1400.0, 0.55);

    let mut fast_env = 0.0_f32;
    let mut slow_env = 0.0_f32;
    let fast_alpha = 1.0 - (-1.0 / (0.004 * sr)).exp();
    let slow_alpha = 1.0 - (-1.0 / (0.065 * sr)).exp();

    let progress_step = (frames / 20).max(1);

    for f in 0..frames {
        if let Some(cb) = on_progress
            && f % progress_step == 0
        {
            cb(
                0.10 + 0.85 * (f as f32 / frames.max(1) as f32),
                "Eco DSP: разделение",
            );
        }

        let base = f * channels;
        let in_l = input.samples[base];
        let in_r = if channels >= 2 {
            input.samples[base + 1]
        } else {
            in_l
        };

        // 1. Bass (<175 Hz, 4th-order cascaded low-pass)
        let b_l = bass_lp2[0].process(bass_lp1[0].process(in_l));
        let b_r = if channels >= 2 {
            bass_lp2[1].process(bass_lp1[1].process(in_r))
        } else {
            b_l
        };

        let rem_l = in_l - b_l;
        let rem_r = in_r - b_r;

        // 2. Center-panned vocals in vocal frequency range
        let mid = 0.5 * (rem_l + rem_r);
        let side = 0.5 * (rem_l - rem_r);
        let v_mid = vocal_bp.process(mid);
        let mid_energy = mid.abs() + 1e-6;
        let side_energy = side.abs();
        let center_ratio =
            ((mid_energy - 0.6 * side_energy) / (mid_energy + side_energy + 1e-6)).clamp(0.0, 1.0);
        let v_out = v_mid * center_ratio;

        let after_vox_l = rem_l - v_out;
        let after_vox_r = rem_r - v_out;

        // 3. Percussive / Drums via fast-vs-slow transient detector
        let inst_mag =
            0.5 * (after_vox_l.abs() + after_vox_r.abs()) + 0.35 * (b_l.abs() + b_r.abs());
        fast_env += fast_alpha * (inst_mag - fast_env);
        slow_env += slow_alpha * (inst_mag - slow_env);
        let transient_mask =
            (((fast_env - slow_env * 1.05) / (fast_env + 1e-5)) * 2.2).clamp(0.0, 1.0);

        let d_l = after_vox_l * transient_mask;
        let d_r = after_vox_r * transient_mask;

        // 4. Residual Other (exact reconstruction)
        let o_l = after_vox_l - d_l;
        let o_r = after_vox_r - d_r;

        bass[base] = b_l;
        vocals[base] = v_out;
        drums[base] = d_l;
        other[base] = o_l;

        if channels >= 2 {
            bass[base + 1] = b_r;
            vocals[base + 1] = v_out;
            drums[base + 1] = d_r;
            other[base + 1] = o_r;
        }
    }

    if let Some(cb) = on_progress {
        cb(1.0, "Готово (Eco DSP)");
    }

    let format = input.format;
    Ok(StemPack {
        format,
        stems: [
            AudioBuffer::new(format, vocals),
            AudioBuffer::new(format, drums),
            AudioBuffer::new(format, bass),
            AudioBuffer::new(format, other),
        ],
        ready: true,
    })
}

/// Spectral STFT Separator (Balanced = 1024-pt FFT / 50% overlap; Studio = 2048-pt FFT / 75% overlap + HPSS).
fn separate_spectral_stft(
    input: &AudioBuffer,
    tier: StemQualityTier,
    on_progress: Option<ProgressCallback<'_>>,
) -> Result<StemPack> {
    let frames = input.frame_count();
    let channels = input.format.channels as usize;
    let sr = input.format.sample_rate as f32;

    let fft_size = if tier == StemQualityTier::Studio {
        2048usize
    } else {
        1024usize
    };
    let hop_size = if tier == StemQualityTier::Studio {
        fft_size / 4
    } else {
        fft_size / 2
    };
    let num_bins = fft_size / 2 + 1;
    let ola_norm = if tier == StemQualityTier::Studio {
        1.0 / 1.5
    } else {
        1.0
    };

    if let Some(cb) = on_progress {
        cb(
            0.05,
            if tier == StemQualityTier::Studio {
                "Studio STFT (2048-pt): подготовка"
            } else {
                "Balanced STFT (1024-pt): подготовка"
            },
        );
    }

    let mut vocals = vec![0.0_f32; frames * channels];
    let mut drums = vec![0.0_f32; frames * channels];
    let mut bass = vec![0.0_f32; frames * channels];
    let mut other = vec![0.0_f32; frames * channels];

    // Periodic sqrt-Hann window for flat COLA
    let win: Vec<f32> = (0..fft_size)
        .map(|i| {
            let h = 0.5 * (1.0 - (2.0 * PI * i as f32 / fft_size as f32).cos());
            h.sqrt()
        })
        .collect();

    let num_windows = frames.div_ceil(hop_size) + 1;
    let mut spec_l = vec![Complex::default(); fft_size];
    let mut spec_r = vec![Complex::default(); fft_size];
    let mut v_spec_l = vec![Complex::default(); fft_size];
    let mut v_spec_r = vec![Complex::default(); fft_size];
    let mut d_spec_l = vec![Complex::default(); fft_size];
    let mut d_spec_r = vec![Complex::default(); fft_size];
    let mut b_spec_l = vec![Complex::default(); fft_size];
    let mut b_spec_r = vec![Complex::default(); fft_size];
    let mut o_spec_l = vec![Complex::default(); fft_size];
    let mut o_spec_r = vec![Complex::default(); fft_size];

    let mut smooth_mag = vec![0.0_f32; num_bins];
    let mut prev_mag = vec![0.0_f32; num_bins];
    let mut mag = vec![0.0_f32; num_bins];

    let bin_hz = sr / fft_size as f32;
    let progress_step = (num_windows / 25).max(1);

    for w in 0..num_windows {
        if let Some(cb) = on_progress
            && w % progress_step == 0
        {
            let p = 0.05 + 0.90 * (w as f32 / num_windows.max(1) as f32);
            cb(
                p,
                if tier == StemQualityTier::Studio {
                    "Studio HQ: спектральное разделение"
                } else {
                    "Balanced: спектральное разделение"
                },
            );
        }

        let start_frame = w * hop_size;
        for i in 0..fft_size {
            let idx = start_frame + i;
            if idx < frames {
                let l = input.samples[idx * channels];
                let r = if channels >= 2 {
                    input.samples[idx * channels + 1]
                } else {
                    l
                };
                spec_l[i] = Complex::new(l * win[i], 0.0);
                spec_r[i] = Complex::new(r * win[i], 0.0);
            } else {
                spec_l[i] = Complex::default();
                spec_r[i] = Complex::default();
            }
        }

        fft(&mut spec_l, false);
        fft(&mut spec_r, false);

        for k in 0..num_bins {
            mag[k] = 0.5 * (spec_l[k].abs() + spec_r[k].abs());
        }

        for k in 0..num_bins {
            let freq = k as f32 * bin_hz;
            let l = spec_l[k];
            let r = spec_r[k];
            let mid = (l + r) * 0.5;
            let side = (l - r) * 0.5;

            let m_mag = mid.abs();
            let s_mag = side.abs();

            let k_prev = k.saturating_sub(1);
            let k_next = (k + 1).min(num_bins - 1);
            let freq_avg = (mag[k_prev] + mag[k] + mag[k_next]) / 3.0;

            smooth_mag[k] = 0.80 * smooth_mag[k] + 0.20 * mag[k];
            let onset_ratio = (mag[k] - prev_mag[k]).max(0.0) / (mag[k] + 1e-6);
            prev_mag[k] = mag[k];

            let percussive_score = ((onset_ratio * 1.35)
                + (freq_avg / (smooth_mag[k] + freq_avg + 1e-6) - 0.45) * 1.2)
                .clamp(0.0, 1.0);

            // 1. Bass weight
            let mut w_bass = if freq <= 140.0 {
                1.0
            } else if freq < 260.0 {
                1.0 - (freq - 140.0) / 120.0
            } else {
                0.0
            };
            let w_kick_drum = w_bass * percussive_score * 0.65;
            w_bass *= 1.0 - percussive_score * 0.65;

            // 2. Vocal weight
            let v_band = if (190.0..=7500.0).contains(&freq) {
                if freq < 320.0 {
                    (freq - 190.0) / 130.0
                } else if freq > 5500.0 {
                    (7500.0 - freq) / 2000.0
                } else {
                    1.0
                }
            } else {
                0.0
            };
            let m2 = m_mag * m_mag;
            let s2 = s_mag * s_mag;
            let center_dominance = if m2 > s2 * 1.15 {
                (m2 - s2) / (m2 + s2 + 1e-10)
            } else {
                0.0
            };
            let harmonic_boost = 1.0 - 0.7 * percussive_score;
            let w_vocals = (v_band * center_dominance * harmonic_boost * 1.35).clamp(0.0, 1.0);

            // 3. Drums weight
            let w_drums = (w_kick_drum
                + (1.0 - w_bass) * percussive_score * (1.0 - 0.6 * w_vocals))
                .clamp(0.0, 1.0);

            // 4. Other weight
            let used = w_bass + w_vocals + w_drums;
            let (norm_bass, norm_vocals, norm_drums, norm_other) = if used > 1.0 {
                let inv = 1.0 / used;
                (w_bass * inv, w_vocals * inv, w_drums * inv, 0.0)
            } else {
                (w_bass, w_vocals, w_drums, 1.0 - used)
            };

            let v_comp = mid * norm_vocals;
            let rem_l = l - v_comp;
            let rem_r = r - v_comp;
            let rem_scale = if 1.0 - norm_vocals > 1e-5 {
                1.0 / (1.0 - norm_vocals)
            } else {
                0.0
            };

            v_spec_l[k] = v_comp;
            v_spec_r[k] = v_comp;
            b_spec_l[k] = rem_l * (norm_bass * rem_scale);
            b_spec_r[k] = rem_r * (norm_bass * rem_scale);
            d_spec_l[k] = rem_l * (norm_drums * rem_scale);
            d_spec_r[k] = rem_r * (norm_drums * rem_scale);
            o_spec_l[k] = rem_l * (norm_other * rem_scale);
            o_spec_r[k] = rem_r * (norm_other * rem_scale);

            if k > 0 && k < num_bins - 1 {
                let mk = fft_size - k;
                v_spec_l[mk] = v_spec_l[k].conj();
                v_spec_r[mk] = v_spec_r[k].conj();
                b_spec_l[mk] = b_spec_l[k].conj();
                b_spec_r[mk] = b_spec_r[k].conj();
                d_spec_l[mk] = d_spec_l[k].conj();
                d_spec_r[mk] = d_spec_r[k].conj();
                o_spec_l[mk] = o_spec_l[k].conj();
                o_spec_r[mk] = o_spec_r[k].conj();
            }
        }

        fft(&mut v_spec_l, true);
        fft(&mut v_spec_r, true);
        fft(&mut b_spec_l, true);
        fft(&mut b_spec_r, true);
        fft(&mut d_spec_l, true);
        fft(&mut d_spec_r, true);
        fft(&mut o_spec_l, true);
        fft(&mut o_spec_r, true);

        for i in 0..fft_size {
            let idx = start_frame + i;
            if idx >= frames {
                break;
            }
            let scale = win[i] * ola_norm;
            let base = idx * channels;

            vocals[base] += v_spec_l[i].re * scale;
            bass[base] += b_spec_l[i].re * scale;
            drums[base] += d_spec_l[i].re * scale;
            other[base] += o_spec_l[i].re * scale;

            if channels >= 2 {
                vocals[base + 1] += v_spec_r[i].re * scale;
                bass[base + 1] += b_spec_r[i].re * scale;
                drums[base + 1] += d_spec_r[i].re * scale;
                other[base + 1] += o_spec_r[i].re * scale;
            }
        }
    }

    if let Some(cb) = on_progress {
        cb(
            1.0,
            if tier == StemQualityTier::Studio {
                "Готово (Studio HQ)"
            } else {
                "Готово (Balanced)"
            },
        );
    }

    let format = input.format;
    Ok(StemPack {
        format,
        stems: [
            AudioBuffer::new(format, vocals),
            AudioBuffer::new(format, drums),
            AudioBuffer::new(format, bass),
            AudioBuffer::new(format, other),
        ],
        ready: true,
    })
}

pub struct StemSeparator {
    config: StemSeparationConfig,
}

impl StemSeparator {
    pub fn new(config: StemSeparationConfig) -> Self {
        Self { config }
    }

    pub fn is_onnx_backend_compiled(&self) -> bool {
        false
    }

    pub fn config(&self) -> &StemSeparationConfig {
        &self.config
    }

    fn cache_subdir(&self, track_key: &str) -> PathBuf {
        self.config
            .cache_dir
            .join(format!("{}_{}", track_key, self.config.quality.name()))
    }

    pub fn load_from_cache(&self, track_key: &str) -> Result<StemPack> {
        if self.config.cache_dir.as_os_str().is_empty() {
            return Err(Error::new("Stem cache directory is not configured"));
        }

        let dir = self.cache_subdir(track_key);
        if !dir.exists() {
            return Err(Error::new(format!(
                "No cached stems found for track key: {track_key}"
            )));
        }

        let mut pack = StemPack::default();
        let mut any_loaded = false;
        for stem_id in StemId::ALL {
            let stem_path = dir.join(format!("{}.wav", stem_id.name()));
            if stem_path.exists() {
                let buf = AudioDecoder::decode_wav_file(&stem_path)?;
                pack.format = buf.format;
                pack.stems[stem_id.index()] = buf;
                any_loaded = true;
            }
        }

        if !any_loaded {
            return Err(Error::new(
                "Stem cache directory exists but contains no WAV stems",
            ));
        }

        pack.ready = true;
        Ok(pack)
    }

    pub fn save_to_cache(&self, track_key: &str, pack: &StemPack) -> Result<()> {
        if self.config.cache_dir.as_os_str().is_empty() {
            return Err(Error::new("Stem cache directory is not configured"));
        }
        if !pack.ready {
            return Err(Error::new("Cannot cache uninitialized StemPack"));
        }

        let dir = self.cache_subdir(track_key);
        std::fs::create_dir_all(&dir)
            .map_err(|e| Error::new(format!("Failed to create stem cache directory: {e}")))?;

        for stem_id in StemId::ALL {
            let stem = &pack.stems[stem_id.index()];
            if stem.is_empty() {
                continue;
            }
            let stem_path: PathBuf = Path::new(&dir).join(format!("{}.wav", stem_id.name()));
            AudioDecoder::write_wav_file(&stem_path, stem)?;
        }

        Ok(())
    }

    pub fn separate(
        &self,
        input: &AudioBuffer,
        on_progress: Option<ProgressCallback<'_>>,
    ) -> Result<StemPack> {
        if input.is_empty() {
            return Err(Error::new("Cannot separate empty AudioBuffer"));
        }

        if self.config.quality == StemQualityTier::Eco {
            separate_eco_dsp(input, on_progress)
        } else {
            separate_spectral_stft(input, self.config.quality, on_progress)
        }
    }
}
