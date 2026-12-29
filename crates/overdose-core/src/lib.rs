pub mod crossfeed;
pub mod decoder;
#[cfg(feature = "desktop-audio")]
pub mod desktop_output;
pub mod engine;
pub mod equalizer;
pub mod gapless;
pub mod resampler;
pub mod stem_mixer;
pub mod stem_separator;
pub mod types;
pub mod usb_pcm;

pub use crossfeed::{Crossfeed, CrossfeedPreset, CrossfeedSettings};
pub use decoder::{AudioDecoder, SymphoniaStream};
#[cfg(feature = "desktop-audio")]
pub use desktop_output::DesktopAudioOutput;
pub use engine::AudioEngine;
pub use equalizer::{
    EqGains, EqSettings, Equalizer, Filter, FilterKind, PeqBand, DEFAULT_PEQ_FREQS, MAX_EQ_BANDS,
};
pub use gapless::GaplessPlayer;
pub use resampler::{Resampler, ResamplerPhase, ResamplerQuality, StreamingResampler};
pub use stem_mixer::{StemControlSnapshot, StemMixer};
pub use stem_separator::{ProgressCallback, StemPack, StemSeparationConfig, StemSeparator};
pub use types::{
    sanitize_pcm, AudioBuffer, AudioFormat, AudioOutputConfig, AudioOutputDeviceInfo, Error,
    PlaybackState, Result, StemId, StemPreset, StemQualityTier, STEM_COUNT,
};
