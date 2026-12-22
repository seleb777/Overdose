#include "overdose/audio_engine.hpp"

#include <algorithm>
#include <array>
#include <cmath>
#include <cstring>

namespace overdose {
namespace {

inline float softLimit(float x) noexcept {
    constexpr float kThreshold = 0.95f;
    const float absX = std::fabs(x);
    if (absX <= kThreshold) {
        return x;
    }
    const float sign = (x < 0.0f) ? -1.0f : 1.0f;
    const float excess = absX - kThreshold;
    return sign * (kThreshold + 0.05f * std::tanh(excess / 0.05f));
}

inline float hannWindow(double phase01) noexcept {
    constexpr double kTwoPi = 6.28318530717958647692;
    return static_cast<float>(0.5 * (1.0 - std::cos(kTwoPi * std::clamp(phase01, 0.0, 1.0))));
}

} // namespace

AudioEngine::AudioEngine(std::uint32_t outputSampleRate)
    : outputSampleRate_(outputSampleRate),
#ifdef OVERDOSE_WITH_SOXR
      resampler_(ResamplerQuality::SoxVeryHigh)
#else
      resampler_(ResamplerQuality::HighCubic)
#endif
{}

void AudioEngine::setOutputSampleRate(std::uint32_t sampleRate) noexcept {
    if (sampleRate >= 8000 && sampleRate <= 384000) {
        outputSampleRate_.store(sampleRate, std::memory_order_release);
    }
}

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
    const std::uint32_t targetRate = outputSampleRate_.load(std::memory_order_acquire);
    AudioBuffer resampled;
    Result res = resampler_.process(buffer, targetRate, resampled);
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
    cursorFrameFrac_ = 0.0;
    hasPendingSeek_.store(false, std::memory_order_release);
    grainsInitialized_ = false;
    fadeGain_ = 0.0f;
    needsFadeIn_.store(true, std::memory_order_release);
    state_.store(PlaybackState::Stopped, std::memory_order_release);
    return Result::success();
}

Result AudioEngine::loadStemPack(StemPack pack) {
    if (!pack.ready || pack.frameCount() == 0) {
        return Result::failure("Cannot load empty or unready StemPack");
    }

    const std::uint32_t targetRate = outputSampleRate_.load(std::memory_order_acquire);
    StemPack resampledPack;
    resampledPack.ready = true;
    std::uint32_t nativeRate = pack.format.sampleRate;
    for (std::size_t i = 0; i < kStemCount; ++i) {
        if (pack.stems[i].empty()) {
            continue;
        }
        nativeRate = pack.stems[i].format.sampleRate;
        Result res = resampler_.process(pack.stems[i], targetRate, resampledPack.stems[i]);
        if (!res.ok) {
            return res;
        }
        resampledPack.format = resampledPack.stems[i].format;
    }

    std::lock_guard<std::mutex> lock(dataMutex_);
    if (sourceSampleRate_.load(std::memory_order_acquire) == 0) {
        sourceSampleRate_.store(nativeRate, std::memory_order_release);
    }
    outputChannels_ = resampledPack.format.channels;
    stemPack_ = std::move(resampledPack);
    stemModeActive_.store(true, std::memory_order_release);
    grainsInitialized_ = false;
    needsFadeIn_.store(true, std::memory_order_release);
    return Result::success();
}

Result AudioEngine::separateLoadedTrack(
    StemQualityTier quality,
    const std::filesystem::path& cacheDir,
    const std::string& trackCacheKey,
    const ProgressCallback& onProgress
) {
    AudioBuffer snapshot;
    {
        std::lock_guard<std::mutex> lock(dataMutex_);
        if (trackBuffer_.empty()) {
            return Result::failure("No track loaded to separate");
        }
        snapshot = trackBuffer_;
    }

    StemSeparationConfig cfg;
    cfg.quality = quality;
    cfg.cacheDir = cacheDir;
    StemSeparator separator(cfg);

    StemPack pack;
    if (!cacheDir.empty() && !trackCacheKey.empty()) {
        if (separator.loadFromCache(trackCacheKey, pack).ok) {
            if (onProgress) onProgress(1.0f, "Загружено из кэша");
            return loadStemPack(std::move(pack));
        }
    }

    const Result sepRes = separator.separate(snapshot, pack, onProgress);
    if (!sepRes.ok) {
        return sepRes;
    }

    if (!cacheDir.empty() && !trackCacheKey.empty()) {
        (void)separator.saveToCache(trackCacheKey, pack);
    }

    return loadStemPack(std::move(pack));
}

void AudioEngine::play() noexcept {
    needsFadeIn_.store(true, std::memory_order_release);
    state_.store(PlaybackState::Playing, std::memory_order_release);
}

void AudioEngine::pause() noexcept {
    if (state_.load(std::memory_order_acquire) == PlaybackState::Playing) {
        state_.store(PlaybackState::Paused, std::memory_order_release);
        needsFadeIn_.store(true, std::memory_order_release);
    }
}

void AudioEngine::stop() noexcept {
    state_.store(PlaybackState::Stopped, std::memory_order_release);
    cursorFrame_.store(0, std::memory_order_release);
    pendingSeekFrame_.store(0, std::memory_order_release);
    hasPendingSeek_.store(true, std::memory_order_release);
    needsFadeIn_.store(true, std::memory_order_release);
}

void AudioEngine::seekFrame(std::size_t frameIndex) noexcept {
    const std::size_t limit = totalFrames();
    const std::size_t clamped = std::min(frameIndex, limit);
    pendingSeekFrame_.store(clamped, std::memory_order_release);
    hasPendingSeek_.store(true, std::memory_order_release);
    cursorFrame_.store(clamped, std::memory_order_release);
    needsFadeIn_.store(true, std::memory_order_release);
}

void AudioEngine::setPlaybackSpeed(float speed) noexcept {
    playbackSpeed_.store(std::clamp(speed, 0.5f, 2.0f), std::memory_order_release);
}

void AudioEngine::setPreservePitch(bool preserve) noexcept {
    preservePitch_.store(preserve, std::memory_order_release);
}

void AudioEngine::setStemModeActive(bool enabled) noexcept {
    std::lock_guard<std::mutex> lock(dataMutex_);
    if (enabled && !stemPack_.ready) {
        stemModeActive_.store(false, std::memory_order_release);
        return;
    }
    stemModeActive_.store(enabled, std::memory_order_release);
    needsFadeIn_.store(true, std::memory_order_release);
}

std::size_t AudioEngine::totalFrames() const noexcept {
    std::lock_guard<std::mutex> lock(dataMutex_);
    if (stemModeActive_.load(std::memory_order_acquire) && stemPack_.ready) {
        return stemPack_.frameCount();
    }
    return trackBuffer_.frameCount();
}

void AudioEngine::sampleFrameLocked(
    bool useStems,
    double framePos,
    std::size_t maxFrames,
    float* outFrame
) const noexcept {
    const std::uint16_t channels = outputChannels_;
    if (maxFrames == 0 || framePos < 0.0 || framePos >= static_cast<double>(maxFrames)) {
        for (std::uint16_t ch = 0; ch < channels; ++ch) {
            outFrame[ch] = 0.0f;
        }
        return;
    }

    const auto i0 = static_cast<std::size_t>(framePos);
    const std::size_t i1 = std::min(i0 + 1u, maxFrames - 1u);
    const float frac = static_cast<float>(framePos - static_cast<double>(i0));

    if (useStems) {
        std::array<float, kStemCount> gains{};
        for (std::size_t s = 0; s < kStemCount; ++s) {
            gains[s] = stemPack_.stems[s].empty() ? 0.0f : stemMixer_.effectiveGain(static_cast<StemId>(s));
        }

        for (std::uint16_t ch = 0; ch < channels; ++ch) {
            float sum = 0.0f;
            for (std::size_t s = 0; s < kStemCount; ++s) {
                if (gains[s] <= 0.0f) continue;
                const auto& buf = stemPack_.stems[s];
                if (i1 >= buf.frameCount()) continue;
                const float s0 = buf.samples[i0 * channels + ch];
                const float s1 = buf.samples[i1 * channels + ch];
                sum += (s0 + (s1 - s0) * frac) * gains[s];
            }
            outFrame[ch] = softLimit(sum);
        }
    } else {
        for (std::uint16_t ch = 0; ch < channels; ++ch) {
            const float s0 = trackBuffer_.samples[i0 * channels + ch];
            const float s1 = trackBuffer_.samples[i1 * channels + ch];
            outFrame[ch] = s0 + (s1 - s0) * frac;
        }
    }
}

std::size_t AudioEngine::render(float* outInterleaved, std::size_t requestedFrames) noexcept {
    if (outInterleaved == nullptr || requestedFrames == 0) {
        return 0;
    }

    // Never block real-time AAudio/WASAPI thread if UI thread is loading a track!
    std::unique_lock<std::mutex> lock(dataMutex_, std::try_to_lock);
    const std::uint16_t channels = outputChannels_;
    const std::size_t totalOutSamples = requestedFrames * channels;

    if (!lock.owns_lock() || state_.load(std::memory_order_acquire) != PlaybackState::Playing) {
        std::memset(outInterleaved, 0, totalOutSamples * sizeof(float));
        fadeGain_ = 0.0f;
        return 0;
    }

    const bool useStems = stemModeActive_.load(std::memory_order_acquire) && stemPack_.ready;
    const std::size_t maxFrames = useStems ? stemPack_.frameCount() : trackBuffer_.frameCount();
    if (maxFrames == 0) {
        std::memset(outInterleaved, 0, totalOutSamples * sizeof(float));
        return 0;
    }

    // Apply pending seek cleanly with a de-click fade-in ramp (eliminates seek crackles!)
    if (hasPendingSeek_.exchange(false, std::memory_order_acq_rel)) {
        cursorFrameFrac_ = static_cast<double>(std::min(pendingSeekFrame_.load(std::memory_order_acquire), maxFrames));
        grainsInitialized_ = false;
        fadeGain_ = 0.0f;
    }
    if (needsFadeIn_.exchange(false, std::memory_order_acq_rel)) {
        fadeGain_ = 0.0f;
    }

    const float speed = playbackSpeed_.load(std::memory_order_acquire);
    const bool keepPitch = preservePitch_.load(std::memory_order_acquire);
    const bool unitySpeed = std::fabs(speed - 1.0f) < 0.002f;

    // 6 ms de-click fade-in (~288 frames at 48 kHz)
    const float sr = static_cast<float>(outputSampleRate_.load(std::memory_order_acquire));
    const float fadeStep = 1.0f / std::max(1.0f, 0.006f * sr);

    std::size_t renderedFrames = 0;

    if (unitySpeed) {
        // Fast exact-sample path (1.0x normal speed)
        const std::size_t cursor = static_cast<std::size_t>(cursorFrameFrac_);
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
            stemMixer_.mixInterleaved(ptrs, framesToRender, channels, outInterleaved);
        } else {
            const float* src = trackBuffer_.samples.data() + cursor * channels;
            std::memcpy(outInterleaved, src, framesToRender * channels * sizeof(float));
        }

        // Apply smooth de-click ramp if fading in
        if (fadeGain_ < 1.0f) {
            for (std::size_t f = 0; f < framesToRender; ++f) {
                fadeGain_ = std::min(1.0f, fadeGain_ + fadeStep);
                const std::size_t base = f * channels;
                for (std::uint16_t ch = 0; ch < channels; ++ch) {
                    outInterleaved[base + ch] *= fadeGain_;
                }
                if (fadeGain_ >= 1.0f) {
                    break;
                }
            }
        }

        cursorFrameFrac_ = static_cast<double>(cursor + framesToRender);
        renderedFrames = framesToRender;
    } else if (!keepPitch) {
        // Smooth varispeed mode (Slowed+Reverb / Nightcore style)
        float frameSample[8]{};
        for (std::size_t f = 0; f < requestedFrames; ++f) {
            if (cursorFrameFrac_ >= static_cast<double>(maxFrames)) {
                state_.store(PlaybackState::Stopped, std::memory_order_release);
                break;
            }
            sampleFrameLocked(useStems, cursorFrameFrac_, maxFrames, frameSample);
            fadeGain_ = std::min(1.0f, fadeGain_ + fadeStep);
            const std::size_t base = f * channels;
            for (std::uint16_t ch = 0; ch < channels; ++ch) {
                outInterleaved[base + ch] = frameSample[ch] * fadeGain_;
            }
            cursorFrameFrac_ += static_cast<double>(speed);
            ++renderedFrames;
        }
    } else {
        // Real-time dual-grain Hann Overlap-Add (OLA) pitch-preserving time-stretcher (45 ms grains)
        const double grainSize = std::max(512.0, 0.045 * static_cast<double>(sr));
        const double halfGrain = grainSize * 0.5;

        if (!grainsInitialized_) {
            grainPhase_ = 0.0;
            grainAStart_ = cursorFrameFrac_;
            grainBStart_ = cursorFrameFrac_;
            grainsInitialized_ = true;
        }

        float sampleA[8]{};
        float sampleB[8]{};

        for (std::size_t f = 0; f < requestedFrames; ++f) {
            if (cursorFrameFrac_ >= static_cast<double>(maxFrames)) {
                state_.store(PlaybackState::Stopped, std::memory_order_release);
                break;
            }

            const double phaseA = grainPhase_;
            const double phaseB = std::fmod(grainPhase_ + halfGrain, grainSize);

            // Reset grain origin cleanly whenever its Hann window hits 0
            if (phaseA < 1.0) {
                grainAStart_ = cursorFrameFrac_;
            }
            if (phaseB < 1.0) {
                grainBStart_ = cursorFrameFrac_;
            }

            const double posA = grainAStart_ + phaseA;
            const double posB = grainBStart_ + phaseB;

            const float wA = hannWindow(phaseA / grainSize);
            const float wB = hannWindow(phaseB / grainSize);

            sampleFrameLocked(useStems, posA, maxFrames, sampleA);
            sampleFrameLocked(useStems, posB, maxFrames, sampleB);

            fadeGain_ = std::min(1.0f, fadeGain_ + fadeStep);
            const std::size_t base = f * channels;
            for (std::uint16_t ch = 0; ch < channels; ++ch) {
                outInterleaved[base + ch] = (sampleA[ch] * wA + sampleB[ch] * wB) * fadeGain_;
            }

            grainPhase_ += 1.0;
            if (grainPhase_ >= grainSize) {
                grainPhase_ -= grainSize;
            }
            cursorFrameFrac_ += static_cast<double>(speed);
            ++renderedFrames;
        }
    }

    if (renderedFrames < requestedFrames) {
        const std::size_t remainingSamples = (requestedFrames - renderedFrames) * channels;
        std::memset(outInterleaved + renderedFrames * channels, 0, remainingSamples * sizeof(float));
    }

    cursorFrame_.store(static_cast<std::size_t>(std::min(cursorFrameFrac_, static_cast<double>(maxFrames))),
                       std::memory_order_release);
    return renderedFrames;
}

} // namespace overdose
