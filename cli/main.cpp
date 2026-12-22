#include "overdose/audio_engine.hpp"

#include <cmath>
#include <filesystem>
#include <iostream>
#include <vector>

namespace {

overdose::AudioBuffer generateTone(std::uint32_t sampleRate, double seconds, double freqHz, float amplitude) {
    overdose::AudioBuffer buf;
    buf.format.sampleRate = sampleRate;
    buf.format.channels = 2;
    buf.format.bitsPerSample = 32;

    const auto frames = static_cast<std::size_t>(sampleRate * seconds);
    buf.samples.resize(frames * buf.format.channels);

    constexpr double kTwoPi = 6.28318530717958647692;
    for (std::size_t i = 0; i < frames; ++i) {
        const float sample = amplitude * static_cast<float>(std::sin(kTwoPi * freqHz * static_cast<double>(i) / sampleRate));
        buf.samples[i * 2 + 0] = sample;
        buf.samples[i * 2 + 1] = sample;
    }
    return buf;
}

float computeRms(const std::vector<float>& samples) {
    if (samples.empty()) {
        return 0.0f;
    }
    double sumSq = 0.0;
    for (float s : samples) {
        sumSq += static_cast<double>(s) * static_cast<double>(s);
    }
    return static_cast<float>(std::sqrt(sumSq / static_cast<double>(samples.size())));
}

} // namespace

int main(int argc, char** argv) {
    std::cout << "=== Overdose C++20 Audio Engine CLI (v0.1.0) ===\n";

    overdose::AudioEngine engine(48000);

    if (argc >= 2) {
        const std::filesystem::path trackPath = argv[1];
        const overdose::Result res = engine.loadTrack(trackPath);
        if (!res.ok) {
            std::cerr << "[ERROR] " << res.error << "\n";
            return 1;
        }
        std::cout << "Loaded: " << trackPath.string()
                  << " | frames@48kHz=" << engine.totalFrames()
                  << " | channels=" << engine.outputChannels() << "\n";
    } else {
        std::cout << "No input WAV passed -> running synthetic 4-stem mixer demo (Vocals/Drums/Bass/Other)...\n";

        overdose::StemPack pack;
        pack.format = {44100, 2, 32};
        pack.stems[static_cast<std::size_t>(overdose::StemId::Vocals)] = generateTone(44100, 0.25, 880.0, 0.30f);
        pack.stems[static_cast<std::size_t>(overdose::StemId::Drums)]  = generateTone(44100, 0.25, 180.0, 0.25f);
        pack.stems[static_cast<std::size_t>(overdose::StemId::Bass)]   = generateTone(44100, 0.25, 65.0,  0.35f);
        pack.stems[static_cast<std::size_t>(overdose::StemId::Other)]  = generateTone(44100, 0.25, 440.0, 0.20f);
        pack.ready = true;

        const overdose::Result res = engine.loadStemPack(std::move(pack));
        if (!res.ok) {
            std::cerr << "[ERROR] " << res.error << "\n";
            return 1;
        }

        std::vector<float> block(512 * engine.outputChannels(), 0.0f);

        const std::pair<const char*, overdose::StemPreset> presets[] = {
            {"Original",      overdose::StemPreset::Original},
            {"Instrumental",  overdose::StemPreset::Instrumental},
            {"Acapella",      overdose::StemPreset::Acapella},
            {"RhythmSection", overdose::StemPreset::RhythmSection}
        };

        for (const auto& [name, preset] : presets) {
            engine.stemMixer().applyPreset(preset);
            engine.seekFrame(0);
            engine.play();
            const std::size_t rendered = engine.render(block.data(), 512);
            std::cout << "  Preset [" << name << "] -> rendered=" << rendered
                      << " frames, RMS=" << computeRms(block) << "\n";
        }
    }

    return 0;
}
