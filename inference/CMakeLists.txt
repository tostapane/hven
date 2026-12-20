# Builds libhven.so, Hven's native library (hven.cpp and llama.cpp), for Android (app/build.gradle.kts) and for the
# computer it runs on (evaluation/runner/build.gradle.kts).
cmake_minimum_required(VERSION 3.22)
project(hven LANGUAGES C CXX)

# llama.cpp, built as static libraries and linked into libhven.so.
set(BUILD_SHARED_LIBS OFF)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)
# ggml's own thread pool instead of OpenMP: one less runtime library to ship.
set(GGML_OPENMP OFF)
if(ANDROID)
    # Our minimum CPU: ARMv8.2 with dot product and FP16 arithmetic; the app checks both before loading (Cpu.kt).
    set(GGML_CPU_ARM_ARCH "armv8.2-a+dotprod+fp16")
endif()
set(LLAMA_CPP ${CMAKE_CURRENT_SOURCE_DIR}/../third_party/llama.cpp)
add_subdirectory(${LLAMA_CPP} llama.cpp)
# Configure again when the submodule moves: saved prompts (PrefixCache.kt) depend on the commit compiled into ggml.
set(LLAMA_HEAD ${CMAKE_CURRENT_SOURCE_DIR}/../.git/modules/third_party/llama.cpp/HEAD)
if(EXISTS ${LLAMA_HEAD})
    set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS ${LLAMA_HEAD})
endif()

add_library(hven SHARED hven.cpp)
target_include_directories(hven PRIVATE ${LLAMA_CPP}/src)
if(ANDROID)
    # log: Android's logging library (logcat).
    target_link_libraries(hven PRIVATE llama log)
else()
    # JNI comes with the JDK. Only its headers are needed.
    find_package(Java REQUIRED COMPONENTS Development)
    find_package(JNI REQUIRED COMPONENTS JVM)
    target_include_directories(hven PRIVATE ${JNI_INCLUDE_DIRS})
    target_link_libraries(hven PRIVATE llama)
    # Checks thinking.h with a model's vocabulary, without inference: built and run by hand (see the file).
    add_executable(thinking_test EXCLUDE_FROM_ALL thinking_test.cpp)
    target_link_libraries(thinking_test PRIVATE llama)
    # Checks lfm25.gbnf against the parser's test calls, without a model: built and run by hand (see the file).
    add_executable(grammar_test EXCLUDE_FROM_ALL grammar_test.cpp)
    target_include_directories(grammar_test PRIVATE ${LLAMA_CPP}/src)
    target_link_libraries(grammar_test PRIVATE llama)
endif()
