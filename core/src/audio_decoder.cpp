#include "overdose/audio_decoder.hpp"

#include <algorithm>
#include <array>
#include <cctype>
#include <cstring>
#include <fstream>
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

std::string toLowerExtension(const std::filesystem::path& path) {
    std::string ext = path.extension().string();
    std::transform(ext.begin(), ext.end(), ext.begin(),
                   [](unsigned char c) { return static_cast<char>(std::tolower(c)); });
    return ext;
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

        if (std::memcmp(chunkHeader, "fmt ", 4) == 0) {
            if (chunkSize < 16) {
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

            // Handle WAVE_FORMAT_EXTENSIBLE (0xFFFE)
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

        // RIFF chunks are word-aligned (pad byte if chunkSize is odd)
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
    if (bytesPerSample == 0 || (rawData.size() % bytesPerSample) != 0) {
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

Result AudioDecoder::decodeFile(const std::filesystem::path& path, AudioBuffer& outBuffer) {
    const std::string ext = toLowerExtension(path);
    if (ext == ".wav" || ext == ".wave") {
        return decodeWavFile(path, outBuffer);
    }
    return Result::failure("Decoder for extension '" + ext +
                           "' is not yet linked (next step: dr_flac / dr_mp3 / stb_vorbis)");
}

} // namespace overdose
