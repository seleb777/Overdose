add_library(overdose_core STATIC
    src/audio_decoder.cpp
    src/resampler.cpp
    src/stem_mixer.cpp
    src/stem_separator.cpp
    src/audio_engine.cpp
)

target_include_directories(overdose_core
    PUBLIC
        $<BUILD_INTERFACE:${CMAKE_CURRENT_SOURCE_DIR}/include>
        $<INSTALL_INTERFACE:include>
)

target_compile_features(overdose_core PUBLIC cxx_std_20)

if(MSVC)
    target_compile_options(overdose_core PRIVATE /W4)
else()
    target_compile_options(overdose_core PRIVATE -Wall -Wextra -Wpedantic)
endif()

if(OVERDOSE_ENABLE_SOXR)
    target_compile_definitions(overdose_core PUBLIC OVERDOSE_WITH_SOXR=1)
endif()

if(OVERDOSE_ENABLE_ONNXRUNTIME)
    target_compile_definitions(overdose_core PUBLIC OVERDOSE_WITH_ONNXRUNTIME=1)
endif()
