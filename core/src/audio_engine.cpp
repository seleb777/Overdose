#include "overdose/audio_engine.hpp"

#include "miniaudio.h"
#ifdef OVERDOSE_WITH_SOXR
#include <soxr.h>
#else
#include "interpolation.hpp"
#endif

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstring>
#include <memory>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#endif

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

ma_result openMiniaudioDecoder(const std::filesystem::path& path, ma_decoder& decoder) {
    ma_decoder_config cfg = ma_decoder_config_init(ma_format_f32, 2, 0);
#ifdef _WIN32
    return ma_decoder_init_file_w(path.c_str(), &cfg, &decoder);
#else
    return ma_decoder_init_file(path.c_str(), &cfg, &decoder);
#endif
}

std::filesystem::path aiCacheDirFor(const std::filesystem::path& cacheDir, const std::string& trackKey) {
    return cacheDir / (trackKey + "_htdemucs");
}

} // namespace

AudioEngine::AudioEngine(std::uint32_t outputSampleRate)
    : outputSampleRate_(outputSampleRate >= 8000 && outputSampleRate <= 384000 ? outputSampleRate : 48000),
      ringBuffer_(kRingCapacityFrames * 2, 0.0f),
      workWindow_(kWorkWindowFrames * 2, 0.0f),
#ifdef OVERDOSE_WITH_SOXR
      resampler_(ResamplerQuality::SoxVeryHigh)
#else
      resampler_(ResamplerQuality::HighCubic)
#endif
{}

AudioEngine::~AudioEngine() {
    stopStreamThread();
    releaseAiStagingBuffers();
}

void AudioEngine::setOutputSampleRate(std::uint32_t sampleRate) noexcept {
    if (sampleRate >= 8000 && sampleRate <= 384000) {
        outputSampleRate_.store(sampleRate, std::memory_order_release);
    }
}

void AudioEngine::ringClear() noexcept {
    ringReadFrame_.store(0, std::memory_order_release);
    ringWriteFrame_.store(0, std::memory_order_release);
}

std::size_t AudioEngine::ringAvailableReadFrames() const noexcept {
    const std::size_t w = ringWriteFrame_.load(std::memory_order_acquire);
    const std::size_t r = ringReadFrame_.load(std::memory_order_acquire);
    return (w >= r) ? (w - r) : (kRingCapacityFrames - r + w);
}

std::size_t AudioEngine::ringAvailableWriteFrames() const noexcept {
    const std::size_t used = ringAvailableReadFrames();
    return (kRingCapacityFrames > 1 + used) ? (kRingCapacityFrames - 1 - used) : 0;
}

std::size_t AudioEngine::ringWriteFrames(const float* src, std::size_t frames) noexcept {
    const std::size_t avail = ringAvailableWriteFrames();
    const std::size_t toWrite = std::min(frames, avail);
    if (toWrite == 0 || ringChannels_ == 0) {
        return 0;
    }

    const std::size_t w = ringWriteFrame_.load(std::memory_order_relaxed);
    const std::size_t first = std::min(toWrite, kRingCapacityFrames - w);
    const std::size_t second = toWrite - first;

    std::memcpy(
        ringBuffer_.data() + w * ringChannels_,
        src,
        first * ringChannels_ * sizeof(float)
    );
    if (second > 0) {
        std::memcpy(
            ringBuffer_.data(),
            src + first * ringChannels_,
            second * ringChannels_ * sizeof(float)
        );
    }

    ringWriteFrame_.store((w + toWrite) % kRingCapacityFrames, std::memory_order_release);
    return toWrite;
}

std::size_t AudioEngine::ringReadFrames(float* dst, std::size_t frames) noexcept {
    const std::size_t avail = ringAvailableReadFrames();
    const std::size_t toRead = std::min(frames, avail);
    if (toRead == 0 || ringChannels_ == 0) {
        return 0;
    }

    const std::size_t r = ringReadFrame_.load(std::memory_order_acquire);
    const std::size_t first = std::min(toRead, kRingCapacityFrames - r);
    const std::size_t second = toRead - first;

    std::memcpy(
        dst,
        ringBuffer_.data() + r * ringChannels_,
        first * ringChannels_ * sizeof(float)
    );
    if (second > 0) {
        std::memcpy(
            dst + first * ringChannels_,
            ringBuffer_.data(),
            second * ringChannels_ * sizeof(float)
        );
    }

    ringReadFrame_.store((r + toRead) % kRingCapacityFrames, std::memory_order_release);
    return toRead;
}

void AudioEngine::wakeFeeder() noexcept {
    std::lock_guard lock(feederMutex_);
    feederWake_.notify_one();
}

void AudioEngine::stopStreamThread() noexcept {
    streamStopFlag_.store(true, std::memory_order_release);
    wakeFeeder();
    if (streamThread_.joinable()) {
        streamThread_.join();
    }
    streamingActive_.store(false, std::memory_order_release);
}

void AudioEngine::streamThreadMain(std::filesystem::path path, std::uint32_t targetRate, std::uint16_t channels) {
    ma_decoder decoder{};
    if (openMiniaudioDecoder(path, decoder) != MA_SUCCESS) {
        streamFailed_ = true;
        return;
    }
    std::unique_ptr<ma_decoder, decltype(&ma_decoder_uninit)> guard(&decoder, ma_decoder_uninit);
    if (decoder.outputChannels != channels || decoder.outputSampleRate < 8000 || decoder.outputSampleRate > 768000) {
        streamFailed_ = true;
        streamEof_.store(true, std::memory_order_release);
        return;
    }

    const std::uint32_t srcRate = decoder.outputSampleRate;
    const bool needResample = (srcRate != targetRate && srcRate > 0);

#ifdef OVERDOSE_WITH_SOXR
    std::unique_ptr<soxr, decltype(&soxr_delete)> resampler(nullptr, soxr_delete);
    if (needResample) {
        soxr_error_t err = nullptr;
        const soxr_io_spec_t ioSpec = soxr_io_spec(SOXR_FLOAT32_I, SOXR_FLOAT32_I);
        const soxr_quality_spec_t qSpec = soxr_quality_spec(SOXR_VHQ, 0);
        const soxr_runtime_spec_t rSpec = soxr_runtime_spec(1);
        resampler.reset(soxr_create(
            static_cast<double>(srcRate),
            static_cast<double>(targetRate),
            static_cast<unsigned>(channels),
            &err,
            &ioSpec,
            &qSpec,
            &rSpec
        ));
        if (err || !resampler) {
            streamFailed_ = true;
            return;
        }
    }
#endif

    constexpr std::size_t kInChunkFrames = 2048;
    std::vector<float> inChunk(kInChunkFrames * channels);
    const std::size_t outChunkCapacity = needResample
        ? static_cast<std::size_t>(std::ceil(static_cast<double>(kInChunkFrames) * targetRate / srcRate)) + 256
        : kInChunkFrames;
    std::vector<float> outChunk(outChunkCapacity * channels);

    std::size_t pendingOffset = 0;
    std::size_t pendingFrames = 0;
    std::size_t remaining = 0;
#ifdef OVERDOSE_WITH_SOXR
    std::size_t offset = 0;
#else
    const bool cubic = resampler_.quality() != ResamplerQuality::FastLinear;
    AudioBuffer window{{srcRate, channels, 32}, {}};
    std::uint64_t phase = 0; // source position in units of 1 / targetRate frames
#endif
    bool decoderDone = false;
    bool flushed = false;

    while (!streamStopFlag_.load(std::memory_order_acquire)) {
        // Handle seeks immediately on the feeder thread so the audio callback stays wait-free!
        if (streamSeekRequested_.load(std::memory_order_acquire)) {
            const std::size_t targetOutFrame = streamSeekTargetFrame_.load(std::memory_order_acquire);
            const ma_uint64 targetSrcFrame = needResample
                ? static_cast<ma_uint64>(std::llround(static_cast<double>(targetOutFrame) * srcRate / targetRate))
                : static_cast<ma_uint64>(targetOutFrame);

            if (ma_decoder_seek_to_pcm_frame(&decoder, targetSrcFrame) != MA_SUCCESS) {
                streamFailed_ = true;
                break;
            }
#ifdef OVERDOSE_WITH_SOXR
            if (resampler != nullptr) {
                soxr_clear(resampler.get());
            }
#endif
            // The producer cannot reset the consumer index during a read.
            std::lock_guard lock(dataMutex_);
            if (streamSeekTargetFrame_.load() != targetOutFrame) continue;
            ringClear();
            streamSeekRequested_ = false;
            remaining = 0;
#ifndef OVERDOSE_WITH_SOXR
            phase = 0;
            window.samples.clear();
#endif
            pendingOffset = 0;
            pendingFrames = 0;
            decoderDone = false;
            flushed = false;
            streamEof_.store(false, std::memory_order_release);
        }

        // No timed polling when the source has drained or the transport is idle.
        const bool atEnd = decoderDone && flushed && !pendingFrames;
        if (atEnd || (state() != PlaybackState::Playing && ringAvailableReadFrames() >= 8192)) {
            if (atEnd) streamEof_.store(true, std::memory_order_release);
            std::unique_lock lock(feederMutex_);
            feederWake_.wait(lock, [&] {
                return streamStopFlag_.load() || streamSeekRequested_.load() ||
                       (!atEnd && state() == PlaybackState::Playing);
            });
            continue;
        }

        // Flush any leftover frames into the ring buffer first
        if (pendingFrames > 0) {
            const std::size_t written = ringWriteFrames(outChunk.data() + pendingOffset * channels, pendingFrames);
            pendingOffset += written;
            pendingFrames -= written;
            if (pendingFrames > 0) {
                std::this_thread::sleep_for(std::chrono::milliseconds(4));
                continue;
            }
        }

        if (ringAvailableWriteFrames() < std::min(outChunkCapacity, kRingCapacityFrames / 2)) {
            std::this_thread::sleep_for(std::chrono::milliseconds(5));
            continue;
        }

        ma_uint64 framesRead = 0;
        if (!decoderDone && remaining == 0) {
            const ma_result r = ma_decoder_read_pcm_frames(&decoder, inChunk.data(), kInChunkFrames, &framesRead);
            if (r != MA_SUCCESS && r != MA_AT_END) {
                streamFailed_ = true;
                break;
            }
#ifdef OVERDOSE_WITH_SOXR
            offset = 0;
#endif
            remaining = framesRead;
            sanitizePcm({inChunk.data(), remaining * channels});
            if (r == MA_AT_END || framesRead == 0) {
                decoderDone = true;
            }
        }

        std::size_t outProduced = 0;
        if (needResample) {
#ifdef OVERDOSE_WITH_SOXR
            std::size_t consumed = 0;
            const bool drain = decoderDone && !remaining;
            if (soxr_process(resampler.get(),
                    drain ? nullptr : inChunk.data() + offset * channels, remaining, &consumed,
                    outChunk.data(), outChunkCapacity, &outProduced) ||
                    (!drain && !consumed && !outProduced)) {
                streamFailed_ = true;
                break;
            }
            offset += consumed;
            remaining -= consumed;
            flushed = drain && !outProduced;
#else
            remaining = 0;
            // Keep the cubic neighbours and fractional phase across decoder chunks.
            auto& samples = window.samples;
            samples.insert(samples.end(), inChunk.data(), inChunk.data() + framesRead * channels);
            const auto frames = window.frameCount();
            const auto end = frames * static_cast<std::uint64_t>(targetRate);
            while (phase + (srcRate + 1u) / 2u <= end) {
                const auto base = phase / targetRate;
                if (!decoderDone && base + 2 >= frames) break;
                const float frac = static_cast<float>(phase % targetRate) / targetRate;
                detail::interpolateFrame(window, base, frac, cubic && frames >= 4,
                                         outChunk.data() + outProduced * channels);
                phase += srcRate;
                ++outProduced;
            }
            const auto next = phase / targetRate;
            if (next > 1) {
                const auto drop = std::min<std::uint64_t>(next - 1, frames);
                samples.erase(samples.begin(), samples.begin() + drop * channels);
                phase -= drop * targetRate;
            }
            if (decoderDone) flushed = true;
#endif
        } else {
            remaining = 0;
            outProduced = static_cast<std::size_t>(framesRead);
            if (outProduced > 0) {
                std::memcpy(outChunk.data(), inChunk.data(), outProduced * channels * sizeof(float));
            }
            if (decoderDone) {
                flushed = true;
            }
        }

        if (outProduced > 0) {
            const std::size_t written = ringWriteFrames(outChunk.data(), outProduced);
            pendingOffset = written;
            pendingFrames = outProduced - written;
        }
    }

}

Result AudioEngine::loadTrack(const std::filesystem::path& filePath, bool followSourceRate) {
    // Quick header probe (does NOT decode the whole file into RAM!)
    ma_decoder probe{};
    if (openMiniaudioDecoder(filePath, probe) != MA_SUCCESS) {
        return Result::failure("Failed to open audio file: " + filePath.string());
    }

    const std::uint32_t nativeRate = probe.outputSampleRate;
    const auto channels = static_cast<std::uint16_t>(probe.outputChannels);
    ma_uint64 srcLengthFrames = 0;
    (void)ma_decoder_get_length_in_pcm_frames(&probe, &srcLengthFrames);
    ma_decoder_uninit(&probe);

    if (nativeRate < 8000 || nativeRate > 768000 || channels != 2) {
        return Result::failure("Unsupported sample rate or channels: " + filePath.string());
    }

    stopStreamThread();
    // Only the first item selects the DAC clock. A prepared successor keeps
    // this output rate so a gapless handoff never has to reopen the USB pipe.
    if (followSourceRate) setOutputSampleRate(std::min(nativeRate, 384000u));

    const std::uint32_t targetRate = outputSampleRate_.load(std::memory_order_acquire);
    const std::size_t estOutFrames = (srcLengthFrames > 0)
        ? static_cast<std::size_t>(std::llround(static_cast<double>(srcLengthFrames) * targetRate / nativeRate))
        : 0u;

    {
        std::lock_guard<std::mutex> lock(dataMutex_);
        loadedTrackPath_ = filePath;
        trackBuffer_ = {};
        stemPack_ = {};
        stemModeActive_.store(false, std::memory_order_release);
        sourceSampleRate_.store(nativeRate, std::memory_order_release);
        outputChannels_ = channels;
        streamTotalFrames_.store(estOutFrames, std::memory_order_release);

        ringChannels_ = channels;
        ringBuffer_.assign(kRingCapacityFrames * channels, 0.0f);
        workWindow_.assign(kWorkWindowFrames * channels, 0.0f);
        workValidFrames_ = 0;
        workCursor_ = 0.0;
        ringClear();

        cursorFrame_.store(0, std::memory_order_release);
        cursorFrameFrac_ = 0.0;
        hasPendingSeek_.store(false, std::memory_order_release);
        streamSeekRequested_.store(false, std::memory_order_release);
        streamEof_.store(false, std::memory_order_release);
        grainsInitialized_ = false;
        fadeGain_ = 0.0f;
        needsFadeIn_.store(true, std::memory_order_release);
        state_.store(PlaybackState::Stopped, std::memory_order_release);
    }

    streamFailed_ = false;
    streamStopFlag_.store(false, std::memory_order_release);
    streamingActive_.store(true, std::memory_order_release);
    streamThread_ = std::thread([this, filePath, targetRate, channels] {
        try {
            streamThreadMain(filePath, targetRate, channels);
        } catch (const std::exception&) {
            streamFailed_ = true;
        }
    });

    // Bound startup wait even if the decoder has not filled the prebuffer yet.
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(100);
    while (!streamFailed_ && ringAvailableReadFrames() < 8192 && !streamEof_.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) {
            break;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(2));
    }

    if (streamFailed_) {
        stopStreamThread();
        return Result::failure("Streaming decoder or SRC failed");
    }
    return Result::success();
}

Result AudioEngine::loadBuffer(AudioBuffer buffer) {
    if (buffer.empty() || buffer.format.channels > 8 || buffer.samples.size() % buffer.format.channels) {
        return Result::failure("Invalid audio buffer format or frame alignment");
    }

    sanitizePcm(buffer.samples);
    const std::uint32_t nativeRate = buffer.format.sampleRate;
    const std::uint32_t targetRate = outputSampleRate_.load(std::memory_order_acquire);
    AudioBuffer resampled;
    Result res = resampler_.process(buffer, targetRate, resampled);
    if (!res.ok) {
        return res;
    }

    stopStreamThread();
    std::lock_guard<std::mutex> lock(dataMutex_);
    loadedTrackPath_.clear();
    sourceSampleRate_.store(nativeRate, std::memory_order_release);
    outputChannels_ = resampled.format.channels;
    streamFailed_ = false;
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
    const auto expected = pack.frameCount();
    std::uint32_t nativeRate = pack.format.sampleRate;
    for (std::size_t i = 0; i < kStemCount; ++i) {
        if (pack.stems[i].empty()) {
            continue;
        }
        const auto channels = pack.stems[i].format.channels;
        if (channels > 8 || channels != pack.format.channels || pack.stems[i].samples.size() % channels ||
            pack.stems[i].frameCount() != expected || pack.stems[i].format.sampleRate != pack.format.sampleRate) {
            return Result::failure("Inconsistent stem format");
        }
        sanitizePcm(pack.stems[i].samples);
        nativeRate = pack.stems[i].format.sampleRate;
        if (nativeRate == targetRate) {
            resampledPack.stems[i] = std::move(pack.stems[i]);
        } else {
            auto result = resampler_.process(pack.stems[i], targetRate, resampledPack.stems[i]);
            if (!result.ok) return result;
            pack.stems[i] = {};
        }
        resampledPack.format = resampledPack.stems[i].format;
    }

    std::lock_guard<std::mutex> lock(dataMutex_);
    if (sourceSampleRate_.load(std::memory_order_acquire) == 0) {
        sourceSampleRate_.store(nativeRate, std::memory_order_release);
    }
    if ((streamingActive_ || !trackBuffer_.empty()) && outputChannels_ != resampledPack.format.channels)
        return Result::failure("Stem channels differ from source");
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
    std::filesystem::path filePath;
    {
        std::lock_guard<std::mutex> lock(dataMutex_);
        snapshot = trackBuffer_;
        filePath = loadedTrackPath_;
    }

    StemSeparationConfig cfg;
    cfg.quality = quality;
    cfg.cacheDir = cacheDir;
    StemSeparator separator(cfg);

    StemPack pack;
    if (!cacheDir.empty() && !trackCacheKey.empty()) {
        if (separator.loadFromCache(trackCacheKey, pack).ok &&
            std::all_of(pack.stems.begin(), pack.stems.end(), [](const auto& stem) { return !stem.empty(); })) {
            if (onProgress) onProgress(1.0f, "Загружено из кэша");
            return loadStemPack(std::move(pack));
        }
    }

    if (snapshot.empty()) {
        if (filePath.empty()) {
            return Result::failure("No track loaded to separate");
        }
        if (onProgress) onProgress(0.03f, "Декодирование трека");
        AudioBuffer decoded;
        const Result dRes = AudioDecoder::decodeFile(filePath, decoded, 2);
        if (!dRes.ok) {
            return dRes;
        }
        const std::uint32_t targetRate = outputSampleRate_.load(std::memory_order_acquire);
        const Result rRes = resampler_.process(decoded, targetRate, snapshot);
        if (!rRes.ok) {
            return rRes;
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

Result AudioEngine::prepareAiMix44100(const std::filesystem::path& path, std::size_t& outTotalFrames) {
    outTotalFrames = 0;
    AudioBuffer decoded;
    const Result dRes = AudioDecoder::decodeFile(path, decoded, 2);
    if (!dRes.ok) {
        return dRes;
    }

    // Ensure stereo 2-channel 44.1 kHz for Meta HTDemucs v4
    constexpr std::uint32_t kModelRate = 44100;
    AudioBuffer resampled;
    const Result rRes = resampler_.process(decoded, kModelRate, resampled);
    if (!rRes.ok) {
        return rRes;
    }

    const std::size_t frames = resampled.frameCount();
    decoded = {};
    std::lock_guard<std::mutex> lock(aiMutex_);
    aiTotalFrames_ = frames;
    aiMix44100_ = std::move(resampled.samples);

    for (auto& buf : aiAccum_) {
        buf.assign(frames * 2, 0.0f);
    }
    aiWeights_.assign(frames, 0.0f);

    outTotalFrames = frames;
    return Result::success();
}

bool AudioEngine::readAiChunkPlanar(std::size_t startFrame, std::size_t chunkFrames, float* outPlanar) const noexcept {
    if (outPlanar == nullptr || chunkFrames == 0) {
        return false;
    }

    std::lock_guard<std::mutex> lock(aiMutex_);
    if (aiMix44100_.empty() || startFrame >= aiTotalFrames_) {
        return false;
    }

    const std::size_t copyFrames = std::min(chunkFrames, aiTotalFrames_ - startFrame);
    float* outL = outPlanar;
    float* outR = outPlanar + chunkFrames;

    for (std::size_t i = 0; i < copyFrames; ++i) {
        outL[i] = aiMix44100_[(startFrame + i) * 2 + 0];
        outR[i] = aiMix44100_[(startFrame + i) * 2 + 1];
    }
    if (copyFrames < chunkFrames) {
        std::memset(outL + copyFrames, 0, (chunkFrames - copyFrames) * sizeof(float));
        std::memset(outR + copyFrames, 0, (chunkFrames - copyFrames) * sizeof(float));
    }
    return true;
}

bool AudioEngine::accumulateAiChunkPlanar(
    std::size_t startFrame,
    std::size_t chunkFrames,
    std::size_t overlapFrames,
    const float* stemsPlanar
) noexcept {
    if (stemsPlanar == nullptr || chunkFrames == 0) {
        return false;
    }

    std::lock_guard<std::mutex> lock(aiMutex_);
    if (aiWeights_.empty() || startFrame >= aiTotalFrames_) {
        return false;
    }

    const std::size_t copyFrames = std::min(chunkFrames, aiTotalFrames_ - startFrame);
    const std::size_t safeOverlap = std::min(overlapFrames, chunkFrames / 2u);

    // HTDemucs ONNX output stem order: 0=drums, 1=bass, 2=other, 3=vocals
    // Overdose StemId enum order:      0=Vocals, 1=Drums, 2=Bass, 3=Other
    constexpr std::array<std::size_t, kStemCount> kOnnxToOverdose = {
        static_cast<std::size_t>(StemId::Drums),
        static_cast<std::size_t>(StemId::Bass),
        static_cast<std::size_t>(StemId::Other),
        static_cast<std::size_t>(StemId::Vocals)
    };

    const std::size_t stemStride = 2u * chunkFrames;
    for (std::size_t i = 0; i < copyFrames; ++i) {
        float w = 1.0f;
        if (safeOverlap > 0) {
            if (i < safeOverlap) {
                w = static_cast<float>(i) / static_cast<float>(safeOverlap);
            } else if (i >= (chunkFrames - safeOverlap)) {
                w = static_cast<float>(chunkFrames - 1u - i) / static_cast<float>(safeOverlap);
            }
        }
        // Guarantee non-zero weight on very first/last edge sample
        w = std::max(w, 1e-4f);

        const std::size_t dstFrame = startFrame + i;
        aiWeights_[dstFrame] += w;
        const std::size_t dstIdx = dstFrame * 2u;

        for (std::size_t onnxIdx = 0; onnxIdx < kStemCount; ++onnxIdx) {
            const float* srcL = stemsPlanar + onnxIdx * stemStride;
            const float* srcR = srcL + chunkFrames;
            auto& dst = aiAccum_[kOnnxToOverdose[onnxIdx]];
            dst[dstIdx + 0] += srcL[i] * w;
            dst[dstIdx + 1] += srcR[i] * w;
        }
    }

    return true;
}

Result AudioEngine::finalizeAiStems(const std::filesystem::path& cacheDir, const std::string& trackKey) {
    StemPack pack;
    {
        std::lock_guard<std::mutex> lock(aiMutex_);
        if (aiTotalFrames_ == 0 || aiWeights_.empty()) {
            return Result::failure("No AI staging stems to finalize");
        }

        pack.format = {44100, 2, 32};
        for (std::size_t s = 0; s < kStemCount; ++s) {
            pack.stems[s].format = pack.format;
            pack.stems[s].samples = std::move(aiAccum_[s]);
            auto& samples = pack.stems[s].samples;
            for (std::size_t f = 0; f < aiTotalFrames_; ++f) {
                const float invW = 1.0f / std::max(aiWeights_[f], 1e-8f);
                samples[f * 2 + 0] *= invW;
                samples[f * 2 + 1] *= invW;
            }
        }
        pack.ready = true;
    }

    releaseAiStagingBuffers();

    // Save normalized 44.1 kHz HTDemucs stems to cache for instant future opens
    if (!cacheDir.empty() && !trackKey.empty()) {
        const auto dir = aiCacheDirFor(cacheDir, trackKey);
        std::error_code ec;
        std::filesystem::create_directories(dir, ec);
        if (!ec) {
            for (std::size_t s = 0; s < kStemCount; ++s) {
                const auto stemPath = dir / (std::string(stemName(static_cast<StemId>(s))) + ".wav");
                (void)AudioDecoder::writeWavFile(stemPath, pack.stems[s]);
            }
        }
    }

    return loadStemPack(std::move(pack));
}

Result AudioEngine::loadCachedAiStems(const std::filesystem::path& cacheDir, const std::string& trackKey) {
    if (cacheDir.empty() || trackKey.empty()) {
        return Result::failure("Cache path or key is empty");
    }

    const auto dir = aiCacheDirFor(cacheDir, trackKey);
    if (!std::filesystem::exists(dir)) {
        return Result::failure("No cached HTDemucs stems found");
    }

    StemPack pack;
    for (std::size_t s = 0; s < kStemCount; ++s) {
        const auto stemPath = dir / (std::string(stemName(static_cast<StemId>(s))) + ".wav");
        if (!std::filesystem::exists(stemPath)) {
            return Result::failure("Incomplete HTDemucs cache");
        }
        const Result res = AudioDecoder::decodeWavFile(stemPath, pack.stems[s]);
        if (!res.ok) {
            return res;
        }
        pack.format = pack.stems[s].format;
    }
    pack.ready = true;
    return loadStemPack(std::move(pack));
}

void AudioEngine::releaseAiStagingBuffers() noexcept {
    std::lock_guard<std::mutex> lock(aiMutex_);
    aiTotalFrames_ = 0;
    std::vector<float>().swap(aiMix44100_);
    for (auto& buf : aiAccum_) {
        std::vector<float>().swap(buf);
    }
    std::vector<float>().swap(aiWeights_);
}

void AudioEngine::play() noexcept {
    needsFadeIn_.store(true, std::memory_order_release);
    state_.store(PlaybackState::Playing, std::memory_order_release);
    wakeFeeder();
}

void AudioEngine::pause() noexcept {
    if (state_.load(std::memory_order_acquire) == PlaybackState::Playing) {
        state_.store(PlaybackState::Paused, std::memory_order_release);
        needsFadeIn_.store(true, std::memory_order_release);
    }
}

void AudioEngine::configureEq(bool enabled, float preamp, Equalizer::Gains gains) noexcept {
    const auto settings = Equalizer::design(outputSampleRate(), enabled, preamp, gains);
    std::lock_guard lock(dataMutex_);
    equalizer_.set(settings);
}

void AudioEngine::stop() noexcept {
    std::lock_guard lock(dataMutex_);
    state_.store(PlaybackState::Stopped, std::memory_order_release);
    cursorFrame_.store(0, std::memory_order_release);
    pendingSeekFrame_.store(0, std::memory_order_release);
    hasPendingSeek_.store(true, std::memory_order_release);
    if (streamingActive_.load(std::memory_order_acquire)) {
        streamSeekTargetFrame_.store(0, std::memory_order_release);
        streamSeekRequested_.store(true, std::memory_order_release);
        wakeFeeder();
    }
    needsFadeIn_.store(true, std::memory_order_release);
}

void AudioEngine::seekFrame(std::size_t frameIndex) noexcept {
    const std::size_t limit = totalFrames();
    const std::size_t clamped = (limit > 0) ? std::min(frameIndex, limit) : frameIndex;
    std::lock_guard lock(dataMutex_);
    pendingSeekFrame_.store(clamped, std::memory_order_release);
    hasPendingSeek_.store(true, std::memory_order_release);
    cursorFrame_.store(clamped, std::memory_order_release);
    if (streamingActive_.load(std::memory_order_acquire) && !stemModeActive_.load(std::memory_order_acquire)) {
        streamSeekTargetFrame_.store(clamped, std::memory_order_release);
        streamSeekRequested_.store(true, std::memory_order_release);
        wakeFeeder();
    }
    needsFadeIn_.store(true, std::memory_order_release);
}

void AudioEngine::setPlaybackSpeed(float speed) noexcept {
    if (!std::isfinite(speed)) return;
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
    grainsInitialized_ = false;
    stemModeActive_.store(enabled, std::memory_order_release);
    if (!enabled && streamingActive_.load(std::memory_order_acquire)) {
        workValidFrames_ = 0;
        workCursor_ = 0;
        grainsInitialized_ = false;
        streamSeekTargetFrame_.store(cursorFrame_.load(std::memory_order_acquire), std::memory_order_release);
        streamSeekRequested_.store(true, std::memory_order_release);
        wakeFeeder();
    }
    needsFadeIn_.store(true, std::memory_order_release);
}

std::size_t AudioEngine::totalFrames() const noexcept {
    if (stemModeActive_.load(std::memory_order_acquire)) {
        std::lock_guard<std::mutex> lock(dataMutex_);
        if (stemPack_.ready) {
            return stemPack_.frameCount();
        }
    }
    if (streamingActive_.load(std::memory_order_acquire)) {
        return streamTotalFrames_.load(std::memory_order_acquire);
    }
    std::lock_guard<std::mutex> lock(dataMutex_);
    return trackBuffer_.frameCount();
}

// Match the overlapping waveforms before crossfading. Keep a single offset for all
// channels and stems, and leave the transport clock independent of that offset.
double AudioEngine::alignedGrainStart(bool stream, bool stems, double cursor, double reference,
                                      double halfGrain) const noexcept {
    const auto channels = outputChannels_.load(std::memory_order_relaxed);
    const auto frames = stream ? workValidFrames_ : stems ? stemPack_.frameCount() : trackBuffer_.frameCount();
    const int radius = static_cast<int>(halfGrain / 5);
    const int stride = std::max(1, radius / 48);
    // The 32 staggered taps below lie between 12.5% and 55% of the overlap.
    const auto center = static_cast<std::size_t>(halfGrain / 8);
    if (cursor < radius + 1 || reference < 0 || std::max(cursor + radius, reference) + halfGrain * .55 >= frames)
        return cursor;

    const auto origin = static_cast<std::ptrdiff_t>(cursor) + static_cast<std::ptrdiff_t>(center);
    const auto ref = static_cast<std::size_t>(reference) + center;
    const float* pcm = stream ? workWindow_.data() : trackBuffer_.samples.data();
    std::array<float, kStemCount> gains{};
    if (stems) {
        for (std::size_t i = 0; i < kStemCount; ++i) {
            if (!stemPack_.stems[i].empty()) gains[i] = stemMixer_.effectiveGain(static_cast<StemId>(i));
        }
    }
    auto sample = [&](std::size_t index) {
        if (!stems) return pcm[index];
        float mix = 0;
        for (std::size_t i = 0; i < kStemCount; ++i) {
            if (gains[i] > 0) mix += gains[i] * stemPack_.stems[i].samples[index];
        }
        return mix;
    };
    // Bound the callback cost even at high sample rates. Prefer nearby matches.
    std::array<std::size_t, 32> taps{};
    for (std::size_t i = 0; i < taps.size(); ++i)
        taps[i] = static_cast<std::size_t>(i * halfGrain / 80) + i % 3;
    auto error = [&](int offset) {
        float sum = 0;
        for (auto tap : taps) {
            const auto a = (static_cast<std::size_t>(origin + offset) + tap) * channels;
            const auto b = (ref + tap) * channels;
            for (unsigned ch = 0; ch < channels; ++ch) {
                const float d = sample(a + ch) - sample(b + ch);
                sum += d * d;
            }
        }
        return sum;
    };
    int best = 0;
    float score = error(0);
    if (score < 1e-12f) return cursor;
    const float penalty = score * .02f / (radius * radius);
    auto consider = [&](int offset) {
        const float candidate = error(offset) + penalty * offset * offset;
        if (candidate < score) {
            best = offset;
            score = candidate;
        }
    };
    for (int i = stride; i <= radius; i += stride) {
        consider(i);
        consider(-i);
    }
    const int coarse = best;
    for (int i = std::max(-radius, coarse - stride + 1); i <= std::min(radius, coarse + stride - 1); ++i)
        consider(i);
    return std::floor(cursor) + best + (reference - std::floor(reference));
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

void AudioEngine::fillStreamWorkWindow(std::size_t neededFrames) noexcept {
    const std::uint16_t channels = outputChannels_;
    // Keep history for the overlapping grain at speeds above unity.
    const double history = std::ceil(0.050 * outputSampleRate()) + 512;
    if (workCursor_ >= history + 4096.0) {
        const auto drop = static_cast<std::size_t>(workCursor_ - history);
        if (drop >= workValidFrames_) {
            workValidFrames_ = 0;
            workCursor_ = 0.0;
        } else {
            const std::size_t remain = workValidFrames_ - drop;
            std::memmove(workWindow_.data(), workWindow_.data() + drop * channels, remain * channels * sizeof(float));
            workValidFrames_ = remain;
            workCursor_ -= static_cast<double>(drop);
            grainAStart_ -= drop;
            grainBStart_ -= drop;
        }
    }

    const std::size_t wantTotal = std::min(kWorkWindowFrames, static_cast<std::size_t>(workCursor_) + neededFrames);
    if (workValidFrames_ < wantTotal) {
        const std::size_t toPull = wantTotal - workValidFrames_;
        const std::size_t pulled = ringReadFrames(workWindow_.data() + workValidFrames_ * channels, toPull);
        workValidFrames_ += pulled;
    }
}

void AudioEngine::sampleWorkWindow(double localPos, float* outFrame) const noexcept {
    const std::uint16_t channels = outputChannels_;
    if (workValidFrames_ == 0 || localPos < 0.0 || localPos >= static_cast<double>(workValidFrames_)) {
        for (std::uint16_t ch = 0; ch < channels; ++ch) {
            outFrame[ch] = 0.0f;
        }
        return;
    }
    const auto i0 = static_cast<std::size_t>(localPos);
    const std::size_t i1 = std::min(i0 + 1u, workValidFrames_ - 1u);
    const float frac = static_cast<float>(localPos - static_cast<double>(i0));
    for (std::uint16_t ch = 0; ch < channels; ++ch) {
        const float s0 = workWindow_[i0 * channels + ch];
        const float s1 = workWindow_[i1 * channels + ch];
        outFrame[ch] = s0 + (s1 - s0) * frac;
    }
}

std::size_t AudioEngine::render(float* outInterleaved, std::size_t requestedFrames, unsigned deviceChannels) noexcept {
    if (outInterleaved == nullptr || requestedFrames == 0) {
        return 0;
    }

    std::unique_lock<std::mutex> lock(dataMutex_, std::try_to_lock);
    const std::uint16_t channels = outputChannels_;
    const std::size_t totalOutSamples = requestedFrames * (deviceChannels ? deviceChannels : channels);

    if (!lock.owns_lock() || (deviceChannels && deviceChannels != channels) ||
        state_.load(std::memory_order_acquire) != PlaybackState::Playing) {
        std::memset(outInterleaved, 0, totalOutSamples * sizeof(float));
        peak_ = 0;
        return 0;
    }

    const bool useStems = stemModeActive_.load(std::memory_order_acquire) && stemPack_.ready;
    const bool useStream = !useStems && streamingActive_.load(std::memory_order_acquire);

    if (useStream && (streamSeekRequested_ || streamFailed_)) {
        peak_ = 0.f;
        if (streamFailed_) state_ = PlaybackState::Stopped;
        std::memset(outInterleaved, 0, totalOutSamples * sizeof(float));
        return 0;
    }
    if (hasPendingSeek_.exchange(false, std::memory_order_acq_rel)) {
        const std::size_t seekPos = pendingSeekFrame_.load(std::memory_order_acquire);
        cursorFrameFrac_ = static_cast<double>(seekPos);
        workValidFrames_ = 0;
        workCursor_ = 0.0;
        grainsInitialized_ = false;
        fadeGain_ = 0.0f;
    }
    if (needsFadeIn_.exchange(false, std::memory_order_acq_rel)) {
        fadeGain_ = 0.0f;
    }

    if (fadeGain_ == 0.f) equalizer_.reset();
    auto finish = [&](std::size_t frames) {
        equalizer_.process(outInterleaved, frames, channels);
        float peak = 0;
        for (std::size_t i = 0; i < frames * channels; ++i) {
            float& x = outInterleaved[i];
            if (!std::isfinite(x)) x = 0.f;
            peak = std::max(peak, std::fabs(x));
        }
        peak_.store(peak, std::memory_order_relaxed);
        return frames;
    };

    const float speed = playbackSpeed_.load(std::memory_order_acquire);
    const bool keepPitch = preservePitch_.load(std::memory_order_acquire);
    const bool unitySpeed = std::fabs(speed - 1.0f) < 0.002f;
    const float sr = static_cast<float>(outputSampleRate_.load(std::memory_order_acquire));
    const float fadeStep = 1.0f / std::max(1.0f, 0.006f * sr);

    if (unitySpeed || !keepPitch) grainsInitialized_ = false;
    std::size_t renderedFrames = 0;

    if (useStream) {
        const std::size_t maxFrames = streamTotalFrames_.load(std::memory_order_acquire);
        // Producer EOF can precede the last read from both the ring and the work window.
        const bool producerDone = streamEof_.load(std::memory_order_acquire);
        constexpr std::size_t slice = 4096;
        if (unitySpeed) {
            // Drain prefetched samples when leaving pitch/speed processing.
            const auto used = static_cast<std::size_t>(workCursor_);
            if (used < workValidFrames_) {
                renderedFrames = std::min(requestedFrames, workValidFrames_ - used);
                std::memcpy(outInterleaved, workWindow_.data() + used * channels,
                            renderedFrames * channels * sizeof(float));
                workCursor_ += renderedFrames;
            }
            if (workCursor_ >= workValidFrames_) {
                workCursor_ = 0;
                workValidFrames_ = 0;
                renderedFrames += ringReadFrames(outInterleaved + renderedFrames * channels,
                                                 requestedFrames - renderedFrames);
            }
            if (renderedFrames > 0 && fadeGain_ < 1.0f) {
                for (std::size_t f = 0; f < renderedFrames; ++f) {
                    fadeGain_ = std::min(1.0f, fadeGain_ + fadeStep);
                    const std::size_t base = f * channels;
                    for (std::uint16_t ch = 0; ch < channels; ++ch) {
                        outInterleaved[base + ch] *= fadeGain_;
                    }
                    if (fadeGain_ >= 1.0f) break;
                }
            }
            cursorFrameFrac_ += static_cast<double>(renderedFrames);
            if (renderedFrames < requestedFrames && producerDone && !ringAvailableReadFrames()) {
                state_.store(PlaybackState::Stopped, std::memory_order_release);
            }
        } else if (!keepPitch) {
            const std::size_t need = static_cast<std::size_t>(std::ceil(std::min(requestedFrames, slice) * speed)) + 8;
            fillStreamWorkWindow(need);
            float sample[8]{};
            for (std::size_t f = 0; f < requestedFrames; ++f) {
                if (f && f % slice == 0) fillStreamWorkWindow(need);
                if (workCursor_ >= workValidFrames_) {
                    if (producerDone && !ringAvailableReadFrames()) state_ = PlaybackState::Stopped;
                    break;
                }
                if (!producerDone && workCursor_ + 1 >= workValidFrames_) {
                    break;
                }
                sampleWorkWindow(workCursor_, sample);
                fadeGain_ = std::min(1.0f, fadeGain_ + fadeStep);
                const std::size_t base = f * channels;
                for (std::uint16_t ch = 0; ch < channels; ++ch) {
                    outInterleaved[base + ch] = sample[ch] * fadeGain_;
                }
                workCursor_ += static_cast<double>(speed);
                cursorFrameFrac_ += static_cast<double>(speed);
                ++renderedFrames;
            }
        } else {
            const double grainSize = std::max(512.0, 0.045 * static_cast<double>(sr));
            const double halfGrain = grainSize * 0.5;
            const std::size_t need = static_cast<std::size_t>(std::ceil(std::min(requestedFrames, slice) * speed + grainSize)) + 16;
            fillStreamWorkWindow(need);

            if (!grainsInitialized_) {
                grainPhase_ = 0.0;
                grainAStart_ = workCursor_;
                grainBStart_ = workCursor_ - halfGrain;
                grainsInitialized_ = true;
            }

            float sampleA[8]{};
            float sampleB[8]{};
            for (std::size_t f = 0; f < requestedFrames; ++f) {
                if (f && f % slice == 0) fillStreamWorkWindow(need);
                if (workCursor_ >= workValidFrames_) {
                    if (producerDone && !ringAvailableReadFrames()) state_ = PlaybackState::Stopped;
                    break;
                }
                if (!producerDone && workCursor_ + grainSize >= workValidFrames_) {
                    break;
                }
                const double phaseA = grainPhase_;
                const double phaseB = std::fmod(grainPhase_ + halfGrain, grainSize);
                if (phaseA < 1.0) grainAStart_ = alignedGrainStart(true, false, workCursor_, grainBStart_ + phaseB - phaseA, halfGrain);
                if (phaseB < 1.0) grainBStart_ = alignedGrainStart(true, false, workCursor_, grainAStart_ + phaseA - phaseB, halfGrain);

                const float wA = hannWindow(phaseA / grainSize);
                const float wB = hannWindow(phaseB / grainSize);
                sampleWorkWindow(grainAStart_ + phaseA, sampleA);
                sampleWorkWindow(grainBStart_ + phaseB, sampleB);

                fadeGain_ = std::min(1.0f, fadeGain_ + fadeStep);
                const std::size_t base = f * channels;
                for (std::uint16_t ch = 0; ch < channels; ++ch) {
                    outInterleaved[base + ch] = (sampleA[ch] * wA + sampleB[ch] * wB) * fadeGain_;
                }

                grainPhase_ += 1.0;
                if (grainPhase_ >= grainSize) grainPhase_ -= grainSize;
                workCursor_ += static_cast<double>(speed);
                cursorFrameFrac_ += static_cast<double>(speed);
                ++renderedFrames;
            }
        }

        if (renderedFrames < requestedFrames) {
            const std::size_t remSamples = (requestedFrames - renderedFrames) * channels;
            std::memset(outInterleaved + renderedFrames * channels, 0, remSamples * sizeof(float));
        }
        const std::size_t clampedCursor = (maxFrames > 0)
            ? std::min(static_cast<std::size_t>(cursorFrameFrac_), maxFrames)
            : static_cast<std::size_t>(cursorFrameFrac_);
        cursorFrame_.store(clampedCursor, std::memory_order_release);
        return finish(renderedFrames);
    }

    // Buffered / Stems mode
    const std::size_t maxFrames = useStems ? stemPack_.frameCount() : trackBuffer_.frameCount();
    if (maxFrames == 0) {
        std::memset(outInterleaved, 0, totalOutSamples * sizeof(float));
        return 0;
    }

    if (unitySpeed) {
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

        if (fadeGain_ < 1.0f) {
            for (std::size_t f = 0; f < framesToRender; ++f) {
                fadeGain_ = std::min(1.0f, fadeGain_ + fadeStep);
                const std::size_t base = f * channels;
                for (std::uint16_t ch = 0; ch < channels; ++ch) {
                    outInterleaved[base + ch] *= fadeGain_;
                }
                if (fadeGain_ >= 1.0f) break;
            }
        }

        cursorFrameFrac_ = static_cast<double>(cursor + framesToRender);
        renderedFrames = framesToRender;
        if (framesToRender < requestedFrames) state_ = PlaybackState::Stopped;
    } else if (!keepPitch) {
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
        const double grainSize = std::max(512.0, 0.045 * static_cast<double>(sr));
        const double halfGrain = grainSize * 0.5;
        if (!grainsInitialized_) {
            grainPhase_ = 0.0;
            grainAStart_ = cursorFrameFrac_;
            grainBStart_ = cursorFrameFrac_ - halfGrain;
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
            if (phaseA < 1.0) grainAStart_ = alignedGrainStart(false, useStems, cursorFrameFrac_, grainBStart_ + phaseB - phaseA, halfGrain);
            if (phaseB < 1.0) grainBStart_ = alignedGrainStart(false, useStems, cursorFrameFrac_, grainAStart_ + phaseA - phaseB, halfGrain);

            const float wA = hannWindow(phaseA / grainSize);
            const float wB = hannWindow(phaseB / grainSize);
            sampleFrameLocked(useStems, grainAStart_ + phaseA, maxFrames, sampleA);
            sampleFrameLocked(useStems, grainBStart_ + phaseB, maxFrames, sampleB);

            fadeGain_ = std::min(1.0f, fadeGain_ + fadeStep);
            const std::size_t base = f * channels;
            for (std::uint16_t ch = 0; ch < channels; ++ch) {
                outInterleaved[base + ch] = (sampleA[ch] * wA + sampleB[ch] * wB) * fadeGain_;
            }

            grainPhase_ += 1.0;
            if (grainPhase_ >= grainSize) grainPhase_ -= grainSize;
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
    return finish(renderedFrames);
}

} // namespace overdose
