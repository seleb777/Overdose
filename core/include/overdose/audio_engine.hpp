#pragma once

#include "overdose/audio_decoder.hpp"
#include "overdose/resampler.hpp"
#include "overdose/stem_mixer.hpp"
#include "overdose/stem_separator.hpp"
#include "overdose/types.hpp"

#include <atomic>
#include <cstddef>
#include <filesystem>
#include <mutex>

namespace overdose {

class AudioEngine {
public:
    explicit AudioEngine(std::uint32_t outputSampleRate = 48000);

    void setOutputSampleRate(std::uint32_t sampleRate) noexcept;

    Result loadTrack(const std::filesystem::path& filePath);
    Result loadBuffer(AudioBuffer buffer);
    Result loadStemPack(StemPack pack);

    /// Separates the currently loaded track into 4 stems using the selected quality tier
    /// and switches cleanly into live stem-mixer mode without interrupting audio position.
    Result separateLoadedTrack(
        StemQualityTier quality,
        const std::filesystem::path& cacheDir = {},
        const std::string& trackCacheKey = {},
        const ProgressCallback& onProgress = nullptr
    );

    void play() noexcept;
    void pause() noexcept;
    void stop() noexcept;
    void seekFrame(std::size_t frameIndex) noexcept;

    void setPlaybackSpeed(float speed) noexcept;
    [[nodiscard]] float playbackSpeed() const noexcept { return playbackSpeed_.load(std::memory_order_acquire); }

    void setPreservePitch(bool preserve) noexcept;
    [[nodiscard]] bool preservePitch() const noexcept { return preservePitch_.load(std::memory_order_acquire); }

    [[nodiscard]] PlaybackState state() const noexcept { return state_.load(std::memory_order_acquire); }
    [[nodiscard]] bool isStemModeActive() const noexcept { return stemModeActive_.load(std::memory_order_acquire); }
    void setStemModeActive(bool enabled) noexcept;

    [[nodiscard]] std::uint32_t sourceSampleRate() const noexcept { return sourceSampleRate_.load(std::memory_order_acquire); }
    [[nodiscard]] std::uint32_t outputSampleRate() const noexcept { return outputSampleRate_.load(std::memory_order_acquire); }
    [[nodiscard]] std::uint16_t outputChannels() const noexcept { return outputChannels_; }
    [[nodiscard]] std::size_t cursorFrame() const noexcept { return cursorFrame_.load(std::memory_order_acquire); }
    [[nodiscard]] std::size_t totalFrames() const noexcept;

    [[nodiscard]] Resampler& resampler() noexcept { return resampler_; }
    [[nodiscard]] const Resampler& resampler() const noexcept { return resampler_; }

    [[nodiscard]] StemMixer& stemMixer() noexcept { return stemMixer_; }
    [[nodiscard]] const StemMixer& stemMixer() const noexcept { return stemMixer_; }

    /// Real-time safe audio callback render (uses try_lock + micro de-click ramp + speed/pitch-lock).
    std::size_t render(float* outInterleaved, std::size_t requestedFrames) noexcept;

private:
    void sampleFrameLocked(bool useStems, double framePos, std::size_t maxFrames, float* outFrame) const noexcept;

    std::atomic<std::uint32_t> outputSampleRate_;
    std::uint16_t outputChannels_ = 2;
    std::atomic<std::uint32_t> sourceSampleRate_{0};

    mutable std::mutex dataMutex_;
    AudioBuffer trackBuffer_;
    StemPack stemPack_;

    Resampler resampler_;
    StemMixer stemMixer_;

    std::atomic<PlaybackState> state_{PlaybackState::Stopped};
    std::atomic<bool> stemModeActive_{false};
    std::atomic<std::size_t> cursorFrame_{0};
    double cursorFrameFrac_ = 0.0;

    // Speed & OLA pitch-preserving time-stretch state
    std::atomic<float> playbackSpeed_{1.0f};
    std::atomic<bool> preservePitch_{true};
    double grainPhase_ = 0.0;
    double grainAStart_ = 0.0;
    double grainBStart_ = 0.0;
    bool grainsInitialized_ = false;

    // De-click envelope & pending smooth seek
    std::atomic<bool> hasPendingSeek_{false};
    std::atomic<std::size_t> pendingSeekFrame_{0};
    std::atomic<bool> needsFadeIn_{true};
    float fadeGain_ = 0.0f;
};

} // namespace overdose
