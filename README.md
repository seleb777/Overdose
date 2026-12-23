# Overdose

Кроссплатформенный локальный аудиоплеер на **C++20** с модульным аудиоядром для **Windows** и **Android (NDK + Google Oboe + Jetpack Compose)**.

## Версия 0.5.0

[Стабильный выпуск для Android](https://github.com/seleb777/Overdose/releases/tag/v0.5.0). [Инструкция для Android](android/README.md).
При воспроизведении из файла ядро выдаёт стерео float32, включая моноисточники.
Частота декодирования сохраняется до этапа пересчёта. Если частоты входа и выхода
совпадают, ядро пропускает ресэмплинг.

## Возможности

- **Декодирование аудио (`AudioDecoder`)**: встроенная поддержка **FLAC (16/24-bit)**, **MP3**, **WAV** и **OGG Vorbis** через `miniaudio` + `stb_vorbis` с сохранением нативной частоты дискретизации исходника (UTF-16 пути Windows поддерживаются).
- **Ресэмплер SoX (`libsoxr` 0.1.3)**: использует **`SOXR_HQ`** для потокового воспроизведения и **`SOXR_VHQ`** для буферного тракта движка (высокоточный ресэмплинг, например `44.1 / 96 кГц → 48 кГц` перед системным микшером Android или под частоту ЦАП).
- **Аудиовыход**:
  - **Windows / Desktop**: `DesktopAudioOutput` на `miniaudio` (WASAPI Shared & **WASAPI Exclusive** — можно выбирать устройство по имени, например `--device MOTU`).
  - **Android**: `OboeAudioOutput` на **Google Oboe 1.9.3** (AAudio `Float32`, `LowLatency`, `Exclusive` с фоллбэком в `Shared` и автоматическим переподключением при смене наушников / Bluetooth / USB ЦАП).
- **4-стемный микшер в реальном времени (`StemMixer`)**: синхронное микширование `Vocals`, `Drums`, `Bass`, `Other`, `Mute` / `Solo` и пресеты (**Оригинал**, **Минус**, **Акапелла**, **Бас + Барабаны**) + кэш стемов. C++ поддерживает DSP и STFT. В Android доступен HTDemucs через ONNX Runtime в Kotlin.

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

## Регрессионные проверки

CTest проверяет 11 входных частот, переход к обычной скорости после растяжения,
данные в первом блоке после перемотки, повторное воспроизведение после конца
файла, заполнение обоих каналов при моноисточнике и уровень суммы стемов Studio.
Для резервного ресэмплера повторите сборку в другом каталоге с
`-DOVERDOSE_ENABLE_SOXR=OFF`.

Штатный тест AI использует искусственные выходные данные модели. Он проверяет
сборку фрагментов и индексы каналов. Для оценки качества разделения нужен
отдельный запуск с реальными весами на устройстве.
