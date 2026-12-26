#include "overdose/stem_mixer.hpp"

#include <algorithm>
#include <cmath>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#define OVERDOSE_USE_NEON 1
#endif

namespace overdose {
namespace {

inline float softLimit(float x) noexcept {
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
    if (!std::isfinite(gain)) return;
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
    if (muted) {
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
    std::size_t i = 0;

#ifdef OVERDOSE_USE_NEON
    const float32x4_t vGain0 = vdupq_n_f32(gains[0]);
    const float32x4_t vGain1 = vdupq_n_f32(gains[1]);
    const float32x4_t vGain2 = vdupq_n_f32(gains[2]);
    const float32x4_t vGain3 = vdupq_n_f32(gains[3]);
    const float32x4_t vThresh = vdupq_n_f32(0.95f);
    const float32x4_t vNegThresh = vdupq_n_f32(-0.95f);

    for (; (i + 4) <= totalSamples; i += 4) {
        float32x4_t acc = vdupq_n_f32(0.0f);
        if (gains[0] > 0.0f) acc = vfmaq_f32(acc, vld1q_f32(stemPointers[0] + i), vGain0);
        if (gains[1] > 0.0f) acc = vfmaq_f32(acc, vld1q_f32(stemPointers[1] + i), vGain1);
        if (gains[2] > 0.0f) acc = vfmaq_f32(acc, vld1q_f32(stemPointers[2] + i), vGain2);
        if (gains[3] > 0.0f) acc = vfmaq_f32(acc, vld1q_f32(stemPointers[3] + i), vGain3);

        // Fast path: only invoke tanh scalar limiter if any lane exceeds +-0.95
        const uint32x4_t over = vorrq_u32(vcgtq_f32(acc, vThresh), vcltq_f32(acc, vNegThresh));
        if (vmaxvq_u32(over) == 0u) {
            vst1q_f32(outInterleaved + i, acc);
        } else {
            float tmp[4];
            vst1q_f32(tmp, acc);
            outInterleaved[i + 0] = softLimit(tmp[0]);
            outInterleaved[i + 1] = softLimit(tmp[1]);
            outInterleaved[i + 2] = softLimit(tmp[2]);
            outInterleaved[i + 3] = softLimit(tmp[3]);
        }
    }
#endif

    for (; i < totalSamples; ++i) {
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
