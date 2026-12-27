#pragma once

#include "overdose/types.hpp"
#include <algorithm>

namespace overdose::detail {

inline float cubicHermite(float y0, float y1, float y2, float y3, float t) noexcept {
    const float c0 = y1;
    const float c1 = 0.5f * (y2 - y0);
    const float c2 = y0 - 2.5f * y1 + 2.0f * y2 - 0.5f * y3;
    const float c3 = 0.5f * (y3 - y0) + 1.5f * (y1 - y2);
    return ((c3 * t + c2) * t + c1) * t + c0;
}

inline float sampleAtClamped(const AudioBuffer& buf, std::ptrdiff_t frame, std::uint16_t ch) noexcept {
    const auto maxFrame = static_cast<std::ptrdiff_t>(buf.frameCount()) - 1;
    const auto clamped = std::clamp<std::ptrdiff_t>(frame, 0, maxFrame);
    return buf.samples[static_cast<std::size_t>(clamped) * buf.format.channels + ch];
}

inline void interpolateFrame(const AudioBuffer& input, std::ptrdiff_t baseFrame, float frac,
                             bool useCubic, float* output) noexcept {
    for (std::uint16_t ch = 0; ch < input.format.channels; ++ch) {
        float value = 0.0f;
        if (useCubic) {
            const float y0 = sampleAtClamped(input, baseFrame - 1, ch);
            const float y1 = sampleAtClamped(input, baseFrame, ch);
            const float y2 = sampleAtClamped(input, baseFrame + 1, ch);
            const float y3 = sampleAtClamped(input, baseFrame + 2, ch);
            value = cubicHermite(y0, y1, y2, y3, frac);
        } else {
            const float y1 = sampleAtClamped(input, baseFrame, ch);
            const float y2 = sampleAtClamped(input, baseFrame + 1, ch);
            value = y1 + (y2 - y1) * frac;
        }
        output[ch] = value;
    }
}

} // namespace overdose::detail
