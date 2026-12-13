cmake_minimum_required(VERSION 3.22)
project(hven LANGUAGES C CXX)

# llama.cpp, built as static libraries and linked into libhven.so.
set(BUILD_SHARED_LIBS OFF)
# Our minimum CPU: ARMv8.2 with dot product and FP16 arithmetic; the app checks both before loading (Cpu.kt).
set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16")
# ggml's own thread pool instead of OpenMP: one less runtime library to ship.
set(GGML_OPENMP OFF)
add_subdirectory(../../../../third_party/llama.cpp llama.cpp)
# Configure again when the submodule moves: saved prompts (PrefixCache.kt) depend on the commit compiled into ggml.
set(LLAMA_HEAD ${CMAKE_CURRENT_SOURCE_DIR}/../../../../.git/modules/third_party/llama.cpp/HEAD)
if(EXISTS ${LLAMA_HEAD})
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS ${LLAMA_HEAD})
endif()

# Builds libhven.so, which Gradle packages into the APK.
add_library(hven SHARED hven.cpp)
target_include_directories(hven PRIVATE ../../../../third_party/llama.cpp/src)
# log: Android's logging library (logcat).
target_link_libraries(hven PRIVATE llama log)
