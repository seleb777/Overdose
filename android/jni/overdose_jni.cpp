#include "oboe_output.hpp"
#include "overdose/audio_engine.hpp"

#include <jni.h>
#include <cstdint>
#include <memory>
#include <string>

namespace {

struct OverdoseAndroidSession {
    overdose::AudioEngine engine;
    overdose::OboeAudioOutput output;

    explicit OverdoseAndroidSession(std::uint32_t sampleRate) : engine(sampleRate) {}
};

OverdoseAndroidSession* fromHandle(jlong handle) noexcept {
    return reinterpret_cast<OverdoseAndroidSession*>(handle);
}

} // namespace

extern "C" {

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
    if (session == nullptr) {
        return JNI_FALSE;
    }
    overdose::AudioOutputConfig cfg;
    cfg.sampleRate = session->engine.outputSampleRate();
    cfg.channels = session->engine.outputChannels();
    cfg.exclusiveMode = (exclusive == JNI_TRUE);
    return session->output.start(session->engine, cfg).ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeStopOutput(JNIEnv*, jobject, jlong handle) {
    if (auto* session = fromHandle(handle)) {
        session->output.stop();
    }
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeLoadTrack(JNIEnv* env, jobject, jlong handle, jstring path) {
    auto* session = fromHandle(handle);
    if (session == nullptr || path == nullptr) {
        return JNI_FALSE;
    }
    const char* rawPath = env->GetStringUTFChars(path, nullptr);
    const std::string filePath(rawPath ? rawPath : "");
    if (rawPath != nullptr) {
        env->ReleaseStringUTFChars(path, rawPath);
    }
    return session->engine.loadTrack(filePath).ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativePlay(JNIEnv*, jobject, jlong handle) {
    if (auto* session = fromHandle(handle)) {
        session->engine.play();
    }
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativePause(JNIEnv*, jobject, jlong handle) {
    if (auto* session = fromHandle(handle)) {
        session->engine.pause();
    }
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeStop(JNIEnv*, jobject, jlong handle) {
    if (auto* session = fromHandle(handle)) {
        session->engine.stop();
    }
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeHasSoxBackend(JNIEnv*, jobject, jlong handle) {
    auto* session = fromHandle(handle);
    return (session != nullptr && session->engine.resampler().hasSoxBackend()) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeSetStemGain(JNIEnv*, jobject, jlong handle, jint stemIndex, jfloat gain) {
    if (auto* session = fromHandle(handle)) {
        if (stemIndex >= 0 && stemIndex < static_cast<jint>(overdose::kStemCount)) {
            session->engine.stemMixer().setGain(static_cast<overdose::StemId>(stemIndex), gain);
        }
    }
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeSetStemMuted(JNIEnv*, jobject, jlong handle, jint stemIndex, jboolean muted) {
    if (auto* session = fromHandle(handle)) {
        if (stemIndex >= 0 && stemIndex < static_cast<jint>(overdose::kStemCount)) {
            session->engine.stemMixer().setMuted(static_cast<overdose::StemId>(stemIndex), muted == JNI_TRUE);
        }
    }
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeApplyStemPreset(JNIEnv*, jobject, jlong handle, jint presetId) {
    if (auto* session = fromHandle(handle)) {
        switch (presetId) {
            case 0: session->engine.stemMixer().applyPreset(overdose::StemPreset::Original); break;
            case 1: session->engine.stemMixer().applyPreset(overdose::StemPreset::Instrumental); break;
            case 2: session->engine.stemMixer().applyPreset(overdose::StemPreset::Acapella); break;
            case 3: session->engine.stemMixer().applyPreset(overdose::StemPreset::RhythmSection); break;
            default: break;
        }
    }
}

} // extern "C"
