#include "overdose/audio_engine.hpp"

#include "miniaudio.h"
#ifdef OVERDOSE_WITH_SOXR
#include <soxr.h>
#endif

#include <algorithm>
#include <array>
#include <chrono>
#include <cmath>
#include <cstring>

#if defined(__ARM_NEON) || defined(__aarch64__)
#include <arm_neon.h>
#endif

namespace overdose {
namespace {

// All output backends and every render path use interleaved stereo.
Result normalizeStereo(AudioBuffer& buffer) {
    const auto ch = buffer.format.channels;
    if (buffer.empty() || buffer.samples.size() % ch != 0 || ch > 2) {
        return Result::failure("Expected complete mono or stereo frames");
    }
    if (ch == 1) {
        const auto n = buffer.samples.size();
        buffer.samples.resize(n * 2);
        for (std::size_t i = n; i-- > 0;) {
            const float x = buffer.samples[i];
            buffer.samples[2 * i] = buffer.samples[2 * i + 1] = x;
        }
        buffer.format.channels = 2;
    }
    return Result::success();
}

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

// Reads remain available even if an existing cache exceeds the Android quota.
// Never evict earlier tracks implicitly. sourceLock serializes writers and cleanup.
bool roomForStems(const std::filesystem::path& dir, const StemPack& pack) {
#ifdef __ANDROID__
    std::uintmax_t budget = 1024ull * 1024 * 1024;
    for (const auto& stem : pack.stems) {
        const auto bytes = stem.samples.size() * sizeof(float) + 4096;
        if (bytes > budget) return false;
        budget -= bytes;
    }
    std::error_code ec;
    std::filesystem::recursive_directory_iterator it(dir, ec), end;
    while (!ec && it != end) {
        if (it->is_regular_file(ec)) {
            const auto bytes = it->file_size(ec);
            if (ec || bytes > budget) return false;
            budget -= bytes;
        }
        if (ec) return false;
        it.increment(ec);
    }
    return !ec;
#else
    (void)dir;
    (void)pack;
    return true;
#endif
}

std::filesystem::path aiCacheDirFor(const std::filesystem::path& cacheDir, const std::string& trackKey) {
    return cacheDir / (trackKey + "_htdemucs");
}

} // namespace

AudioEngine::AudioEngine(std::uint32_t outputSampleRate)
    : outputSampleRate_(outputSampleRate),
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

void AudioEngine::stopStreamThread() noexcept {
    streamStopFlag_.store(true, std::memory_order_release);
    if (streamThread_.joinable()) {
        streamThread_.join();
    }
    streamingActive_.store(false, std::memory_order_release);
}

void AudioEngine::streamThreadMain(std::filesystem::path path, std::uint32_t targetRate, std::uint16_t channels,
                                   [[maybe_unused]] StreamQuality quality) {
    ma_decoder decoder{};
    if (openMiniaudioDecoder(path, decoder) != MA_SUCCESS) {
        streamEof_.store(true, std::memory_order_release);
        return;
    }

    const std::uint32_t srcRate = decoder.outputSampleRate;
    const bool needResample = (srcRate != targetRate && srcRate > 0);

#ifdef OVERDOSE_WITH_SOXR
    soxr_t resampler = nullptr;
    if (needResample) {
        soxr_error_t err = nullptr;
        const soxr_io_spec_t ioSpec = soxr_io_spec(SOXR_FLOAT32_I, SOXR_FLOAT32_I);
        const auto qSpec = quality == StreamQuality::VHQ
            ? soxr_quality_spec(SOXR_VHQ, SOXR_DOUBLE_PRECISION)
            : soxr_quality_spec(SOXR_HQ, 0);
        const soxr_runtime_spec_t rSpec = soxr_runtime_spec(1);
        resampler = soxr_create(
            static_cast<double>(srcRate),
            static_cast<double>(targetRate),
            static_cast<unsigned>(channels),
            &err,
            &ioSpec,
            &qSpec,
            &rSpec
        );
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
    std::size_t inputPending = 0;
#ifdef OVERDOSE_WITH_SOXR
    std::size_t inputOffset = 0;
#else
    std::vector<float> history;
    std::uint64_t historyStart = 0, inputTotal = 0, outputTotal = 0;
#endif
    bool decoderDone = false;
    bool flushed = false;

    while (!streamStopFlag_.load(std::memory_order_acquire)) {
        // Handle seeks immediately on the feeder thread so the audio callback stays wait-free!
        if (streamSeekRequested_.load(std::memory_order_acquire)) {
            // render() only tries this lock. It must not consume the old ring
            // until the feeder acknowledges the latest seek.
            std::lock_guard<std::mutex> guard(dataMutex_);
            const std::size_t targetOutFrame = streamSeekTargetFrame_.load(std::memory_order_acquire);
            const ma_uint64 targetSrcFrame = needResample
                ? static_cast<ma_uint64>(std::llround(static_cast<double>(targetOutFrame) * srcRate / targetRate))
                : static_cast<ma_uint64>(targetOutFrame);

            const bool seekOk = ma_decoder_seek_to_pcm_frame(&decoder, targetSrcFrame) == MA_SUCCESS;
#ifdef OVERDOSE_WITH_SOXR
            if (resampler != nullptr) {
                soxr_clear(resampler);
            }
#endif
            ringClear();
            inputPending = 0;
#ifdef OVERDOSE_WITH_SOXR
            inputOffset = 0;
#else
            history.clear();
            historyStart = inputTotal = outputTotal = 0;
#endif
            pendingOffset = 0;
            pendingFrames = 0;
            decoderDone = flushed = !seekOk;
            streamEof_.store(!seekOk, std::memory_order_release);
            streamSeekRequested_.store(false, std::memory_order_release);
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

        if (ringAvailableWriteFrames() < std::min(outChunkCapacity, kRingCapacityFrames - 1)) {
            std::this_thread::sleep_for(std::chrono::milliseconds(5));
            continue;
        }

        if (decoderDone && flushed) {
            streamEof_.store(true, std::memory_order_release);
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
            continue;
        }

        ma_uint64 framesRead = 0;
        if (!decoderDone && inputPending == 0) {
            const ma_result r = ma_decoder_read_pcm_frames(&decoder, inChunk.data(), kInChunkFrames, &framesRead);
            if (r == MA_AT_END || framesRead == 0) {
                decoderDone = true;
            }
        }

        std::size_t outProduced = 0;
        if (needResample) {
#ifdef OVERDOSE_WITH_SOXR
            if (!resampler) {
                streamEof_.store(true, std::memory_order_release);
                break;
            }
            if (framesRead) {
                inputOffset = 0;
                inputPending = static_cast<std::size_t>(framesRead);
            }
            const bool draining = decoderDone && !inputPending;
            std::size_t used = 0;
            const auto err = soxr_process(resampler,
                draining ? nullptr : inChunk.data() + inputOffset * channels,
                inputPending, &used, outChunk.data(), outChunkCapacity, &outProduced);
            if (err || (!draining && !used && !outProduced)) {
                streamEof_.store(true, std::memory_order_release);
                break;
            }
            inputPending -= used;
            inputOffset += used;
            // A single drain call may fill the output block with more still pending.
            flushed = draining && outProduced == 0;
#else
            // Keep a continuous source clock and the neighbouring cubic taps.
            history.insert(history.end(), inChunk.begin(), inChunk.begin() + framesRead * channels);
            inputTotal += framesRead;
            const auto targetTotal = (inputTotal * targetRate + srcRate / 2) / srcRate;
            while (outputTotal < targetTotal && outProduced < outChunkCapacity) {
                const auto numerator = outputTotal * srcRate;
                const auto center = numerator / targetRate;
                if (!decoderDone && center + 2 >= inputTotal) break;
                const float f = static_cast<float>(numerator % targetRate) / targetRate;
                for (std::size_t c = 0; c < channels; ++c) {
                    auto tap = [&](std::uint64_t frame) {
                        return history[(std::min(frame, inputTotal - 1) - historyStart) * channels + c];
                    };
                    const float a = tap(center ? center - 1 : 0), b = tap(center);
                    const float c1 = tap(center + 1), d = tap(center + 2);
                    outChunk[outProduced * channels + c] = b + 0.5f * f * (c1 - a +
                        f * (2*a - 5*b + 4*c1 - d + f * (3*(b-c1) + d-a)));
                }
                ++outProduced;
                ++outputTotal;
            }
            const auto nextFrame = outputTotal * srcRate / targetRate;
            const auto keep = std::min(inputTotal, nextFrame ? nextFrame - 1 : 0);
            history.erase(history.begin(), history.begin() + (keep - historyStart) * channels);
            historyStart = keep;
            flushed = decoderDone && outputTotal == targetTotal;
#endif
        } else {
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

#ifdef OVERDOSE_WITH_SOXR
    if (resampler != nullptr) {
        soxr_delete(resampler);
    }
#endif
    ma_decoder_uninit(&decoder);
}

Result AudioEngine::loadTrack(const std::filesystem::path& filePath, StreamQuality quality) {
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

    if (nativeRate < 1000 || channels != outputChannels_) {
        return Result::failure("Invalid audio format: " + filePath.string());
    }

    stopStreamThread();

    const std::uint32_t targetRate = outputSampleRate_.load(std::memory_order_acquire);
    const std::size_t estOutFrames = (srcLengthFrames > 0)
        ? static_cast<std::size_t>(std::llround(static_cast<double>(srcLengthFrames) * targetRate / nativeRate))
        : 0u;

    // Retire the previous track outside the callback lock.
    StemPack retiredStems;
    AudioBuffer retiredTrack;
    {
        std::lock_guard<std::mutex> lock(dataMutex_);
        loadedTrackPath_ = filePath;
        std::swap(retiredTrack, trackBuffer_);
        std::swap(retiredStems, stemPack_);
        stemModeActive_.store(false, std::memory_order_release);
        sourceSampleRate_.store(nativeRate, std::memory_order_release);
        ended_ = false;
        streamTotalFrames_.store(estOutFrames, std::memory_order_release);

        ringChannels_ = channels;
        // The stereo storage is fixed at construction. Only published frames are readable.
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

    streamStopFlag_.store(false, std::memory_order_release);
    streamingActive_.store(true, std::memory_order_release);
    streamThread_ = std::thread(&AudioEngine::streamThreadMain, this, filePath, targetRate, channels, quality);

    // Pre-buffer ~8192 frames (~170ms) so the very first play() starts instantly with zero underrun!
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(100);
    while (ringAvailableReadFrames() < 8192 && !streamEof_.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) {
            break;
        }
        std::this_thread::sleep_for(std::chrono::milliseconds(2));
    }

    return Result::success();
}

Result AudioEngine::loadBuffer(AudioBuffer buffer) {
    if (buffer.empty()) {
        return Result::failure("Cannot load empty AudioBuffer into engine");
    }

    if (auto valid = normalizeStereo(buffer); !valid.ok) return valid;
    stopStreamThread();

    const std::uint32_t nativeRate = buffer.format.sampleRate;
    const std::uint32_t targetRate = outputSampleRate_.load(std::memory_order_acquire);
    AudioBuffer resampled;
    Result res;
    if (nativeRate == targetRate) resampled = std::move(buffer);
    else res = resampler_.process(buffer, targetRate, resampled);
    if (!res.ok) {
        return res;
    }

    std::lock_guard<std::mutex> lock(dataMutex_);
    loadedTrackPath_.clear();
    sourceSampleRate_.store(nativeRate, std::memory_order_release);
    ended_ = false;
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
    std::size_t expectedFrames = 0;
    for (std::size_t i = 0; i < kStemCount; ++i) {
        if (pack.stems[i].empty()) {
            continue;
        }
        nativeRate = pack.stems[i].format.sampleRate;
        auto& in = pack.stems[i];
        if (auto valid = normalizeStereo(in); !valid.ok) return valid;
        if (nativeRate == targetRate) {
            resampledPack.stems[i] = std::move(in);
        } else {
            auto result = resampler_.process(in, targetRate, resampledPack.stems[i]);
            if (!result.ok) return result;
            in = {};
        }
        if (!expectedFrames) expectedFrames = resampledPack.stems[i].frameCount();
        if (resampledPack.stems[i].frameCount() != expectedFrames)
            return Result::failure("Mismatched stem lengths");
        resampledPack.format = resampledPack.stems[i].format;
    }

    std::lock_guard<std::mutex> lock(dataMutex_);
    if (sourceSampleRate_.load(std::memory_order_acquire) == 0) {
        sourceSampleRate_.store(nativeRate, std::memory_order_release);
    }
    // Loading stems for an ended track must preserve the next Play rewind.
    // Swap so old sample storage is released after the render lock is dropped.
    std::swap(stemPack_, resampledPack);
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
            std::all_of(pack.stems.begin(), pack.stems.end(), [](const auto& buf) { return !buf.empty(); })) {
            if (onProgress) onProgress(1.0f, "Загружено из кэша");
            return loadStemPack(std::move(pack));
        }
    }

    pack = {};
    if (snapshot.empty()) {
        if (filePath.empty()) {
            return Result::failure("No track loaded to separate");
        }
        if (onProgress) onProgress(0.03f, "Декодирование трека");
        AudioBuffer decoded;
        const Result dRes = AudioDecoder::decodeFile(filePath, decoded);
        if (!dRes.ok) {
            return dRes;
        }
        const std::uint32_t targetRate = outputSampleRate_.load(std::memory_order_acquire);
        Result rRes;
        if (decoded.format.sampleRate == targetRate) snapshot = std::move(decoded);
        else rRes = resampler_.process(decoded, targetRate, snapshot);
        if (!rRes.ok) {
            return rRes;
        }
    }

    const Result sepRes = separator.separate(snapshot, pack, onProgress);
    snapshot = {};
    if (!sepRes.ok) {
        return sepRes;
    }

    if (!cacheDir.empty() && !trackCacheKey.empty() && roomForStems(cacheDir, pack)) {
        (void)separator.saveToCache(trackCacheKey, pack);
    }

    return loadStemPack(std::move(pack));
}

Result AudioEngine::prepareAiMix44100(const std::filesystem::path& path, std::size_t& outTotalFrames) {
    outTotalFrames = 0;
    AudioBuffer decoded;
    const Result dRes = AudioDecoder::decodeFile(path, decoded);
    if (!dRes.ok) {
        return dRes;
    }

    // Ensure stereo 2-channel 44.1 kHz for Meta HTDemucs v4
    constexpr std::uint32_t kModelRate = 44100;
    AudioBuffer resampled;
    Result rRes;
    if (decoded.format.sampleRate == kModelRate) resampled = std::move(decoded);
    else rRes = resampler_.process(decoded, kModelRate, resampled);
    decoded = {};
    if (!rRes.ok) {
        return rRes;
    }

    const std::size_t frames = resampled.frameCount();
    const std::uint16_t ch = resampled.format.channels;

    std::lock_guard<std::mutex> lock(aiMutex_);
    aiTotalFrames_ = frames;
    if (ch == 2) {
        aiMix44100_ = std::move(resampled.samples);
    } else {
        aiMix44100_.resize(frames * 2);
        for (std::size_t f = 0; f < frames; ++f) {
            const float l = resampled.samples[f * ch];
            aiMix44100_[f * 2] = l;
            aiMix44100_[f * 2 + 1] = ch >= 2 ? resampled.samples[f * ch + 1] : l;
        }
    }

    for (auto& buf : aiAccum_) {
        // Reserve once, commit pages only as the model produces each window.
        buf.clear();
        buf.reserve(frames * 2);
    }
    aiCoveredFrames_ = 0;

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
    if (startFrame >= aiTotalFrames_ || overlapFrames > chunkFrames / 2 ||
        aiCoveredFrames_ == aiTotalFrames_ || startFrame > aiCoveredFrames_ ||
        aiCoveredFrames_ - startFrame != (startFrame == 0 ? 0 : overlapFrames)) {
        return false;
    }

    const std::size_t copyFrames = std::min(chunkFrames, aiTotalFrames_ - startFrame);
    const std::size_t blend = aiCoveredFrames_ - startFrame;

    // HTDemucs ONNX output stem order: 0=drums, 1=bass, 2=other, 3=vocals
    // Overdose StemId enum order:      0=Vocals, 1=Drums, 2=Bass, 3=Other
    constexpr std::array<std::size_t, kStemCount> kOnnxToOverdose = {
        static_cast<std::size_t>(StemId::Drums),
        static_cast<std::size_t>(StemId::Bass),
        static_cast<std::size_t>(StemId::Other),
        static_cast<std::size_t>(StemId::Vocals)
    };

    // Only the leading overlap has an earlier prediction. Complementary ramps
    // sum to one, so no weight track or final normalization pass is needed.
    const float step = 1.0f / static_cast<float>(blend + 1);
    for (std::size_t s = 0; s < kStemCount; ++s) {
        const float* left = stemsPlanar + s * 2 * chunkFrames;
        const float* right = left + chunkFrames;
        auto& accumulated = aiAccum_[kOnnxToOverdose[s]];
        accumulated.resize((startFrame + copyFrames) * 2);
        float* dst = accumulated.data() + startFrame * 2;
        for (std::size_t i = 0; i < blend; ++i) {
            // Smoothstep reduces the contribution of the unreliable window edges.
            const float t = static_cast<float>(i + 1) * step;
            const float w = t * t * (3.0f - 2.0f * t);
            dst[2*i] += w * (left[i] - dst[2*i]);
            dst[2*i + 1] += w * (right[i] - dst[2*i + 1]);
        }
        for (std::size_t i = blend; i < copyFrames; ++i) {
            dst[2*i] = left[i];
            dst[2*i + 1] = right[i];
        }
    }
    aiCoveredFrames_ = startFrame + copyFrames;
    return true;
}

Result AudioEngine::finalizeAiStems(const std::filesystem::path& cacheDir, const std::string& trackKey) {
    StemPack pack;
    {
        std::lock_guard<std::mutex> lock(aiMutex_);
        if (aiTotalFrames_ == 0 || aiCoveredFrames_ != aiTotalFrames_) {
            return Result::failure("Incomplete AI staging stems");
        }

        pack.format = {44100, 2, 32};
        for (std::size_t s = 0; s < kStemCount; ++s) {
            pack.stems[s].format = pack.format;
            pack.stems[s].samples = std::move(aiAccum_[s]);
        }
        pack.ready = true;
    }

    releaseAiStagingBuffers();

    // Save normalized 44.1 kHz HTDemucs stems to cache for instant future opens
    if (!cacheDir.empty() && !trackKey.empty() && roomForStems(cacheDir, pack)) {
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
    aiCoveredFrames_ = 0;
}

void AudioEngine::play() noexcept {
    std::lock_guard<std::mutex> guard(dataMutex_);
    if (ended_) queueSeekLocked(0);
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
    std::lock_guard<std::mutex> guard(dataMutex_);
    state_.store(PlaybackState::Stopped, std::memory_order_release);
    queueSeekLocked(0);
}

void AudioEngine::seekFrame(std::size_t frameIndex) noexcept {
    std::lock_guard<std::mutex> guard(dataMutex_);
    const auto limit = stemModeActive_.load() ? stemPack_.frameCount()
        : streamingActive_.load() ? streamTotalFrames_.load() : trackBuffer_.frameCount();
    queueSeekLocked(limit ? std::min(frameIndex, limit) : frameIndex);
}

void AudioEngine::queueSeekLocked(std::size_t clamped) noexcept {
    ended_ = false;
    pendingSeekFrame_.store(clamped, std::memory_order_release);
    hasPendingSeek_.store(true, std::memory_order_release);
    cursorFrame_.store(clamped, std::memory_order_release);
    if (streamingActive_.load(std::memory_order_acquire) && !stemModeActive_.load(std::memory_order_acquire)) {
        streamSeekTargetFrame_.store(clamped, std::memory_order_release);
        streamSeekRequested_.store(true, std::memory_order_release);
    }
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
    if (!ended_) queueSeekLocked(cursorFrame_.load(std::memory_order_acquire));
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

void AudioEngine::sampleFrameLocked(
    const float* gains,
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

    if (gains) {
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
    // Discard already-consumed frames past half the window to keep memory bounded
    if (workCursor_ >= 4096.0) {
        const auto drop = static_cast<std::size_t>(workCursor_);
        if (drop >= workValidFrames_) {
            workValidFrames_ = 0;
            workCursor_ = 0.0;
        } else {
            const std::size_t remain = workValidFrames_ - drop;
            std::memmove(workWindow_.data(), workWindow_.data() + drop * channels, remain * channels * sizeof(float));
            workValidFrames_ = remain;
            workCursor_ -= static_cast<double>(drop);
            grainAStart_ = std::max(0.0, grainAStart_ - static_cast<double>(drop));
            grainBStart_ = std::max(0.0, grainBStart_ - static_cast<double>(drop));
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

std::size_t AudioEngine::render(float* outInterleaved, std::size_t requestedFrames) noexcept {
    if (outInterleaved == nullptr || requestedFrames == 0) {
        return 0;
    }

    std::unique_lock<std::mutex> lock(dataMutex_, std::try_to_lock);
    const std::uint16_t channels = outputChannels_;
    const std::size_t totalOutSamples = requestedFrames * channels;

    if (!lock.owns_lock()) {
        std::memset(outInterleaved, 0, totalOutSamples * sizeof(float));
        return 0;
    }
    if (state_.load(std::memory_order_acquire) != PlaybackState::Playing) {
        std::memset(outInterleaved, 0, totalOutSamples * sizeof(float));
        fadeGain_ = 0.0f;
        return 0;
    }

    const bool useStems = stemModeActive_.load(std::memory_order_acquire) && stemPack_.ready;
    const bool useStream = !useStems && streamingActive_.load(std::memory_order_acquire);

    if (useStream && streamSeekRequested_.load(std::memory_order_acquire)) {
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

    const float speed = playbackSpeed_.load(std::memory_order_acquire);
    const bool keepPitch = preservePitch_.load(std::memory_order_acquire);
    const bool unitySpeed = std::fabs(speed - 1.0f) < 0.002f;
    const float sr = static_cast<float>(outputSampleRate_.load(std::memory_order_acquire));
    const float fadeStep = 1.0f / std::max(1.0f, 0.006f * sr);

    std::size_t renderedFrames = 0;

    if (useStream) {
        const std::size_t maxFrames = streamTotalFrames_.load(std::memory_order_acquire);
        if (unitySpeed) {
            // The stretch path has prefetched audio past the logical cursor.
            // Drain that window before resuming the zero-copy ring path.
            grainsInitialized_ = false;
            const auto offset = static_cast<std::size_t>(workCursor_);
            if (offset < workValidFrames_) {
                renderedFrames = std::min(requestedFrames, workValidFrames_ - offset);
                std::memcpy(outInterleaved, workWindow_.data() + offset * channels,
                            renderedFrames * channels * sizeof(float));
                workCursor_ += renderedFrames;
            }
            if (static_cast<std::size_t>(workCursor_) >= workValidFrames_) {
                workCursor_ = 0;
                workValidFrames_ = 0;
            }
            renderedFrames += ringReadFrames(outInterleaved + renderedFrames * channels,
                                              requestedFrames - renderedFrames);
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
            if (renderedFrames == 0 && streamEof_.load(std::memory_order_acquire)) {
                ended_ = true;
                state_.store(PlaybackState::Stopped, std::memory_order_release);
            }
        } else if (!keepPitch) {
            grainsInitialized_ = false;
            const std::size_t need = static_cast<std::size_t>(std::ceil(requestedFrames * speed)) + 8;
            fillStreamWorkWindow(need);
            float sample[8]{};
            for (std::size_t f = 0; f < requestedFrames; ++f) {
                const bool atEnd = streamEof_.load(std::memory_order_acquire)
                    && ringAvailableReadFrames() == 0;
                if (workCursor_ >= workValidFrames_ ||
                    (!atEnd && workCursor_ + 1.0 >= workValidFrames_)) {
                    if (atEnd) {
                        ended_ = true;
                        state_.store(PlaybackState::Stopped, std::memory_order_release);
                    }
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
            const std::size_t need = static_cast<std::size_t>(std::ceil(requestedFrames * speed + grainSize)) + 16;
            fillStreamWorkWindow(need);

            if (!grainsInitialized_) {
                grainPhase_ = 0.0;
                grainAStart_ = workCursor_;
                grainBStart_ = workCursor_;
                grainsInitialized_ = true;
            }

            float sampleA[8]{};
            float sampleB[8]{};
            for (std::size_t f = 0; f < requestedFrames; ++f) {
                const bool atEnd = streamEof_.load(std::memory_order_acquire)
                    && ringAvailableReadFrames() == 0;
                if (workCursor_ >= workValidFrames_ ||
                    (!atEnd && workCursor_ + grainSize >= workValidFrames_)) {
                    if (atEnd) {
                        ended_ = true;
                        state_.store(PlaybackState::Stopped, std::memory_order_release);
                    }
                    break;
                }
                const double phaseA = grainPhase_;
                const double phaseB = std::fmod(grainPhase_ + halfGrain, grainSize);
                if (phaseA < 1.0) grainAStart_ = workCursor_;
                if (phaseB < 1.0) grainBStart_ = workCursor_;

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
        return renderedFrames;
    }

    // Buffered / Stems mode
    const std::size_t maxFrames = useStems ? stemPack_.frameCount() : trackBuffer_.frameCount();
    if (maxFrames == 0) {
        std::memset(outInterleaved, 0, totalOutSamples * sizeof(float));
        return 0;
    }

    // Snapshot the mixer once per callback, including both pitch-lock grains.
    std::array<float, kStemCount> gains{};
    if (useStems && !unitySpeed) {
        for (std::size_t s = 0; s < kStemCount; ++s) {
            if (!stemPack_.stems[s].empty())
                gains[s] = stemMixer_.effectiveGain(static_cast<StemId>(s));
        }
    }
    const float* stemGains = useStems ? gains.data() : nullptr;

    if (unitySpeed) {
        const std::size_t cursor = static_cast<std::size_t>(cursorFrameFrac_);
        if (cursor >= maxFrames) {
            std::memset(outInterleaved, 0, totalOutSamples * sizeof(float));
            ended_ = true;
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
    } else if (!keepPitch) {
        float frameSample[8]{};
        for (std::size_t f = 0; f < requestedFrames; ++f) {
            if (cursorFrameFrac_ >= static_cast<double>(maxFrames)) {
                ended_ = true;
                state_.store(PlaybackState::Stopped, std::memory_order_release);
                break;
            }
            sampleFrameLocked(stemGains, cursorFrameFrac_, maxFrames, frameSample);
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
            grainBStart_ = cursorFrameFrac_;
            grainsInitialized_ = true;
        }

        float sampleA[8]{};
        float sampleB[8]{};
        for (std::size_t f = 0; f < requestedFrames; ++f) {
            if (cursorFrameFrac_ >= static_cast<double>(maxFrames)) {
                ended_ = true;
                state_.store(PlaybackState::Stopped, std::memory_order_release);
                break;
            }
            const double phaseA = grainPhase_;
            const double phaseB = std::fmod(grainPhase_ + halfGrain, grainSize);
            if (phaseA < 1.0) grainAStart_ = cursorFrameFrac_;
            if (phaseB < 1.0) grainBStart_ = cursorFrameFrac_;

            const float wA = hannWindow(phaseA / grainSize);
            const float wB = hannWindow(phaseB / grainSize);
            sampleFrameLocked(stemGains, grainAStart_ + phaseA, maxFrames, sampleA);
            sampleFrameLocked(stemGains, grainBStart_ + phaseB, maxFrames, sampleB);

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
    return renderedFrames;
}

} // namespace overdose
