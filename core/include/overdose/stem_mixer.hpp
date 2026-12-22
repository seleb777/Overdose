#pragma once

#include "overdose/types.hpp"

#include <array>
#include <atomic>
#include <cstddef>

namespace overdose {

struct StemControlSnapshot {
    float gain = 1.0f;
    bool muted = false;
    bool solo = false;
};

/// Real-time safe 4-stem mixer supporting lock-free parameter updates (gain, mute, solo, presets).
class StemMixer {
public:
    StemMixer() noexcept;

    void setGain(StemId stem, float gain) noexcept;
    [[nodiscard]] float gain(StemId stem) const noexcept;

    void setMuted(StemId stem, bool muted) noexcept;
    [[nodiscard]] bool isMuted(StemId stem) const noexcept;

    void setSolo(StemId stem, bool solo) noexcept;
    [[nodiscard]] bool isSolo(StemId stem) const noexcept;

    void applyPreset(StemPreset preset) noexcept;
    void reset() noexcept;

    [[nodiscard]] StemControlSnapshot snapshot(StemId stem) const noexcept;
    [[nodiscard]] float effectiveGain(StemId stem) const noexcept;

    /// Mixes up to 4 synchronized interleaved stem buffers into outInterleaved (with soft-clip protection).
    void mixInterleaved(
        const std::array<const float*, kStemCount>& stemPointers,
        std::size_t frameCount,
        std::uint16_t channels,
        float* outInterleaved
    ) const noexcept;

private:
    struct AtomicStemControl {
        std::atomic<float> gain{1.0f};
        std::atomic<bool> muted{false};
        std::atomic<bool> solo{false};
    };

    std::array<AtomicStemControl, kStemCount> controls_;
};

} // namespace overdose
