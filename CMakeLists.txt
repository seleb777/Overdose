cmake_minimum_required(VERSION 3.22)

# Allow older third-party CMakeLists (e.g. libsoxr 0.1.3) on CMake 4.x
set(CMAKE_POLICY_VERSION_MINIMUM 3.5 CACHE STRING "" FORCE)

project(Overdose
    VERSION 0.2.0
    DESCRIPTION "Overdose C++20 Cross-Platform Audio Player Engine"
    LANGUAGES C CXX
)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

option(OVERDOSE_BUILD_CLI "Build desktop CLI test harness" ON)
option(OVERDOSE_BUILD_TESTS "Build unit tests" ON)
option(OVERDOSE_ENABLE_SOXR "Enable libsoxr high-quality resampler backend" ON)
option(OVERDOSE_ENABLE_DESKTOP_AUDIO "Enable desktop WASAPI/CoreAudio/ALSA playback via miniaudio" ON)
option(OVERDOSE_ENABLE_ONNXRUNTIME "Enable ONNX Runtime backend for stem separation" OFF)
option(OVERDOSE_BUILD_ANDROID_JNI "Build Android JNI + Oboe bridge library" OFF)

if(ANDROID)
    set(OVERDOSE_ENABLE_DESKTOP_AUDIO OFF CACHE BOOL "" FORCE)
endif()

include(FetchContent)

# --- 1. miniaudio 0.11.26 (FLAC, MP3, WAV decoders + Desktop WASAPI output) ---
set(MINIAUDIO_BUILD_TESTS OFF CACHE BOOL "" FORCE)
set(MINIAUDIO_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(MINIAUDIO_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
FetchContent_Declare(
    miniaudio
    GIT_REPOSITORY https://github.com/mackron/miniaudio.git
    GIT_TAG 0.11.26
    GIT_SHALLOW TRUE
)
FetchContent_MakeAvailable(miniaudio)

# --- 2. stb (stb_vorbis.c for OGG Vorbis decoding) ---
FetchContent_Declare(
    stb
    GIT_REPOSITORY https://github.com/nothings/stb.git
    GIT_TAG 21866938dc8288aec83f31bb02e655a0d3847cd7
    GIT_SHALLOW TRUE
)
FetchContent_MakeAvailable(stb)

# --- 3. libsoxr 0.1.3 (SoX High-Quality Resampler) ---
if(OVERDOSE_ENABLE_SOXR)
    set(BUILD_SHARED_LIBS OFF CACHE BOOL "" FORCE)
    set(BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
    set(WITH_OPENMP OFF CACHE BOOL "" FORCE)
    set(WITH_LSR_BINDINGS OFF CACHE BOOL "" FORCE)
    set(WITH_DEV_TRACE OFF CACHE BOOL "" FORCE)

    FetchContent_Declare(
        soxr
        GIT_REPOSITORY https://github.com/chirlu/soxr.git
        GIT_TAG 0.1.3
        GIT_SHALLOW TRUE
    )
    if(FETCHCONTENT_SOURCE_DIR_SOXR)
        list(APPEND CMAKE_MODULE_PATH "${FETCHCONTENT_SOURCE_DIR_SOXR}/cmake/Modules")
    else()
        list(APPEND CMAKE_MODULE_PATH "${CMAKE_BINARY_DIR}/_deps/soxr-src/cmake/Modules")
    endif()
    FetchContent_MakeAvailable(soxr)
    if(NOT MSVC AND TARGET soxr)
        if(ANDROID AND CMAKE_SYSTEM_PROCESSOR MATCHES "aarch64|arm64")
            target_compile_options(soxr PRIVATE -O3 -march=armv8-a+simd -ftree-vectorize)
        else()
            target_compile_options(soxr PRIVATE -O3)
        endif()
    endif()
endif()

add_subdirectory(core)

if(OVERDOSE_BUILD_CLI AND NOT ANDROID)
    add_subdirectory(cli)
endif()

if(OVERDOSE_BUILD_TESTS AND NOT ANDROID)
    enable_testing()
    add_subdirectory(tests)
endif()

# --- 4. Android JNI + Google Oboe 1.9.3 ---
if(OVERDOSE_BUILD_ANDROID_JNI OR ANDROID)
    FetchContent_Declare(
        oboe
        GIT_REPOSITORY https://github.com/google/oboe.git
        GIT_TAG 1.9.3
        GIT_SHALLOW TRUE
    )
    FetchContent_MakeAvailable(oboe)

    add_library(overdose_jni SHARED
        android/jni/oboe_output.cpp
        android/jni/usb_output.cpp
        android/jni/overdose_jni.cpp
    )
    target_include_directories(overdose_jni PRIVATE android/jni)
    target_link_libraries(overdose_jni PRIVATE overdose_core oboe)
    if(ANDROID)
        find_library(log-lib log)
        target_link_libraries(overdose_jni PRIVATE ${log-lib})
    endif()
endif()
