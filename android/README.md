# Overdose Android Layer

Android-оболочка над C++20-ядром `overdose_core`:

- **Аудиовыход**: **Google Oboe** (AAudio `LowLatency` / `Exclusive` 32-bit float на Android 14–17 / ColorOS 17 + поддержка `AudioMixerAttributes` / `MIXER_BEHAVIOR_BIT_PERFECT` для USB ЦАП).
- **JNI-мост**: `android/jni/overdose_jni.cpp` связывает Kotlin/Jetpack Compose с `overdose::AudioEngine` и `overdose::StemMixer`.
- **UI**: Jetpack Compose + AGSL `RuntimeShader` (120 Гц, эстетика Persona 3 Reload / LANE, экран управления стемами `Vocals / Drums / Bass / Other`).
