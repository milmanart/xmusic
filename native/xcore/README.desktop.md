# xcore desktop build (Windows x64, MSVC)

The shared C++17 xcore engine with a desktop JNI bridge (moved from `old/xmusic-mobile`; the original
sources stay in the archive repository). It builds:

- `build/windows-x64/xcore.dll` - xcore core + the desktop JNI bridge exporting the same
  `Java_win_milmanart_xmusic_audio_XCoreNative_*` symbols as `android/xcore_jni.cpp`.
- `build/windows-x64/xcore_tests.exe` - host unit tests, linked against a private static
  `xcore_tests_core` + `opus` (the DLL exports only the JNI entry points and carries no test hooks).

Everything under `build/` is ignored by the repository root `.gitignore` (`build/` pattern).

## Prerequisites

- Visual Studio 18 Community with MSVC 14.51 (`vcvars64.bat`).
- CMake and Ninja (the working setup uses the Android SDK copies in
  `C:\Users\milma\AppData\Local\Android\Sdk\cmake\3.22.1\bin`).
- JDK 21 with JNI headers (`include\jni.h` and `include\win32\jni_md.h`); the default is
  `C:\Program Files\Java\jdk-21.0.10`. `-DJAVA_HOME=...` or the `JAVA_HOME` environment
  variable is accepted; if it has no JNI headers CMake falls back to `find_package(JNI)`.
- A working Windows audio output device only for actual playback; the unit tests run deterministically
  with the test-only no-device hook (`XCORE_ENABLE_TEST_NO_DEVICE` is compiled into `xcore_tests_core`
  and `xcore_tests.exe` sets `XCORE_TEST_NO_DEVICE=1`, never into the DLL).

## Build and test

From the repository root (`C:\Users\milma\RiderProjects\xMusic`):

```bat
.\native\xcore\scripts\build_windows.cmd
```

The script:
- removes a stale `build\windows-x64\CMakeCache.txt` whose `CMAKE_HOME_DIRECTORY` points at another
  source path (for example after moving/copying the repository);
- configures, builds and runs `xcore_tests.exe`, and exits with the test binary's exit code (0 on the
  current tree). Optional environment overrides: `XCORE_VCVARS`, `XCORE_CMAKE_BIN`, `JAVA_HOME`,
  `XCORE_BUILD_TYPE` (`Release` by default; `Debug` goes to `build\windows-x64-Debug`).

Manual equivalent (Release):

```bat
call "C:\Program Files\Microsoft Visual Studio\18\Community\VC\Auxiliary\Build\vcvars64.bat"
set "PATH=C:\Users\milma\AppData\Local\Android\Sdk\cmake\3.22.1\bin;%PATH%"
set "ROOT=C:\Users\milma\RiderProjects\xMusic\native\xcore"
cmake -S "%ROOT%" -B "%ROOT%\build\windows-x64" -G Ninja ^
  -DCMAKE_BUILD_TYPE=Release -DXCORE_BUILD_TESTS=ON -DXCORE_DESKTOP_JNI=ON ^
  "-DJAVA_HOME=C:\Program Files\Java\jdk-21.0.10"
cmake --build "%ROOT%\build\windows-x64"
"%ROOT%\build\windows-x64\xcore_tests.exe"
```

Build the DLL before running the Gradle JNI smoke tests (`:audio:desktopTest` includes `jniSmoke`,
which loads `xcore.dll` from `native/xcore/build/windows-x64` or `-PxcoreDir=<dir>`).

Debug build:

```bat
set "XCORE_BUILD_TYPE=Debug"
.\native\xcore\scripts\build_windows.cmd
```

Output directory for Debug: `build\windows-x64-Debug\`.

## Outputs and checks

- `build\windows-x64\xcore.dll` - 36 exports, all `Java_win_milmanart_xmusic_audio_XCoreNative_*`
  (JNIEXPORT on Windows x64, undecorated).
- `build\windows-x64\xcore.lib` - import library for the JNI symbols.
- `build\windows-x64\xcore_tests.exe` - test executable; `build\windows-x64\xcore_tests_core.lib`.

Verify exports and imports from a vcvars shell:

```bat
dumpbin /EXPORTS "%ROOT%\build\windows-x64\xcore.dll" | findstr XCoreNative
dumpbin /DEPENDENTS "%ROOT%\build\windows-x64\xcore.dll"
```

`xcore.dll` imports only `KERNEL32.dll`, `MSVCP140.dll`, `VCRUNTIME140*.dll` and UCRT
(`api-ms-win-crt-*`). No `winmm`/`ole32`/`avrt` import library is needed: miniaudio loads
those system DLLs with `LoadLibrary`/`GetProcAddress` at run time.

## Portability changes vs the archived mobile xcore

- `CMakeLists.txt`: MSVC warning flags (`/W3 /wd4100 /wd4244 /wd4267 /wd4996 /utf-8`) for C and
  C++, GNU/Clang keeps `-Wall -Wextra -Wno-unused-parameter` (now also for C). Added
  `XCORE_DESKTOP_JNI` (default OFF): builds `xcore` SHARED with
  `desktop/xcore_jni_desktop.cpp`, locates JNI headers, and builds a static
  `xcore_tests_core` for `xcore_tests.exe` whenever either JNI library is built. Android/GNU paths
  are unchanged.
- `desktop/xcore_jni_desktop.cpp`: copy of the Android bridge with identical exported names
  and signatures; `__android_log_print` replaced by `fprintf(stderr, ...)`; includes `<jni.h>`
  only. `android/xcore_jni.cpp` is untouched in the copy.
- `src/miniaudio_impl.c`: when `_WIN32`, enables the WASAPI, DirectSound and WinMM backends
  (miniaudio picks WASAPI first). On Android/iOS the original AAudio/OpenSL/CoreAudio macros
  are unchanged.
- `src/engine.cpp`: `<pthread.h>` included only for Android/Linux (where `pthread_setname_np`
  is used); non-Android `XLOG` now writes to `stderr` with a `xcore: ` prefix instead of
  being a no-op; debug tap captures are immutable control-published buffers (`tap_active_` atomic
  pointer, buffers retained until engine destruction) so the realtime callback never takes a lock
  or waits while `tap_start` allocates a new capture; `play()` publishes `XC_EV_DEVICE_ERROR` when
  opening/starting the output device fails; deliberate stops (`stopping_`) suppress miniaudio's
  synchronous stopped notification so pause/idle shutdown is not reported as a hardware failure.
- `src/engine.h`: atomic capture pointer/retained capture list (`tap_mu_`, `tap_captures_`) and
  `stopping_` flag.
- `tests/xcore_tests.cpp`: compile-only fixes for MSVC: added `<algorithm>`, forward
  declaration of `tone_webm()`, `__builtin_sin` -> `std::sin`, and `uint64_t(0)` to
  disambiguate `PcmStore::evict_outside`/`clear` overloads; `test_host_handoff` updated for the
  1.0 s vocal ramp, and the engine tests run with `XCORE_TEST_NO_DEVICE=1`.

## Headless unit tests

`xcore_tests.exe` builds its own deterministic test core (no WASAPI device) and currently passes
all test groups (`OK (0 failures)`), including the mixer/crossfade coverage, concurrent debug tap
restart (`test_tap_concurrent_restart`), deliberate-stop notification suppression and the 1.0 s
vocal ramp handoff. The real output device path is additionally exercised by the desktop
application smoke run and the Gradle JNI smoke (`:audio:desktopTest`).

Third-party Opus emits harmless `cl: ... warning D9002: ignoring unknown command line
option "-msse4.1"` under MSVC (from `third_party/opus` CMake logic, not this project).
