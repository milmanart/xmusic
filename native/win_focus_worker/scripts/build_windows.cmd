@echo off
setlocal
rem Builds xmusic-focus-worker.exe on Windows (x64, C++17, no vendored ORT or DirectML binaries).
rem Review/approval is still required before any ORT/DirectML/model payload is distributed.
set "ROOT=%~dp0.."
for %%I in ("%ROOT%") do set "ROOT=%%~fI"
cmake -S "%ROOT%" -B "%ROOT%\build\windows-x64" -A x64 -G "Visual Studio 17 2022" || exit /b 1
cmake --build "%ROOT%\build\windows-x64" --config Release || exit /b 1
ctest --test-dir "%ROOT%\build\windows-x64" -C Release --output-on-failure || exit /b 1
echo Built: %ROOT%\build\windows-x64\Release\xmusic-focus-worker.exe
