cmake_minimum_required(VERSION 3.22)
project(win_rtc CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

option(XMUSIC_WIN_RTC_USE_LIBDATACHANNEL "Link an externally installed libdatachannel (no download)" OFF)
option(XMUSIC_WIN_RTC_FAKE_BACKEND "Build the portable test-only fake backend into xmusic-rtc-worker" OFF)
option(XMUSIC_WIN_RTC_BUILD_TESTS "Build portable fake-backend worker tests" ON)
option(XMUSIC_WIN_RTC_SANITIZE "Enable ASan/UBSan on non-MSVC test builds" OFF)

if(XMUSIC_WIN_RTC_USE_LIBDATACHANNEL AND XMUSIC_WIN_RTC_FAKE_BACKEND)
    message(FATAL_ERROR "XMUSIC_WIN_RTC_USE_LIBDATACHANNEL and XMUSIC_WIN_RTC_FAKE_BACKEND are mutually exclusive")
endif()

find_package(Threads REQUIRED)

set(WIN_RTC_CORE_SOURCES
    src/protocol.cpp
    src/ice_policy.cpp
    src/worker_core.cpp
    src/fake_backend.cpp
    src/unavailable_backend.cpp
    src/worker_main.cpp
)
set(WIN_RTC_CORE_HEADERS
    src/protocol.h
    src/ice_policy.h
    src/rtc_backend.h
    src/worker_core.h
    src/worker_main.h
    src/fake_backend.h
)

add_library(win_rtc_core STATIC ${WIN_RTC_CORE_SOURCES} ${WIN_RTC_CORE_HEADERS})
target_include_directories(win_rtc_core PUBLIC src)
target_link_libraries(win_rtc_core PUBLIC Threads::Threads)

if(MSVC)
    target_compile_options(win_rtc_core PRIVATE /W3 /utf-8 /permissive- /EHsc)
    target_compile_definitions(win_rtc_core PUBLIC NOMINMAX WIN32_LEAN_AND_MEAN _CRT_SECURE_NO_WARNINGS)
else()
    target_compile_options(win_rtc_core PRIVATE -Wall -Wextra -Wno-unused-parameter)
    if(XMUSIC_WIN_RTC_SANITIZE)
        target_compile_options(win_rtc_core PUBLIC -fsanitize=address,undefined -fno-omit-frame-pointer)
        target_link_options(win_rtc_core PUBLIC -fsanitize=address,undefined)
    endif()
endif()

if(XMUSIC_WIN_RTC_USE_LIBDATACHANNEL)
    # Dependency approval is required: this project never downloads or vendors libdatachannel/OpenSSL/ICE stacks.
    # Supply an installed CMake package (LibDataChannel::LibDataChannel) or include/lib + datachannel library.
    find_package(LibDataChannel CONFIG QUIET)
    set(_ldc_target "")
    if(TARGET LibDataChannel::LibDataChannel)
        set(_ldc_target LibDataChannel::LibDataChannel)
    elseif(TARGET LibDataChannel::datachannel)
        set(_ldc_target LibDataChannel::datachannel)
    else()
        find_path(LIBDATACHANNEL_INCLUDE_DIR rtc/rtc.hpp)
        find_library(LIBDATACHANNEL_LIBRARY NAMES datachannel)
        if(NOT LIBDATACHANNEL_INCLUDE_DIR OR NOT LIBDATACHANNEL_LIBRARY)
            message(FATAL_ERROR
                "XMUSIC_WIN_RTC_USE_LIBDATACHANNEL=ON requires an installed libdatachannel (approved dependency); "
                "no package, rtc/rtc.hpp or datachannel library was found. Nothing is downloaded automatically.")
        endif()
    endif()
    target_sources(win_rtc_core PRIVATE src/libdatachannel_backend.cpp)
    target_compile_definitions(win_rtc_core PUBLIC XMUSIC_HAVE_LIBDATACHANNEL=1)
    if(_ldc_target)
        target_link_libraries(win_rtc_core PUBLIC ${_ldc_target})
    else()
        target_include_directories(win_rtc_core PUBLIC "${LIBDATACHANNEL_INCLUDE_DIR}")
        target_link_libraries(win_rtc_core PUBLIC "${LIBDATACHANNEL_LIBRARY}")
    endif()
    if(WIN32)
        # OpenSSL's Windows certificate store integration (used by libdatachannel TLS) needs crypt32.
        target_link_libraries(win_rtc_core PUBLIC crypt32)
    endif()
endif()

add_executable(xmusic-rtc-worker src/main.cpp)
target_link_libraries(xmusic-rtc-worker PRIVATE win_rtc_core)
if(XMUSIC_WIN_RTC_FAKE_BACKEND)
    target_compile_definitions(xmusic-rtc-worker PRIVATE XMUSIC_WIN_RTC_TEST_FAKE_BACKEND=1)
endif()
if(MSVC)
    target_compile_options(xmusic-rtc-worker PRIVATE /W3 /utf-8 /permissive- /EHsc)
endif()

if(XMUSIC_WIN_RTC_BUILD_TESTS)
    enable_testing()
    add_executable(win_rtc_tests tests/win_rtc_tests.cpp)
    target_link_libraries(win_rtc_tests PRIVATE win_rtc_core)
    if(MSVC)
        target_compile_options(win_rtc_tests PRIVATE /W3 /utf-8 /permissive- /EHsc)
    else()
        target_compile_options(win_rtc_tests PRIVATE -Wall -Wextra)
    endif()
    add_test(NAME win_rtc_tests COMMAND win_rtc_tests)
endif()
