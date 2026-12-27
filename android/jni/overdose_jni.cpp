#include "oboe_output.hpp"
#include "usb_output.hpp"
#include "overdose/audio_engine.hpp"

#include <jni.h>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace {

struct OverdoseAndroidSession {
    overdose::GaplessPlayer player;
    overdose::OboeAudioOutput output;
    overdose::UsbOutput usb{player};
    std::atomic<float> separationProgress{0.0f};

    explicit OverdoseAndroidSession(std::uint32_t sampleRate) : player(sampleRate), output(player) {}
};

OverdoseAndroidSession* fromHandle(jlong handle) noexcept {
    return reinterpret_cast<OverdoseAndroidSession*>(handle);
}

std::string jstringToStd(JNIEnv* env, jstring js) {
    if (js == nullptr) return {};
    const char* raw = env->GetStringUTFChars(js, nullptr);
    std::string out(raw ? raw : "");
    if (raw != nullptr) env->ReleaseStringUTFChars(js, raw);
    return out;
}

overdose::AudioBuffer buildDemoStem(std::uint32_t sampleRate, double seconds, double baseFreq, float amp, bool pulse) {
    overdose::AudioBuffer buf;
    buf.format = {sampleRate, 2, 32};
    const auto frames = static_cast<std::size_t>(sampleRate * seconds);
    buf.samples.resize(frames * 2);

    constexpr double kTwoPi = 6.28318530717958647692;
    for (std::size_t i = 0; i < frames; ++i) {
        const double t = static_cast<double>(i) / static_cast<double>(sampleRate);
        double env = 1.0;
        if (pulse) {
            const double beatPhase = std::fmod(t * 2.0, 1.0);
            env = std::exp(-beatPhase * 6.5);
        }
        const float s = static_cast<float>(amp * env * std::sin(kTwoPi * baseFreq * t));
        buf.samples[i * 2 + 0] = s;
        buf.samples[i * 2 + 1] = s;
    }
    return buf;
}

} // namespace

extern "C" {

JNIEXPORT jint JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeStartUsb(
    JNIEnv*, jobject, jlong handle, jint fd, jint endpoint, jint maxPacket) {
    auto* s = fromHandle(handle);
    if (!s || maxPacket <= 0) return EINVAL;
    s->output.stop();
    return s->usb.start(fd, endpoint, static_cast<unsigned>(maxPacket));
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeStopUsb(JNIEnv*, jobject, jlong handle) {
    if (auto* s = fromHandle(handle)) s->usb.stop();
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeUsbGain(JNIEnv*, jobject, jlong handle, jfloat db) {
    if (auto* s = fromHandle(handle)) s->usb.setGain(db);
}


JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeConfigureEq(
    JNIEnv* env, jobject, jlong handle, jboolean enabled, jfloat preamp, jfloatArray bands
) {
    auto* session = fromHandle(handle);
    if (!session || !bands || env->GetArrayLength(bands) != 5) return;
    overdose::Equalizer::Gains gains{};
    env->GetFloatArrayRegion(bands, 0, 5, gains.data());
    session->player.configureEq(enabled, preamp, gains);
}

JNIEXPORT jfloat JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativePeak(JNIEnv*, jobject, jlong handle) {
    auto* s = fromHandle(handle);
    return s ? s->player.active().peak() : 0;
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeFailed(JNIEnv*, jobject, jlong handle) {
    auto* s = fromHandle(handle);
    return s && s->player.active().streamFailed();
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeRunning(JNIEnv*, jobject, jlong handle) {
    auto* s = fromHandle(handle);
    return s && (s->usb.running() || s->output.isRunning());
}


JNIEXPORT jlong JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeCreate(JNIEnv*, jobject, jint sampleRate) {
    auto* session = new OverdoseAndroidSession(static_cast<std::uint32_t>(sampleRate));
    return reinterpret_cast<jlong>(session);
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    if (session != nullptr) {
        session->output.stop();
        delete session;
    }
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeStartOutput(JNIEnv*, jobject, jlong handle, jboolean exclusive) {
    auto* session = fromHandle(handle);
    if (session == nullptr) return JNI_FALSE;
    overdose::AudioOutputConfig cfg;
    cfg.sampleRate = session->player.active().outputSampleRate();
    cfg.channels = session->player.active().outputChannels();
    cfg.exclusiveMode = (exclusive == JNI_TRUE);
    return session->output.start(session->player.active(), cfg).ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeEnsureOutputStarted(JNIEnv*, jobject, jlong handle, jboolean exclusive) {
    auto* session = fromHandle(handle);
    if (session == nullptr) return JNI_FALSE;
    overdose::AudioOutputConfig cfg;
    cfg.sampleRate = session->player.active().outputSampleRate();
    cfg.channels = session->player.active().outputChannels();
    cfg.exclusiveMode = (exclusive == JNI_TRUE);
    return session->output.ensureStarted(session->player.active(), cfg).ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeStopOutput(JNIEnv*, jobject, jlong handle) {
    if (auto* session = fromHandle(handle)) {
        session->output.stop();
    }
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeLoadTrack(JNIEnv* env, jobject, jlong handle, jstring path, jint rate) try {
    auto* session = fromHandle(handle);
    if (session == nullptr || path == nullptr) return JNI_FALSE;
    if (rate > 0) session->player.active().setOutputSampleRate(rate);
    return session->player.active().loadTrack(jstringToStd(env, path), rate == 0).ok ? JNI_TRUE : JNI_FALSE;
} catch (const std::exception&) {
    return 0;
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativePrepareNext(JNIEnv* env, jobject, jlong handle, jstring path) try {
    auto* session = fromHandle(handle);
    return session && path && session->player.prepare(jstringToStd(env, path));
} catch (const std::exception&) {
    return JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeDiscardStandby(JNIEnv*, jobject, jlong handle) {
    if (auto* session = fromHandle(handle)) session->player.discardStandby();
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeArmNext(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    return session && session->player.arm();
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeTakeTransition(JNIEnv*, jobject, jlong handle, jboolean cancel) {
    auto* session = fromHandle(handle);
    return session && session->player.takeTransition(cancel);
}

JNIEXPORT jfloatArray JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeExtractWaveform(JNIEnv* env, jobject, jstring path, jint barCount) try {
    if (path == nullptr || barCount <= 0) {
        return env->NewFloatArray(0);
    }
    std::vector<float> peaks;
    const auto res = overdose::AudioDecoder::extractWaveformPeaks(
        jstringToStd(env, path),
        static_cast<std::size_t>(barCount),
        peaks
    );
    if (!res.ok || peaks.empty()) {
        return env->NewFloatArray(0);
    }
    jfloatArray out = env->NewFloatArray(static_cast<jsize>(peaks.size()));
    if (out != nullptr) {
        env->SetFloatArrayRegion(out, 0, static_cast<jsize>(peaks.size()), peaks.data());
    }
    return out;
} catch (const std::exception&) {
    return nullptr;
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeSeparateLoadedTrack(
    JNIEnv* env,
    jobject,
    jlong handle,
    jint qualityTier,
    jstring cacheDir,
    jstring trackKey
) try {
    auto* session = fromHandle(handle);
    if (session == nullptr) return JNI_FALSE;

    overdose::StemQualityTier tier = overdose::StemQualityTier::Balanced;
    if (qualityTier == 0) tier = overdose::StemQualityTier::Eco;
    else if (qualityTier == 2) tier = overdose::StemQualityTier::Studio;

    session->separationProgress.store(0.01f, std::memory_order_release);
    const auto res = session->player.active().separateLoadedTrack(
        tier,
        jstringToStd(env, cacheDir),
        jstringToStd(env, trackKey),
        [session](float progress, const std::string&) {
            session->separationProgress.store(progress, std::memory_order_release);
        }
    );
    if (res.ok) {
        session->separationProgress.store(1.0f, std::memory_order_release);
    }
    return res.ok ? JNI_TRUE : JNI_FALSE;
} catch (const std::exception&) {
    return 0;
}

JNIEXPORT jlong JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativePrepareAiMix(JNIEnv* env, jobject, jlong handle, jstring path) try {
    auto* session = fromHandle(handle);
    if (session == nullptr || path == nullptr) return 0;
    std::size_t totalFrames = 0;
    const auto res = session->player.active().prepareAiMix44100(jstringToStd(env, path), totalFrames);
    return res.ok ? static_cast<jlong>(totalFrames) : 0;
} catch (const std::exception&) {
    return 0;
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeReadAiChunkPlanar(
    JNIEnv* env,
    jobject,
    jlong handle,
    jlong startFrame,
    jint chunkFrames,
    jfloatArray outPlanar
) {
    auto* session = fromHandle(handle);
    if (session == nullptr || outPlanar == nullptr || startFrame < 0 || chunkFrames <= 0) return JNI_FALSE;
    if (chunkFrames > env->GetArrayLength(outPlanar) / 2) return JNI_FALSE;
    jfloat* ptr = env->GetFloatArrayElements(outPlanar, nullptr);
    if (ptr == nullptr) return JNI_FALSE;
    const bool ok = session->player.active().readAiChunkPlanar(
        static_cast<std::size_t>(startFrame),
        static_cast<std::size_t>(chunkFrames),
        ptr
    );
    env->ReleaseFloatArrayElements(outPlanar, ptr, ok ? 0 : JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeAccumulateAiChunkPlanar(
    JNIEnv* env,
    jobject,
    jlong handle,
    jlong startFrame,
    jint chunkFrames,
    jint overlapFrames,
    jfloatArray stemsPlanar
) {
    auto* session = fromHandle(handle);
    if (session == nullptr || stemsPlanar == nullptr || startFrame < 0 || chunkFrames <= 0 || overlapFrames < 0) {
        return JNI_FALSE;
    }
    if (chunkFrames > env->GetArrayLength(stemsPlanar) / 8 || overlapFrames > chunkFrames)
        return JNI_FALSE;
    jfloat* ptr = env->GetFloatArrayElements(stemsPlanar, nullptr);
    if (ptr == nullptr) return JNI_FALSE;
    const bool ok = session->player.active().accumulateAiChunkPlanar(
        static_cast<std::size_t>(startFrame),
        static_cast<std::size_t>(chunkFrames),
        static_cast<std::size_t>(overlapFrames),
        ptr
    );
    env->ReleaseFloatArrayElements(stemsPlanar, ptr, JNI_ABORT);
    return ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeFinalizeAiStems(
    JNIEnv* env,
    jobject,
    jlong handle,
    jstring cacheDir,
    jstring trackKey
) try {
    auto* session = fromHandle(handle);
    if (session == nullptr) return JNI_FALSE;
    return session->player.active().finalizeAiStems(jstringToStd(env, cacheDir), jstringToStd(env, trackKey)).ok
        ? JNI_TRUE : JNI_FALSE;
} catch (const std::exception&) {
    return 0;
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeLoadCachedAiStems(
    JNIEnv* env,
    jobject,
    jlong handle,
    jstring cacheDir,
    jstring trackKey
) try {
    auto* session = fromHandle(handle);
    if (session == nullptr) return JNI_FALSE;
    return session->player.active().loadCachedAiStems(jstringToStd(env, cacheDir), jstringToStd(env, trackKey)).ok
        ? JNI_TRUE : JNI_FALSE;
} catch (const std::exception&) {
    return 0;
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeReleaseAiStaging(JNIEnv*, jobject, jlong handle) {
    if (auto* session = fromHandle(handle)) {
        session->player.active().releaseAiStagingBuffers();
    }
}

JNIEXPORT jfloat JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeGetSeparationProgress(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    return session ? session->separationProgress.load(std::memory_order_acquire) : 0.0f;
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeLoadDemoStems(JNIEnv*, jobject, jlong handle) try {
    auto* session = fromHandle(handle);
    if (session == nullptr) return JNI_FALSE;
    overdose::StemPack pack;
    const std::uint32_t sr = session->player.active().outputSampleRate();
    pack.format = {sr, 2, 32};
    pack.stems[static_cast<std::size_t>(overdose::StemId::Vocals)] = buildDemoStem(sr, 8.0, 523.25, 0.22f, false);
    pack.stems[static_cast<std::size_t>(overdose::StemId::Drums)]  = buildDemoStem(sr, 8.0, 110.00, 0.30f, true);
    pack.stems[static_cast<std::size_t>(overdose::StemId::Bass)]   = buildDemoStem(sr, 8.0, 65.41,  0.28f, false);
    pack.stems[static_cast<std::size_t>(overdose::StemId::Other)]  = buildDemoStem(sr, 8.0, 329.63, 0.18f, false);
    pack.ready = true;
    // A standalone demo must not inherit the stream cursor or its bypass source.
    if (!session->player.active().loadBuffer(pack.stems[0]).ok) return JNI_FALSE;
    return session->player.active().loadStemPack(std::move(pack)).ok ? JNI_TRUE : JNI_FALSE;
} catch (const std::exception&) {
    return 0;
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativePlay(JNIEnv*, jobject, jlong handle) {
    if (auto* session = fromHandle(handle)) session->player.active().play();
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativePause(JNIEnv*, jobject, jlong handle) {
    if (auto* session = fromHandle(handle)) session->player.pause();
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeStop(JNIEnv*, jobject, jlong handle) {
    if (auto* session = fromHandle(handle)) session->player.stop();
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeSeekFrame(JNIEnv*, jobject, jlong handle, jlong frame) {
    if (auto* session = fromHandle(handle)) {
        if (frame >= 0) session->player.seekFrame(static_cast<std::size_t>(frame));
    }
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeSetPlaybackSpeed(JNIEnv*, jobject, jlong handle, jfloat speed) {
    if (auto* session = fromHandle(handle)) session->player.setPlaybackSpeed(speed);
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeSetPreservePitch(JNIEnv*, jobject, jlong handle, jboolean preserve) {
    if (auto* session = fromHandle(handle)) session->player.setPreservePitch(preserve == JNI_TRUE);
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeSetStemModeActive(JNIEnv*, jobject, jlong handle, jboolean enabled) {
    if (auto* session = fromHandle(handle)) session->player.active().setStemModeActive(enabled == JNI_TRUE);
}

JNIEXPORT jlong JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeGetCursorFrame(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    return session ? static_cast<jlong>(session->player.active().cursorFrame()) : 0;
}

JNIEXPORT jlong JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeGetTotalFrames(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    return session ? static_cast<jlong>(session->player.active().totalFrames()) : 0;
}

JNIEXPORT jint JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeGetSourceSampleRate(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    return session ? static_cast<jint>(session->player.active().sourceSampleRate()) : 0;
}

JNIEXPORT jint JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeGetOutputSampleRate(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    if (session == nullptr) return 0;
    const auto active = session->output.activeSampleRate();
    return static_cast<jint>(active > 0 ? active : session->player.active().outputSampleRate());
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeIsPlaying(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    return (session != nullptr && (session->player.active().state() == overdose::PlaybackState::Playing || session->usb.draining())) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeIsStemModeActive(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    return (session != nullptr && session->player.active().isStemModeActive()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeHasSoxBackend(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    return (session != nullptr && session->player.active().resampler().hasSoxBackend()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeHasNeonSimd(JNIEnv*, jobject) {
#if defined(__ARM_NEON) || defined(__aarch64__)
    return JNI_TRUE;
#else
    return JNI_FALSE;
#endif
}

JNIEXPORT jstring JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeGetOutputDeviceName(JNIEnv* env, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    const std::string name = session ? session->output.activeDeviceName() : "Oboe";
    return env->NewStringUTF(name.c_str());
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeSetStemGain(JNIEnv*, jobject, jlong handle, jint stemIndex, jfloat gain) {
    if (auto* session = fromHandle(handle)) {
        if (stemIndex >= 0 && stemIndex < static_cast<jint>(overdose::kStemCount)) {
            session->player.active().stemMixer().setGain(static_cast<overdose::StemId>(stemIndex), gain);
        }
    }
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeSetStemMuted(JNIEnv*, jobject, jlong handle, jint stemIndex, jboolean muted) {
    if (auto* session = fromHandle(handle)) {
        if (stemIndex >= 0 && stemIndex < static_cast<jint>(overdose::kStemCount)) {
            session->player.active().stemMixer().setMuted(static_cast<overdose::StemId>(stemIndex), muted == JNI_TRUE);
        }
    }
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeSetStemSolo(JNIEnv*, jobject, jlong handle, jint stemIndex, jboolean solo) {
    if (auto* session = fromHandle(handle)) {
        if (stemIndex >= 0 && stemIndex < static_cast<jint>(overdose::kStemCount)) {
            session->player.active().stemMixer().setSolo(static_cast<overdose::StemId>(stemIndex), solo == JNI_TRUE);
        }
    }
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeApplyStemPreset(JNIEnv*, jobject, jlong handle, jint presetId) {
    if (auto* session = fromHandle(handle)) {
        switch (presetId) {
            case 0: session->player.active().stemMixer().applyPreset(overdose::StemPreset::Original); break;
            case 1: session->player.active().stemMixer().applyPreset(overdose::StemPreset::Instrumental); break;
            case 2: session->player.active().stemMixer().applyPreset(overdose::StemPreset::Acapella); break;
            case 3: session->player.active().stemMixer().applyPreset(overdose::StemPreset::RhythmSection); break;
            default: break;
        }
    }
}

} // extern "C"
