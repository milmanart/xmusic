@echo off
setlocal
rem Configure and build win_smtc.dll for Windows x64 (MSVC + Windows SDK 10.0.26100 C++/WinRT headers).
rem Optional environment overrides:
rem   XCORE_VCVARS     path to vcvars64.bat
rem   JAVA_HOME        JDK home with include\jni.h and include\win32\jni_md.h
rem   XCORE_BUILD_TYPE Release (default) or Debug

set "ROOT=%~dp0.."
for %%I in ("%ROOT%") do set "ROOT=%%~fI"

if not defined XCORE_VCVARS set "XCORE_VCVARS=C:\Program Files\Microsoft Visual Studio\18\Community\VC\Auxiliary\Build\vcvars64.bat"
if not defined JAVA_HOME set "JAVA_HOME=C:\Program Files\Java\jdk-21.0.10"
if not defined XCORE_BUILD_TYPE set "XCORE_BUILD_TYPE=Release"

if not exist "%XCORE_VCVARS%" (
    echo ERROR: vcvars64.bat not found: %XCORE_VCVARS%
    exit /b 1
)

call "%XCORE_VCVARS%" >nul
if %errorlevel% neq 0 exit /b %errorlevel%

set "OUT=%ROOT%\build\windows-x64"
if exist "%ROOT%\build\windows-x64\win_smtc.dll" del /q "%ROOT%\build\windows-x64\win_smtc.dll"
if not exist "%OUT%" mkdir "%OUT%"

set "CPPWINRT=%WindowsSdkDir%Include\%WindowsSdkVersion%cppwinrt"
if not exist "%CPPWINRT%\winrt\base.h" (
    echo ERROR: C++/WinRT headers not found under "%CPPWINRT%"
    exit /b 1
)

set "OPT=/O2 /DNDEBUG"
if /I not "%XCORE_BUILD_TYPE%"=="Release" set "OPT=/Od /Zi /D_DEBUG"

cl /nologo /std:c++20 /EHsc /MD /utf-8 /LD %OPT% ^
    /I "%JAVA_HOME%\include" /I "%JAVA_HOME%\include\win32" /I "%CPPWINRT%" ^
    "%ROOT%\src\win_smtc_jni.cpp" ^
    /Fo"%OUT%\\" /Fe:"%OUT%\win_smtc.dll" ^
    /link /IMPLIB:"%OUT%\win_smtc.lib" /PDB:"%OUT%\win_smtc.pdb" windowsapp.lib ole32.lib user32.lib
if %errorlevel% neq 0 exit /b %errorlevel%

echo Built "%OUT%\win_smtc.dll"
exit /b 0
