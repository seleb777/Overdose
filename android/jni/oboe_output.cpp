#include "oboe_output.hpp"

#include <cstring>

namespace overdose {

OboeAudioOutput::~OboeAudioOutput() {
    stop();
}

Result OboeAudioOutput::openStreamLocked() {
    oboe::AudioStreamBuilder builder;
    builder.setDirection(oboe::Direction::Output)
        ->setAudioApi(oboe::AudioApi::AAudio)
        ->setPerformanceMode(oboe::PerformanceMode::LowLatency)
        ->setSharingMode(lastConfig_.exclusiveMode ? oboe::SharingMode::Exclusive : oboe::SharingMode::Shared)
        ->setFormat(oboe::AudioFormat::Float)
        ->setChannelCount(lastConfig_.channels)
        ->setSampleRate(static_cast<std::int32_t>(lastConfig_.sampleRate))
        ->setSampleRateConversionQuality(oboe::SampleRateConversionQuality::Best)
        ->setUsage(oboe::Usage::Media)
        ->setContentType(oboe::ContentType::Music)
        ->setDataCallback(this)
        ->setErrorCallback(this);

    oboe::Result openRes = builder.openStream(stream_);
    if (openRes != oboe::Result::OK && lastConfig_.exclusiveMode) {
        builder.setSharingMode(oboe::SharingMode::Shared);
        openRes = builder.openStream(stream_);
    }

    if (openRes != oboe::Result::OK || !stream_) {
        return Result::failure(std::string("Oboe openStream failed: ") + oboe::convertToText(openRes));
    }

    const oboe::Result startRes = stream_->requestStart();
    if (startRes != oboe::Result::OK) {
        stream_->close();
        stream_.reset();
        return Result::failure(std::string("Oboe requestStart failed: ") + oboe::convertToText(startRes));
    }

    const auto negotiatedRate = static_cast<std::uint32_t>(stream_->getSampleRate());
    activeSampleRate_.store(negotiatedRate, std::memory_order_release);
    if (engine_ != nullptr && negotiatedRate >= 8000) {
        engine_->setOutputSampleRate(negotiatedRate);
    }
    running_.store(true, std::memory_order_release);
    return Result::success();
}

Result OboeAudioOutput::start(AudioEngine& engine, const AudioOutputConfig& config) {
    stop();
    std::lock_guard<std::mutex> lock(streamMutex_);
    engine_ = &engine;
    lastConfig_ = config;
    return openStreamLocked();
}

Result OboeAudioOutput::ensureStarted(AudioEngine& engine, const AudioOutputConfig& config) {
    std::lock_guard<std::mutex> lock(streamMutex_);
    engine_ = &engine;

    if (stream_) {
        const auto st = stream_->getState();
        const bool modeMatches = (lastConfig_.exclusiveMode == config.exclusiveMode);
        if (modeMatches && (st == oboe::StreamState::Started || st == oboe::StreamState::Starting)) {
            running_.store(true, std::memory_order_release);
            return Result::success();
        }
        stream_->requestStop();
        stream_->close();
        stream_.reset();
    }

    lastConfig_ = config;
    return openStreamLocked();
}

void OboeAudioOutput::stop() noexcept {
    running_.store(false, std::memory_order_release);
    std::lock_guard<std::mutex> lock(streamMutex_);
    if (stream_) {
        stream_->requestStop();
        stream_->close();
        stream_.reset();
    }
    engine_ = nullptr;
    activeSampleRate_.store(0, std::memory_order_release);
}

bool OboeAudioOutput::isRunning() const noexcept {
    return running_.load(std::memory_order_acquire);
}

std::uint32_t OboeAudioOutput::activeSampleRate() const noexcept {
    return activeSampleRate_.load(std::memory_order_acquire);
}

std::string OboeAudioOutput::activeDeviceName() const {
    std::lock_guard<std::mutex> lock(streamMutex_);
    if (!stream_) {
        return "Oboe (standby)";
    }
    const char* api = (stream_->getAudioApi() == oboe::AudioApi::AAudio) ? "AAudio" : "OpenSLES";
    const char* mode = (stream_->getSharingMode() == oboe::SharingMode::Exclusive) ? "Exclusive" : "Shared";
    return std::string("Oboe ") + api + " (" + mode + ")";
}

oboe::DataCallbackResult OboeAudioOutput::onAudioReady(
    oboe::AudioStream* audioStream,
    void* audioData,
    std::int32_t numFrames
) {
    auto* outFloat = static_cast<float*>(audioData);
    if (engine_ == nullptr || numFrames <= 0) {
        if (audioStream != nullptr && numFrames > 0) {
            const std::size_t samples = static_cast<std::size_t>(numFrames) *
                                        static_cast<std::size_t>(audioStream->getChannelCount());
            std::memset(outFloat, 0, samples * sizeof(float));
        }
        return oboe::DataCallbackResult::Continue;
    }

    engine_->render(outFloat, static_cast<std::size_t>(numFrames));
    return oboe::DataCallbackResult::Continue;
}

void OboeAudioOutput::onErrorAfterClose(oboe::AudioStream* /*audioStream*/, oboe::Result error) {
    if (error == oboe::Result::ErrorDisconnected && running_.load(std::memory_order_acquire)) {
        std::lock_guard<std::mutex> lock(streamMutex_);
        stream_.reset();
        if (engine_ != nullptr) {
            (void)openStreamLocked();
        }
    }
}

} // namespace overdose
