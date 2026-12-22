#include "overdose/stem_separator.hpp"
#include "overdose/audio_decoder.hpp"

#include <utility>

namespace overdose {

StemSeparator::StemSeparator(StemSeparationConfig config)
    : config_(std::move(config)) {}

bool StemSeparator::isOnnxBackendCompiled() const noexcept {
#ifdef OVERDOSE_WITH_ONNXRUNTIME
    return true;
#else
    return false;
#endif
}

Result StemSeparator::loadFromCache(const std::string& trackKey, StemPack& outPack) const {
    if (config_.cacheDir.empty()) {
        return Result::failure("Stem cache directory is not configured");
    }

    const auto trackCacheDir = config_.cacheDir / trackKey;
    if (!std::filesystem::exists(trackCacheDir)) {
        return Result::failure("No cached stems found for track key: " + trackKey);
    }

    bool anyLoaded = false;
    for (std::size_t i = 0; i < kStemCount; ++i) {
        const auto stemId = static_cast<StemId>(i);
        const auto stemPath = trackCacheDir / (std::string(stemName(stemId)) + ".wav");
        if (std::filesystem::exists(stemPath)) {
            const Result res = AudioDecoder::decodeWavFile(stemPath, outPack.stems[i]);
            if (!res.ok) {
                return res;
            }
            outPack.format = outPack.stems[i].format;
            anyLoaded = true;
        }
    }

    if (!anyLoaded) {
        return Result::failure("Stem cache directory exists but contains no WAV stems");
    }

    outPack.ready = true;
    return Result::success();
}

Result StemSeparator::saveToCache(const std::string& trackKey, const StemPack& pack) const {
    if (config_.cacheDir.empty()) {
        return Result::failure("Stem cache directory is not configured");
    }
    if (!pack.ready) {
        return Result::failure("Cannot cache uninitialized StemPack");
    }

    const auto trackCacheDir = config_.cacheDir / trackKey;
    std::error_code ec;
    std::filesystem::create_directories(trackCacheDir, ec);
    if (ec) {
        return Result::failure("Failed to create stem cache directory: " + ec.message());
    }

    for (std::size_t i = 0; i < kStemCount; ++i) {
        if (pack.stems[i].empty()) {
            continue;
        }
        const auto stemId = static_cast<StemId>(i);
        const auto stemPath = trackCacheDir / (std::string(stemName(stemId)) + ".wav");
        const Result res = AudioDecoder::writeWavFile(stemPath, pack.stems[i]);
        if (!res.ok) {
            return res;
        }
    }

    return Result::success();
}

Result StemSeparator::separate(
    const AudioBuffer& input,
    StemPack& outPack,
    const ProgressCallback& onProgress
) const {
    if (input.empty()) {
        return Result::failure("Cannot separate empty AudioBuffer");
    }

    if (onProgress) {
        onProgress(0.0f, "Checking ONNX model");
    }

    if (config_.modelPath.empty() || !std::filesystem::exists(config_.modelPath)) {
        return Result::failure("ONNX stem separation model not found at: " + config_.modelPath.string());
    }

#ifdef OVERDOSE_WITH_ONNXRUNTIME
    (void)outPack;
    return Result::failure("ONNX Runtime inference runner stub — ready for HTDemucs / MDX-Net tensor wiring");
#else
    (void)outPack;
    return Result::failure("Build compiled without OVERDOSE_ENABLE_ONNXRUNTIME=ON");
#endif
}

} // namespace overdose
