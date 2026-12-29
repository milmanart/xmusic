@echo off
setlocal
rem Configure, build and test xcore for Windows x64 (MSVC + Ninja).
rem Optional environment overrides:
rem   XCORE_VCVARS     path to vcvars64.bat
rem   XCORE_CMAKE_BIN  directory containing cmake.exe and ninja.exe
rem   JAVA_HOME        JDK home with include\jni.h and include\win32\jni_md.h
rem   XCORE_BUILD_TYPE Release (default) or Debug

set "ROOT=%~dp0.."
for %%I in ("%ROOT%") do set "ROOT=%%~fI"

if not defined XCORE_VCVARS set "XCORE_VCVARS=C:\Program Files\Microsoft Visual Studio\18\Community\VC\Auxiliary\Build\vcvars64.bat"
if not defined XCORE_CMAKE_BIN if exist "%LOCALAPPDATA%\Android\Sdk\cmake\3.22.1\bin\cmake.exe" set "XCORE_CMAKE_BIN=%LOCALAPPDATA%\Android\Sdk\cmake\3.22.1\bin"
if not defined JAVA_HOME set "JAVA_HOME=C:\Program Files\Java\jdk-21.0.10"
if not defined XCORE_BUILD_TYPE set "XCORE_BUILD_TYPE=Release"

if not exist "%XCORE_VCVARS%" (
    echo ERROR: vcvars64.bat not found: %XCORE_VCVARS%
    exit /b 1
)
if defined XCORE_CMAKE_BIN set "PATH=%XCORE_CMAKE_BIN%;%PATH%"

call "%XCORE_VCVARS%" >nul
if %errorlevel% neq 0 exit /b %errorlevel%

set "BUILD=%ROOT%\build\windows-x64"
if /I not "%XCORE_BUILD_TYPE%"=="Release" set "BUILD=%ROOT%\build\windows-x64-%XCORE_BUILD_TYPE%"

rem A build directory copied/moved with the repository has a stale CMakeCache pointing at the old source path.
set "ROOT_FWD=%ROOT:\=/%"
if exist "%BUILD%\CMakeCache.txt" (
    findstr /X /C:"CMAKE_HOME_DIRECTORY:INTERNAL=%ROOT_FWD%" "%BUILD%\CMakeCache.txt" >nul 2>nul
    if errorlevel 1 (
        echo Stale CMake cache for another source path in "%BUILD%"; removing it
        rmdir /s /q "%BUILD%"
        if exist "%BUILD%" (
            echo ERROR: could not remove stale build directory "%BUILD%"
            exit /b 1
        )
    )
)

cmake -S "%ROOT%" -B "%BUILD%" -G Ninja -DCMAKE_BUILD_TYPE=%XCORE_BUILD_TYPE% -DXCORE_BUILD_TESTS=ON -DXCORE_DESKTOP_JNI=ON "-DJAVA_HOME=%JAVA_HOME%"
if %errorlevel% neq 0 exit /b %errorlevel%

cmake --build "%BUILD%"
if %errorlevel% neq 0 exit /b %errorlevel%

echo.
echo Running "%BUILD%\xcore_tests.exe"
"%BUILD%\xcore_tests.exe"
exit /b %errorlevel%
