# xcore desktop build (Windows x64, MSVC)

Standalone copy of `mobile/xcore` with a desktop JNI bridge. It builds:

- `build/windows-x64/xcore.dll` — xcore core + the desktop JNI bridge exporting the same
  `Java_win_milmanart_xmusic_audio_XCoreNative_*` symbols as `android/xcore_jni.cpp`.
- `build/windows-x64/xcore_tests.exe` — host unit tests, linked against a private static
  `xcore_tests_core` + `opus` (the DLL exports only the JNI entry points).

Everything under `build/` is ignored by the repository root `.gitignore` (`build/` pattern).

## Prerequisites

- Visual Studio 18 Community with MSVC 14.51 (`vcvars64.bat`).
- CMake and Ninja (the working setup uses the Android SDK copies in
  `C:\Users\milma\AppData\Local\Android\Sdk\cmake\3.22.1\bin`).
- JDK 21 with JNI headers (`include\jni.h` and `include\win32\jni_md.h`); the default is
  `C:\Program Files\Java\jdk-21.0.10`. `-DJAVA_HOME=...` or the `JAVA_HOME` environment
  variable is accepted; if it has no JNI headers CMake falls back to `find_package(JNI)`.
- A working Windows audio output device (the engine tests open a real device).

## Build and test

From a normal terminal:

```bat
C:\Users\milma\RiderProjects\xMusic\unified\native\xcore\scripts\build_windows.cmd
```

The script configures, builds and runs `xcore_tests.exe`, and exits with the test binary's
exit code (currently `1` because of the inherited `test_host_handoff` failures below). Optional
environment overrides: `XCORE_VCVARS`, `XCORE_CMAKE_BIN`, `JAVA_HOME`, `XCORE_BUILD_TYPE`
(`Release` by default; `Debug` goes to `build\windows-x64-Debug`).

Manual equivalent (Release):

```bat
call "C:\Program Files\Microsoft Visual Studio\18\Community\VC\Auxiliary\Build\vcvars64.bat"
set "PATH=C:\Users\milma\AppData\Local\Android\Sdk\cmake\3.22.1\bin;%PATH%"
set "ROOT=C:\Users\milma\RiderProjects\xMusic\unified\native\xcore"
cmake -S "%ROOT%" -B "%ROOT%\build\windows-x64" -G Ninja ^
  -DCMAKE_BUILD_TYPE=Release -DXCORE_BUILD_TESTS=ON -DXCORE_DESKTOP_JNI=ON ^
  "-DJAVA_HOME=C:\Program Files\Java\jdk-21.0.10"
cmake --build "%ROOT%\build\windows-x64"
"%ROOT%\build\windows-x64\xcore_tests.exe"
```

Debug build:

```bat
set "XCORE_BUILD_TYPE=Debug"
C:\Users\milma\RiderProjects\xMusic\unified\native\xcore\scripts\build_windows.cmd
```

Output directory for Debug: `build\windows-x64-Debug\`.

## Outputs and checks

- `build\windows-x64\xcore.dll` — 36 exports, all `Java_win_milmanart_xmusic_audio_XCoreNative_*`
  (JNIEXPORT on Windows x64, undecorated).
- `build\windows-x64\xcore.lib` — import library for the JNI symbols.
- `build\windows-x64\xcore_tests.exe` — test executable; `build\windows-x64\xcore_tests_core.lib`.

Verify exports and imports from a vcvars shell:

```bat
dumpbin /EXPORTS "%ROOT%\build\windows-x64\xcore.dll" | findstr XCoreNative
dumpbin /DEPENDENTS "%ROOT%\build\windows-x64\xcore.dll"
```

`xcore.dll` imports only `KERNEL32.dll`, `MSVCP140.dll`, `VCRUNTIME140*.dll` and UCRT
(`api-ms-win-crt-*`). No `winmm`/`ole32`/`avrt` import library is needed: miniaudio loads
those system DLLs with `LoadLibrary`/`GetProcAddress` at run time.

## Portability changes vs `mobile/xcore`

- `CMakeLists.txt`: MSVC warning flags (`/W3 /wd4100 /wd4244 /wd4267 /wd4996 /utf-8`) for C and
  C++, GNU/Clang keeps `-Wall -Wextra -Wno-unused-parameter` (now also for C). Added
  `XCORE_DESKTOP_JNI` (default OFF): builds `xcore` SHARED with
  `desktop/xcore_jni_desktop.cpp`, locates JNI headers, and builds a static
  `xcore_tests_core` for `xcore_tests.exe`. Android/GNU paths are unchanged.
- `desktop/xcore_jni_desktop.cpp`: copy of the Android bridge with identical exported names
  and signatures; `__android_log_print` replaced by `fprintf(stderr, ...)`; includes `<jni.h>`
  only. `android/xcore_jni.cpp` is untouched in the copy.
- `src/miniaudio_impl.c`: when `_WIN32`, enables the WASAPI, DirectSound and WinMM backends
  (miniaudio picks WASAPI first). On Android/iOS the original AAudio/OpenSL/CoreAudio macros
  are unchanged.
- `src/engine.cpp`: `<pthread.h>` included only for Android/Linux (where `pthread_setname_np`
  is used); non-Android `XLOG` now writes to `stderr` with a `xcore: ` prefix instead of
  being a no-op.
- `tests/xcore_tests.cpp`: compile-only fixes for MSVC: added `<algorithm>`, forward
  declaration of `tone_webm()`, `__builtin_sin` -> `std::sin`, and `uint64_t(0)` to
  disambiguate `PcmStore::evict_outside`/`clear` overloads. No expectations changed.

## Known test caveats at current mobile HEAD (`ee06474` / xcore from `edd12c4`)

- `test_host_handoff` fails 4 assertions (lines 383, 390, 407, 419): mobile changed
  `kVocalRampMs` from `25.f` to `1000.f` (`src/engine.cpp`), but the test still expects the
  instrumental to be at full gain after only `4 * 960 = 3840` frames (80 ms) and hosts its
  synthetic data at sample 0. This is inherited from `mobile/xcore`, not an MSVC issue
  (Debug and Release show the same 4 failures).
- `test_xf_track_lifetime` is timing-sensitive on a live device: `Engine::play()` starts the
  output device, whose WASAPI callback can finish the 15 ms crossfade during the test's
  20 ms sleep, so `!wa.expired()` (line 129) fails intermittently (observed ~1 in 10 runs).
  The unit tests manually call `Engine::render()` while the device callback also renders.
- Third-party Opus emits harmless `cl: ... warning D9002: ignoring unknown command line
  option "-msse4.1"` under MSVC (from `third_party/opus` CMake logic, not this project).
