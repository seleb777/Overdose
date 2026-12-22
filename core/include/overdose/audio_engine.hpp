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

    Result loadTrack(const std::filesystem::path& filePath);
    Result loadBuffer(AudioBuffer buffer);
    Result loadStemPack(StemPack pack);

    void play() noexcept;
    void pause() noexcept;
    void stop() noexcept;
    void seekFrame(std::size_t frameIndex) noexcept;

    [[nodiscard]] PlaybackState state() const noexcept { return state_.load(std::memory_order_acquire); }
    [[nodiscard]] bool isStemModeActive() const noexcept { return stemModeActive_.load(std::memory_order_acquire); }
    void setStemModeActive(bool enabled) noexcept;

    [[nodiscard]] std::uint32_t sourceSampleRate() const noexcept { return sourceSampleRate_.load(std::memory_order_acquire); }
    [[nodiscard]] std::uint32_t outputSampleRate() const noexcept { return outputSampleRate_; }
    [[nodiscard]] std::uint16_t outputChannels() const noexcept { return outputChannels_; }
    [[nodiscard]] std::size_t cursorFrame() const noexcept { return cursorFrame_.load(std::memory_order_acquire); }
    [[nodiscard]] std::size_t totalFrames() const noexcept;

    [[nodiscard]] Resampler& resampler() noexcept { return resampler_; }
    [[nodiscard]] const Resampler& resampler() const noexcept { return resampler_; }

    [[nodiscard]] StemMixer& stemMixer() noexcept { return stemMixer_; }
    [[nodiscard]] const StemMixer& stemMixer() const noexcept { return stemMixer_; }

    /// Renders up to requestedFrames into outInterleaved (float32). Returns actual frames rendered.
    std::size_t render(float* outInterleaved, std::size_t requestedFrames) noexcept;

private:
    std::uint32_t outputSampleRate_;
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
};

} // namespace overdose
