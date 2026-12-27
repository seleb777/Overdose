#include "overdose/audio_decoder.hpp"

#include "miniaudio.h"

#include <algorithm>
#include <array>
#include <cctype>
#include <cmath>
#include <cstring>
#include <fstream>
#include <memory>
#include <string>

namespace overdose {
namespace {

std::uint16_t readU16LE(const std::uint8_t* p) noexcept {
    return static_cast<std::uint16_t>(p[0]) |
           static_cast<std::uint16_t>(static_cast<std::uint16_t>(p[1]) << 8);
}

std::uint32_t readU32LE(const std::uint8_t* p) noexcept {
    return static_cast<std::uint32_t>(p[0]) |
           (static_cast<std::uint32_t>(p[1]) << 8) |
           (static_cast<std::uint32_t>(p[2]) << 16) |
           (static_cast<std::uint32_t>(p[3]) << 24);
}

void writeU16LE(std::ofstream& out, std::uint16_t v) {
    const std::uint8_t b[2] = {
        static_cast<std::uint8_t>(v & 0xFFu),
        static_cast<std::uint8_t>((v >> 8) & 0xFFu)
    };
    out.write(reinterpret_cast<const char*>(b), 2);
}

void writeU32LE(std::ofstream& out, std::uint32_t v) {
    const std::uint8_t b[4] = {
        static_cast<std::uint8_t>(v & 0xFFu),
        static_cast<std::uint8_t>((v >> 8) & 0xFFu),
        static_cast<std::uint8_t>((v >> 16) & 0xFFu),
        static_cast<std::uint8_t>((v >> 24) & 0xFFu)
    };
    out.write(reinterpret_cast<const char*>(b), 4);
}

} // namespace

Result AudioDecoder::decodeWavFile(const std::filesystem::path& path, AudioBuffer& outBuffer) {
    std::ifstream file(path, std::ios::binary);
    if (!file) {
        return Result::failure("Failed to open WAV file: " + path.string());
    }

    std::uint8_t riffHeader[12]{};
    if (!file.read(reinterpret_cast<char*>(riffHeader), sizeof(riffHeader))) {
        return Result::failure("WAV file is truncated (missing RIFF header)");
    }

    if (std::memcmp(riffHeader, "RIFF", 4) != 0 || std::memcmp(riffHeader + 8, "WAVE", 4) != 0) {
        return Result::failure("Invalid WAV header (expected RIFF/WAVE)");
    }

    std::error_code ec;
    const auto fileSize = std::filesystem::file_size(path, ec);
    if (ec) return Result::failure("Cannot determine WAV size");
    bool hasFmt = false;
    bool hasData = false;
    std::uint16_t audioFormat = 0;
    std::uint16_t channels = 0;
    std::uint32_t sampleRate = 0;
    std::uint16_t bitsPerSample = 0;
    std::vector<std::uint8_t> rawData;

    while (file.good()) {
        std::uint8_t chunkHeader[8]{};
        if (!file.read(reinterpret_cast<char*>(chunkHeader), sizeof(chunkHeader))) {
            break;
        }
        const std::uint32_t chunkSize = readU32LE(chunkHeader + 4);

        const auto offset = static_cast<std::uintmax_t>(file.tellg());
        if (offset > fileSize || chunkSize > fileSize - offset)
            return Result::failure("Truncated WAV chunk");

        if (std::memcmp(chunkHeader, "fmt ", 4) == 0) {
            if (chunkSize < 16 || chunkSize > 65536) {
                return Result::failure("Invalid WAV fmt chunk size");
            }
            std::vector<std::uint8_t> fmt(chunkSize);
            if (!file.read(reinterpret_cast<char*>(fmt.data()), static_cast<std::streamsize>(chunkSize))) {
                return Result::failure("Truncated WAV fmt chunk");
            }
            audioFormat = readU16LE(fmt.data() + 0);
            channels = readU16LE(fmt.data() + 2);
            sampleRate = readU32LE(fmt.data() + 4);
            bitsPerSample = readU16LE(fmt.data() + 14);

            if (audioFormat == 0xFFFEu && chunkSize >= 40) {
                audioFormat = readU16LE(fmt.data() + 24);
            }
            hasFmt = true;
        } else if (std::memcmp(chunkHeader, "data", 4) == 0) {
            rawData.resize(chunkSize);
            if (!file.read(reinterpret_cast<char*>(rawData.data()), static_cast<std::streamsize>(chunkSize))) {
                return Result::failure("Truncated WAV data chunk");
            }
            hasData = true;
        } else {
            file.seekg(static_cast<std::streamoff>(chunkSize), std::ios::cur);
        }

        if ((chunkSize & 1u) != 0u) {
            file.seekg(1, std::ios::cur);
        }

        if (hasFmt && hasData) {
            break;
        }
    }

    if (!hasFmt || !hasData) {
        return Result::failure("WAV file missing fmt or data chunk");
    }
    if (channels == 0 || sampleRate == 0) {
        return Result::failure("Invalid WAV channel count or sample rate");
    }

    const std::size_t bytesPerSample = bitsPerSample / 8u;
    if (bytesPerSample == 0 || rawData.empty() || (rawData.size() % (bytesPerSample * channels)) != 0) {
        return Result::failure("Invalid WAV sample bit depth or alignment");
    }

    const std::size_t totalSamples = rawData.size() / bytesPerSample;
    outBuffer.format.sampleRate = sampleRate;
    outBuffer.format.channels = channels;
    outBuffer.format.bitsPerSample = 32;
    outBuffer.samples.resize(totalSamples);

    if (audioFormat == 1u && bitsPerSample == 16u) {
        constexpr float kScale = 1.0f / 32768.0f;
        for (std::size_t i = 0; i < totalSamples; ++i) {
            const auto raw = static_cast<std::int16_t>(readU16LE(rawData.data() + i * 2));
            outBuffer.samples[i] = static_cast<float>(raw) * kScale;
        }
    } else if (audioFormat == 1u && bitsPerSample == 24u) {
        constexpr float kScale = 1.0f / 8388608.0f;
        for (std::size_t i = 0; i < totalSamples; ++i) {
            const std::uint8_t* p = rawData.data() + i * 3;
            std::int32_t v = static_cast<std::int32_t>(p[0]) |
                             (static_cast<std::int32_t>(p[1]) << 8) |
                             (static_cast<std::int32_t>(p[2]) << 16);
            if ((v & 0x800000) != 0) {
                v |= ~0xFFFFFF;
            }
            outBuffer.samples[i] = static_cast<float>(v) * kScale;
        }
    } else if (audioFormat == 1u && bitsPerSample == 32u) {
        constexpr float kScale = 1.0f / 2147483648.0f;
        for (std::size_t i = 0; i < totalSamples; ++i) {
            const auto raw = static_cast<std::int32_t>(readU32LE(rawData.data() + i * 4));
            outBuffer.samples[i] = static_cast<float>(raw) * kScale;
        }
    } else if (audioFormat == 3u && bitsPerSample == 32u) {
        std::memcpy(outBuffer.samples.data(), rawData.data(), rawData.size());
        sanitizePcm(outBuffer.samples);
    } else {
        return Result::failure("Unsupported WAV format (format=" + std::to_string(audioFormat) +
                               ", bits=" + std::to_string(bitsPerSample) + ")");
    }

    return Result::success();
}

Result AudioDecoder::writeWavFile(const std::filesystem::path& path, const AudioBuffer& buffer) {
    if (buffer.empty()) {
        return Result::failure("Cannot write empty AudioBuffer to WAV");
    }

    if (path.has_parent_path()) {
        std::error_code ec;
        std::filesystem::create_directories(path.parent_path(), ec);
    }

    std::ofstream out(path, std::ios::binary);
    if (!out) {
        return Result::failure("Failed to open output WAV file: " + path.string());
    }

    const std::uint16_t channels = buffer.format.channels;
    const std::uint32_t sampleRate = buffer.format.sampleRate;
    const std::uint16_t bitsPerSample = 32;
    const std::uint16_t blockAlign = static_cast<std::uint16_t>(channels * (bitsPerSample / 8u));
    const std::uint32_t byteRate = sampleRate * blockAlign;
    const std::uint32_t dataSize = static_cast<std::uint32_t>(buffer.samples.size() * sizeof(float));
    const std::uint32_t riffSize = 36u + dataSize;

    out.write("RIFF", 4);
    writeU32LE(out, riffSize);
    out.write("WAVE", 4);

    out.write("fmt ", 4);
    writeU32LE(out, 16u);
    writeU16LE(out, 3u); // IEEE float
    writeU16LE(out, channels);
    writeU32LE(out, sampleRate);
    writeU32LE(out, byteRate);
    writeU16LE(out, blockAlign);
    writeU16LE(out, bitsPerSample);

    out.write("data", 4);
    writeU32LE(out, dataSize);
    out.write(reinterpret_cast<const char*>(buffer.samples.data()), static_cast<std::streamsize>(dataSize));

    if (!out.good()) {
        return Result::failure("I/O error while writing WAV file: " + path.string());
    }
    return Result::success();
}

Result AudioDecoder::decodeFile(const std::filesystem::path& path, AudioBuffer& outBuffer, unsigned requestedChannels) {
    // and leaves high-precision resampling strictly to Overdose's libsoxr pipeline.
    ma_decoder_config config = ma_decoder_config_init(ma_format_f32, requestedChannels, 0);
    ma_decoder decoder{};

#ifdef _WIN32
    const ma_result initRes = ma_decoder_init_file_w(path.c_str(), &config, &decoder);
#else
    const ma_result initRes = ma_decoder_init_file(path.c_str(), &config, &decoder);
#endif
    if (initRes != MA_SUCCESS) {
        return Result::failure("Failed to decode audio file '" + path.string() +
                               "' (supported: FLAC, MP3, WAV, OGG Vorbis; ma_result=" +
                               std::to_string(static_cast<int>(initRes)) + ")");
    }

    std::unique_ptr<ma_decoder, decltype(&ma_decoder_uninit)> guard(&decoder, ma_decoder_uninit);
    const std::uint32_t channels = decoder.outputChannels;
    const std::uint32_t sampleRate = decoder.outputSampleRate;

    if (channels == 0 || sampleRate == 0) {
        return Result::failure("Decoded audio file has invalid format (0 channels or 0 Hz)");
    }

    outBuffer.format.sampleRate = sampleRate;
    outBuffer.format.channels = static_cast<std::uint16_t>(channels);
    outBuffer.format.bitsPerSample = 32;
    outBuffer.samples.clear();

    ma_uint64 totalLengthHint = 0;
    if (ma_decoder_get_length_in_pcm_frames(&decoder, &totalLengthHint) == MA_SUCCESS && totalLengthHint > 0) {
        outBuffer.samples.reserve(static_cast<std::size_t>(std::min<ma_uint64>(totalLengthHint, 1u << 20)) * channels);
    }

    constexpr ma_uint64 kChunkFrames = 8192;
    std::vector<float> chunk(static_cast<std::size_t>(kChunkFrames) * channels);

    while (true) {
        ma_uint64 framesRead = 0;
        const ma_result readRes = ma_decoder_read_pcm_frames(&decoder, chunk.data(), kChunkFrames, &framesRead);
        if (framesRead > 0) {
            const std::size_t sampleCount = static_cast<std::size_t>(framesRead) * channels;
            sanitizePcm({chunk.data(), sampleCount});
            outBuffer.samples.insert(outBuffer.samples.end(), chunk.begin(), chunk.begin() + static_cast<std::ptrdiff_t>(sampleCount));
        }
        if (readRes == MA_AT_END || (readRes == MA_SUCCESS && !framesRead)) {
            break;
        }
        if (readRes != MA_SUCCESS) {
            return Result::failure("Error while decoding PCM frames (ma_result=" +
                                   std::to_string(static_cast<int>(readRes)) + ")");
        }
    }


    if (outBuffer.empty()) {
        return Result::failure("Decoded audio file contains 0 PCM frames: " + path.string());
    }

    return Result::success();
}

Result AudioDecoder::extractWaveformPeaks(
    const std::filesystem::path& path,
    std::size_t barCount,
    std::vector<float>& outPeaks
) {
    if (barCount == 0) {
        outPeaks.clear();
        return Result::success();
    }

    ma_decoder_config config = ma_decoder_config_init(ma_format_f32, 0, 0);
    ma_decoder decoder{};

#ifdef _WIN32
    const ma_result initRes = ma_decoder_init_file_w(path.c_str(), &config, &decoder);
#else
    const ma_result initRes = ma_decoder_init_file(path.c_str(), &config, &decoder);
#endif
    if (initRes != MA_SUCCESS) {
        return Result::failure("Failed to open audio file for waveform extraction: " + path.string());
    }

    std::unique_ptr<ma_decoder, decltype(&ma_decoder_uninit)> guard(&decoder, ma_decoder_uninit);
    const std::uint32_t channels = decoder.outputChannels;
    if (channels == 0) {
        return Result::failure("Invalid channel count (0) during waveform extraction");
    }

    ma_uint64 totalFrames = 0;
    if (ma_decoder_get_length_in_pcm_frames(&decoder, &totalFrames) != MA_SUCCESS || totalFrames == 0) {
        outPeaks.clear();
        return Result::failure("Unknown duration");
    }

    outPeaks.assign(barCount, 0.0f);
    std::vector<double> sumSq(barCount, 0.0);
    std::vector<std::size_t> counts(barCount, 0u);

    constexpr ma_uint64 kChunkFrames = 4096;
    std::vector<float> chunk(static_cast<std::size_t>(kChunkFrames) * channels);

    ma_uint64 frameCursor = 0;
    while (true) {
        ma_uint64 framesRead = 0;
        const ma_result readRes = ma_decoder_read_pcm_frames(&decoder, chunk.data(), kChunkFrames, &framesRead);
        if (framesRead > 0) {
            // Sub-sample every 8th frame for blazing fast extraction even on 10-minute Hi-Res FLACs
            const ma_uint64 stride = (totalFrames > 200000) ? 8u : 1u;
            for (ma_uint64 f = 0; f < framesRead; f += stride) {
                const ma_uint64 absFrame = frameCursor + f;
                std::size_t bar = static_cast<std::size_t>((absFrame * barCount) / totalFrames);
                if (bar >= barCount) bar = barCount - 1;

                const std::size_t base = static_cast<std::size_t>(f) * channels;
                float peak = 0.0f;
                for (std::uint32_t ch = 0; ch < channels; ++ch) {
                    const float v = std::fabs(chunk[base + ch]);
                    if (std::isfinite(v) && v > peak) peak = v;
                }
                sumSq[bar] += static_cast<double>(peak) * static_cast<double>(peak);
                counts[bar] += 1u;
            }
            frameCursor += framesRead;
        }
        if (readRes == MA_AT_END || (readRes == MA_SUCCESS && !framesRead)) {
            break;
        }
        if (readRes != MA_SUCCESS) {
            outPeaks.clear();
            return Result::failure("PCM read error");
        }
    }


    float maxVal = 0.0f;
    for (std::size_t i = 0; i < barCount; ++i) {
        if (counts[i] > 0) {
            outPeaks[i] = static_cast<float>(std::sqrt(sumSq[i] / static_cast<double>(counts[i])));
            if (outPeaks[i] > maxVal) maxVal = outPeaks[i];
        }
    }

    if (maxVal > 1e-5f) {
        for (float& p : outPeaks) {
            p = std::clamp(0.08f + 0.92f * (p / maxVal), 0.08f, 1.0f);
        }
    } else {
        outPeaks.assign(barCount, 0.0f);
    }

    return Result::success();
}

} // namespace overdose
