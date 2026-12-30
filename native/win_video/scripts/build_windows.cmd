@echo off
setlocal
rem Build xmusic-video-worker.exe for Windows x64 (MSVC + Windows SDK).
rem No third-party dependencies. Media Foundation entry points are loaded dynamically at runtime;
rem only mfuuid.lib (static GUID data) is linked.
rem Optional environment overrides:
rem   XCORE_VCVARS     path to vcvars64.bat
rem   XCORE_BUILD_TYPE Release (default) or Debug
rem   CMAKE_EXE        full path to cmake.exe (falls back to cmake on PATH)

set "ROOT=%~dp0.."
for %%I in ("%ROOT%") do set "ROOT=%%~fI"

if not defined XCORE_VCVARS set "XCORE_VCVARS=C:\Program Files\Microsoft Visual Studio\18\Community\VC\Auxiliary\Build\vcvars64.bat"
if not defined XCORE_BUILD_TYPE set "XCORE_BUILD_TYPE=Release"

if not exist "%XCORE_VCVARS%" (
    echo ERROR: vcvars64.bat not found: %XCORE_VCVARS%
    exit /b 1
)

call "%XCORE_VCVARS%" >nul
if %errorlevel% neq 0 exit /b %errorlevel%

if not defined CMAKE_EXE set "CMAKE_EXE=cmake"
where "%CMAKE_EXE%" >nul 2>nul
if %errorlevel% equ 0 (
    set "BUILD=%ROOT%\build\windows-x64"
    "%CMAKE_EXE%" -S "%ROOT%" -B "%BUILD%" -G "NMake Makefiles" -DCMAKE_BUILD_TYPE=%XCORE_BUILD_TYPE%
    if %errorlevel% neq 0 exit /b %errorlevel%
    "%CMAKE_EXE%" --build "%BUILD%" --target xmusic-video-worker
    if %errorlevel% neq 0 exit /b %errorlevel%
    echo Built "%BUILD%\xmusic-video-worker.exe"
    exit /b 0
)

rem No CMake: compile directly with cl (portable core + Windows backend).
set "OUT=%ROOT%\build\windows-x64"
if not exist "%OUT%" mkdir "%OUT%"
set "OPT=/O2 /DNDEBUG"
if /I not "%XCORE_BUILD_TYPE%"=="Release" set "OPT=/Od /Zi /D_DEBUG"

cl /nologo /std:c++17 /EHsc /MD /utf-8 %OPT% /DUNICODE /D_UNICODE /DWIN32_LEAN_AND_MEAN /DNOMINMAX ^
    /I "%ROOT%\src" ^
    "%ROOT%\src\protocol.cpp" "%ROOT%\src\fake_frame_source.cpp" "%ROOT%\src\temp_file.cpp" ^
    "%ROOT%\src\worker_core.cpp" "%ROOT%\src\win_mf_backend.cpp" "%ROOT%\src\worker_main_win.cpp" ^
    /Fo"%OUT%\\" /Fe:"%OUT%\xmusic-video-worker.exe" ^
    /link mfuuid.lib
if %errorlevel% neq 0 exit /b %errorlevel%

echo Built "%OUT%\xmusic-video-worker.exe"
exit /b 0
