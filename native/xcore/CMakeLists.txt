cmake_minimum_required(VERSION 3.22)
project(xcore C CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_POSITION_INDEPENDENT_CODE ON)

option(XCORE_ANDROID_JNI "Build the Android JNI bridge into libxcore.so" OFF)
option(XCORE_DESKTOP_JNI "Build the desktop JNI bridge into the xcore shared library" OFF)

# Reviewed vendored stb_vorbis single-header backend (Windows local decoder only). No FetchContent or package
# resolution: the header must already exist in-tree with the reviewed size/SHA-256 recorded in
# third_party/stb_vorbis/PROVENANCE.md. Missing header (or XCORE_WITH_VORBIS=OFF) builds a reduced matrix with the
# OGG_VORBIS bit clear; a mismatching header fails configuration instead of silently building unreviewed code.
set(_xcore_stb_vorbis_dir "${CMAKE_CURRENT_SOURCE_DIR}/third_party/stb_vorbis")
set(_xcore_stb_vorbis_header "${_xcore_stb_vorbis_dir}/stb_vorbis.h")
set(_xcore_stb_vorbis_sha256 "97a8febc738e6a29fafc8d8bc557c7f17ad3db7ba6544485f59395cc6008b764")
if(WIN32 AND EXISTS "${_xcore_stb_vorbis_header}")
    set(_xcore_with_vorbis_default ON)
else()
    set(_xcore_with_vorbis_default OFF)
endif()
option(XCORE_WITH_VORBIS "Build the reviewed vendored Windows Ogg Vorbis decoder" ${_xcore_with_vorbis_default})
# Re-run configure (and re-verify provenance hashes) whenever vendored inputs change in an incremental build.
set_property(DIRECTORY APPEND PROPERTY CMAKE_CONFIGURE_DEPENDS
    "${_xcore_stb_vorbis_header}"
    "${_xcore_stb_vorbis_dir}/LICENSE"
    "${_xcore_stb_vorbis_dir}/PROVENANCE.md")
if(XCORE_WITH_VORBIS AND WIN32)
    if(NOT EXISTS "${_xcore_stb_vorbis_header}")
        message(FATAL_ERROR "XCORE_WITH_VORBIS=ON requires ${_xcore_stb_vorbis_header}")
    endif()
    if(NOT EXISTS "${_xcore_stb_vorbis_dir}/LICENSE" OR NOT EXISTS "${_xcore_stb_vorbis_dir}/PROVENANCE.md")
        message(FATAL_ERROR "Reviewed stb_vorbis LICENSE/PROVENANCE.md missing in ${_xcore_stb_vorbis_dir}")
    endif()
    file(SIZE "${_xcore_stb_vorbis_header}" _xcore_stb_vorbis_size)
    file(SHA256 "${_xcore_stb_vorbis_header}" _xcore_stb_vorbis_actual)
    if(NOT _xcore_stb_vorbis_size EQUAL 199371)
        message(FATAL_ERROR "Reviewed stb_vorbis.h size mismatch: ${_xcore_stb_vorbis_size} (expected 199371)")
    endif()
    if(NOT _xcore_stb_vorbis_actual STREQUAL _xcore_stb_vorbis_sha256)
        message(FATAL_ERROR "Reviewed stb_vorbis.h SHA-256 mismatch: ${_xcore_stb_vorbis_actual}")
    endif()
    message(STATUS "xcore: vendored stb_vorbis Ogg Vorbis decoder enabled (reviewed header verified)")
elseif(XCORE_WITH_VORBIS AND NOT WIN32)
    message(STATUS "xcore: XCORE_WITH_VORBIS is Windows-only; building reduced non-Vorbis configuration")
endif()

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
    src/eq_fir.cpp
    src/engine.cpp
    src/mp4_demux.cpp
    src/pcm_convert.cpp
    src/aac_mf_decoder.cpp
    src/media_probe.cpp
    src/local_decoder.cpp
    src/ogg_decoder.cpp
    src/adts_index.cpp
    src/vorbis_backend.cpp
    src/miniaudio_impl.c
)

# Rely on explicit header dependencies for the Ninja/MSVC build: localized /showIncludes output makes the
# compiler-generated dependency prefix unreliable on some machines, which otherwise leaves stale objects with a
# mismatched class layout (e.g. xc_engine_create allocating an old sizeof(Engine)).
set(XCORE_HEADERS
    "${CMAKE_CURRENT_SOURCE_DIR}/include/xcore.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/engine.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/eq_fir.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/track.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/bytestore.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/pcmstore.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/intervals.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/webm.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/mdx_stft.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/mp4_demux.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/pcm_convert.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/aac_mf_decoder.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/media_probe.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/local_decoder.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/ogg_decoder.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/src/adts_index.h"
    "${CMAKE_CURRENT_SOURCE_DIR}/third_party/miniaudio/miniaudio.h"
)
if(EXISTS "${_xcore_stb_vorbis_header}")
    list(APPEND XCORE_HEADERS "${_xcore_stb_vorbis_header}")
endif()
set_source_files_properties(${XCORE_SOURCES} PROPERTIES OBJECT_DEPENDS "${XCORE_HEADERS}")
set_source_files_properties(tests/xcore_tests.cpp PROPERTIES OBJECT_DEPENDS "${XCORE_HEADERS};${CMAKE_CURRENT_SOURCE_DIR}/tests/aac_fixtures.h;${CMAKE_CURRENT_SOURCE_DIR}/tests/mp4_cases.h;${CMAKE_CURRENT_SOURCE_DIR}/tests/local_fixtures.h;${CMAKE_CURRENT_SOURCE_DIR}/tests/local_cases.h")

# Shared target setup for the core library (used by xcore and, with desktop JNI, by the static test core).
function(xcore_configure_target tgt)
    target_include_directories(${tgt} PUBLIC include PRIVATE src third_party/miniaudio)
    if(MSVC)
        target_compile_options(${tgt} PRIVATE
            $<$<COMPILE_LANGUAGE:CXX>:/W3 /wd4100 /wd4244 /wd4267 /wd4996 /utf-8>
            $<$<COMPILE_LANGUAGE:C>:/W3 /wd4100 /wd4244 /wd4267 /wd4996 /utf-8>)
    else()
        target_compile_options(${tgt} PRIVATE
            $<$<COMPILE_LANGUAGE:CXX>:-Wall -Wextra -Wno-unused-parameter>
            $<$<COMPILE_LANGUAGE:C>:-Wall -Wextra -Wno-unused-parameter>)
    endif()
    # miniaudio loads the Windows system libraries (ole32, winmm, avrt) at run time with LoadLibrary,
    # so no extra link libraries are needed on Windows. The AAC path uses only GUID/COM support libraries
    # (mfuuid, wmcodecdspuuid, ole32, uuid); mfplat.dll is loaded dynamically at run time.
    if(WIN32)
        target_link_libraries(${tgt} PUBLIC mfuuid wmcodecdspuuid ole32 uuid)
        if(XCORE_WITH_VORBIS)
            target_compile_definitions(${tgt} PRIVATE XCORE_WITH_VORBIS=1)
            target_include_directories(${tgt} PRIVATE "${_xcore_stb_vorbis_dir}")
        endif()
    endif()
    if(APPLE)
        target_link_libraries(${tgt} PUBLIC "-framework CoreAudio" "-framework AudioToolbox" "-framework CoreFoundation")
    endif()
endfunction()

if(XCORE_ANDROID_JNI)
    set_source_files_properties(android/xcore_jni.cpp PROPERTIES OBJECT_DEPENDS "${XCORE_HEADERS}")
    add_library(xcore SHARED ${XCORE_SOURCES} android/xcore_jni.cpp)
elseif(XCORE_DESKTOP_JNI)
    set_source_files_properties(desktop/xcore_jni_desktop.cpp PROPERTIES OBJECT_DEPENDS "${XCORE_HEADERS}")
    add_library(xcore SHARED ${XCORE_SOURCES} desktop/xcore_jni_desktop.cpp)
    # JNI headers: JAVA_HOME (CMake variable or environment) first, then FindJNI.
    set(_xcore_java_home "$ENV{JAVA_HOME}")
    if(JAVA_HOME)
        set(_xcore_java_home "${JAVA_HOME}")
    endif()
    if(_xcore_java_home AND EXISTS "${_xcore_java_home}/include/jni.h")
        if(WIN32)
            set(_xcore_jni_platform win32)
        elseif(APPLE)
            set(_xcore_jni_platform darwin)
        else()
            set(_xcore_jni_platform linux)
        endif()
        target_include_directories(xcore PRIVATE "${_xcore_java_home}/include"
                                                   "${_xcore_java_home}/include/${_xcore_jni_platform}")
    else()
        find_package(JNI REQUIRED)
        target_include_directories(xcore PRIVATE ${JNI_INCLUDE_DIRS})
    endif()
else()
    add_library(xcore STATIC ${XCORE_SOURCES})
endif()

xcore_configure_target(xcore)
target_link_libraries(xcore PRIVATE opus)

if(ANDROID)
    find_library(log-lib log)
    set(_xcore_android_libs ${log-lib} dl m)
else()
    set(_xcore_android_libs "")
endif()

if(ANDROID)
    target_link_libraries(xcore PRIVATE ${_xcore_android_libs})
    # 16 KB page alignment (required for new Play uploads on Android 15+ devices).
    target_link_options(xcore PRIVATE "-Wl,-z,max-page-size=16384")
endif()

# Host-side tests run on the emulator via adb (built with the NDK as a plain executable).
if(XCORE_BUILD_TESTS)
    if(XCORE_DESKTOP_JNI OR XCORE_ANDROID_JNI)
        # A JNI build (shared library exporting only JNI entry points) must never carry the test-only hook;
        # build the same core statically for the host test executable.
        add_library(xcore_tests_core STATIC ${XCORE_SOURCES})
        xcore_configure_target(xcore_tests_core)
        target_compile_definitions(xcore_tests_core PRIVATE XCORE_ENABLE_TEST_NO_DEVICE=1)
        target_link_libraries(xcore_tests_core PRIVATE opus ${_xcore_android_libs})
        set(_xcore_tests_core xcore_tests_core)
    else()
        target_compile_definitions(xcore PRIVATE XCORE_ENABLE_TEST_NO_DEVICE=1)
        set(_xcore_tests_core xcore)
    endif()
    add_executable(xcore_tests tests/xcore_tests.cpp)
    target_compile_definitions(xcore_tests PRIVATE XCORE_ENABLE_TEST_NO_DEVICE=1)
    target_link_libraries(xcore_tests PRIVATE ${_xcore_tests_core} opus ${_xcore_android_libs})
    target_include_directories(xcore_tests PRIVATE src third_party/miniaudio)
endif()
