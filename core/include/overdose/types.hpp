#pragma once

#include <cstddef>
#include <cmath>
#include <span>
#include <cstdint>
#include <string>
#include <vector>

namespace overdose {

enum class StemId : std::size_t {
    Vocals = 0,
    Drums = 1,
    Bass = 2,
    Other = 3,
    Count = 4
};

constexpr std::size_t kStemCount = static_cast<std::size_t>(StemId::Count);

enum class StemPreset {
    Original,       // All stems at 1.0
    Instrumental,   // Minus: Vocals muted, Drums/Bass/Other at 1.0
    Acapella,       // Vocals only
    RhythmSection   // Bass + Drums only
};

enum class StemQualityTier : int {
    Eco = 0,      // Weak devices: ultra-fast time-domain DSP (<0.5s, low RAM)
    Balanced = 1, // Mid-range devices: fast spectral STFT separation (1024-pt FFT)
    Studio = 2    // Flagship devices (e.g. OnePlus 15): high-res STFT HPSS + vocal mask (2048-pt FFT) or ONNX HTDemucs
};

enum class PlaybackState {
    Stopped,
    Playing,
    Paused
};

struct AudioFormat {
    std::uint32_t sampleRate = 48000;
    std::uint16_t channels = 2;
    std::uint16_t bitsPerSample = 32;
};

// IEEE float WAV can carry NaN and infinity. Keep them out of SRC/filter history.
inline void sanitizePcm(std::span<float> samples) noexcept {
    for (float& x : samples) if (!std::isfinite(x)) x = 0.f;
}

struct AudioBuffer {
    AudioFormat format;
    std::vector<float> samples; // Interleaved float32 PCM [-1.0, 1.0]

    [[nodiscard]] std::size_t frameCount() const noexcept {
        if (format.channels == 0) {
            return 0;
        }
        return samples.size() / format.channels;
    }

    [[nodiscard]] double durationSeconds() const noexcept {
        if (format.sampleRate == 0) {
            return 0.0;
        }
        return static_cast<double>(frameCount()) / static_cast<double>(format.sampleRate);
    }

    [[nodiscard]] bool empty() const noexcept {
        return samples.empty() || format.channels == 0 || format.sampleRate == 0;
    }
};

struct Result {
    bool ok = true;
    std::string error;

    static Result success() { return {true, {}}; }
    static Result failure(std::string message) { return {false, std::move(message)}; }
};

[[nodiscard]] inline const char* stemName(StemId id) noexcept {
    switch (id) {
        case StemId::Vocals: return "vocals";
        case StemId::Drums:  return "drums";
        case StemId::Bass:   return "bass";
        case StemId::Other:  return "other";
        default:             return "unknown";
    }
}

[[nodiscard]] inline const char* stemQualityName(StemQualityTier tier) noexcept {
    switch (tier) {
        case StemQualityTier::Eco:      return "eco";
        case StemQualityTier::Balanced: return "balanced";
        case StemQualityTier::Studio:   return "studio";
        default:                        return "balanced";
    }
}

} // namespace overdose
