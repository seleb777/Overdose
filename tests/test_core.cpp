#include "overdose/audio_engine.hpp"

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

void testWavRoundTrip() {
    const auto tempPath = std::filesystem::temp_directory_path() / "overdose_test_roundtrip.wav";
    const auto src = makeConstantBuffer(44100, 256, 0.25f);

    const auto writeRes = overdose::AudioDecoder::writeWavFile(tempPath, src);
    expect(writeRes.ok, "WAV write should succeed");

    overdose::AudioBuffer decoded;
    const auto readRes = overdose::AudioDecoder::decodeFile(tempPath, decoded);
    std::error_code ec;
    std::filesystem::remove(tempPath, ec);

    expect(readRes.ok, "WAV decode should succeed");
    expect(decoded.format.sampleRate == 44100, "Decoded sample rate must match");
    expect(decoded.format.channels == 2, "Decoded channel count must match");
    expect(decoded.frameCount() == 256, "Decoded frame count must match");
    expect(near(decoded.samples[0], 0.25f), "Decoded PCM sample must match");
}

void testResampler() {
    const auto src = makeConstantBuffer(44100, 4410, 0.5f);
    overdose::Resampler resampler(overdose::ResamplerQuality::HighCubic);
    overdose::AudioBuffer dst;
    const auto res = resampler.process(src, 48000, dst);

    expect(res.ok, "Resampling 44.1kHz -> 48kHz should succeed");
    expect(dst.format.sampleRate == 48000, "Target sample rate must be 48000");
    expect(dst.frameCount() == 4800, "Resampled frame count should be 4800 for 0.1s");
    expect(near(dst.samples[100], 0.5f, 1e-3f), "DC level must remain 0.5 after cubic resampling");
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

    // Original: 0.10 + 0.20 + 0.30 + 0.15 = 0.75
    engine.stemMixer().applyPreset(overdose::StemPreset::Original);
    engine.seekFrame(0);
    engine.play();
    expect(engine.render(out.data(), 64) == 64, "Should render 64 frames");
    expect(near(out[0], 0.75f), "Original preset sum must be 0.75");

    // Instrumental (Minus): 0.20 + 0.30 + 0.15 = 0.65
    engine.stemMixer().applyPreset(overdose::StemPreset::Instrumental);
    engine.seekFrame(0);
    engine.render(out.data(), 64);
    expect(near(out[0], 0.65f), "Instrumental (Minus) preset must mute vocals");

    // Acapella: 0.10
    engine.stemMixer().applyPreset(overdose::StemPreset::Acapella);
    engine.seekFrame(0);
    engine.render(out.data(), 64);
    expect(near(out[0], 0.10f), "Acapella preset must solo vocals");

    // Rhythm section (Bass + Drums): 0.20 + 0.30 = 0.50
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

} // namespace

int main() {
    testWavRoundTrip();
    testResampler();
    testStemMixerPresets();
    testStemCache();
    std::cout << "[PASS] All Overdose core unit tests passed.\n";
    return 0;
}
