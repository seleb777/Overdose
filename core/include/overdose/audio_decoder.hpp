#pragma once

#include "overdose/types.hpp"

#include <cstddef>
#include <filesystem>
#include <vector>

namespace overdose {

class AudioDecoder {
public:
    /// Decodes a local WAV file (PCM 16/24/32-bit int or 32-bit IEEE float) into interleaved float32 PCM.
    static Result decodeWavFile(const std::filesystem::path& path, AudioBuffer& outBuffer);

    /// Writes interleaved float32 PCM to a standard 32-bit IEEE float WAV file (useful for caching stems & testing).
    static Result writeWavFile(const std::filesystem::path& path, const AudioBuffer& buffer);

    /// Decodes FLAC, MP3, WAV, or OGG Vorbis via miniaudio + stb_vorbis preserving native sample rate.
    static Result decodeFile(const std::filesystem::path& path, AudioBuffer& outBuffer, unsigned channels = 0);

    /// Streams an audio file in small chunks to extract normalized waveform peaks [0.08, 1.0] without caching full PCM.
    static Result extractWaveformPeaks(const std::filesystem::path& path, std::size_t barCount, std::vector<float>& outPeaks);
};

} // namespace overdose
