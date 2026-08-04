cmake_minimum_required(VERSION 3.22.1)
project(airtone_native C CXX)

set(CMAKE_C_STANDARD 11)
set(CMAKE_CXX_STANDARD 17)

set(THIRD_PARTY ${CMAKE_CURRENT_SOURCE_DIR}/third_party)
set(ALAC_DIR ${THIRD_PARTY}/alac/codec)
set(LSR_DIR ${THIRD_PARTY}/libsamplerate)

# ---------------------------------------------------------------------------
# Apple ALAC reference encoder (Apache-2.0)
#
# IMPORTANT: EndianPortable.c only defines TARGET_RT_LITTLE_ENDIAN for
# __i386__, __x86_64__ and TARGET_OS_WIN32. On arm64 it is left undefined, and
# `#if TARGET_RT_LITTLE_ENDIAN` then silently evaluates to 0 -- the encoder
# would treat ARM as big-endian and skip every byte swap, producing corrupt
# ALAC frames with no compile error. Every Android ABI is little-endian, so we
# force the define here. Do not remove.
# ---------------------------------------------------------------------------
add_library(alac STATIC
    ${ALAC_DIR}/ALACEncoder.cpp
    ${ALAC_DIR}/ALACBitUtilities.c
    ${ALAC_DIR}/EndianPortable.c
    ${ALAC_DIR}/ag_enc.c
    ${ALAC_DIR}/dp_enc.c
    ${ALAC_DIR}/matrix_enc.c
    # Encode-only build, but set_ag_params/set_standard_ag_params live in
    # ag_dec.c and the encoder calls both. Omitting it fails at link time.
    ${ALAC_DIR}/ag_dec.c
)
target_include_directories(alac PUBLIC ${ALAC_DIR})
target_compile_definitions(alac PUBLIC TARGET_RT_LITTLE_ENDIAN=1)
target_compile_options(alac PRIVATE -O3 -ffast-math -Wno-multichar -Wno-unused-parameter)

# ---------------------------------------------------------------------------
# libsamplerate (BSD-2-Clause)
#
# Built from sources directly rather than via its own CMakeLists, which
# declares `cmake_minimum_required(VERSION 3.1..3.18)` -- rejected outright by
# CMake 4.x. Our hand-written config.h in config/ replaces its generated one.
# ---------------------------------------------------------------------------
add_library(samplerate STATIC
    ${LSR_DIR}/src/samplerate.c
    ${LSR_DIR}/src/src_sinc.c
    ${LSR_DIR}/src/src_linear.c
    ${LSR_DIR}/src/src_zoh.c
)
target_include_directories(samplerate
    PUBLIC ${LSR_DIR}/include
    PRIVATE ${LSR_DIR}/src ${CMAKE_CURRENT_SOURCE_DIR}/config
)
target_compile_definitions(samplerate PRIVATE HAVE_CONFIG_H=1)
target_compile_options(samplerate PRIVATE -O3 -Wno-unused-parameter)

# ---------------------------------------------------------------------------
# JNI glue
# ---------------------------------------------------------------------------
add_library(airtone SHARED
    airtone_alac.cpp
    airtone_resampler.cpp
)
target_link_libraries(airtone PRIVATE alac samplerate android log)
target_compile_options(airtone PRIVATE -O2 -Wall -Wextra -Wno-unused-parameter)
