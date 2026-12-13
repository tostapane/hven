# Builds the fingerprint program for the phone, with llama.cpp's ggml configured as in the app.
# Built by evaluation/scripts/fingerprint.py; FP_ARCH changes the CPU target (e.g. armv8.6-a+dotprod+i8mm for Pixel 8 and newer).
cmake_minimum_required(VERSION 3.22)
project(fingerprint LANGUAGES C CXX)

set(BUILD_SHARED_LIBS OFF)
set(FP_ARCH "armv8.2-a+dotprod" CACHE STRING "CPU target, same default as the app")
set(GGML_CPU_ARM_ARCH ${FP_ARCH} CACHE STRING "" FORCE)
set(GGML_OPENMP OFF CACHE BOOL "" FORCE)
# On in the app too: llama.cpp's own CMake turns it on by default.
set(GGML_LLAMAFILE ON CACHE BOOL "" FORCE)
add_subdirectory(../../third_party/llama.cpp/ggml ggml)

add_executable(fingerprint fingerprint.cpp)
target_link_libraries(fingerprint PRIVATE ggml)
