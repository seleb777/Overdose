cmake_minimum_required(VERSION 3.22)

project(Overdose
    VERSION 0.1.0
    DESCRIPTION "Overdose C++20 Cross-Platform Audio Player Engine"
    LANGUAGES CXX
)

set(CMAKE_CXX_STANDARD 20)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

option(OVERDOSE_BUILD_CLI "Build desktop CLI test harness" ON)
option(OVERDOSE_BUILD_TESTS "Build unit tests" ON)
option(OVERDOSE_ENABLE_SOXR "Enable libsoxr high-quality resampler backend" OFF)
option(OVERDOSE_ENABLE_ONNXRUNTIME "Enable ONNX Runtime backend for stem separation" OFF)
option(OVERDOSE_BUILD_ANDROID_JNI "Build Android JNI bridge library" OFF)

add_subdirectory(core)

if(OVERDOSE_BUILD_CLI AND NOT ANDROID)
    add_subdirectory(cli)
endif()

if(OVERDOSE_BUILD_TESTS AND NOT ANDROID)
    enable_testing()
    add_subdirectory(tests)
endif()

if(OVERDOSE_BUILD_ANDROID_JNI OR ANDROID)
    add_library(overdose_jni SHARED
        android/jni/overdose_jni.cpp
    )
    target_link_libraries(overdose_jni PRIVATE overdose_core)
    if(ANDROID)
        find_library(log-lib log)
        target_link_libraries(overdose_jni PRIVATE ${log-lib})
    endif()
endif()
