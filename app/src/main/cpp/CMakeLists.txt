# Voice search (CLAUDE.md, "Voice search"): whisper.cpp, built from its release
# source for the head unit, and the app's bridge to it (voice.c), in one library:
# libvoice.so (arm64-v8a only, see app/voice.gradle).
cmake_minimum_required(VERSION 3.22)
project(voice C CXX)

include(FetchContent)
# Pinned: the release's source, checked against its SHA-256.
FetchContent_Declare(whisper
    URL      https://github.com/ggml-org/whisper.cpp/archive/refs/tags/v1.9.6.tar.gz
    URL_HASH SHA256=7ab15dc88022d2425ad94dcffd8abbf1b6d7018089b4e48d6b40780738e0b445)

# whisper.cpp and ggml linked into libvoice.so: nothing else to ship.
set(BUILD_SHARED_LIBS      OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_TESTS    OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
set(WHISPER_BUILD_SERVER   OFF CACHE BOOL "" FORCE)
set(WHISPER_ALL_WARNINGS   OFF CACHE BOOL "" FORCE)
# For the head unit's CPU (MT2712: Cortex-A72 and A35, plain ARMv8), not the
# machine building it.
set(GGML_NATIVE            OFF CACHE BOOL "" FORCE)
# ggml's own thread pool, so there's no OpenMP library to ship.
set(GGML_OPENMP            OFF CACHE BOOL "" FORCE)
FetchContent_MakeAvailable(whisper)

add_library(voice SHARED voice.c)
target_link_libraries(voice PRIVATE whisper android log)
target_compile_options(voice PRIVATE -O3)
target_link_options(voice PRIVATE -Wl,--gc-sections -Wl,--exclude-libs,ALL)
