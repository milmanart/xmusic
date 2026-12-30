@echo off
setlocal EnableExtensions
rem Configure, build and test xmusic-rtc-worker.exe on Windows x64 (MSVC + Ninja).
rem Default build has no libdatachannel: the worker builds and honestly rejects with BACKEND_UNAVAILABLE.
rem Set XMUSIC_WIN_RTC_USE_LIBDATACHANNEL=ON and point CMAKE_PREFIX_PATH at an externally installed,
rem owner-approved libdatachannel (nothing is vendored or downloaded by this script).
rem Optional environment overrides:
rem   XCORE_VCVARS     path to vcvars64.bat
rem   XCORE_CMAKE_BIN  directory containing cmake.exe, ninja.exe and ctest.exe
rem   XCORE_BUILD_TYPE Release (default) or Debug
rem   CMAKE_EXE        path or name of cmake.exe (default: cmake)
rem   XMUSIC_WIN_RTC_USE_LIBDATACHANNEL OFF (default) or ON
rem   CMAKE_PREFIX_PATH directory containing the installed libdatachannel package (when ON)

set "ROOT=%~dp0.."
for %%I in ("%ROOT%") do set "ROOT=%%~fI"

if not defined XCORE_VCVARS set "XCORE_VCVARS=C:\Program Files\Microsoft Visual Studio\18\Community\VC\Auxiliary\Build\vcvars64.bat"
if not defined XCORE_CMAKE_BIN if exist "%LOCALAPPDATA%\Android\Sdk\cmake\3.22.1\bin\cmake.exe" set "XCORE_CMAKE_BIN=%LOCALAPPDATA%\Android\Sdk\cmake\3.22.1\bin"
if not defined XCORE_BUILD_TYPE set "XCORE_BUILD_TYPE=Release"
if not defined CMAKE_EXE set "CMAKE_EXE=cmake"
if not defined XMUSIC_WIN_RTC_USE_LIBDATACHANNEL set "XMUSIC_WIN_RTC_USE_LIBDATACHANNEL=OFF"
if defined XMUSIC_LIBDATACHANNEL_PREFIX if not defined CMAKE_PREFIX_PATH set "CMAKE_PREFIX_PATH=%XMUSIC_LIBDATACHANNEL_PREFIX%"

if not exist "%XCORE_VCVARS%" (
    echo ERROR: vcvars64.bat not found: %XCORE_VCVARS%
    exit /b 1
)
if defined XCORE_CMAKE_BIN set "PATH=%XCORE_CMAKE_BIN%;%PATH%"

call "%XCORE_VCVARS%" >nul
if errorlevel 1 exit /b 1

set "BUILD=%ROOT%\build\windows-x64"
if not exist "%BUILD%\CMakeCache.txt" goto :configure
set "ROOT_FWD=%ROOT:\=/%"
findstr /X /C:"CMAKE_HOME_DIRECTORY:INTERNAL=%ROOT_FWD%" "%BUILD%\CMakeCache.txt" >nul 2>nul
if errorlevel 1 goto :clean_build
findstr /X /C:"CMAKE_GENERATOR:INTERNAL=Ninja" "%BUILD%\CMakeCache.txt" >nul 2>nul
if not errorlevel 1 goto :configure
:clean_build
echo Stale CMake cache in "%BUILD%"; removing it
rmdir /s /q "%BUILD%"
if exist "%BUILD%" (
    echo ERROR: could not remove stale build directory "%BUILD%"
    exit /b 1
)
:configure
rem Default configuration: -G Ninja -DCMAKE_BUILD_TYPE=Release into build\windows-x64.
"%CMAKE_EXE%" -S "%ROOT%" -B "%BUILD%" -G Ninja "-DCMAKE_BUILD_TYPE=%XCORE_BUILD_TYPE%" "-DXMUSIC_WIN_RTC_USE_LIBDATACHANNEL=%XMUSIC_WIN_RTC_USE_LIBDATACHANNEL%" -DXMUSIC_WIN_RTC_FAKE_BACKEND=OFF -DXMUSIC_WIN_RTC_BUILD_TESTS=ON
if errorlevel 1 exit /b 1
"%CMAKE_EXE%" --build "%BUILD%"
if errorlevel 1 exit /b 1
if not exist "%BUILD%\xmusic-rtc-worker.exe" (
    echo ERROR: xmusic-rtc-worker.exe was not produced under "%BUILD%"
    exit /b 1
)
if not exist "%BUILD%\win_rtc_tests.exe" (
    echo ERROR: win_rtc_tests.exe was not produced under "%BUILD%"
    exit /b 1
)
set "CTEST_EXE=ctest"
if defined XCORE_CMAKE_BIN if exist "%XCORE_CMAKE_BIN%\ctest.exe" set "CTEST_EXE=%XCORE_CMAKE_BIN%\ctest.exe"
for %%I in ("%CMAKE_EXE%") do if exist "%%~dpIctest.exe" set "CTEST_EXE=%%~dpIctest.exe"
"%CTEST_EXE%" --test-dir "%BUILD%" --output-on-failure
if errorlevel 1 exit /b 1
echo Built "%BUILD%\xmusic-rtc-worker.exe"
exit /b 0
