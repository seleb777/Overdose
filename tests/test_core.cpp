#include "overdose/audio_engine.hpp"
#include "overdose/audio_output.hpp"

#include <cmath>
#include <cstdlib>
#include <filesystem>
#include <iostream>
#include <vector>

namespace {

void expect(bool condition, const char* message) {
    if (!condition) {
        std::cerr << "[FAIL] " << message << "\n";
        std::exit(1);
    }
}

bool near(float a, float b, float eps = 1e-4f) {
    return std::fabs(a - b) <= eps;
}

overdose::AudioBuffer makeConstantBuffer(std::uint32_t sampleRate, std::size_t frames, float value) {
    overdose::AudioBuffer buf;
    buf.format = {sampleRate, 2, 32};
    buf.samples.assign(frames * 2, value);
    return buf;
}

overdose::AudioBuffer makeSineBuffer(std::uint32_t sampleRate, std::size_t frames, double freqHz, float amplitude) {
    overdose::AudioBuffer buf;
    buf.format = {sampleRate, 2, 32};
    buf.samples.resize(frames * 2);
    constexpr double kTwoPi = 6.28318530717958647692;
    for (std::size_t i = 0; i < frames; ++i) {
        const float s = amplitude * static_cast<float>(std::sin(kTwoPi * freqHz * static_cast<double>(i) / sampleRate));
        buf.samples[i * 2 + 0] = s;
        buf.samples[i * 2 + 1] = s;
    }
    return buf;
}

void testWavAndMiniaudioDecodeRoundTrip() {
    const auto tempPath = std::filesystem::temp_directory_path() / "overdose_test_roundtrip.wav";
    const auto src = makeConstantBuffer(44100, 256, 0.25f);

    const auto writeRes = overdose::AudioDecoder::writeWavFile(tempPath, src);
    expect(writeRes.ok, "WAV write should succeed");

    overdose::AudioBuffer decoded;
    const auto readRes = overdose::AudioDecoder::decodeFile(tempPath, decoded);
    std::error_code ec;
    std::filesystem::remove(tempPath, ec);

    expect(readRes.ok, "miniaudio decodeFile should succeed on WAV");
    expect(decoded.format.sampleRate == 44100, "Decoded sample rate must preserve native 44100 Hz");
    expect(decoded.format.channels == 2, "Decoded channel count must match");
    expect(decoded.frameCount() == 256, "Decoded frame count must match");
    expect(near(decoded.samples[0], 0.25f), "Decoded PCM sample must match");
}

void testSoxResampler() {
    overdose::Resampler resampler(overdose::ResamplerQuality::SoxVeryHigh);
#ifdef OVERDOSE_WITH_SOXR
    expect(resampler.hasSoxBackend(), "libsoxr backend must be active when OVERDOSE_WITH_SOXR=1");
#endif

    // Upsample 44.1 kHz -> 48 kHz (1 kHz sine wave)
    const auto srcUp = makeSineBuffer(44100, 4410, 1000.0, 0.8f);
    overdose::AudioBuffer dstUp;
    expect(resampler.process(srcUp, 48000, dstUp).ok, "44.1kHz -> 48kHz SoX VHQ resampling should succeed");
    expect(dstUp.format.sampleRate == 48000, "Target sample rate must be 48000");
    expect(dstUp.frameCount() >= 4790 && dstUp.frameCount() <= 4810, "Resampled frame count should be ~4800");

    // Check steady-state RMS in the middle of the buffer (away from filter edge transients)
    double sumSq = 0.0;
    std::size_t count = 0;
    for (std::size_t f = 1000; f < 3800; ++f) {
        const float s = dstUp.samples[f * 2];
        sumSq += static_cast<double>(s) * static_cast<double>(s);
        ++count;
    }
    const float rms = static_cast<float>(std::sqrt(sumSq / static_cast<double>(count)));
    const float expectedRms = 0.8f / std::sqrt(2.0f);
    expect(near(rms, expectedRms, 0.02f), "SoX VHQ resampled sine RMS must match input sine RMS");

    // Downsample Hi-Res 96 kHz -> 48 kHz
    const auto srcDown = makeConstantBuffer(96000, 9600, 0.5f);
    overdose::AudioBuffer dstDown;
    expect(resampler.process(srcDown, 48000, dstDown).ok, "96kHz -> 48kHz downsample should succeed");
    expect(dstDown.frameCount() >= 4790 && dstDown.frameCount() <= 4810, "Downsampled frame count should be ~4800");
    expect(near(dstDown.samples[2400 * 2], 0.5f, 1e-3f), "Steady-state DC level must stay 0.5 after 96->48kHz SoX");
}

void testStemMixerPresets() {
    overdose::AudioEngine engine(48000);

    overdose::StemPack pack;
    pack.format = {48000, 2, 32};
    pack.stems[static_cast<std::size_t>(overdose::StemId::Vocals)] = makeConstantBuffer(48000, 128, 0.10f);
    pack.stems[static_cast<std::size_t>(overdose::StemId::Drums)]  = makeConstantBuffer(48000, 128, 0.20f);
    pack.stems[static_cast<std::size_t>(overdose::StemId::Bass)]   = makeConstantBuffer(48000, 128, 0.30f);
    pack.stems[static_cast<std::size_t>(overdose::StemId::Other)]  = makeConstantBuffer(48000, 128, 0.15f);
    pack.ready = true;

    expect(engine.loadStemPack(std::move(pack)).ok, "Loading StemPack should succeed");
    expect(engine.isStemModeActive(), "Stem mode should be active");

    std::vector<float> out(64 * 2, 0.0f);

    engine.stemMixer().applyPreset(overdose::StemPreset::Original);
    engine.seekFrame(0);
    engine.play();
    expect(engine.render(out.data(), 64) == 64, "Should render 64 frames");
    expect(near(out[0], 0.75f), "Original preset sum must be 0.75");

    engine.stemMixer().applyPreset(overdose::StemPreset::Instrumental);
    engine.seekFrame(0);
    engine.render(out.data(), 64);
    expect(near(out[0], 0.65f), "Instrumental (Minus) preset must mute vocals");

    engine.stemMixer().applyPreset(overdose::StemPreset::Acapella);
    engine.seekFrame(0);
    engine.render(out.data(), 64);
    expect(near(out[0], 0.10f), "Acapella preset must solo vocals");

    engine.stemMixer().applyPreset(overdose::StemPreset::RhythmSection);
    engine.seekFrame(0);
    engine.render(out.data(), 64);
    expect(near(out[0], 0.50f), "RhythmSection preset must solo drums + bass");
}

void testStemCache() {
    const auto cacheRoot = std::filesystem::temp_directory_path() / "overdose_test_stem_cache";
    std::error_code ec;
    std::filesystem::remove_all(cacheRoot, ec);

    overdose::StemSeparationConfig cfg;
    cfg.cacheDir = cacheRoot;
    overdose::StemSeparator separator(cfg);

    overdose::StemPack src;
    src.format = {48000, 2, 32};
    src.stems[static_cast<std::size_t>(overdose::StemId::Vocals)] = makeConstantBuffer(48000, 64, 0.42f);
    src.ready = true;

    expect(separator.saveToCache("track_demo_01", src).ok, "Saving stem cache should succeed");

    overdose::StemPack loaded;
    expect(separator.loadFromCache("track_demo_01", loaded).ok, "Loading stem cache should succeed");
    expect(loaded.ready, "Loaded StemPack should be ready");
    expect(near(loaded.stems[static_cast<std::size_t>(overdose::StemId::Vocals)].samples[0], 0.42f),
           "Cached vocals stem sample must match");

    std::filesystem::remove_all(cacheRoot, ec);
}

void testDesktopDeviceEnumeration() {
#ifdef OVERDOSE_WITH_DESKTOP_AUDIO
    const auto devices = overdose::DesktopAudioOutput::listPlaybackDevices();
    std::cout << "[INFO] Desktop playback devices enumerated: " << devices.size() << "\n";
#endif
}

} // namespace

int main() {
    testWavAndMiniaudioDecodeRoundTrip();
    testSoxResampler();
    testStemMixerPresets();
    testStemCache();
    testDesktopDeviceEnumeration();
    std::cout << "[PASS] All Overdose core unit tests passed.\n";
    return 0;
}
