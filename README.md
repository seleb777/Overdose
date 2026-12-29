# Overdose

Кроссплатформенный локальный аудиоплеер на **Rust** (pure-Rust аудиоядро, десктопный CLI, Android JNI + AAudio + прямой USB-ЦАП) с интерфейсом для Android на **Kotlin + Jetpack Compose**.

## Структура Cargo Workspace

- **`crates/overdose-core`** — pure-Rust аудиодвижок:
  - **Декодирование (`AudioDecoder` / `SymphoniaStream`)**: `symphonia` (FLAC, MP3, WAV, OGG Vorbis, AAC/M4A, ALAC, AIFF, MKV) с сохранением нативной частоты дискретизации, защитой от невалидных float-сэмплов (`NaN`/`Inf`), точным seek по кадрам и потоковым расчётом огибающей волны.
  - **Высокоточный ресэмплер (`Resampler` / `StreamingResampler`)**: `rubato` (линейно-фазовый FFT / Blackman-Harris2 Sinc) с компенсацией задержки фильтра и точным до кадра дренажом на EOF.
  - **Потоковый движок (`AudioEngine`) и бесшовная очередь (`GaplessPlayer`)**: фоновый декодер + lock-free SPSC кольцевой буфер, 5-полосный параметрический эквалайзер (`Equalizer`) с бесшовной передачей состояния фильтров на стыке треков, изменение скорости (varispeed и OLA pitch-lock с фазовым выравниванием зёрен) и плавный 6 мс de-click.
  - **4-стемный микшер и сепаратор (`StemMixer` / `StemSeparator`)**: синхронное микширование `Vocals`, `Drums`, `Bass`, `Other` (с NEON SIMD на `aarch64`), режимы `Eco` / `Balanced` / `Studio`, кэш WAV-стемов и нативный staging 44.1 кГц для нейросетевой модели **Meta HTDemucs v4** (ONNX Runtime).
  - **Десктопный аудиовыход (`DesktopAudioOutput`)**: `cpal` (ALSA / PipeWire / PulseAudio на Linux, WASAPI на Windows, CoreAudio на macOS).
- **`crates/overdose-cli`** — консольный плеер (`overdose_cli`) для Linux / Windows / macOS.
- **`crates/overdose-jni`** — нативная библиотека `liboverdose_jni.so` для Android: все 47 JNI-экспортов `OverdoseNative.kt`, прямой вывод через NDK **AAudio** (`LowLatency`, `Exclusive` с фолбэком в `Shared`) и прямой изохронный USB Audio 2.0 (24-bit PCM) через Linux `usbdevfs`.

## Сборка и запуск (Linux / Windows / macOS)

```bash
# Запустить все юнит- и интеграционные тесты
cargo test --workspace

# Собрать релизный CLI-плеер
cargo build --release -p overdose-cli

# Показать доступные аудиовыходы
./target/release/overdose_cli --devices

# Проиграть аудиофайл (FLAC / MP3 / WAV / OGG / M4A / ALAC / AIFF)
./target/release/overdose_cli /path/to/track.flac --rate 48000

# Запустить встроенную проверку 4-стемного микшера и ресэмплера
./target/release/overdose_cli
```

## Сборка Android APK

См. [android/README.md](android/README.md). Требуется установленный Rust-таргет `aarch64-linux-android` (`rustup target add aarch64-linux-android`) и Android NDK 29.
