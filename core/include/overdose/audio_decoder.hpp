#pragma once

#include "overdose/types.hpp"

#include <filesystem>

namespace overdose {

class AudioDecoder {
public:
    /// Decodes a local WAV file (PCM 16/24/32-bit int or 32-bit IEEE float) into interleaved float32 PCM.
    static Result decodeWavFile(const std::filesystem::path& path, AudioBuffer& outBuffer);

    /// Writes interleaved float32 PCM to a standard 32-bit IEEE float WAV file (useful for caching stems & testing).
    static Result writeWavFile(const std::filesystem::path& path, const AudioBuffer& buffer);

    /// Dispatches decoding by file extension (WAV built-in; FLAC/MP3/OGG backends can be registered here).
    static Result decodeFile(const std::filesystem::path& path, AudioBuffer& outBuffer);
};

} // namespace overdose
