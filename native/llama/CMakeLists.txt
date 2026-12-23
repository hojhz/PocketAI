cmake_minimum_required(VERSION 3.22.1)
project(pocketmoe_llama LANGUAGES CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)

# The JNI bridge (com.pocketmoe.app.nativebridge.LlamaJni) is now a pure-Rust
# cdylib in native/rust/pocketmoe_llama, built by scripts/build-rust-native.py
# and wired into the APK as generated jniLibs (see app/build.gradle). This
# CMake project only (1) builds llama.cpp for the cpu flavor, or (2) validates
# the prebuilt Snapdragon package for the npu flavor. No C++ bridge target.

set(
    POCKETMOE_LLAMA_PREBUILT_DIR
    ""
    CACHE PATH
    "Root of a prebuilt llama.cpp package containing include/ and lib/"
)

if(NOT "${POCKETMOE_LLAMA_PREBUILT_DIR}" STREQUAL "")
    set(POCKETMOE_PREBUILT_INCLUDE
        "${POCKETMOE_LLAMA_PREBUILT_DIR}/include"
    )
    set(POCKETMOE_PREBUILT_LIBRARY
        "${POCKETMOE_LLAMA_PREBUILT_DIR}/lib/libllama.so"
    )
    if(NOT EXISTS "${POCKETMOE_PREBUILT_INCLUDE}/llama.h" OR
       NOT EXISTS "${POCKETMOE_PREBUILT_LIBRARY}")
        message(FATAL_ERROR
            "Invalid POCKETMOE_LLAMA_PREBUILT_DIR: expected include/llama.h "
            "and lib/libllama.so"
        )
    endif()
    # Prebuilt libraries are staged by :app:syncNpuJniLibs; nothing to compile.
elseif(EXISTS "${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp/CMakeLists.txt")
    # llama.cpp is a git submodule at native/llama/llama.cpp (pinned commit in LLAMA_PIN.json).
    set(LLAMA_BUILD_TESTS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_EXAMPLES OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_SERVER OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_TOOLS OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_APP OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_HTML OFF CACHE BOOL "" FORCE)
    set(LLAMA_BUILD_COMMON OFF CACHE BOOL "" FORCE)
    # libmtmd provides the multimodal/OCR projector runtime used by the
    # PaddleOCR-VL image path. Build it as a standalone shared library.
    set(LLAMA_BUILD_MTMD ON CACHE BOOL "" FORCE)
    add_subdirectory(${CMAKE_CURRENT_SOURCE_DIR}/llama.cpp ${CMAKE_CURRENT_BINARY_DIR}/llama.cpp)
else()
    # Neither a prebuilt package nor llama.cpp sources: leave the build empty.
    # The Rust bridge links against libllama.so at runtime.
endif()
