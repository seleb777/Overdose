use std::f64::consts::PI;

#[repr(i32)]
#[derive(Debug, Clone, Copy, PartialEq, Eq, Default)]
pub enum CrossfeedPreset {
    #[default]
    Off = 0,
    /// BS2B Standard: 700 Hz cutoff, 4.5 dB low-frequency feed.
    Default = 1,
    /// Chu Moy: 700 Hz cutoff, 6.0 dB low-frequency feed.
    Cmoy = 2,
    /// Jan Meier: 650 Hz cutoff, 9.5 dB low-frequency feed (gentle audiophile crossfeed).
    Jmeier = 3,
}

impl CrossfeedPreset {
    pub fn from_i32(v: i32) -> Option<Self> {
        match v {
            0 => Some(Self::Off),
            1 => Some(Self::Default),
            2 => Some(Self::Cmoy),
            3 => Some(Self::Jmeier),
            _ => None,
        }
    }

    pub fn params(self) -> Option<(f64, f64)> {
        match self {
            Self::Off => None,
            Self::Default => Some((700.0, 4.5)),
            Self::Cmoy => Some((700.0, 6.0)),
            Self::Jmeier => Some((650.0, 9.5)),
        }
    }
}

#[derive(Debug, Clone, Copy, Default)]
pub struct CrossfeedSettings {
    pub active: bool,
    pub lp_a0: f64,
    pub lp_b1: f64,
    pub gx: f64,
}

#[derive(Debug, Clone, Copy, Default)]
struct CrossfeedBank {
    settings: CrossfeedSettings,
    z: f64,
}

impl CrossfeedBank {
    fn with_settings(settings: CrossfeedSettings) -> Self {
        Self { settings, z: 0.0 }
    }

    #[inline]
    fn run_stereo(&mut self, l: f64, r: f64) -> (f64, f64) {
        if !self.settings.active {
            return (l, r);
        }
        // Complementary Bauer 1st-order IIR on the Side signal (L - R):
        // - Exact 0.000 dB magnitude & 0.000 deg phase invariance for mono/center (L == R)
        // - Exact `feed_db` interaural separation at DC: 20*log10((1 - gx) / gx) == feed_db
        // - -6 dB/oct crossfeed rolloff above fcut
        let diff = l - r;
        let d = self.settings.lp_a0 * diff + self.settings.lp_b1 * self.z;
        self.z = d;
        let bleed = self.settings.gx * d;
        let mut out_l = l - bleed;
        let mut out_r = r + bleed;

        if out_l.abs() > 0.98 {
            out_l = (0.98 + 0.02 * ((out_l.abs() - 0.98) * 50.0).tanh()).copysign(out_l);
        }
        if out_r.abs() > 0.98 {
            out_r = (0.98 + 0.02 * ((out_r.abs() - 0.98) * 50.0).tanh()).copysign(out_r);
        }
        (out_l, out_r)
    }
}

/// Bauer stereophonic-to-binaural (BS2B) headphone crossfeed in f64 with smooth 256-frame
/// crossfading and bit-exact bypass when disabled. Zero heap allocations.
#[derive(Debug, Clone, Default)]
pub struct Crossfeed {
    current: CrossfeedBank,
    next: CrossfeedBank,
    target: CrossfeedSettings,
    ramp: u32,
    changed: bool,
}

impl Crossfeed {
    pub fn new() -> Self {
        Self::default()
    }

    pub fn design(rate: u32, preset: CrossfeedPreset) -> CrossfeedSettings {
        let Some((fcut, feed_db)) = preset.params() else {
            return CrossfeedSettings::default();
        };
        if rate < 8000 {
            return CrossfeedSettings::default();
        }
        let x = (-2.0 * PI * fcut / rate as f64).exp();
        let r = 10.0_f64.powf(-feed_db / 20.0);
        let gx = r / (1.0 + r);
        CrossfeedSettings {
            active: true,
            lp_a0: 1.0 - x,
            lp_b1: x,
            gx,
        }
    }

    #[inline]
    pub fn set(&mut self, next: CrossfeedSettings) {
        self.target = next;
        self.changed = true;
    }

    #[inline]
    pub fn reset(&mut self) {
        self.current = CrossfeedBank::with_settings(self.target);
        self.ramp = 0;
        self.changed = false;
    }

    pub fn process(&mut self, pcm: &mut [f32], frames: usize, channels: usize) {
        if channels != 2 || frames == 0 {
            return;
        }
        let needed = frames.saturating_mul(2);
        if pcm.len() < needed {
            return;
        }
        const TRANSITION: u32 = 256;
        if self.changed && self.ramp == 0 {
            self.next = CrossfeedBank::with_settings(self.target);
            self.ramp = TRANSITION;
            self.changed = false;
        }
        if self.ramp == 0 && !self.current.settings.active {
            return;
        }

        for f in 0..frames {
            let base = f * 2;
            let mut l = pcm[base];
            let mut r = pcm[base + 1];
            if !l.is_finite() {
                l = 0.0;
            }
            if !r.is_finite() {
                r = 0.0;
            }
            let lf = l as f64;
            let rf = r as f64;
            let (mut out_l, mut out_r) = self.current.run_stereo(lf, rf);
            if self.ramp != 0 {
                let (nl, nr) = self.next.run_stereo(lf, rf);
                let alpha = (TRANSITION + 1 - self.ramp) as f64 / TRANSITION as f64;
                out_l += (nl - out_l) * alpha;
                out_r += (nr - out_r) * alpha;
                self.ramp -= 1;
                if self.ramp == 0 {
                    self.current = self.next;
                }
            }
            pcm[base] = out_l as f32;
            pcm[base + 1] = out_r as f32;
        }
    }
}
