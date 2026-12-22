#include "overdose/audio_engine.hpp"

#include <jni.h>
#include <cstdint>
#include <string>

namespace {

overdose::AudioEngine* fromHandle(jlong handle) noexcept {
    return reinterpret_cast<overdose::AudioEngine*>(handle);
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeCreate(JNIEnv*, jobject, jint sampleRate) {
    auto* engine = new overdose::AudioEngine(static_cast<std::uint32_t>(sampleRate));
    return reinterpret_cast<jlong>(engine);
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    delete fromHandle(handle);
}

JNIEXPORT jboolean JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeLoadTrack(JNIEnv* env, jobject, jlong handle, jstring path) {
    auto* engine = fromHandle(handle);
    if (engine == nullptr || path == nullptr) {
        return JNI_FALSE;
    }
    const char* rawPath = env->GetStringUTFChars(path, nullptr);
    const std::string filePath(rawPath ? rawPath : "");
    if (rawPath != nullptr) {
        env->ReleaseStringUTFChars(path, rawPath);
    }
    return engine->loadTrack(filePath).ok ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativePlay(JNIEnv*, jobject, jlong handle) {
    if (auto* engine = fromHandle(handle)) {
        engine->play();
    }
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativePause(JNIEnv*, jobject, jlong handle) {
    if (auto* engine = fromHandle(handle)) {
        engine->pause();
    }
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeStop(JNIEnv*, jobject, jlong handle) {
    if (auto* engine = fromHandle(handle)) {
        engine->stop();
    }
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeSetStemGain(JNIEnv*, jobject, jlong handle, jint stemIndex, jfloat gain) {
    if (auto* engine = fromHandle(handle)) {
        if (stemIndex >= 0 && stemIndex < static_cast<jint>(overdose::kStemCount)) {
            engine->stemMixer().setGain(static_cast<overdose::StemId>(stemIndex), gain);
        }
    }
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeSetStemMuted(JNIEnv*, jobject, jlong handle, jint stemIndex, jboolean muted) {
    if (auto* engine = fromHandle(handle)) {
        if (stemIndex >= 0 && stemIndex < static_cast<jint>(overdose::kStemCount)) {
            engine->stemMixer().setMuted(static_cast<overdose::StemId>(stemIndex), muted == JNI_TRUE);
        }
    }
}

JNIEXPORT void JNICALL
Java_com_overdose_player_audio_OverdoseNative_nativeApplyStemPreset(JNIEnv*, jobject, jlong handle, jint presetId) {
    if (auto* engine = fromHandle(handle)) {
        switch (presetId) {
            case 0: engine->stemMixer().applyPreset(overdose::StemPreset::Original); break;
            case 1: engine->stemMixer().applyPreset(overdose::StemPreset::Instrumental); break;
            case 2: engine->stemMixer().applyPreset(overdose::StemPreset::Acapella); break;
            case 3: engine->stemMixer().applyPreset(overdose::StemPreset::RhythmSection); break;
            default: break;
        }
    }
}

} // extern "C"
