#include "overdose/audio_engine.hpp"

#include <algorithm>
#include <array>
#include <cstring>

namespace overdose {

AudioEngine::AudioEngine(std::uint32_t outputSampleRate)
    : outputSampleRate_(outputSampleRate),
#ifdef OVERDOSE_WITH_SOXR
      resampler_(ResamplerQuality::SoxVeryHigh)
#else
      resampler_(ResamplerQuality::HighCubic)
#endif
{}

Result AudioEngine::loadTrack(const std::filesystem::path& filePath) {
    AudioBuffer decoded;
    Result res = AudioDecoder::decodeFile(filePath, decoded);
    if (!res.ok) {
        return res;
    }
    return loadBuffer(std::move(decoded));
}

Result AudioEngine::loadBuffer(AudioBuffer buffer) {
    if (buffer.empty()) {
        return Result::failure("Cannot load empty AudioBuffer into engine");
    }

    const std::uint32_t nativeRate = buffer.format.sampleRate;
    AudioBuffer resampled;
    Result res = resampler_.process(buffer, outputSampleRate_, resampled);
    if (!res.ok) {
        return res;
    }

    std::lock_guard<std::mutex> lock(dataMutex_);
    sourceSampleRate_.store(nativeRate, std::memory_order_release);
    outputChannels_ = resampled.format.channels;
    trackBuffer_ = std::move(resampled);
    stemPack_ = {};
    stemModeActive_.store(false, std::memory_order_release);
    cursorFrame_.store(0, std::memory_order_release);
    state_.store(PlaybackState::Stopped, std::memory_order_release);
    return Result::success();
}

Result AudioEngine::loadStemPack(StemPack pack) {
    if (!pack.ready || pack.frameCount() == 0) {
        return Result::failure("Cannot load empty or unready StemPack");
    }

    StemPack resampledPack;
    resampledPack.ready = true;
    std::uint32_t nativeRate = pack.format.sampleRate;
    for (std::size_t i = 0; i < kStemCount; ++i) {
        if (pack.stems[i].empty()) {
            continue;
        }
        nativeRate = pack.stems[i].format.sampleRate;
        Result res = resampler_.process(pack.stems[i], outputSampleRate_, resampledPack.stems[i]);
        if (!res.ok) {
            return res;
        }
        resampledPack.format = resampledPack.stems[i].format;
    }

    std::lock_guard<std::mutex> lock(dataMutex_);
    sourceSampleRate_.store(nativeRate, std::memory_order_release);
    outputChannels_ = resampledPack.format.channels;
    stemPack_ = std::move(resampledPack);
    stemModeActive_.store(true, std::memory_order_release);
    return Result::success();
}

void AudioEngine::play() noexcept {
    state_.store(PlaybackState::Playing, std::memory_order_release);
}

void AudioEngine::pause() noexcept {
    if (state_.load(std::memory_order_acquire) == PlaybackState::Playing) {
        state_.store(PlaybackState::Paused, std::memory_order_release);
    }
}

void AudioEngine::stop() noexcept {
    state_.store(PlaybackState::Stopped, std::memory_order_release);
    cursorFrame_.store(0, std::memory_order_release);
}

void AudioEngine::seekFrame(std::size_t frameIndex) noexcept {
    const std::size_t limit = totalFrames();
    cursorFrame_.store(std::min(frameIndex, limit), std::memory_order_release);
}

void AudioEngine::setStemModeActive(bool enabled) noexcept {
    std::lock_guard<std::mutex> lock(dataMutex_);
    if (enabled && !stemPack_.ready) {
        stemModeActive_.store(false, std::memory_order_release);
        return;
    }
    stemModeActive_.store(enabled, std::memory_order_release);
}

std::size_t AudioEngine::totalFrames() const noexcept {
    std::lock_guard<std::mutex> lock(dataMutex_);
    if (stemModeActive_.load(std::memory_order_acquire) && stemPack_.ready) {
        return stemPack_.frameCount();
    }
    return trackBuffer_.frameCount();
}

std::size_t AudioEngine::render(float* outInterleaved, std::size_t requestedFrames) noexcept {
    if (outInterleaved == nullptr || requestedFrames == 0) {
        return 0;
    }

    std::lock_guard<std::mutex> lock(dataMutex_);
    const std::size_t channels = outputChannels_;
    const std::size_t totalOutSamples = requestedFrames * channels;

    if (state_.load(std::memory_order_acquire) != PlaybackState::Playing) {
        std::memset(outInterleaved, 0, totalOutSamples * sizeof(float));
        return 0;
    }

    const bool useStems = stemModeActive_.load(std::memory_order_acquire) && stemPack_.ready;
    const std::size_t maxFrames = useStems ? stemPack_.frameCount() : trackBuffer_.frameCount();
    const std::size_t cursor = cursorFrame_.load(std::memory_order_acquire);

    if (cursor >= maxFrames) {
        std::memset(outInterleaved, 0, totalOutSamples * sizeof(float));
        state_.store(PlaybackState::Stopped, std::memory_order_release);
        return 0;
    }

    const std::size_t framesToRender = std::min(requestedFrames, maxFrames - cursor);

    if (useStems) {
        std::array<const float*, kStemCount> ptrs{};
        for (std::size_t s = 0; s < kStemCount; ++s) {
            const auto& stemBuf = stemPack_.stems[s];
            if (!stemBuf.empty() && (cursor + framesToRender) <= stemBuf.frameCount()) {
                ptrs[s] = stemBuf.samples.data() + cursor * stemBuf.format.channels;
            }
        }
        stemMixer_.mixInterleaved(ptrs, framesToRender, outputChannels_, outInterleaved);
    } else {
        const float* src = trackBuffer_.samples.data() + cursor * channels;
        std::memcpy(outInterleaved, src, framesToRender * channels * sizeof(float));
    }

    if (framesToRender < requestedFrames) {
        const std::size_t remainingSamples = (requestedFrames - framesToRender) * channels;
        std::memset(outInterleaved + framesToRender * channels, 0, remainingSamples * sizeof(float));
    }

    cursorFrame_.store(cursor + framesToRender, std::memory_order_release);
    return framesToRender;
}

} // namespace overdose
