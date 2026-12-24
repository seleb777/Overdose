#pragma once

#include "overdose/audio_engine.hpp"
#include "overdose/audio_output.hpp"
#include "overdose/spectrum.hpp"

#include <oboe/Oboe.h>

#include <array>
#include <atomic>
#include <memory>
#include <mutex>

namespace overdose {

/// Android real-time audio output powered by Google Oboe (AAudio float32, LowLatency / Exclusive).
class OboeAudioOutput final : public IAudioOutput,
                              public oboe::AudioStreamDataCallback,
                              public oboe::AudioStreamErrorCallback {
public:
    OboeAudioOutput() = default;
    ~OboeAudioOutput() override;

    Result start(AudioEngine& engine, const AudioOutputConfig& config) override;
    /// Ensures the Oboe stream is open AND actively started; reopens cleanly if ColorOS suspended/disconnected it.
    Result ensureStarted(AudioEngine& engine, const AudioOutputConfig& config);
    void stop() noexcept override;
    [[nodiscard]] bool isRunning() const noexcept override;
    [[nodiscard]] std::uint32_t activeSampleRate() const noexcept override;
    [[nodiscard]] std::string activeDeviceName() const override;

    std::array<int32_t, 7> metrics() const;
    Spectrum::Levels spectrum() noexcept { return meter_.read(activeSampleRate()); }

    oboe::DataCallbackResult onAudioReady(
        oboe::AudioStream* audioStream,
        void* audioData,
        std::int32_t numFrames
    ) override;

    void onErrorAfterClose(oboe::AudioStream* audioStream, oboe::Result error) override;

private:
    Result openStreamLocked();

    mutable std::mutex streamMutex_;
    std::shared_ptr<oboe::AudioStream> stream_;
    std::atomic<AudioEngine*> engine_{nullptr};
    AudioOutputConfig lastConfig_{};
    std::atomic<bool> running_{false};
    std::atomic<std::uint32_t> activeSampleRate_{0};
    Spectrum meter_;
};

} // namespace overdose
