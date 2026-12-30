cmake_minimum_required(VERSION 3.16)
project(xmusic_win_video CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

option(XMUSIC_VIDEO_SANITIZE "Build portable tests with ASan/UBSan" OFF)

add_library(xmusic_video_core STATIC
    src/protocol.cpp
    src/fake_frame_source.cpp
    src/temp_file.cpp
    src/worker_core.cpp
)
target_include_directories(xmusic_video_core PUBLIC ${CMAKE_CURRENT_SOURCE_DIR}/src)
if(MSVC)
    target_compile_options(xmusic_video_core PRIVATE /W4 /utf-8)
else()
    target_compile_options(xmusic_video_core PRIVATE -Wall -Wextra -Wpedantic)
    if(XMUSIC_VIDEO_SANITIZE)
        target_compile_options(xmusic_video_core PUBLIC -fsanitize=address,undefined -fno-omit-frame-pointer)
        target_link_options(xmusic_video_core PUBLIC -fsanitize=address,undefined)
    endif()
endif()

add_executable(xmusic_video_fake_worker
    src/fake_worker_main.cpp
)
target_link_libraries(xmusic_video_fake_worker PRIVATE xmusic_video_core)
if(MSVC)
    target_compile_options(xmusic_video_fake_worker PRIVATE /W4 /utf-8)
else()
    target_compile_options(xmusic_video_fake_worker PRIVATE -Wall -Wextra -Wpedantic)
endif()

add_executable(xmusic_video_tests
    tests/video_tests.cpp
)
target_link_libraries(xmusic_video_tests PRIVATE xmusic_video_core)
if(MSVC)
    target_compile_options(xmusic_video_tests PRIVATE /W4 /utf-8)
else()
    target_compile_options(xmusic_video_tests PRIVATE -Wall -Wextra -Wpedantic)
endif()

enable_testing()
add_test(NAME xmusic_video_tests COMMAND xmusic_video_tests $<TARGET_FILE:xmusic_video_fake_worker>)

# Windows production worker. Media Foundation / WinHTTP / COM are resolved dynamically at runtime;
# mfuuid.lib contributes static GUID data only (no Media Foundation DLL import).
if(WIN32)
    add_executable(xmusic-video-worker
        src/worker_main_win.cpp
        src/win_mf_backend.cpp
    )
    target_link_libraries(xmusic-video-worker PRIVATE xmusic_video_core mfuuid)
    target_compile_definitions(xmusic-video-worker PRIVATE UNICODE _UNICODE WIN32_LEAN_AND_MEAN NOMINMAX)
    if(MSVC)
        target_compile_options(xmusic-video-worker PRIVATE /W4 /utf-8)
    else()
        target_compile_options(xmusic-video-worker PRIVATE -Wall -Wextra -Wpedantic)
    endif()
    set_target_properties(xmusic-video-worker PROPERTIES OUTPUT_NAME "xmusic-video-worker")
    install(TARGETS xmusic-video-worker RUNTIME DESTINATION .)
endif()
