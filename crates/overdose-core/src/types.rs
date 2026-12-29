use std::fmt;

pub const STEM_COUNT: usize = 4;

#[derive(Debug, Clone, Copy, PartialEq, Eq, Hash)]
#[repr(usize)]
pub enum StemId {
    Vocals = 0,
    Drums = 1,
    Bass = 2,
    Other = 3,
}

impl StemId {
    pub const ALL: [StemId; STEM_COUNT] = [
        StemId::Vocals,
        StemId::Drums,
        StemId::Bass,
        StemId::Other,
    ];

    #[inline]
    pub const fn index(self) -> usize {
        self as usize
    }

    #[inline]
    pub const fn from_index(index: usize) -> Option<Self> {
        match index {
            0 => Some(Self::Vocals),
            1 => Some(Self::Drums),
            2 => Some(Self::Bass),
            3 => Some(Self::Other),
            _ => None,
        }
    }

    #[inline]
    pub const fn name(self) -> &'static str {
        match self {
            Self::Vocals => "vocals",
            Self::Drums => "drums",
            Self::Bass => "bass",
            Self::Other => "other",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub enum StemPreset {
    Original,      // All stems at 1.0
    Instrumental,  // Minus: Vocals muted, Drums/Bass/Other at 1.0
    Acapella,      // Vocals only
    RhythmSection, // Bass + Drums only
}

impl StemPreset {
    pub const fn from_id(id: i32) -> Option<Self> {
        match id {
            0 => Some(Self::Original),
            1 => Some(Self::Instrumental),
            2 => Some(Self::Acapella),
            3 => Some(Self::RhythmSection),
            _ => None,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(i32)]
pub enum StemQualityTier {
    /// Weak devices: ultra-fast time-domain DSP (<0.5s, low RAM)
    Eco = 0,
    /// Mid-range devices: fast spectral STFT separation (1024-pt FFT)
    Balanced = 1,
    /// Flagship devices: high-res STFT HPSS + vocal mask (2048-pt FFT) or ONNX HTDemucs
    Studio = 2,
}

impl StemQualityTier {
    #[inline]
    pub const fn from_i32(tier: i32) -> Self {
        match tier {
            0 => Self::Eco,
            2 => Self::Studio,
            _ => Self::Balanced,
        }
    }

    #[inline]
    pub const fn name(self) -> &'static str {
        match self {
            Self::Eco => "eco",
            Self::Balanced => "balanced",
            Self::Studio => "studio",
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
#[repr(u8)]
pub enum PlaybackState {
    Stopped = 0,
    Playing = 1,
    Paused = 2,
}

impl PlaybackState {
    #[inline]
    pub const fn from_u8(v: u8) -> Self {
        match v {
            1 => Self::Playing,
            2 => Self::Paused,
            _ => Self::Stopped,
        }
    }
}

#[derive(Debug, Clone, Copy, PartialEq, Eq)]
pub struct AudioFormat {
    pub sample_rate: u32,
    pub channels: u16,
    pub bits_per_sample: u16,
}

impl Default for AudioFormat {
    fn default() -> Self {
        Self {
            sample_rate: 48_000,
            channels: 2,
            bits_per_sample: 32,
        }
    }
}

/// IEEE float WAV can carry NaN and infinity. Keep them out of SRC/filter history.
#[inline]
pub fn sanitize_pcm(samples: &mut [f32]) {
    for x in samples.iter_mut() {
        if !x.is_finite() {
            *x = 0.0;
        }
    }
}

#[derive(Debug, Clone, Default)]
pub struct AudioBuffer {
    pub format: AudioFormat,
    /// Interleaved float32 PCM [-1.0, 1.0]
    pub samples: Vec<f32>,
}

impl AudioBuffer {
    pub fn new(format: AudioFormat, samples: Vec<f32>) -> Self {
        Self { format, samples }
    }

    #[inline]
    pub fn frame_count(&self) -> usize {
        if self.format.channels == 0 {
            return 0;
        }
        self.samples.len() / self.format.channels as usize
    }

    #[inline]
    pub fn duration_seconds(&self) -> f64 {
        if self.format.sample_rate == 0 {
            return 0.0;
        }
        self.frame_count() as f64 / self.format.sample_rate as f64
    }

    #[inline]
    pub fn is_empty(&self) -> bool {
        self.samples.is_empty() || self.format.channels == 0 || self.format.sample_rate == 0
    }
}

#[derive(Debug, Clone)]
pub struct AudioOutputConfig {
    pub sample_rate: u32,
    pub channels: u16,
    /// WASAPI Exclusive on Windows / AAudio Exclusive on Android
    pub exclusive_mode: bool,
    /// Optional case-insensitive substring match (e.g. "MOTU")
    pub preferred_device_name: String,
}

impl Default for AudioOutputConfig {
    fn default() -> Self {
        Self {
            sample_rate: 48_000,
            channels: 2,
            exclusive_mode: false,
            preferred_device_name: String::new(),
        }
    }
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct AudioOutputDeviceInfo {
    pub name: String,
    pub is_default: bool,
}

#[derive(Debug, Clone, PartialEq, Eq)]
pub struct Error(pub String);

impl Error {
    pub fn new(msg: impl Into<String>) -> Self {
        Self(msg.into())
    }
}

impl fmt::Display for Error {
    fn fmt(&self, f: &mut fmt::Formatter<'_>) -> fmt::Result {
        f.write_str(&self.0)
    }
}

impl std::error::Error for Error {}

impl From<String> for Error {
    fn from(s: String) -> Self {
        Self(s)
    }
}

impl From<&str> for Error {
    fn from(s: &str) -> Self {
        Self(s.to_owned())
    }
}

impl From<std::io::Error> for Error {
    fn from(e: std::io::Error) -> Self {
        Self(e.to_string())
    }
}

pub type Result<T> = std::result::Result<T, Error>;

#[inline]
pub(crate) fn soft_limit(x: f32) -> f32 {
    const THRESHOLD: f32 = 0.95;
    let abs_x = x.abs();
    if abs_x <= THRESHOLD {
        return x;
    }
    let sign = if x < 0.0 { -1.0 } else { 1.0 };
    let excess = abs_x - THRESHOLD;
    sign * (THRESHOLD + 0.05 * (excess / 0.05).tanh())
}
