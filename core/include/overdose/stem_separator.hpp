#pragma once

#include "overdose/types.hpp"

#include <array>
#include <filesystem>
#include <functional>

namespace overdose {

struct StemSeparationConfig {
    std::filesystem::path modelPath; // e.g., models/htdemucs_4stems.onnx or models/mdx_vocals.onnx
    std::filesystem::path cacheDir;  // Optional directory to cache separated WAV stems
    bool twoStemFastMode = false;    // true => Vocals + Instrumental (Other); false => 4 stems
    int intraOpThreads = 4;
};

struct StemPack {
    AudioFormat format;
    std::array<AudioBuffer, kStemCount> stems;
    bool ready = false;

    [[nodiscard]] std::size_t frameCount() const noexcept {
        std::size_t maxFrames = 0;
        for (const auto& s : stems) {
            if (s.frameCount() > maxFrames) {
                maxFrames = s.frameCount();
            }
        }
        return maxFrames;
    }
};

using ProgressCallback = std::function<void(float progress01, const std::string& stage)>;

class StemSeparator {
public:
    explicit StemSeparator(StemSeparationConfig config = {});

    [[nodiscard]] bool isOnnxBackendCompiled() const noexcept;

    /// Checks if pre-separated stems already exist in cacheDir for the given track key.
    Result loadFromCache(const std::string& trackKey, StemPack& outPack) const;

    /// Saves separated stems to cacheDir so re-opening the track switches stems instantaneously.
    Result saveToCache(const std::string& trackKey, const StemPack& pack) const;

    /// Separates input audio into stems via ONNX Runtime (when OVERDOSE_WITH_ONNXRUNTIME=1 & model present).
    Result separate(const AudioBuffer& input, StemPack& outPack, const ProgressCallback& onProgress = nullptr) const;

private:
    StemSeparationConfig config_;
};

} // namespace overdose
