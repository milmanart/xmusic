cmake_minimum_required(VERSION 3.22)
project(xcore C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

option(XCORE_ANDROID_JNI "Build the Android JNI bridge into libxcore.so" OFF)

# libopus, decoder side only; no DNN extras (DRED/OSCE/deep PLC) to keep the binary small.
set(OPUS_BUILD_SHARED_LIBRARY OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_TESTING OFF CACHE BOOL "" FORCE)
set(OPUS_BUILD_PROGRAMS OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_PKG_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
set(OPUS_INSTALL_CMAKE_CONFIG_MODULE OFF CACHE BOOL "" FORCE)
set(OPUS_DRED OFF CACHE BOOL "" FORCE)
set(OPUS_OSCE OFF CACHE BOOL "" FORCE)
add_subdirectory(third_party/opus EXCLUDE_FROM_ALL)

set(XCORE_SOURCES
    src/xcore.cpp
    src/bytestore.cpp
    src/webm.cpp
    src/pcmstore.cpp
    src/mdx_stft.cpp
    src/track.cpp
    src/engine.cpp
    src/miniaudio_impl.c
)

if(XCORE_ANDROID_JNI)
    add_library(xcore SHARED ${XCORE_SOURCES} android/xcore_jni.cpp)
else()
    add_library(xcore STATIC ${XCORE_SOURCES})
endif()

target_include_directories(xcore PUBLIC include PRIVATE src third_party/miniaudio)
target_link_libraries(xcore PRIVATE opus)
target_compile_options(xcore PRIVATE $<$<COMPILE_LANGUAGE:CXX>:-Wall -Wextra -Wno-unused-parameter>)

if(ANDROID)
    find_library(log-lib log)
    target_link_libraries(xcore PRIVATE ${log-lib} dl m)
    # 16 KB page alignment (required for new Play uploads on Android 15+ devices).
    target_link_options(xcore PRIVATE "-Wl,-z,max-page-size=16384")
endif()

# Host-side tests run on the emulator via adb (built with the NDK as a plain executable).
if(XCORE_BUILD_TESTS)
    add_executable(xcore_tests tests/xcore_tests.cpp)
    target_link_libraries(xcore_tests PRIVATE xcore opus)
    target_include_directories(xcore_tests PRIVATE src third_party/miniaudio)
endif()
