#include "overdose/resampler.hpp"

#ifdef OVERDOSE_WITH_SOXR
#include <soxr.h>
#endif

#include <algorithm>
#include <cmath>
#include <string>

namespace overdose {
namespace {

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

} // namespace

Resampler::Resampler(ResamplerQuality quality) noexcept : quality_(quality) {}

bool Resampler::hasSoxBackend() const noexcept {
#ifdef OVERDOSE_WITH_SOXR
    return true;
#else
    return false;
#endif
}

Result Resampler::process(const AudioBuffer& input, std::uint32_t targetSampleRate, AudioBuffer& output) const {
    if (input.empty()) {
        return Result::failure("Cannot resample empty audio buffer");
    }
    if (targetSampleRate == 0) {
        return Result::failure("Invalid target sample rate (0)");
    }

    if (input.format.sampleRate == targetSampleRate) {
        output = input;
        return Result::success();
    }

    const std::size_t inFrames = input.frameCount();
    const std::uint16_t channels = input.format.channels;
    const double ratio = static_cast<double>(targetSampleRate) / static_cast<double>(input.format.sampleRate);
    const auto expectedOutFrames = std::max<std::size_t>(
        1,
        static_cast<std::size_t>(std::llround(static_cast<double>(inFrames) * ratio))
    );

#ifdef OVERDOSE_WITH_SOXR
    if (quality_ != ResamplerQuality::FastLinear) {
        const unsigned long recipe = (quality_ == ResamplerQuality::SoxVeryHigh) ? SOXR_VHQ : SOXR_HQ;
        const soxr_io_spec_t ioSpec = soxr_io_spec(SOXR_FLOAT32_I, SOXR_FLOAT32_I);
        const soxr_quality_spec_t qSpec = soxr_quality_spec(recipe, 0);
        const soxr_runtime_spec_t rSpec = soxr_runtime_spec(1);

        // Allocate small headroom so soxr_oneshot never truncates the tail frames.
        const std::size_t allocFrames = expectedOutFrames + 64;
        output.format.sampleRate = targetSampleRate;
        output.format.channels = channels;
        output.format.bitsPerSample = 32;
        output.samples.resize(allocFrames * channels);

        std::size_t odone = 0;
        const soxr_error_t err = soxr_oneshot(
            static_cast<double>(input.format.sampleRate),
            static_cast<double>(targetSampleRate),
            static_cast<unsigned>(channels),
            input.samples.data(),
            inFrames,
            nullptr,
            output.samples.data(),
            allocFrames,
            &odone,
            &ioSpec,
            &qSpec,
            &rSpec
        );

        if (err != nullptr) {
            return Result::failure(std::string("libsoxr resampling failed: ") + err);
        }

        output.samples.resize(odone * channels);
        return Result::success();
    }
#endif

    output.format.sampleRate = targetSampleRate;
    output.format.channels = channels;
    output.format.bitsPerSample = 32;
    output.samples.resize(expectedOutFrames * channels);

    const double step = static_cast<double>(input.format.sampleRate) / static_cast<double>(targetSampleRate);
    const bool useCubic = (quality_ != ResamplerQuality::FastLinear) && (inFrames >= 4);

    for (std::size_t outIdx = 0; outIdx < expectedOutFrames; ++outIdx) {
        const double srcPos = static_cast<double>(outIdx) * step;
        const auto baseFrame = static_cast<std::ptrdiff_t>(std::floor(srcPos));
        const float frac = static_cast<float>(srcPos - static_cast<double>(baseFrame));

        for (std::uint16_t ch = 0; ch < channels; ++ch) {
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
            output.samples[outIdx * channels + ch] = value;
        }
    }

    return Result::success();
}

} // namespace overdose
