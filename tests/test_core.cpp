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

float bufferRms(const overdose::AudioBuffer& buf) {
    if (buf.samples.empty()) return 0.0f;
    double sq = 0.0;
    for (float s : buf.samples) sq += static_cast<double>(s) * static_cast<double>(s);
    return static_cast<float>(std::sqrt(sq / static_cast<double>(buf.samples.size())));
}

void testWavAndMiniaudioDecodeRoundTrip() {
    const auto tempPath = std::filesystem::temp_directory_path() / "overdose_test_roundtrip.wav";
    const auto src = makeConstantBuffer(44100, 256, 0.25f);

    expect(overdose::AudioDecoder::writeWavFile(tempPath, src).ok, "WAV write should succeed");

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

    const auto srcUp = makeSineBuffer(44100, 4410, 1000.0, 0.8f);
    overdose::AudioBuffer dstUp;
    expect(resampler.process(srcUp, 48000, dstUp).ok, "44.1kHz -> 48kHz SoX VHQ resampling should succeed");
    expect(dstUp.format.sampleRate == 48000, "Target sample rate must be 48000");
    expect(dstUp.frameCount() >= 4790 && dstUp.frameCount() <= 4810, "Resampled frame count should be ~4800");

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
}

void testDeclickSeekAndStemMixerPresets() {
    overdose::AudioEngine engine(48000);

    overdose::StemPack pack;
    pack.format = {48000, 2, 32};
    pack.stems[static_cast<std::size_t>(overdose::StemId::Vocals)] = makeConstantBuffer(48000, 1024, 0.10f);
    pack.stems[static_cast<std::size_t>(overdose::StemId::Drums)]  = makeConstantBuffer(48000, 1024, 0.20f);
    pack.stems[static_cast<std::size_t>(overdose::StemId::Bass)]   = makeConstantBuffer(48000, 1024, 0.30f);
    pack.stems[static_cast<std::size_t>(overdose::StemId::Other)]  = makeConstantBuffer(48000, 1024, 0.15f);
    pack.ready = true;

    expect(engine.loadStemPack(std::move(pack)).ok, "Loading StemPack should succeed");
    expect(engine.isStemModeActive(), "Stem mode should be active");

    std::vector<float> out(512 * 2, 0.0f);

    // Original: first frame ramps up gently (de-click), steady-state after ~288 frames == 0.75
    engine.stemMixer().applyPreset(overdose::StemPreset::Original);
    engine.seekFrame(0);
    engine.play();
    expect(engine.render(out.data(), 512) == 512, "Should render 512 frames");
    expect(out[0] < 0.05f, "De-click fade-in must ramp gently on frame 0 after seek");
    expect(near(out[400 * 2], 0.75f), "Original preset steady-state sum must be 0.75");

    // Instrumental (Minus): 0.20 + 0.30 + 0.15 = 0.65
    engine.stemMixer().applyPreset(overdose::StemPreset::Instrumental);
    engine.seekFrame(0);
    engine.render(out.data(), 512);
    expect(near(out[400 * 2], 0.65f), "Instrumental (Minus) preset must mute vocals");

    // Acapella: 0.10
    engine.stemMixer().applyPreset(overdose::StemPreset::Acapella);
    engine.seekFrame(0);
    engine.render(out.data(), 512);
    expect(near(out[400 * 2], 0.10f), "Acapella preset must solo vocals");

    // Rhythm section (Bass + Drums): 0.20 + 0.30 = 0.50
    engine.stemMixer().applyPreset(overdose::StemPreset::RhythmSection);
    engine.seekFrame(0);
    engine.render(out.data(), 512);
    expect(near(out[400 * 2], 0.50f), "RhythmSection preset must solo drums + bass");
}

void testPlaybackSpeedModes() {
    overdose::AudioEngine engine(48000);
    expect(engine.loadBuffer(makeConstantBuffer(48000, 4800, 0.4f)).ok, "Load buffer for speed test");

    std::vector<float> out(512 * 2, 0.0f);

    // Pitch-preserving 1.5x speed: rendering 512 output frames advances cursor by ~768 source frames
    engine.setPreservePitch(true);
    engine.setPlaybackSpeed(1.5f);
    engine.seekFrame(0);
    engine.play();
    expect(engine.render(out.data(), 512) == 512, "OLA 1.5x should render 512 frames");
    expect(engine.cursorFrame() >= 760 && engine.cursorFrame() <= 776, "1.5x speed must advance cursor by ~768 frames");
    expect(near(out[400 * 2], 0.4f, 0.03f), "OLA pitch-lock must maintain steady amplitude");

    // Varispeed 0.75x (Slowed)
    engine.setPreservePitch(false);
    engine.setPlaybackSpeed(0.75f);
    engine.seekFrame(0);
    engine.play();
    expect(engine.render(out.data(), 512) == 512, "Varispeed 0.75x should render 512 frames");
    expect(engine.cursorFrame() >= 380 && engine.cursorFrame() <= 388, "0.75x speed must advance cursor by ~384 frames");
}

void testStemSeparationTiers() {
    // Build a 0.25s test mix: 70 Hz Bass + 1200 Hz center Vocals + 400 Hz stereo-panned Other
    overdose::AudioBuffer mix;
    mix.format = {48000, 2, 32};
    const std::size_t frames = 12000;
    mix.samples.resize(frames * 2);
    constexpr double kTwoPi = 6.28318530717958647692;
    for (std::size_t i = 0; i < frames; ++i) {
        const double t = static_cast<double>(i) / 48000.0;
        const float bass = 0.35f * static_cast<float>(std::sin(kTwoPi * 70.0 * t));
        const float vox  = 0.30f * static_cast<float>(std::sin(kTwoPi * 1200.0 * t));
        const float instL = 0.25f * static_cast<float>(std::sin(kTwoPi * 400.0 * t));
        const float instR = -instL; // Pure stereo side signal
        mix.samples[i * 2 + 0] = bass + vox + instL;
        mix.samples[i * 2 + 1] = bass + vox + instR;
    }

    const overdose::StemQualityTier tiers[] = {
        overdose::StemQualityTier::Eco,
        overdose::StemQualityTier::Balanced,
        overdose::StemQualityTier::Studio
    };

    for (auto tier : tiers) {
        overdose::StemSeparationConfig cfg;
        cfg.quality = tier;
        overdose::StemSeparator sep(cfg);
        overdose::StemPack pack;
        expect(sep.separate(mix, pack).ok, "Stem separation must succeed for all quality tiers");
        expect(pack.ready, "Separated StemPack must be ready");
        const float bassRms = bufferRms(pack.stems[static_cast<std::size_t>(overdose::StemId::Bass)]);
        const float voxRms  = bufferRms(pack.stems[static_cast<std::size_t>(overdose::StemId::Vocals)]);
        expect(bassRms > 0.08f, "Bass stem must capture low-frequency energy");
        expect(voxRms > 0.05f, "Vocals stem must capture centered vocal energy");
    }
}

void testStemCache() {
    const auto cacheRoot = std::filesystem::temp_directory_path() / "overdose_test_stem_cache";
    std::error_code ec;
    std::filesystem::remove_all(cacheRoot, ec);

    overdose::StemSeparationConfig cfg;
    cfg.cacheDir = cacheRoot;
    cfg.quality = overdose::StemQualityTier::Studio;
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

void testStreamingAndWaveformAndAiStaging() {
    const auto tempWav = std::filesystem::temp_directory_path() / "overdose_test_stream.wav";
    const auto src = makeSineBuffer(44100, 22050, 440.0, 0.5f); // 0.5s stereo
    expect(overdose::AudioDecoder::writeWavFile(tempWav, src).ok, "Write WAV for streaming test");

    // 1. Waveform peaks extraction
    std::vector<float> peaks;
    expect(overdose::AudioDecoder::extractWaveformPeaks(tempWav, 32, peaks).ok, "extractWaveformPeaks must succeed");
    expect(peaks.size() == 32, "Waveform peaks count must match barCount");
    expect(peaks[10] >= 0.08f && peaks[10] <= 1.0f, "Waveform peaks must be normalized to [0.08, 1.0]");

    // 2. Instant streaming playback + seek
    overdose::AudioEngine engine(48000);
    expect(engine.loadTrack(tempWav).ok, "Streaming loadTrack must succeed");
    expect(engine.isStreamingMode(), "Engine must enter streaming mode on loadTrack");
    expect(engine.totalFrames() >= 23800 && engine.totalFrames() <= 24200, "Estimated 48kHz totalFrames must be ~24000");

    std::vector<float> out(512 * 2, 0.0f);
    engine.play();
    const std::size_t r1 = engine.render(out.data(), 512);
    expect(r1 == 512, "Streaming render must deliver 512 frames");
    expect(out[0] < 0.05f, "Streaming start must de-click ramp gently");

    engine.seekFrame(12000);
    expect(engine.cursorFrame() == 12000, "Seek cursor must update to 12000");

    // 3. AI HTDemucs planar chunk round-trip
    std::size_t aiFrames = 0;
    expect(engine.prepareAiMix44100(tempWav, aiFrames).ok, "prepareAiMix44100 must succeed");
    expect(aiFrames == 22050, "AI staging rate must be 44100 Hz");

    constexpr std::size_t kChunk = 8192;
    std::vector<float> inPlanar(2 * kChunk, 0.0f);
    expect(engine.readAiChunkPlanar(0, kChunk, inPlanar.data()), "readAiChunkPlanar must succeed");

    // Mock ONNX output [4, 2, kChunk] where 0=Drums, 1=Bass, 2=Other, 3=Vocals
    std::vector<float> mockOut(4 * 2 * kChunk, 0.0f);
    for (std::size_t i = 0; i < kChunk; ++i) {
        mockOut[3 * 2 * kChunk + i] = 0.25f;
        mockOut[3 * 2 * kChunk + kChunk + i] = 0.25f;
    }
    expect(engine.accumulateAiChunkPlanar(0, kChunk, 1024, mockOut.data()), "accumulateAiChunkPlanar must succeed");
    expect(engine.accumulateAiChunkPlanar(kChunk - 1024, kChunk, 1024, mockOut.data()), "overlap accumulate must succeed");
    expect(engine.accumulateAiChunkPlanar(2 * (kChunk - 1024), kChunk, 1024, mockOut.data()), "tail accumulate must succeed");

    const auto aiCache = std::filesystem::temp_directory_path() / "overdose_test_ai_cache";
    std::error_code ec;
    std::filesystem::remove_all(aiCache, ec);
    expect(engine.finalizeAiStems(aiCache, "unit_ai_01").ok, "finalizeAiStems must succeed");
    expect(engine.isStemModeActive(), "Stem mode must activate after finalizeAiStems");

    engine.stemMixer().applyPreset(overdose::StemPreset::Acapella);
    engine.seekFrame(1000);
    engine.play();
    expect(engine.render(out.data(), 512) == 512, "Render finalized AI vocals stem");
    expect(near(out[400 * 2], 0.25f, 0.02f), "Finalized ONNX index 3 must map to Vocals stem (0.25)");

    expect(engine.loadCachedAiStems(aiCache, "unit_ai_01").ok, "loadCachedAiStems must succeed");

    std::filesystem::remove_all(aiCache, ec);
    std::filesystem::remove(tempWav, ec);
}

void testEqualizer() {
    auto signal = makeSineBuffer(48000, 48000, 1000, .1f);
    auto pcm = signal.samples;
    overdose::Equalizer eq;
    eq.process(pcm.data(), signal.frameCount(), 2);
    expect(pcm == signal.samples, "Disabled EQ preserves float samples exactly");
    eq.set(eq.design(48000, true, 0, {0, 0, 6, 0, 0}));
    eq.process(pcm.data(), signal.frameCount(), 2);
    double wet = 0, dry = 0;
    for (std::size_t i = 48000; i < pcm.size(); ++i) {
        wet += pcm[i] * pcm[i];
        dry += signal.samples[i] * signal.samples[i];
    }
    const double db = 10 * std::log10(wet / dry);
    std::cout << "1 kHz EQ gain: " << db << " dB\n";
    expect(std::abs(db - 6) < .01, "1 kHz gain matches design");
    pcm = signal.samples;
    eq.set(eq.design(48000, true, -6, {}));
    eq.process(pcm.data(), 512, 2);
    expect(near(pcm[984], .05f, .001f), "Preamp attenuates");
    eq.set(eq.design(48000, true, 0, {12, 12, 12, 12, 12}));
    eq.reset();
    pcm.assign(2048, 1.f);
    eq.process(pcm.data(), 1024, 2);
    for (float x : pcm) expect(std::isfinite(x) && std::abs(x) <= 1, "Overload bounded");
    eq.set(eq.design(48000, false, -6, {}));
    eq.process(pcm.data(), 256, 2);
    pcm = signal.samples;
    eq.process(pcm.data(), signal.frameCount(), 2);
    expect(pcm == signal.samples, "Live bypass exact after transition");
}

void testStreamIntegrity() {
    const auto path = std::filesystem::temp_directory_path() / "overdose_test_seek.wav";
    {
        auto src = makeConstantBuffer(48000, 48000, .25f);
        src.format.channels = 1;
        src.samples.resize(48000);
        std::fill(src.samples.begin() + 24000, src.samples.end(), -.5f);
        expect(overdose::AudioDecoder::writeWavFile(path, src).ok, "Mono fixture");
        overdose::AudioEngine e;
        expect(e.loadTrack(path).ok && e.outputChannels() == 2, "Stereo output contract");
        e.play();
        std::vector<float> out(1026, 9);
        e.render(out.data(), 512);
        expect(out[1024] == 9 && near(out[1022], .25f) && out[1022] == out[1023], "Stereo bounds");
        for (int i = 0; i < 80; ++i) e.seekFrame(i % 2 ? 30000 : 1000);
        std::size_t got = 0;
        for (int i = 0; i < 500 && !got; ++i) {
            got = e.render(out.data(), 512);
            if (!got) std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        expect(got == 512 && near(out[1022], -.5f) && e.cursorFrame() == 30512, "No stale PCM after seek");
    }
#ifdef OVERDOSE_WITH_SOXR
    for (auto rate : {44100, 96000, 192000}) {
        auto src = makeSineBuffer(rate, rate, 1000, .2f);
        expect(overdose::AudioDecoder::writeWavFile(path, src).ok, "SRC fixture");
        overdose::AudioEngine e;
        expect(e.loadTrack(path).ok, "Open SRC fixture");
        e.play();
        std::vector<float> out(512);
        std::size_t count = 0;
        for (int i = 0; i < 1500 && e.state() == overdose::PlaybackState::Playing; ++i) {
            auto n = e.render(out.data(), 256);
            count += n;
            if (!n) std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        std::cout << rate << " Hz -> " << count << " frames\n";
        expect(count == 48000 && !e.streamFailed(), "Drain all resampled PCM");
    }
#endif
    std::filesystem::remove(path);
}

void testSpeedTransitionAndPause() {
    const auto path = std::filesystem::temp_directory_path() / "overdose-speed.wav";
    auto src = makeConstantBuffer(48000, 48000, .6f);
    std::fill_n(src.samples.begin(), 3000, -.2f);
    expect(overdose::AudioDecoder::writeWavFile(path, src).ok, "Speed fixture");
    overdose::AudioEngine e;
    expect(e.loadTrack(path).ok, "Load speed fixture");
    e.setPlaybackSpeed(.75f);
    e.play();
    std::array<float, 1024> out{};
    expect(e.render(out.data(), 512) == 512, "Pitch playback");
    e.setPlaybackSpeed(1.f);
    expect(e.render(out.data(), 512) == 512 && near(out.back(), -.2f), "Do not skip prefetch on speed reset");
    e.pause();
    const auto paused = e.cursorFrame();
    expect(!e.render(out.data(), 512) && e.cursorFrame() == paused, "Pause freezes transport");
    for (auto sample : out) expect(sample == 0, "Pause clears entire block");
    e.play();
    expect(e.render(out.data(), 512) == 512, "Resume");
    e.stop();
    std::filesystem::remove(path);
}

void testConcurrentControl() {
    const auto path = std::filesystem::temp_directory_path() / "overdose-stress.wav";
    expect(overdose::AudioDecoder::writeWavFile(path, makeConstantBuffer(44100, 150000, .1f)).ok, "Stress fixture");
    overdose::AudioEngine e;
    expect(e.loadTrack(path).ok, "Load stress fixture");
    std::atomic<bool> done{false};
    std::thread audio([&] {
        std::array<float, 386> pcm{};
        pcm[384] = 5.f;
        while (!done) {
            e.render(pcm.data(), 192);
            expect(pcm[384] == 5.f, "Transport must not overwrite next buffer");
            for (float sample : pcm) expect(std::isfinite(sample), "Finite PCM under concurrent control");
            std::this_thread::yield();
        }
    });
    for (unsigned i = 0; i < 100; ++i) {
        if (i % 10 == 0) expect(e.loadTrack(path).ok, "Concurrent replacement");
        e.play();
        e.seekFrame(i * 480);
        e.setPlaybackSpeed(i % 2 ? .5f : 2.f);
        e.configureEq(i % 2, -3, {0, 3, 0, 0, -6});
        if (i % 3 == 0) e.pause();
    }
    done = true;
    audio.join();
    std::filesystem::remove(path);
}

int main() {
    testSpeedTransitionAndPause();
    testConcurrentControl();
    testEqualizer();
    testStreamIntegrity();
    testWavAndMiniaudioDecodeRoundTrip();
    testSoxResampler();
    testDeclickSeekAndStemMixerPresets();
    testPlaybackSpeedModes();
    testStemSeparationTiers();
    testStemCache();
    testStreamingAndWaveformAndAiStaging();
    std::cout << "[PASS] All Overdose core unit tests passed.\n";
    return 0;
}
