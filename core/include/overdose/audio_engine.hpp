#pragma once

#include "overdose/audio_decoder.hpp"
#include "overdose/equalizer.hpp"
#include "overdose/resampler.hpp"
#include "overdose/stem_mixer.hpp"
#include "overdose/stem_separator.hpp"
#include "overdose/types.hpp"

#include <array>
#include <atomic>
#include <cstddef>
#include <filesystem>
#include <mutex>
#include <thread>
#include <condition_variable>
#include <vector>

namespace overdose {

class AudioEngine {
public:
    explicit AudioEngine(std::uint32_t outputSampleRate = 48000);
    ~AudioEngine();

    AudioEngine(const AudioEngine&) = delete;
    AudioEngine& operator=(const AudioEngine&) = delete;

    void setOutputSampleRate(std::uint32_t sampleRate) noexcept;

    /// Instant streaming load using background ma_decoder + streaming libsoxr + lock-free SPSC ring buffer.
    Result loadTrack(const std::filesystem::path& filePath, bool followSourceRate = false);
    Result loadBuffer(AudioBuffer buffer);
    Result loadStemPack(StemPack pack);

    /// Fast DSP fallback stem separator (works on both buffered and streamed tracks).
    Result separateLoadedTrack(
        StemQualityTier quality,
        const std::filesystem::path& cacheDir = {},
        const std::string& trackCacheKey = {},
        const ProgressCallback& onProgress = nullptr
    );

    // --- Native C++ staging helpers for Meta HTDemucs v4 ONNX Runtime ---
    /// Decodes & resamples file to 44.1 kHz stereo in native memory and allocates 4 stem accumulators.
    Result prepareAiMix44100(const std::filesystem::path& path, std::size_t& outTotalFrames);
    /// Writes planar [2, chunkFrames] (L then R, zero-padded at tail) for ONNX "mix" tensor.
    bool readAiChunkPlanar(std::size_t startFrame, std::size_t chunkFrames, float* outPlanar) const noexcept;
    /// Accumulates ONNX output [4, 2, chunkFrames] (0=Drums,1=Bass,2=Other,3=Vocals) with linear overlap-add fade.
    bool accumulateAiChunkPlanar(
        std::size_t startFrame,
        std::size_t chunkFrames,
        std::size_t overlapFrames,
        const float* stemsPlanar
    ) noexcept;
    /// Normalizes accumulators, caches 4 WAVs, resamples to outputSampleRate_, enables live stem mode, and frees AI buffers.
    Result finalizeAiStems(const std::filesystem::path& cacheDir, const std::string& trackKey);
    /// Loads cached HTDemucs stems from cacheDir/<trackKey>_htdemucs/ instantaneously.
    Result loadCachedAiStems(const std::filesystem::path& cacheDir, const std::string& trackKey);
    void releaseAiStagingBuffers() noexcept;

    void play() noexcept;
    void pause() noexcept;
    void stop() noexcept;
    void seekFrame(std::size_t frameIndex) noexcept;

    void configureEq(bool enabled, float preamp, Equalizer::Gains gains) noexcept;
    float peak() const noexcept { return peak_.load(std::memory_order_relaxed); }
    bool streamFailed() const noexcept { return streamFailed_.load(); }
    void setPlaybackSpeed(float speed) noexcept;
    [[nodiscard]] float playbackSpeed() const noexcept { return playbackSpeed_.load(std::memory_order_acquire); }

    void setPreservePitch(bool preserve) noexcept;
    [[nodiscard]] bool preservePitch() const noexcept { return preservePitch_.load(std::memory_order_acquire); }

    [[nodiscard]] PlaybackState state() const noexcept { return state_.load(std::memory_order_acquire); }
    [[nodiscard]] bool isStemModeActive() const noexcept { return stemModeActive_.load(std::memory_order_acquire); }
    void setStemModeActive(bool enabled) noexcept;
    [[nodiscard]] bool isStreamingMode() const noexcept { return streamingActive_.load(std::memory_order_acquire); }

    [[nodiscard]] std::uint32_t sourceSampleRate() const noexcept { return sourceSampleRate_.load(std::memory_order_acquire); }
    [[nodiscard]] std::uint32_t outputSampleRate() const noexcept { return outputSampleRate_.load(std::memory_order_acquire); }
    [[nodiscard]] std::uint16_t outputChannels() const noexcept { return outputChannels_; }
    [[nodiscard]] std::size_t cursorFrame() const noexcept { return cursorFrame_.load(std::memory_order_acquire); }
    [[nodiscard]] std::size_t totalFrames() const noexcept;

    [[nodiscard]] Resampler& resampler() noexcept { return resampler_; }
    [[nodiscard]] const Resampler& resampler() const noexcept { return resampler_; }

    [[nodiscard]] StemMixer& stemMixer() noexcept { return stemMixer_; }
    [[nodiscard]] const StemMixer& stemMixer() const noexcept { return stemMixer_; }

    /// Real-time safe audio callback render (try_lock / lock-free ring buffer + 6 ms de-click + speed/pitch-lock).
    /// Device callbacks pass their actual channel count so a source change cannot overrun the output.
    std::size_t render(float* outInterleaved, std::size_t requestedFrames, unsigned deviceChannels = 0) noexcept;

private:
    friend class GaplessPlayer;
    void stopStreamThread() noexcept;
    void streamThreadMain(std::filesystem::path path, std::uint32_t targetRate, std::uint16_t channels);
    void ringClear() noexcept;
    std::size_t ringAvailableReadFrames() const noexcept;
    std::size_t ringAvailableWriteFrames() const noexcept;
    std::size_t ringWriteFrames(const float* src, std::size_t frames) noexcept;
    std::size_t ringReadFrames(float* dst, std::size_t frames) noexcept;
    void fillStreamWorkWindow(std::size_t neededFrames) noexcept;

    double alignedGrainStart(bool stream, bool stems, double cursor, double reference, double halfGrain) const noexcept;
    void sampleFrameLocked(bool useStems, double framePos, std::size_t maxFrames, float* outFrame) const noexcept;
    void sampleWorkWindow(double localPos, float* outFrame) const noexcept;

    static constexpr std::size_t kRingCapacityFrames = 131072; // ~2.73s @ 48 kHz (1 MB stereo float32)
    static constexpr std::size_t kWorkWindowFrames = 65536;    // Working window for variable-speed OLA in streaming mode

    std::atomic<std::uint32_t> outputSampleRate_;
    std::atomic<std::uint16_t> outputChannels_{2};
    std::atomic<std::uint32_t> sourceSampleRate_{0};

    mutable std::mutex dataMutex_;
    std::filesystem::path loadedTrackPath_;
    AudioBuffer trackBuffer_;
    StemPack stemPack_;

    // Background streaming decoder state
    std::thread streamThread_;
    std::condition_variable feederWake_;
    std::mutex feederMutex_;
    void wakeFeeder() noexcept;
    std::atomic<bool> streamStopFlag_{false};
    std::atomic<bool> streamingActive_{false};
    std::atomic<bool> streamEof_{false};
    std::atomic<std::size_t> streamTotalFrames_{0};
    std::atomic<bool> streamSeekRequested_{false};
    std::atomic<std::size_t> streamSeekTargetFrame_{0};

    // Lock-free SPSC ring buffer (audio callback reads, streamThread writes)
    std::vector<float> ringBuffer_;
    std::uint16_t ringChannels_ = 2;
    std::atomic<std::size_t> ringReadFrame_{0};
    std::atomic<std::size_t> ringWriteFrame_{0};

    // Variable-speed working window (used only on audio thread during streaming != 1.0x)
    std::vector<float> workWindow_;
    std::size_t workValidFrames_ = 0;
    double workCursor_ = 0.0;

    // Native staging buffers for Meta HTDemucs v4 ONNX inference (44.1 kHz stereo)
    mutable std::mutex aiMutex_;
    std::size_t aiTotalFrames_ = 0;
    std::vector<float> aiMix44100_; // Interleaved stereo @ 44.1 kHz
    std::array<std::vector<float>, kStemCount> aiAccum_;
    std::vector<float> aiWeights_;

    Resampler resampler_;
    StemMixer stemMixer_;
    Equalizer equalizer_;
    std::atomic<float> peak_{0};
    std::atomic<bool> streamFailed_{false};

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
