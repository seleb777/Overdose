use std::f64::consts::PI;

pub const MAX_EQ_BANDS: usize = 10;

pub const DEFAULT_PEQ_FREQS: [f32; MAX_EQ_BANDS] = [
    32.0, 64.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0,
];

pub type EqGains = [f32; 5];

#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum FilterKind {
    #[default]
    Peaking = 0,
    LowShelf = 1,
    HighShelf = 2,
}

impl FilterKind {
    pub fn from_i32(v: i32) -> Option<Self> {
        match v {
            0 => Some(Self::Peaking),
            1 => Some(Self::LowShelf),
            2 => Some(Self::HighShelf),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq)]
pub struct PeqBand {
    pub kind: FilterKind,
    pub freq_hz: f32,
    pub gain_db: f32,
    pub q: f32,
    pub enabled: bool,
}

impl Default for PeqBand {
    fn default() -> Self {
        Self {
            kind: FilterKind::Peaking,
            freq_hz: 1000.0,
            gain_db: 0.0,
            q: 1.41,
            enabled: true,
        }
    }
}

impl PeqBand {
    pub fn new(kind: FilterKind, freq_hz: f32, gain_db: f32, q: f32) -> Self {
        Self {
            kind,
            freq_hz,
            gain_db,
            q,
            enabled: true,
        }
    }

    pub fn default_bands() -> [Self; MAX_EQ_BANDS] {
        std::array::from_fn(|i| Self {
            kind: FilterKind::Peaking,
            freq_hz: DEFAULT_PEQ_FREQS[i],
            gain_db: 0.0,
            q: 1.41,
            enabled: true,
        })
    }
}

#[derive(Debug, Clone, Copy)]
pub struct Filter {
    pub b0: f64,
    pub b1: f64,
    pub b2: f64,
    pub a1: f64,
    pub a2: f64,
}

impl Default for Filter {
    fn default() -> Self {
        Self {
            b0: 1.0,
            b1: 0.0,
            b2: 0.0,
            a1: 0.0,
            a2: 0.0,
        }
    }
}

impl Filter {
    /// Exact biquad magnitude response in dB at `freq_hz` (numerically stable RBJ form).
    pub fn magnitude_db(&self, sample_rate: u32, freq_hz: f64) -> f64 {
        if sample_rate == 0 || !freq_hz.is_finite() || freq_hz <= 0.0 {
            return 0.0;
        }
        let w = 2.0 * PI * freq_hz / sample_rate as f64;
        let s = (0.5 * w).sin();
        let phi = s * s;
        let b_half = 0.5 * (self.b0 + self.b1 + self.b2);
        let a_half = 0.5 * (1.0 + self.a1 + self.a2);
        let num = b_half * b_half
            - phi * (4.0 * self.b0 * self.b2 * (1.0 - phi) + self.b1 * (self.b0 + self.b2));
        let den = a_half * a_half
            - phi * (4.0 * self.a2 * (1.0 - phi) + self.a1 * (1.0 + self.a2));
        let mag_sq = (num / den.max(1e-24)).max(1e-24);
        10.0 * mag_sq.log10()
    }
}

#[derive(Debug, Clone, Copy)]
pub struct EqSettings {
    pub filters: [Filter; MAX_EQ_BANDS],
    pub active_count: usize,
    pub gain: f64,
    pub active: bool,
}

impl Default for EqSettings {
    fn default() -> Self {
        Self {
            filters: [Filter::default(); MAX_EQ_BANDS],
            active_count: 0,
            gain: 1.0,
            active: false,
        }
    }
}

impl EqSettings {
    /// Combined frequency response in dB (excluding preamp) at `freq_hz`.
    pub fn magnitude_db(&self, sample_rate: u32, freq_hz: f64) -> f64 {
        if !self.active || self.active_count == 0 {
            return 0.0;
        }
        let mut total = 0.0;
        for f in &self.filters[..self.active_count] {
            total += f.magnitude_db(sample_rate, freq_hz);
        }
        total
    }
}

#[derive(Debug, Clone, Copy, Default)]
struct Delay {
    z1: f64,
    z2: f64,
}

#[derive(Debug, Clone, Copy, Default)]
struct Bank {
    settings: EqSettings,
    history: [[Delay; MAX_EQ_BANDS]; 8],
}

impl Bank {
    fn with_settings(settings: EqSettings) -> Self {
        Self {
            settings,
            history: [[Delay::default(); MAX_EQ_BANDS]; 8],
        }
    }

    #[inline]
    fn run(&mut self, mut x: f64, channel: usize) -> f64 {
        if !self.settings.active {
            return x;
        }
        x *= self.settings.gain;
        let ch_hist = &mut self.history[channel];
        let count = self.settings.active_count;
        for i in 0..count {
            let c = &self.settings.filters[i];
            let d = &mut ch_hist[i];
            let y = x * c.b0 + d.z1;
            d.z1 = x * c.b1 - y * c.a1 + d.z2;
            d.z2 = x * c.b2 - y * c.a2;
            x = y;
        }
        // A soft knee only on the processed path. Leave headroom via the preamp.
        if x.abs() > 0.95 {
            return (0.95 + 0.05 * ((x.abs() - 0.95) * 20.0).tanh()).copysign(x);
        }
        x
    }
}

fn design_biquad(rate: u32, band: PeqBand, max_gain_db: f32) -> Option<Filter> {
    if !band.enabled
        || !band.freq_hz.is_finite()
        || !band.gain_db.is_finite()
        || !band.q.is_finite()
    {
        return None;
    }
    let gain_db = band.gain_db.clamp(-max_gain_db, max_gain_db) as f64;
    if gain_db.abs() < 1e-4 {
        return None;
    }
    let f0 = band.freq_hz as f64;
    if f0 < 10.0 || 2.0 * f0 >= rate as f64 {
        return None;
    }
    let q = (band.q as f64).clamp(0.1, 20.0);
    let a = 10.0_f64.powf(gain_db / 40.0);
    let w0 = 2.0 * PI * f0 / rate as f64;
    let cos_w0 = w0.cos();
    let sin_w0 = w0.sin();
    let alpha = sin_w0 / (2.0 * q);

    let (b0, b1, b2, a0, a1, a2) = match band.kind {
        FilterKind::Peaking => (
            1.0 + alpha * a,
            -2.0 * cos_w0,
            1.0 - alpha * a,
            1.0 + alpha / a,
            -2.0 * cos_w0,
            1.0 - alpha / a,
        ),
        FilterKind::LowShelf => {
            // Audio EQ Cookbook Q-parameterized shelf (matches EqualizerAPO / AutoEQ LSC).
            let beta = 2.0 * a.sqrt() * alpha;
            let ap1 = a + 1.0;
            let am1 = a - 1.0;
            (
                a * (ap1 - am1 * cos_w0 + beta),
                2.0 * a * (am1 - ap1 * cos_w0),
                a * (ap1 - am1 * cos_w0 - beta),
                ap1 + am1 * cos_w0 + beta,
                -2.0 * (am1 + ap1 * cos_w0),
                ap1 + am1 * cos_w0 - beta,
            )
        }
        FilterKind::HighShelf => {
            // Audio EQ Cookbook Q-parameterized shelf (matches EqualizerAPO / AutoEQ HSC).
            let beta = 2.0 * a.sqrt() * alpha;
            let ap1 = a + 1.0;
            let am1 = a - 1.0;
            (
                a * (ap1 + am1 * cos_w0 + beta),
                -2.0 * a * (am1 + ap1 * cos_w0),
                a * (ap1 + am1 * cos_w0 - beta),
                ap1 - am1 * cos_w0 + beta,
                2.0 * (am1 - ap1 * cos_w0),
                ap1 - am1 * cos_w0 - beta,
            )
        }
    };

    if !a0.is_finite() || a0.abs() < 1e-18 {
        return None;
    }
    let inv_a0 = 1.0 / a0;
    Some(Filter {
        b0: b0 * inv_a0,
        b1: b1 * inv_a0,
        b2: b2 * inv_a0,
        a1: a1 * inv_a0,
        a2: a2 * inv_a0,
    })
}

/// Up-to-10-band Parametric Equalizer (f64 Direct Form II Transposed biquads: Peaking, LowShelf, HighShelf)
/// with smooth 256-frame crossfading and bit-exact bypass when disabled.
/// Coefficients are prepared on the control thread; owner serializes publication, reset, and process.
#[derive(Debug, Clone, Default)]
pub struct Equalizer {
    current: Bank,
    next: Bank,
    target: EqSettings,
    ramp: u32,
    changed: bool,
}

impl Equalizer {
    pub fn new() -> Self {
        Self::default()
    }

    /// Designs a 10-band Parametric EQ (Peaking, LowShelf, HighShelf) in f64.
    pub fn design_peq(rate: u32, enabled: bool, preamp: f32, bands: &[PeqBand]) -> EqSettings {
        Self::design_peq_with_limit(rate, enabled, preamp, bands, 15.0)
    }

    /// Legacy 5-band fixed peaking EQ helper (60, 250, 1000, 4000, 12000 Hz, Q = 0.8).
    pub fn design(rate: u32, enabled: bool, preamp: f32, bands: EqGains) -> EqSettings {
        const HZ: [f32; 5] = [60.0, 250.0, 1000.0, 4000.0, 12000.0];
        let peq: [PeqBand; 5] = std::array::from_fn(|i| PeqBand {
            kind: FilterKind::Peaking,
            freq_hz: HZ[i],
            gain_db: bands[i],
            q: 0.8,
            enabled: true,
        });
        Self::design_peq_with_limit(rate, enabled, preamp, &peq, 12.0)
    }

    fn design_peq_with_limit(
        rate: u32,
        enabled: bool,
        preamp: f32,
        bands: &[PeqBand],
        max_gain_db: f32,
    ) -> EqSettings {
        let mut result = EqSettings::default();
        if !enabled || rate < 8000 || !preamp.is_finite() {
            return result;
        }
        result.gain = 10.0_f64.powf(preamp.clamp(-18.0, 0.0) as f64 / 20.0);
        result.active = preamp < 0.0;

        for &band in bands.iter().take(MAX_EQ_BANDS) {
            if let Some(filter) = design_biquad(rate, band, max_gain_db) {
                result.filters[result.active_count] = filter;
                result.active_count += 1;
                result.active = true;
            }
        }
        result
    }

    #[inline]
    pub fn set(&mut self, next: EqSettings) {
        self.target = next;
        self.changed = true;
    }

    #[inline]
    pub fn reset(&mut self) {
        self.current = Bank::with_settings(self.target);
        self.ramp = 0;
        self.changed = false;
    }

    pub fn process(&mut self, pcm: &mut [f32], frames: usize, channels: usize) {
        if channels == 0 || channels > 8 || frames == 0 {
            return;
        }
        let needed = frames.saturating_mul(channels);
        if pcm.len() < needed {
            return;
        }
        const TRANSITION: u32 = 256;
        if self.changed && self.ramp == 0 {
            self.next = Bank::with_settings(self.target);
            self.ramp = TRANSITION;
            self.changed = false;
        }
        if self.ramp == 0 && !self.current.settings.active {
            return;
        }
        for f in 0..frames {
            let base = f * channels;
            for ch in 0..channels {
                let sample = &mut pcm[base + ch];
                if !sample.is_finite() {
                    *sample = 0.0;
                }
                let x = *sample as f64;
                let mut y = self.current.run(x, ch);
                if self.ramp != 0 {
                    let ny = self.next.run(x, ch);
                    y += (ny - y) * (TRANSITION + 1 - self.ramp) as f64 / TRANSITION as f64;
                }
                *sample = y as f32;
            }
            if self.ramp != 0 {
                self.ramp -= 1;
                if self.ramp == 0 {
                    self.current = self.next;
                }
            }
        }
    }
}
