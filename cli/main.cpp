#include "overdose/audio_engine.hpp"
#include "overdose/audio_output.hpp"

#include <charconv>
#include <chrono>
#include <cmath>
#include <filesystem>
#include <iomanip>
#include <iostream>
#include <string>
#include <thread>
#include <vector>

#ifdef _WIN32
#include <conio.h>
#endif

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

void printUsage() {
    std::cout << "Usage:\n"
              << "  overdose_cli --devices\n"
              << "  overdose_cli <file.(flac|mp3|wav|ogg)> [--device <name>] [--rate <Hz>] [--exclusive]\n"
              << "  overdose_cli   (runs synthetic 4-stem + libsoxr verification demo)\n";
}

} // namespace

int main(int argc, char** argv) {
    std::cout << "=== Overdose C++20 Audio Engine CLI (v0.5.0-beta01) ===\n";

    std::filesystem::path trackPath;
    std::string preferredDevice;
    std::uint32_t targetRate = 48000;
    bool exclusive = false;
    bool listDevicesOnly = false;

    for (int i = 1; i < argc; ++i) {
        const std::string arg = argv[i];
        if (arg == "--devices") {
            listDevicesOnly = true;
        } else if (arg == "--exclusive") {
            exclusive = true;
        } else if (arg == "--device" && (i + 1) < argc) {
            preferredDevice = argv[++i];
        } else if (arg == "--rate") {
            if (++i == argc) { printUsage(); return 2; }
            const std::string value(argv[i]);
            const auto end = value.data() + value.size();
            const auto parsed = std::from_chars(value.data(), end, targetRate);
            if (parsed.ec != std::errc{} || parsed.ptr != end || targetRate < 8000 || targetRate > 384000) {
                std::cerr << "Invalid sample rate (expected 8000..384000 Hz)\n";
                return 2;
            }
        } else if (arg == "--help" || arg == "-h") {
            printUsage();
            return 0;
        } else if (trackPath.empty()) {
            trackPath = std::filesystem::path(arg);
        }
    }

#ifdef OVERDOSE_WITH_DESKTOP_AUDIO
    if (listDevicesOnly) {
        const auto devices = overdose::DesktopAudioOutput::listPlaybackDevices();
        std::cout << "Available playback devices (" << devices.size() << "):\n";
        for (std::size_t i = 0; i < devices.size(); ++i) {
            std::cout << "  [" << i << "] " << devices[i].name
                      << (devices[i].isDefault ? " (default)" : "") << "\n";
        }
        return 0;
    }
#endif

    overdose::AudioEngine engine(targetRate);
    std::cout << "Resampler: " << (engine.resampler().hasSoxBackend() ? "libsoxr (stream HQ / buffered VHQ)" : "Built-in Cubic")
              << " | Target rate: " << targetRate << " Hz\n";

    if (!trackPath.empty()) {
        const overdose::Result loadRes = engine.loadTrack(trackPath);
        if (!loadRes.ok) {
            std::cerr << "[ERROR] " << loadRes.error << "\n";
            return 1;
        }

        const double totalSec = static_cast<double>(engine.totalFrames()) / static_cast<double>(engine.outputSampleRate());
        std::cout << "Loaded: " << trackPath.filename().string()
                  << " | Source: " << engine.sourceSampleRate() << " Hz"
                  << " -> Output: " << engine.outputSampleRate() << " Hz"
                  << " | Channels: " << engine.outputChannels()
                  << " | Duration: " << std::fixed << std::setprecision(1) << totalSec << "s\n";

#ifdef OVERDOSE_WITH_DESKTOP_AUDIO
        overdose::DesktopAudioOutput output;
        overdose::AudioOutputConfig outCfg;
        outCfg.sampleRate = engine.outputSampleRate();
        outCfg.channels = engine.outputChannels();
        outCfg.exclusiveMode = exclusive;
        outCfg.preferredDeviceName = preferredDevice;

        const overdose::Result outRes = output.start(engine, outCfg);
        if (!outRes.ok) {
            std::cerr << "[ERROR] " << outRes.error << "\n";
            return 1;
        }

        std::cout << "Output device: " << output.activeDeviceName()
                  << " (" << (exclusive ? "WASAPI Exclusive" : "WASAPI Shared")
                  << ", " << output.activeSampleRate() << " Hz)\n";
        std::cout << "Controls: [Space] Pause/Resume | [r] Restart | [q] Quit\n";

        engine.play();
        while (engine.state() != overdose::PlaybackState::Stopped) {
#ifdef _WIN32
            if (_kbhit()) {
                const int ch = _getch();
                if (ch == 'q' || ch == 'Q') {
                    engine.stop();
                    break;
                }
                if (ch == ' ') {
                    if (engine.state() == overdose::PlaybackState::Playing) {
                        engine.pause();
                        std::cout << "\r[PAUSED]   " << std::flush;
                    } else {
                        engine.play();
                        std::cout << "\r[PLAYING]  " << std::flush;
                    }
                }
                if (ch == 'r' || ch == 'R') {
                    engine.seekFrame(0);
                    engine.play();
                }
            }
#endif
            std::this_thread::sleep_for(std::chrono::milliseconds(50));
        }

        output.stop();
        std::cout << "\nPlayback finished.\n";
#endif
        return 0;
    }

    // Synthetic 4-stem + resampler demo when run with no arguments
    std::cout << "No audio file passed -> running 44.1kHz->48kHz libsoxr + 4-stem mixer demo...\n";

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

#ifdef OVERDOSE_WITH_DESKTOP_AUDIO
    const auto devices = overdose::DesktopAudioOutput::listPlaybackDevices();
    std::cout << "Detected playback devices: " << devices.size() << "\n";
    for (const auto& d : devices) {
        std::cout << "  - " << d.name << (d.isDefault ? " [DEFAULT]" : "") << "\n";
    }
#endif

    return 0;
}
