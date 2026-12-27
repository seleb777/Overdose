# Overdose

Кроссплатформенный локальный аудиоплеер на **C++20** с модульным аудиоядром для **Windows** и **Android (NDK + Google Oboe + Jetpack Compose)**.

## Overdose Music 0.7.1 для Android

[Скачать APK для ARM64](https://github.com/seleb777/Overdose/releases/download/v0.7.1/Overdose-0.7.1-arm64.apk) · [Инструкция](android/README.md) · [Проверки](TEST_REPORT.md)

Версия 0.7.1 обновляет Overdose Music 0.7.0. В ней появились бесшовная очередь, прямой USB-выход и перемотка в мини-плеере. Устанавливается рядом с 0.6.0 и Tide. Плейлисты и настройки прежних установок автоматически не переносятся.

<img src="docs/screenshots/0.7.0/player.png" width="270" alt="Волна"> <img src="docs/screenshots/0.7.0/lyrics.png" width="270" alt="Синхронный текст">

## Возможности ядра

- **Декодирование аудио (`AudioDecoder`)**: встроенная поддержка **FLAC (16/24-bit)**, **MP3**, **WAV** и **OGG Vorbis** через `miniaudio` + `stb_vorbis` с сохранением нативной частоты дискретизации исходника (UTF-16 пути Windows поддерживаются).
- **Ресэмплер SoX (`libsoxr` 0.1.3)**: подключён по умолчанию в режиме **`SOXR_VHQ`** (высокоточный ресэмплинг, например `44.1 / 96 кГц → 48 кГц` перед системным микшером Android или под частоту ЦАП).
- **Аудиовыход**:
  - **Windows / Desktop**: `DesktopAudioOutput` на `miniaudio` (WASAPI Shared & **WASAPI Exclusive** — можно выбирать устройство по имени, например `--device MOTU`).
  - **Android** — обычный вывод через Oboe 1.9.3 (AAudio Float32, LowLatency). В 0.7.1 доступен отдельный [эксклюзивный USB-выход](android/README.md) для совместимых синхронных UAC2-устройств. При потере ЦАП воспроизведение останавливается.
- **4-стемный микшер в реальном времени (`StemMixer`)**: синхронное микширование `Vocals`, `Drums`, `Bass`, `Other`, `Mute` / `Solo` и пресеты (**Оригинал**, **Минус**, **Акапелла**, **Бас + Барабаны**) + кэш стемов и интерфейс `StemSeparator` под ONNX Runtime (**HTDemucs v4** / **MDX-Net**).

## Сборка и запуск на Windows (CMake + Ninja + MinGW/GCC)

```powershell
cmake -S . -B build -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build
ctest --test-dir build --output-on-failure
```

Запуск CLI-плеера на Windows:

```powershell
# Показать все аудиовыходы (включая MOTU)
.\build\cli\overdose_cli.exe --devices

# Проиграть FLAC / MP3 / WAV / OGG через MOTU в WASAPI Exclusive
.\build\cli\overdose_cli.exe "C:\Music\track.flac" --device MOTU --rate 48000 --exclusive
```
