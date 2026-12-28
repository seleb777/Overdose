#include "oboe_output.hpp"

#include <cstring>

namespace overdose {

OboeAudioOutput::~OboeAudioOutput() {
    stop();
}

Result OboeAudioOutput::openStreamLocked() {
    running_.store(false);
    activeSampleRate_.store(0);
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

    // Give the shared music stream one extra burst of scheduling headroom.
    // Leave exclusive output and larger device defaults alone.
    const auto burst = stream_->getFramesPerBurst();
    if (stream_->getSharingMode() == oboe::SharingMode::Shared && burst > 0 &&
        stream_->getBufferSizeInFrames() < 3 * burst &&
        stream_->getBufferCapacityInFrames() >= 3 * burst) {
        (void)stream_->setBufferSizeInFrames(3 * burst);
    }
    const oboe::Result startRes = stream_->requestStart();
    if (startRes != oboe::Result::OK) {
        stream_->close();
        stream_.reset();
        return Result::failure(std::string("Oboe requestStart failed: ") + oboe::convertToText(startRes));
    }

    const auto negotiatedRate = static_cast<std::uint32_t>(stream_->getSampleRate());
    activeSampleRate_.store(negotiatedRate, std::memory_order_release);
    if (auto* engine = engine_.load(); engine && negotiatedRate >= 8000) {
        engine->setOutputSampleRate(negotiatedRate);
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
        if (modeMatches && stream_->getChannelCount() == config.channels &&
            stream_->getSampleRate() == static_cast<int32_t>(config.sampleRate) && (st == oboe::StreamState::Started || st == oboe::StreamState::Starting)) {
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
        return "Oboe";
    }
    const bool exclusive = (stream_->getSharingMode() == oboe::SharingMode::Exclusive);
    return exclusive ? "Oboe Excl" : "Oboe AAudio";
}

std::array<int32_t, 7> OboeAudioOutput::metrics() const {
    // Read from the control thread, never allocate or query the OS on the audio callback.
    std::lock_guard<std::mutex> lock(streamMutex_);
    if (!stream_ || !running_.load()) return {};
    const auto xruns = stream_->getXRunCount();
    return {stream_->getSampleRate(), stream_->getBufferSizeInFrames(),
            stream_->getFramesPerBurst(), xruns ? xruns.value() : -1,
            stream_->getDeviceId(), stream_->getSharingMode() == oboe::SharingMode::Exclusive,
            stream_->getPerformanceMode() == oboe::PerformanceMode::LowLatency};
}

oboe::DataCallbackResult OboeAudioOutput::onAudioReady(
    oboe::AudioStream* audioStream,
    void* audioData,
    std::int32_t numFrames
) {
    auto* outFloat = static_cast<float*>(audioData);
    auto* engine = engine_.load();
    if (!engine || !audioStream || !outFloat || numFrames <= 0 ||
        audioStream->getChannelCount() != engine->outputChannels()) {
        if (outFloat && audioStream && numFrames > 0) {
            const std::size_t samples = static_cast<std::size_t>(numFrames) *
                                        static_cast<std::size_t>(audioStream->getChannelCount());
            std::memset(outFloat, 0, samples * sizeof(float));
        }
        return oboe::DataCallbackResult::Continue;
    }

    engine->render(outFloat, static_cast<std::size_t>(numFrames));
    if (audioStream->getChannelCount() == 2) meter_.push(outFloat, static_cast<unsigned>(numFrames));
    return oboe::DataCallbackResult::Continue;
}

void OboeAudioOutput::onErrorAfterClose(oboe::AudioStream* audioStream, oboe::Result error) {
    if (error == oboe::Result::ErrorDisconnected && running_.load(std::memory_order_acquire)) {
        std::lock_guard<std::mutex> lock(streamMutex_);
        if (stream_.get() != audioStream || !running_.load()) return;
        stream_.reset();
        running_.store(false);
        activeSampleRate_.store(0);
        if (engine_.load()) (void)openStreamLocked();
    }
}

} // namespace overdose
