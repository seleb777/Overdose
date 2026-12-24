#include "overdose/audio_engine.hpp"
#include "overdose/audio_output.hpp"
#include "overdose/spectrum.hpp"

#include <algorithm>
#include <chrono>
#include <thread>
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
    expect(!engine.finalizeAiStems({}, {}).ok, "partial AI output must not enter cache");
    expect(!engine.accumulateAiChunkPlanar(kChunk, kChunk, 1024, mockOut.data()), "reject missing overlap");
    std::fill(mockOut.begin() + 6 * kChunk, mockOut.end(), 0.75f);
    expect(engine.accumulateAiChunkPlanar(kChunk - 1024, kChunk, 1024, mockOut.data()), "overlap accumulate must succeed");
    expect(engine.accumulateAiChunkPlanar(2 * (kChunk - 1024), kChunk, 1024, mockOut.data()), "tail accumulate must succeed");

    expect(!engine.accumulateAiChunkPlanar(3 * (kChunk - 1024), kChunk, 1024, mockOut.data()),
           "reject redundant tail");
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

    // Check at the native output rate, after the 6 ms fade.
    engine.seekFrame(static_cast<std::size_t>((kChunk - 1024 + 512) * engine.outputSampleRate() / 44100) - 400);
    expect(engine.render(out.data(), 512) == 512, "render overlap");
    expect(near(out[800], 0.5f, 0.003f) && near(out[801], 0.5f, 0.003f), "smooth stereo crossfade");
    engine.seekFrame(static_cast<std::size_t>((kChunk - 1024 + 256) * engine.outputSampleRate() / 44100) - 400);
    expect(engine.render(out.data(), 512) == 512 && near(out[800], 0.328125f, 0.002f),
           "quarter overlap follows smoothstep");
    engine.seekFrame(engine.totalFrames() - 512);
    expect(engine.render(out.data(), 512) == 512 && near(out[800], 0.75f, 0.01f), "tail stays at unity");
    expect(engine.render(out.data(), 512) == 0, "reach end of stem playback");
    expect(engine.loadCachedAiStems(aiCache, "unit_ai_01").ok, "loadCachedAiStems must succeed");
    engine.play();
    expect(engine.render(out.data(), 512) == 512 && engine.cursorFrame() == 512,
           "one Play must rewind after loading cached stems at EOF");

    expect(engine.prepareAiMix44100(tempWav, aiFrames).ok, "prepare aligned windows");
    expect(engine.accumulateAiChunkPlanar(0, kChunk, 0, mockOut.data()) &&
           engine.accumulateAiChunkPlanar(6930, kChunk, 1262, mockOut.data()) &&
           engine.accumulateAiChunkPlanar(13858, kChunk, 1264, mockOut.data()) &&
           engine.finalizeAiStems({}, {}).ok, "variable overlaps end at last source frame");

    expect(engine.prepareAiMix44100(tempWav, aiFrames).ok, "reopen short track");
    std::vector<float> single(8 * aiFrames, 0.05f);
    expect(engine.accumulateAiChunkPlanar(0, aiFrames, aiFrames / 4, single.data()),
           "one full model window");
    expect(engine.finalizeAiStems({}, {}).ok, "no extra chunk needed at exact window length");
    engine.setPlaybackSpeed(1.25f);
    engine.setPreservePitch(false);
    engine.stemMixer().applyPreset(overdose::StemPreset::Original);
    engine.seekFrame(0);
    engine.play();
    expect(engine.render(out.data(), 512) == 512 && near(out[800], 0.2f, 0.002f), "all stems at 1.25x");
    engine.stemMixer().applyPreset(overdose::StemPreset::Acapella);
    expect(engine.render(out.data(), 512) == 512 && near(out[800], 0.05f, 0.002f), "solo updates next block");

    std::filesystem::remove_all(aiCache, ec);
    std::filesystem::remove(tempWav, ec);
}

namespace {
std::size_t drain(overdose::AudioEngine& engine) {
    std::size_t total = 0;
    float block[512]{};
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::seconds(5);
    while (engine.state() == overdose::PlaybackState::Playing) {
        expect(std::chrono::steady_clock::now() < deadline, "render should reach EOF");
        const auto n = engine.render(block, 256);
        total += n;
        if (!n) std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return total;
}

void testRepeatedTrackSwitch() {
    using namespace overdose;
    const auto a = std::filesystem::temp_directory_path() / "overdose_switch_a.wav";
    const auto b = std::filesystem::temp_directory_path() / "overdose_switch_b.wav";
    expect(AudioDecoder::writeWavFile(a, makeConstantBuffer(48000, 48000, 0.25f)).ok &&
           AudioDecoder::writeWavFile(b, makeConstantBuffer(48000, 12000, -0.25f)).ok,
           "write alternating tracks");
    {
        AudioEngine engine(48000);
        StemPack stems;
        stems.ready = true;
        stems.format = {48000, 2, 32};
        for (auto& stem : stems.stems) stem = makeConstantBuffer(48000, 4096, -0.05f);
        expect(engine.loadStemPack(std::move(stems)).ok && engine.isStemModeActive(), "start with stems");
        float block[1024];
        for (int i = 0; i < 32; ++i) {
            const float sign = i % 2 ? -1.0f : 1.0f;
            engine.pause();
            expect(engine.loadTrack(i % 2 ? b : a).ok, "switch with unread audio buffered");
            expect(!engine.isStemModeActive(), "switching tracks must retire the previous stems");
            expect(engine.cursorFrame() == 0 && engine.totalFrames() == (i % 2 ? 12000u : 48000u),
                   "new track position and duration");
            engine.play();
            expect(engine.render(block, 512) == 512, "first block after switch");
            for (float sample : block) {
                expect(sample * sign >= 0.0f, "previous track leaked through reused storage");
            }
            expect(near(block[1023], sign * 0.25f), "new track reaches unity after fade");
            engine.pause();
            expect(!engine.hasEnded(), "pause must not advance the playback queue");
            engine.play();
            expect(engine.render(block, 512) == 512 && engine.cursorFrame() == 1024 &&
                   near(block[1023], sign * 0.25f), "pause and resume on new track");
        }
    }
    std::filesystem::remove(a);
    std::filesystem::remove(b);
}

void testStreamBoundaries() {
    using namespace overdose;
    const auto path = std::filesystem::temp_directory_path() / "overdose_stream_edges.wav";
    for (unsigned rate : {8000u, 16000u, 22050u, 32000u, 44100u, 48000u,
                          88200u, 96000u, 176400u, 192000u, 384000u}) {
        expect(AudioDecoder::writeWavFile(path, makeConstantBuffer(rate, 2 * rate, 0.25f)).ok, "write rate test");
        for (auto quality : {StreamQuality::HQ, StreamQuality::VHQ}) {
            AudioEngine engine(48000);
            expect(engine.loadTrack(path, quality).ok, "load rate test");
            engine.play();
            expect(drain(engine) == 96000, "resampling must preserve the complete two seconds");
            expect(engine.hasEnded(), "natural EOF must be visible to the playback queue");
            engine.seekFrame(0);
            expect(!engine.hasEnded(), "seek clears natural EOF");
        }
    }

#ifdef OVERDOSE_WITH_SOXR
    // The filter's impulse response distinguishes HQ from VHQ even with float output.
    for (unsigned rate : {44100u, 48000u}) {
        auto impulse = makeConstantBuffer(rate, 16000, 0.0f);
        impulse.samples[2 * 1500] = 0.5f;
        expect(AudioDecoder::writeWavFile(path, impulse).ok, "write resampler impulse");
        AudioBuffer decoded;
        expect(AudioDecoder::decodeFile(path, decoded).ok, "read resampler impulse");
        AudioBuffer reference;
        Resampler vhq(ResamplerQuality::SoxVeryHigh);
        expect(vhq.process(decoded, 48000, reference).ok, "render VHQ reference");
        AudioEngine engine(48000);
        std::vector<float> standard(4096 * 2), high(4096 * 2);
        expect(engine.loadTrack(path).ok, "load default HQ");
        engine.play();
        expect(engine.render(standard.data(), 4096) == 4096, "render HQ");
        expect(engine.loadTrack(path, StreamQuality::VHQ).ok, "reopen same track in VHQ");
        engine.play();
        expect(engine.render(high.data(), 4096) == 4096, "render VHQ");
        for (std::size_t i = 0; i < high.size(); ++i)
            expect(near(high[i], reference.samples[i], 1e-6f), "stream must match VHQ reference");
        if (rate == 48000) expect(standard == high, "matching rates must bypass both filters");
        else expect(standard != high, "VHQ must change the conversion filter");
    }
#endif

    auto mono = makeConstantBuffer(48000, 24000, 0.25f);
    mono.format.channels = 1;
    std::fill(mono.samples.begin() + 24000, mono.samples.end(), -0.25f);
    expect(AudioDecoder::writeWavFile(path, mono).ok, "write mono");
    for (float speed : {0.5f, 0.75f, 1.0f, 1.25f, 1.5f, 2.0f}) {
        AudioEngine engine(48000);
        expect(engine.loadTrack(path).ok && engine.outputChannels() == 2, "stereo output for mono track");
        engine.setPlaybackSpeed(speed);
        engine.play();
        expect(drain(engine) == static_cast<std::size_t>(48000 / speed), "pitch lock must render the last window");
        engine.play();
        expect(drain(engine) == static_cast<std::size_t>(48000 / speed), "play after EOF rewinds");
    }
    {
        AudioEngine engine;
        expect(engine.loadTrack(path).ok, "load seek test");
        float out[1024];
        std::fill_n(out, 1024, 5.f);
        engine.play();
        expect(engine.render(out, 512) == 512, "first block");
        for (size_t i = 0; i < 1024; i += 2)
            expect(out[i] == out[i+1] && out[i] <= 0.25f, "mono should fill both channels");
        engine.seekFrame(3000);
        engine.seekFrame(36000);
        bool heard = false;
        for (int retry = 0; retry < 500 && !heard; ++retry) {
            if (engine.render(out, 512)) {
                expect(near(out[800], -0.25f), "stale samples after seek");
                heard = true;
            } else {
                expect(engine.cursorFrame() == 36000 && out[800] == 0, "pre-seek silence must not advance cursor");
                std::this_thread::sleep_for(std::chrono::milliseconds(2));
            }
        }
        expect(heard, "seek should resume playback");
    }
    {
        AudioEngine engine;
        auto ramp = makeConstantBuffer(48000, 48000, 0);
        for (size_t i = 0; i < 48000; ++i) ramp.samples[2*i] = ramp.samples[2*i+1] = i / 96000.f;
        expect(AudioDecoder::writeWavFile(path, ramp).ok && engine.loadTrack(path).ok, "load ramp");
        engine.setPlaybackSpeed(1.5f);
        engine.play();
        float out[1024];
        expect(engine.render(out, 512) == 512, "prefetch ramp");
        engine.setPlaybackSpeed(1.f);
        expect(engine.render(out, 512) == 512 && std::lround(out[0] * 96000.f) == 768, "lost prefetched samples");
    }
    std::filesystem::remove(path);
}

void testStudioUnityGain() {
    using namespace overdose;
    auto tone = makeSineBuffer(48000, 48000, 440, 0.25f);
    StemSeparationConfig cfg;
    cfg.quality = StemQualityTier::Studio;
    StemPack pack;
    expect(StemSeparator(cfg).separate(tone, pack).ok, "studio separation");
    double ref = 0, error = 0;
    for (size_t i = 8192; i < 88000; ++i) {
        double sum = 0;
        for (const auto& stem : pack.stems) sum += stem.samples[i];
        double d = sum - tone.samples[i];
        error += d * d;
        ref += tone.samples[i] * tone.samples[i];
    }
    expect(std::sqrt(error/ref) < 0.001, "Studio stem sum must reconstruct steady sine");
}
} // namespace

void testSpectrum() {
    overdose::Spectrum meter;
    for (float v : meter.read(48000)) expect(v == 0.f, "silence gives a flat spectrum");
    int last = -1;
    for (double hz : {94., 1000., 8000.}) {
        auto source = makeSineBuffer(48000, overdose::Spectrum::length, hz, 0.6f);
        for (size_t i = 1; i < source.samples.size(); i += 2) source.samples[i] *= -1;
        meter.push(source.samples.data(), overdose::Spectrum::length);
        auto bins = meter.read(48000);
        const auto peak = std::max_element(bins.begin(), bins.end());
        expect(*peak > 0.75f && peak - bins.begin() > last, "ascending tones, opposite stereo phase");
        for (float v : bins) expect(v >= 0 && v <= 1, "spectrum range");
        last = static_cast<int>(peak - bins.begin());
    }
}

int main() {
    testSpectrum();
    testRepeatedTrackSwitch();
    testStreamBoundaries();
    testStudioUnityGain();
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
