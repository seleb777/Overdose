#pragma once

#include "overdose/audio_engine.hpp"

namespace overdose {

// The control thread stages one file at a time. Both engines outlive the audio
// callback, so even the last buffer of a track never joins or destroys a decoder.
class GaplessPlayer {
public:
    explicit GaplessPlayer(std::uint32_t rate) : decks_{AudioEngine(rate), AudioEngine(rate)} {}

    AudioEngine& active() noexcept { return decks_[index_.load(std::memory_order_acquire)]; }
    bool prepare(const std::filesystem::path& path);
    void discardStandby() noexcept; // serial loader only
    bool arm() noexcept;
    bool takeTransition(bool cancelNext = false) noexcept;
    void stop() noexcept;
    void pause() noexcept;
    void seekFrame(std::size_t frame) noexcept;
    void setPlaybackSpeed(float speed) noexcept;
    void setPreservePitch(bool preserve) noexcept;
    void configureEq(bool enabled, float preamp, Equalizer::Gains gains) noexcept;
    std::size_t render(float* pcm, std::size_t frames, unsigned channels) noexcept;

private:
    AudioEngine& standby() noexcept { return decks_[1 - index_.load(std::memory_order_relaxed)]; }
    AudioEngine decks_[2];
    std::atomic<unsigned> index_{0};
    std::mutex gate_;
    bool armed_ = false;
    bool prepared_ = false;
    std::atomic<bool> changed_{false};
};

} // namespace overdose
