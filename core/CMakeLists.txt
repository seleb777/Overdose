set(OVERDOSE_CORE_SOURCES
    src/miniaudio_impl.c
    src/audio_decoder.cpp
    src/resampler.cpp
    src/equalizer.cpp
    src/stem_mixer.cpp
    src/stem_separator.cpp
    src/audio_engine.cpp
    src/gapless_player.cpp
)

if(OVERDOSE_ENABLE_DESKTOP_AUDIO)
    list(APPEND OVERDOSE_CORE_SOURCES src/desktop_audio_output.cpp)
endif()

add_library(overdose_core STATIC ${OVERDOSE_CORE_SOURCES})

target_include_directories(overdose_core
    PUBLIC
        $<BUILD_INTERFACE:${CMAKE_CURRENT_SOURCE_DIR}/include>
        $<INSTALL_INTERFACE:include>
    PRIVATE
        "${miniaudio_SOURCE_DIR}"
        "${stb_SOURCE_DIR}"
)

target_compile_features(overdose_core PUBLIC cxx_std_20)

# Apply strict warnings only to our own C++ sources, not third-party C single-headers
if(MSVC)
    set_source_files_properties(
        src/audio_decoder.cpp
        src/resampler.cpp
        src/stem_mixer.cpp
        src/stem_separator.cpp
        src/audio_engine.cpp
        src/desktop_audio_output.cpp
        PROPERTIES COMPILE_OPTIONS "/W4"
    )
else()
    if(ANDROID AND CMAKE_SYSTEM_PROCESSOR MATCHES "aarch64|arm64")
        set(OVERDOSE_OPT_FLAGS "-O3;-march=armv8-a+simd;-ftree-vectorize")
    else()
        set(OVERDOSE_OPT_FLAGS "-O3")
    endif()
    set_source_files_properties(
        src/audio_decoder.cpp
        src/resampler.cpp
        src/stem_mixer.cpp
        src/stem_separator.cpp
        src/audio_engine.cpp
        src/desktop_audio_output.cpp
        PROPERTIES COMPILE_OPTIONS "${OVERDOSE_OPT_FLAGS};-Wall;-Wextra;-Wpedantic"
    )
    set_source_files_properties(
        src/miniaudio_impl.c
        PROPERTIES COMPILE_OPTIONS "${OVERDOSE_OPT_FLAGS};-w"
    )
endif()

if(UNIX AND NOT ANDROID)
    find_package(Threads REQUIRED)
    target_link_libraries(overdose_core PUBLIC Threads::Threads)
endif()

if(OVERDOSE_ENABLE_SOXR)
    target_compile_definitions(overdose_core PUBLIC OVERDOSE_WITH_SOXR=1)
    target_link_libraries(overdose_core PRIVATE soxr)
    target_include_directories(overdose_core PRIVATE "${soxr_SOURCE_DIR}/src")
endif()

if(OVERDOSE_ENABLE_DESKTOP_AUDIO)
    target_compile_definitions(overdose_core PUBLIC OVERDOSE_WITH_DESKTOP_AUDIO=1)
    if(WIN32)
        target_link_libraries(overdose_core PUBLIC ole32 winmm)
    elseif(UNIX AND NOT APPLE AND NOT ANDROID)
        find_package(Threads REQUIRED)
        target_link_libraries(overdose_core PUBLIC Threads::Threads dl m)
    endif()
endif()

if(OVERDOSE_ENABLE_ONNXRUNTIME)
    target_compile_definitions(overdose_core PUBLIC OVERDOSE_WITH_ONNXRUNTIME=1)
endif()
