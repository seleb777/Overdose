#include "overdose/stem_mixer.hpp"

#include <algorithm>
#include <cmath>

namespace overdose {
namespace {

inline float softLimit(float x) noexcept {
    // Transparent up to +-0.95, smooth saturation beyond to avoid harsh digital clipping when boosting stems.
    constexpr float kThreshold = 0.95f;
    const float absX = std::fabs(x);
    if (absX <= kThreshold) {
        return x;
    }
    const float sign = (x < 0.0f) ? -1.0f : 1.0f;
    const float excess = absX - kThreshold;
    return sign * (kThreshold + 0.05f * std::tanh(excess / 0.05f));
}

} // namespace

StemMixer::StemMixer() noexcept {
    reset();
}

void StemMixer::setGain(StemId stem, float gain) noexcept {
    const auto idx = static_cast<std::size_t>(stem);
    if (idx >= kStemCount) {
        return;
    }
    const float clamped = std::clamp(gain, 0.0f, 2.0f);
    controls_[idx].gain.store(clamped, std::memory_order_release);
}

float StemMixer::gain(StemId stem) const noexcept {
    const auto idx = static_cast<std::size_t>(stem);
    if (idx >= kStemCount) {
        return 0.0f;
    }
    return controls_[idx].gain.load(std::memory_order_acquire);
}

void StemMixer::setMuted(StemId stem, bool muted) noexcept {
    const auto idx = static_cast<std::size_t>(stem);
    if (idx >= kStemCount) {
        return;
    }
    controls_[idx].muted.store(muted, std::memory_order_release);
}

bool StemMixer::isMuted(StemId stem) const noexcept {
    const auto idx = static_cast<std::size_t>(stem);
    if (idx >= kStemCount) {
        return true;
    }
    return controls_[idx].muted.load(std::memory_order_acquire);
}

void StemMixer::setSolo(StemId stem, bool solo) noexcept {
    const auto idx = static_cast<std::size_t>(stem);
    if (idx >= kStemCount) {
        return;
    }
    controls_[idx].solo.store(solo, std::memory_order_release);
}

bool StemMixer::isSolo(StemId stem) const noexcept {
    const auto idx = static_cast<std::size_t>(stem);
    if (idx >= kStemCount) {
        return false;
    }
    return controls_[idx].solo.load(std::memory_order_acquire);
}

void StemMixer::reset() noexcept {
    for (auto& c : controls_) {
        c.gain.store(1.0f, std::memory_order_release);
        c.muted.store(false, std::memory_order_release);
        c.solo.store(false, std::memory_order_release);
    }
}

void StemMixer::applyPreset(StemPreset preset) noexcept {
    reset();
    switch (preset) {
        case StemPreset::Original:
            break;
        case StemPreset::Instrumental:
            setMuted(StemId::Vocals, true);
            break;
        case StemPreset::Acapella:
            setSolo(StemId::Vocals, true);
            break;
        case StemPreset::RhythmSection:
            setSolo(StemId::Drums, true);
            setSolo(StemId::Bass, true);
            break;
    }
}

StemControlSnapshot StemMixer::snapshot(StemId stem) const noexcept {
    return StemControlSnapshot{
        gain(stem),
        isMuted(stem),
        isSolo(stem)
    };
}

float StemMixer::effectiveGain(StemId stem) const noexcept {
    const auto idx = static_cast<std::size_t>(stem);
    if (idx >= kStemCount) {
        return 0.0f;
    }

    bool anySolo = false;
    for (const auto& c : controls_) {
        if (c.solo.load(std::memory_order_acquire)) {
            anySolo = true;
            break;
        }
    }

    const bool muted = controls_[idx].muted.load(std::memory_order_acquire);
    const bool solo = controls_[idx].solo.load(std::memory_order_acquire);

    if (anySolo && !solo) {
        return 0.0f;
    }
    if (muted && !solo) {
        return 0.0f;
    }
    return controls_[idx].gain.load(std::memory_order_acquire);
}

void StemMixer::mixInterleaved(
    const std::array<const float*, kStemCount>& stemPointers,
    std::size_t frameCount,
    std::uint16_t channels,
    float* outInterleaved
) const noexcept {
    if (outInterleaved == nullptr || frameCount == 0 || channels == 0) {
        return;
    }

    std::array<float, kStemCount> gains{};
    for (std::size_t s = 0; s < kStemCount; ++s) {
        gains[s] = (stemPointers[s] != nullptr) ? effectiveGain(static_cast<StemId>(s)) : 0.0f;
    }

    const std::size_t totalSamples = frameCount * channels;
    for (std::size_t i = 0; i < totalSamples; ++i) {
        float sum = 0.0f;
        for (std::size_t s = 0; s < kStemCount; ++s) {
            if (gains[s] > 0.0f) {
                sum += stemPointers[s][i] * gains[s];
            }
        }
        outInterleaved[i] = softLimit(sum);
    }
}

} // namespace overdose
