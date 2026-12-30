cmake_minimum_required(VERSION 3.22)
project(xmusic_focus_worker CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

option(FOCUS_WORKER_SANITIZE "Enable ASan/UBSan for portable tests (GCC/Clang)" OFF)

add_library(focus_worker_core STATIC
    src/json.cpp
    src/protocol.cpp
    src/sha256.cpp
    src/runtime.cpp
    src/worker.cpp
)
target_include_directories(focus_worker_core PUBLIC include PRIVATE src)
if(MSVC)
    add_compile_definitions(NOMINMAX WIN32_LEAN_AND_MEAN _CRT_SECURE_NO_WARNINGS)
    target_compile_options(focus_worker_core PRIVATE /W3 /utf-8)
else()
    target_compile_options(focus_worker_core PRIVATE -Wall -Wextra -Wpedantic)
    target_link_libraries(focus_worker_core PUBLIC dl)
    if(FOCUS_WORKER_SANITIZE)
        target_compile_options(focus_worker_core PUBLIC -fsanitize=address,undefined -fno-omit-frame-pointer -g -O1)
        target_link_options(focus_worker_core PUBLIC -fsanitize=address,undefined)
    endif()
endif()

add_executable(xmusic-focus-worker src/main.cpp)
target_link_libraries(xmusic-focus-worker PRIVATE focus_worker_core)
if(MSVC)
    target_compile_options(xmusic-focus-worker PRIVATE /W3 /utf-8)
    set_target_properties(xmusic-focus-worker PROPERTIES OUTPUT_NAME "xmusic-focus-worker")
endif()

# Portable fake ORT + bridge shared library used by the dynamic-loader tests.
add_library(fake_ort_runtime MODULE tests/fake_ort_lib.cpp)
target_include_directories(fake_ort_runtime PRIVATE include)
if(MSVC)
    target_compile_options(fake_ort_runtime PRIVATE /W3 /utf-8)
    set_target_properties(fake_ort_runtime PROPERTIES PREFIX "" OUTPUT_NAME "onnxruntime")
else()
    target_compile_options(fake_ort_runtime PRIVATE -Wall -Wextra -Wpedantic)
    set_target_properties(fake_ort_runtime PROPERTIES PREFIX "lib" OUTPUT_NAME "onnxruntime")
endif()

enable_testing()
add_executable(focus_worker_tests tests/focus_worker_tests.cpp)
target_link_libraries(focus_worker_tests PRIVATE focus_worker_core)
if(MSVC)
    target_compile_options(focus_worker_tests PRIVATE /W3 /utf-8)
else()
    target_compile_options(focus_worker_tests PRIVATE -Wall -Wextra)
endif()
target_compile_definitions(focus_worker_tests PRIVATE FOCUS_FAKE_ORT_DIR=".")
add_dependencies(focus_worker_tests fake_ort_runtime)
add_test(NAME focus_worker_tests COMMAND focus_worker_tests WORKING_DIRECTORY "$<TARGET_FILE_DIR:fake_ort_runtime>")
