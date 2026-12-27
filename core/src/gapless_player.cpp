#include "overdose/gapless_player.hpp"

#include <algorithm>

namespace overdose {

bool GaplessPlayer::prepare(const std::filesystem::path& path) {
    {
        std::lock_guard lock(gate_);
        if (armed_ || changed_) return false;
        prepared_ = false;
    }
    // Only the serial loader can call prepare/arm. Nothing is published during I/O.
    auto& next = standby();
    next.setOutputSampleRate(active().outputSampleRate());
    if (!next.loadTrack(path).ok || !next.ringAvailableReadFrames()) return false;
    next.play(); // wake and prefill on the loader, never from the audio thread
    std::lock_guard lock(gate_);
    prepared_ = true;
    return true;
}

void GaplessPlayer::discardStandby() noexcept {
    {
        std::lock_guard lock(gate_);
        if (armed_ || changed_) return;
        prepared_ = false;
    }
    auto& idle = standby();
    idle.stopStreamThread();
    std::lock_guard lock(idle.dataMutex_);
    idle.state_ = PlaybackState::Stopped;
    idle.trackBuffer_ = {};
    idle.stemPack_ = {};
}

bool GaplessPlayer::arm() noexcept {
    std::lock_guard lock(gate_);
    if (!prepared_ || armed_ || changed_ || active().state() != PlaybackState::Playing ||
        standby().state() != PlaybackState::Playing || standby().streamFailed() ||
        active().outputSampleRate() != standby().outputSampleRate() ||
        active().outputChannels() != standby().outputChannels()) return false;
    prepared_ = false;
    armed_ = true;
    return true;
}

bool GaplessPlayer::takeTransition(bool cancelNext) noexcept {
    // A routine position poll must never contend with the output callback.
    if (!cancelNext && active().state() == PlaybackState::Playing && !changed_) return false;
    std::lock_guard lock(gate_);
    if (cancelNext) armed_ = prepared_ = false;
    return changed_.exchange(false);
}

void GaplessPlayer::stop() noexcept {
    std::lock_guard lock(gate_);
    armed_ = prepared_ = false;
    active().stop();
}

void GaplessPlayer::pause() noexcept {
    std::lock_guard lock(gate_);
    active().pause();
}

void GaplessPlayer::seekFrame(std::size_t frame) noexcept {
    std::lock_guard lock(gate_);
    active().seekFrame(frame);
}

void GaplessPlayer::setPlaybackSpeed(float speed) noexcept {
    std::lock_guard lock(gate_);
    active().setPlaybackSpeed(speed);
}

void GaplessPlayer::setPreservePitch(bool preserve) noexcept {
    std::lock_guard lock(gate_);
    active().setPreservePitch(preserve);
}

void GaplessPlayer::configureEq(bool enabled, float preamp, Equalizer::Gains gains) noexcept {
    const auto settings = Equalizer::design(active().outputSampleRate(), enabled, preamp, gains);
    std::lock_guard lock(gate_);
    active().equalizer_.set(settings);
}

std::size_t GaplessPlayer::render(float* pcm, std::size_t frames, unsigned channels) noexcept {
    if (!pcm || !channels || !frames) return 0;
    std::unique_lock lock(gate_, std::try_to_lock);
    if (!lock.owns_lock()) {
        std::fill_n(pcm, frames * channels, 0.f);
        return 0;
    }
    auto& old = active();
    const auto n = old.render(pcm, frames, channels);
    if (!armed_ || n == frames || old.state() != PlaybackState::Stopped ||
        old.streamFailed() || channels != old.outputChannels()) return n;

    auto& next = standby();
    if (next.streamFailed()) return n;
    // Keep the filter delay lines, tempo and gain continuous. A normal play()
    // would reset the EQ and add a new six-millisecond fade at each boundary.
    next.equalizer_ = old.equalizer_;
    next.setPlaybackSpeed(old.playbackSpeed());
    next.setPreservePitch(old.preservePitch());
    next.needsFadeIn_ = false;
    next.fadeGain_ = old.fadeGain_;
    const auto rest = next.render(pcm + n * channels, frames - n, channels);
    index_.store(1 - index_.load(std::memory_order_relaxed), std::memory_order_release);
    armed_ = false;
    changed_ = true;
    return n + rest;
}

} // namespace overdose
