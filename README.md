# Overdose

Кроссплатформенный локальный аудиоплеер с нативным аудиоядром на **Rust** (`Symphonia`, `Rubato VHQ f64`, `realfft`, `cpal`, прямой Android NDK **AAudio** + **USB DAC**) и интерфейсом для Android на **Kotlin + Jetpack Compose**.

## Скачать для Android (ARM64)

- **Rust Preview (`0.8.0`):** [Overdose-0.8.0-rust.1-arm64.apk](https://github.com/seleb777/Overdose/releases/tag/v0.8.0-rust.1) · [Инструкция](android/README.md)
- **Предыдущая стабильная ветка (`0.7.1`):** [v0.7.1](https://github.com/seleb777/Overdose/releases/tag/v0.7.1)

<img src="docs/screenshots/0.7.0/player.png" width="270" alt="Волна"> <img src="docs/screenshots/0.7.0/lyrics.png" width="270" alt="Синхронный текст">

## Структура Cargo Workspace

- **`crates/overdose-core`** — pure-Rust аудиодвижок:
  - **Декодирование (`AudioDecoder` / `SymphoniaStream`)**: `symphonia 0.6` (`opt-simd-neon`) + pure-Rust `symphonia-opus` (FLAC, MP3, WAV, OGG Vorbis, **Opus**, AAC/M4A, ALAC, AIFF, WebM/MKV) с сохранением нативной частоты дискретизации, телеметрией разрядности (бит) и битрейта (кбит/с), gapless-обрезкой `pre_skip`/padding, защитой от невалидных float-сэмплов (`NaN`/`Inf`), точным seek по кадрам, потоковым чанковым WAV I/O (64 КБ) и расчётом огибающей волны.
  - **Ресэмплер (`Resampler` / `StreamingResampler`)**: внутренняя точность `f64` с выбором фазы — **линейно-фазовый Rubato VHQ** (`BlackmanHarris2` FFT, блок ≥ 1024 на обеих сторонах, >98.5% полосы Найквиста, >175 дБ подавления алиасинга) или **минимально-фазовый кепстральный полифазный FIR (`f64`)** с нулевым предзвоном на атаках, компенсацией задержки фильтра и точным до кадра дренажом на EOF.
  - **Потоковый движок (`AudioEngine`) и бесшовная очередь (`GaplessPlayer`)**: фоновый декодер + lock-free SPSC кольцевой буфер, **10-полосный параметрический эквалайзер (`Equalizer`, `f64`)** (`Peaking` / `LowShelf` / `HighShelf`, импорт/экспорт **AutoEQ** `ParametricEQ.txt`, сохранение профилей под разные наушники), **кроссфид для наушников BS2B (`Crossfeed`, `f64`)** с бесшовной передачей состояния фильтров на стыке треков, изменение скорости (varispeed и OLA pitch-lock с фазовым выравниванием зёрен) и плавный 6 мс de-click.
  - **4-стемный микшер и сепаратор (`StemMixer` / `StemSeparator`)**: синхронное микширование `Vocals`, `Drums`, `Bass`, `Other` (ручной ARM64 NEON fast-path), NEON-ускоренный STFT-сепаратор на `realfft`/`rustfft` (`Eco` / `Balanced` / `Studio`), кэш WAV-стемов и нативный staging 44.1 кГц для нейросети **Meta HTDemucs v4** (ONNX Runtime).
  - **Десктопный аудиовыход (`DesktopAudioOutput`)**: `cpal` (ALSA / PipeWire / PulseAudio на Linux, WASAPI на Windows, CoreAudio на macOS).
- **`crates/overdose-cli`** — консольный плеер (`overdose_cli`) для Linux / Windows / macOS.
- **`crates/overdose-jni`** — нативная библиотека `liboverdose_jni.so` (`lto = "fat"`, выравнивание 16 КБ) для Android: все 51 JNI-экспорт `OverdoseNative.kt`, прямой вывод через NDK **AAudio** (`LowLatency`, `Exclusive` с фолбэком в `Shared`) и прямой изохронный **USB Audio 2.0** (Async с explicit feedback IN / Sync / Adaptive, Clock Selector, PCM 16 / 24 / 24-in-32 / 32 бит, `GET_RANGE`) через Linux `usbdevfs` — без C++ и `libc++_shared.so`.

## Сборка и запуск (Linux / Windows / macOS)

```bash
# Запустить все юнит- и интеграционные тесты
cargo test --workspace --release

# Собрать релизный CLI-плеер
cargo build --release -p overdose-cli

# Показать доступные аудиовыходы
./target/release/overdose_cli --devices

# Проиграть аудиофайл (FLAC / OPUS / MP3 / WAV / OGG / M4A / ALAC / AIFF)
./target/release/overdose_cli /path/to/track.flac --rate 48000

# Запустить встроенную проверку 4-стемного микшера и ресэмплера
./target/release/overdose_cli
```

## Сборка Android APK

См. [android/README.md](android/README.md). Требуется установленный Rust-таргет `aarch64-linux-android` (`rustup target add aarch64-linux-android`) и Android NDK 29.
