# Overdose

Кроссплатформенный локальный аудиоплеер на **C++20** с модульным аудиоядром для **Windows** и **Android (NDK + Jetpack Compose)**.

## Возможности (архитектура)

- **Кроссплатформенное C++20-ядро (`core/`)**: единый движок для быстрого тестирования на ПК (Windows / MOTU) и сборки под Android NDK (`arm64-v8a`, `x86_64`).
- **4-стемный микшер в реальном времени (`StemMixer`)**: синхронное микширование дорожек `Vocals`, `Drums`, `Bass`, `Other` с индивидуальной громкостью, `Mute` / `Solo` и пресетами в один клик (**Оригинал**, **Минус**, **Акапелла**, **Бас + Барабаны**).
- **Разделение на стемы (`StemSeparator`)**: асинхронный интерфейс с прогрессом и кэшированием под локальные ONNX-модели (**HTDemucs v4** / **MDX-Net** через ONNX Runtime C++ API).
- **Высококачественный ресэмплинг (`Resampler`)**: встроенный интерполятор + точка подключения **`libsoxr`** (например, точный ресэмплинг в 48 кГц перед системным микшером Android).
- **Прямой вывод звука**: задел под **AAudio (32-bit float)** и **USB Direct Bit-Perfect** на Android, а также локальный тест-раннер на Windows.

## Структура репозитория

```text
Overdose/
├── CMakeLists.txt          # Корневая сборка CMake
├── core/                   # Кроссплатформенное C++20-ядро (liboverdose_core)
│   ├── include/overdose/   # Публичные заголовки движка
│   └── src/                # Реализация декодера, микшера, ресэмплера и движка
├── cli/                    # Консольная утилита для быстрых тестов на Windows
├── tests/                  # Модульные тесты ядра (CTest)
└── android/                # Android-клиент (JNI-мост + будущий UI на Jetpack Compose)
```

## Сборка на Windows (CMake + Ninja + MinGW/GCC)

```powershell
cmake -S . -B build -G Ninja -DCMAKE_BUILD_TYPE=Release
cmake --build build
ctest --test-dir build --output-on-failure
```

Опциональные флаги CMake:
- `-DOVERDOSE_ENABLE_SOXR=ON` — включить бэкенд `libsoxr`
- `-DOVERDOSE_ENABLE_ONNXRUNTIME=ON` — включить ONNX Runtime для локального разделения на стемы
- `-DOVERDOSE_BUILD_CLI=ON` — собрать консольный тест-раннер
- `-DOVERDOSE_BUILD_TESTS=ON` — собрать unit-тесты
