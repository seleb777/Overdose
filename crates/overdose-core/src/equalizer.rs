use std::f64::consts::PI;

pub type EqGains = [f32; 5];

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

#[derive(Debug, Clone, Copy)]
pub struct EqSettings {
    pub filters: [Filter; 5],
    pub gain: f64,
    pub active: bool,
}

impl Default for EqSettings {
    fn default() -> Self {
        Self {
            filters: [Filter::default(); 5],
            gain: 1.0,
            active: false,
        }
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
    history: [[Delay; 5]; 8],
}

impl Bank {
    fn with_settings(settings: EqSettings) -> Self {
        Self {
            settings,
            history: [[Delay::default(); 5]; 8],
        }
    }

    #[inline]
    fn run(&mut self, mut x: f64, channel: usize) -> f64 {
        if !self.settings.active {
            return x;
        }
        x *= self.settings.gain;
        let ch_hist = &mut self.history[channel];
        for i in 0..5 {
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

/// Five peaking filters (60, 250, 1000, 4000, 12000 Hz) with smooth 256-frame crossfading.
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

    pub fn design(rate: u32, enabled: bool, preamp: f32, bands: EqGains) -> EqSettings {
        let mut result = EqSettings::default();
        if !enabled || rate < 8000 || !preamp.is_finite() {
            return result;
        }
        const HZ: [u32; 5] = [60, 250, 1000, 4000, 12000];
        result.gain = 10.0_f64.powf(preamp.clamp(-18.0, 0.0) as f64 / 20.0);
        result.active = preamp < 0.0;
        for i in 0..5 {
            if !bands[i].is_finite() || bands[i] == 0.0 || 2 * HZ[i] >= rate {
                continue;
            }
            let a = 10.0_f64.powf(bands[i].clamp(-12.0, 12.0) as f64 / 40.0);
            let omega = 2.0 * PI * HZ[i] as f64 / rate as f64;
            let alpha = omega.sin() / (2.0 * 0.8);
            let norm = 1.0 / (1.0 + alpha / a);
            let b1 = -2.0 * omega.cos() * norm;
            result.filters[i] = Filter {
                b0: (1.0 + alpha * a) * norm,
                b1,
                b2: (1.0 - alpha * a) * norm,
                a1: b1,
                a2: (1.0 - alpha / a) * norm,
            };
            result.active = true;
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
