#pragma once

#include "overdose/types.hpp"

#include <cstdint>

namespace overdose {

enum class ResamplerQuality {
    FastLinear,
    HighCubic,
    SoxVeryHigh // Uses libsoxr when compiled with OVERDOSE_WITH_SOXR=1
};

class Resampler {
public:
    explicit Resampler(ResamplerQuality quality = ResamplerQuality::HighCubic) noexcept;

    [[nodiscard]] ResamplerQuality quality() const noexcept { return quality_; }
    void setQuality(ResamplerQuality quality) noexcept { quality_ = quality; }

    [[nodiscard]] bool hasSoxBackend() const noexcept;

    /// Resamples interleaved float32 PCM to targetSampleRate.
    Result process(const AudioBuffer& input, std::uint32_t targetSampleRate, AudioBuffer& output) const;

private:
    ResamplerQuality quality_;
};

} // namespace overdose
