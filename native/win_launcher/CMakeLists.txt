cmake_minimum_required(VERSION 3.22)
project(xmusic_win_launcher CXX)

set(CMAKE_CXX_STANDARD 17)
set(CMAKE_CXX_STANDARD_REQUIRED ON)
set(CMAKE_CXX_EXTENSIONS OFF)

# Portable launcher core (current.json state machine, recovery, rollback, orchestration). Builds everywhere.
add_library(xmusic_launcher_core STATIC
    launcher_core.cpp
    launcher_core.h
)
target_include_directories(xmusic_launcher_core PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
if(MSVC)
    target_compile_options(xmusic_launcher_core PRIVATE /W4)
else()
    target_compile_options(xmusic_launcher_core PRIVATE -Wall -Wextra -Wpedantic)
endif()

# Stable GUI launcher binary: <install-root>/xMusic.exe. Windows only; no third-party dependencies.
if(WIN32)
    add_executable(xMusic WIN32
        launcher.cpp
        launcher_core.h
    )
    target_link_libraries(xMusic PRIVATE xmusic_launcher_core shell32)
    target_compile_definitions(xMusic PRIVATE UNICODE _UNICODE WIN32_LEAN_AND_MEAN NOMINMAX)
    set_target_properties(xMusic PROPERTIES
        OUTPUT_NAME "xMusic"
        DEBUG_POSTFIX ""
    )
    if(MINGW)
        target_link_options(xMusic PRIVATE -municode)
    endif()
    if(MSVC)
        target_compile_options(xMusic PRIVATE /W4 /utf-8)
    else()
        target_compile_options(xMusic PRIVATE -Wall -Wextra -Wpedantic)
    endif()
    install(TARGETS xMusic RUNTIME DESTINATION .)
endif()

# Portable install/upgrade/uninstall transaction core (fake + real std::filesystem tests; no Windows APIs).
add_library(xmusic_installer_core STATIC
    installer_core.cpp
    installer_core.h
)
target_include_directories(xmusic_installer_core PUBLIC ${CMAKE_CURRENT_SOURCE_DIR})
target_link_libraries(xmusic_installer_core PUBLIC xmusic_launcher_core)
if(MSVC)
    target_compile_options(xmusic_installer_core PRIVATE /W4)
else()
    target_compile_options(xmusic_installer_core PRIVATE -Wall -Wextra -Wpedantic)
endif()

# Portable rollback/launch tests (fake filesystem + fake runner; no real JVM or Windows APIs required).
add_executable(launcher_tests
    launcher_tests.cpp
    launcher_core.h
)
target_link_libraries(launcher_tests PRIVATE xmusic_launcher_core)
if(MSVC)
    target_compile_options(launcher_tests PRIVATE /W4 /utf-8)
else()
    target_compile_options(launcher_tests PRIVATE -Wall -Wextra -Wpedantic)
endif()

add_executable(installer_tests
    installer_tests.cpp
    installer_core.h
)
target_link_libraries(installer_tests PRIVATE xmusic_installer_core xmusic_launcher_core)
if(MSVC)
    target_compile_options(installer_tests PRIVATE /W4 /utf-8)
else()
    target_compile_options(installer_tests PRIVATE -Wall -Wextra -Wpedantic)
endif()

enable_testing()
add_test(NAME launcher_tests COMMAND launcher_tests)
add_test(NAME installer_tests COMMAND installer_tests)
