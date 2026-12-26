# xMusic Unified — Desktop (`:apps:desktop`)

First runnable Windows/macOS JVM desktop slice of xMusic Unified on top of the shared KMP modules
(`:base`, `:net`, `:audio`, `:player`, `:ui`, …). It is **guest-only**: it browses, searches and plays
the public YouTube Music catalog without an account.

## Requirements

- JDK 21 (`JAVA_HOME`), Windows 10/11 x64 (or macOS with the matching `libxcore.dylib`).
- Native audio core `xcore` built into `unified/native/xcore/build/windows-x64` (or pass
  `-PxcoreDir=<dir>` / `-Dxmusic.xcore.dir=<dir>`). The app starts without it — catalog browsing still
  works and a non-blocking banner reports that the audio engine is unavailable; playback is not faked.
- No Android SDK is needed for the desktop target.

## Run

From `unified/`:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21.0.10'

# 1) Normal run through Gradle (Compose Desktop `run` task):
.\gradlew.bat :apps:desktop:run --console=plain

# 2) Direct launch without the Gradle daemon in the measured path (cold-start metrics / smoke):
.\gradlew.bat :apps:desktop:stageDesktopRuntime --console=plain
.\apps\desktop\build\stage\xmusic.bat
# or:
& 'C:\Program Files\Java\jdk-21.0.10\bin\java.exe' "@unified\apps\desktop\build\stage\jvmArgs.txt"
```

`stageDesktopRuntime` writes `build/stage/lib/*.jar` (app + runtime classpath), `build/stage/jvmArgs.txt`
(`-Dxmusic.xcore.dir=...`, `-Djavax.net.ssl.trustStoreType=Windows-ROOT`, `-Dfile.encoding=UTF-8`,
`-cp ...`, main class `win.milmanart.xmusic.desktop.MainKt`) and `build/stage/xmusic.bat` (uses
`%JAVA_HOME%\bin\java.exe`, falls back to the JDK that built the stage).

### Smoke / metrics mode

`--smoke-exit-ms=<N>` (or `-Dxmusic.smokeExitMs=<N>`) opens the real window, waits for the first rendered
frame, keeps the window open for `N` ms (clamped to 250 ms … 600 000 ms; invalid values are ignored), prints
one JSON line to stdout, shuts the graph down and exits with code 0:

```powershell
.\apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=3000
# or
.\gradlew.bat :apps:desktop:run -PxcoreDir=native/xcore/build/windows-x64 --args="--smoke-exit-ms=3000"
```

Example line:

```json
{"event":"xmusic.desktop.smoke","pid":32352,"firstFrameMs":2228,"smokeMs":3000,"uptimeMs":5273,"heapUsedMiB":34.3,"heapMaxMiB":8124.0,"xcoreVersion":"xcore 0.1.0 (opus 1.6.1, miniaudio 0.11.26)","audioEngine":"Ready","profileDir":"C:\\Users\\milma\\AppData\\Local\\xMusic-Unified"}
```

No secrets, cookies, tokens or URLs are written to the JSON or to the logs.

### TLS trust store

On Windows the app sets `javax.net.ssl.trustStoreType=Windows-ROOT` as the first action of `main()`
(before any HTTP/TLS client exists) unless a value is already provided, and the Gradle launcher passes the
same `-D` flag. This is required on machines with TLS interception (e.g. Norton) and harmless otherwise.

## Profile and data isolation

- Windows: `%LOCALAPPDATA%\xMusic-Unified` (fallback `%USERPROFILE%\.xmusic-unified` when `LOCALAPPDATA` is missing).
- macOS: `~/Library/Application Support/xMusic-Unified`.
- Other JVMs: `~/.local/share/xMusic-Unified`.
- Override for tests/portable runs: `-Dxmusic.desktop.profileDir=<abs or relative dir>`.

The unified client **never** reads or writes the existing Python client profiles
(`%APPDATA%\xMusic`, `%LOCALAPPDATA%\xMusic`); the override is rejected if it points there.

`prefs.json` is a flat JSON object of non-secret service preferences (`ui.theme`, `ui.window.w/h`,
`audio.volume`, `audio.quality`, `yt.visitorData`, …), written atomically (temp file + fsync + move;
`.corrupt-<ts>` quarantine on corruption), thread-safe, with an explicit `flush()` on exit. Keys that look
like secrets (cookie/password/token/secret/credential/authorization) are rejected by `FilePrefs`.

`AppLanguage` stores its `language.txt` under `%APPDATA%\xMusic-Unified` (separate from the Python
`%APPDATA%\xMusic` profile).

## Implemented in this slice

- Guest catalog browsing, search, artist/album/playlist pages, library-less browsing, queue and playback
  through the shared `:ui` Compose UI (adaptive layout from W8) and `:player`/`:audio`/xcore at 48 kHz.
- `DesktopGraph`: one dependency graph per process — `FilePrefs`, `CapabilityRegistry`, `Platform.httpClient()`
  (OkHttp, no disk cache), guest `InnerTube(http, prefs, jsSolver = null)`, `createAudioEngine()` with honest
  fallback to `UnavailableAudioEngine`, `Player(yt, http, engine)` with restored quality/volume, in-memory
  `InMemoryPersonalizationStore` + `ChoiceTracker` attached (`downloads = null`, no offload/RTC,
  no Connect broker, no sign-in/update callbacks, no telemetry upload), all-no-op `DesktopIntegration`.
- Honest capability states passed to `App(..., capabilities = graph.capabilities)`; the UI hides or blocks
  unavailable features instead of showing dead controls.
- Deterministic bounded shutdown (`shutdown()` / `shutdownBlocking()`, idempotent, thread-safe):
  `player.shutdown()` (≤ 3 s) → `integration.close()` → `engine.close()` exactly once (+
  `shutdownAudioEngine()` safety net) → clear session secret store → `AUDIO_ENGINE = Unknown` →
  `closeHttpClient()` (cancels OkHttp dispatcher/pool) → `prefs.flush()`. Window close, smoke exit, JVM
  shutdown hook and a final explicit `exitProcess(0)` after cleanup.
- Window size restored from `ui.window.w` / `ui.window.h` (default 900×640, clamped to 420×560 …
  4096×2400), minimum window size 420×560, debounced save on resize and save on close.
- `UnavailableAudioEngine`: `STOPPED` status, zero cursor, no events, no-op commands, `createTrack` throws;
  a red top banner "Аудиоядро xcore недоступно: …" is shown while browsing still works.
- `DesktopIntegration` interfaces (`TrayController`, `GlobalHotkeyManager`, `MediaSessionBridge`,
  `SleepInhibitor`, `PowerEventMonitor`) with no-op implementations — seams for Windows tray /
  `RegisterHotKey` / SMTC and macOS Now Playing later. In-window shortcuts are handled by `:ui`.

## Deliberately not wired (reported as `Unavailable` in `CapabilityRegistry`)

| Capability | Reason code | Why |
|---|---|---|
| `FOCUS_LOCAL`, `FOCUS_NPU`, `FOCUS_GPU` | `adapter_not_wired` | Local Focus ML adapter is not wired in the unified desktop slice; the Python desktop separator remains the reference. |
| `FOCUS_HOST` | `not_implemented` | Focus host over RTC/WebRTC is not implemented on desktop. |
| `EQUALIZER` | `not_implemented` | EQ profile, presets and FIR design exist in `:audio`, but audible FIR DSP is not wired into xcore yet. |
| `AUDIO_MOOD`, `AUDIO_FEATURES` | `adapter_not_wired` | Streaming mood analysis / audio feature extraction pipeline not wired on desktop. |
| `PERSONALIZATION_SYNC` | `not_implemented` | Needs Connect; local personalization of this run is in-memory only. |
| `CONNECT_SYNC` | `adapter_not_wired` | First slice runs without the broker (`connect = null`); existing Connect code is preserved. |
| `YOUTUBE_SIGN_IN` | `adapter_not_wired` | Guest-only slice; existing login implementations (Android/Python) are untouched. |
| `OFFLINE_DOWNLOADS` | `adapter_not_wired` | `player.downloads = null`. |
| `TRACK_VIDEO`, `SUBTITLE_TRANSLATION` | `not_implemented` | Desktop actuals are not implemented (no video surface / ML Kit). |
| `UPDATES` | `not_implemented` | No update feed or installer in this slice (no production update URLs). |
| `WIDGETS` | `not_implemented` | Not implemented. |
| `SYSTEM_TRAY`, `GLOBAL_HOTKEYS`, `MEDIA_SESSION`, `SLEEP_INHIBIT` | `adapter_not_wired` | `DesktopIntegration` uses no-op bridges; nothing is registered with the OS. |

`AUDIO_ENGINE` is `Ready(<xcore version>)` when native engine creation succeeds, otherwise
`Unavailable(runtime_missing, "Аудиоядро xcore недоступно: …")`; after shutdown it becomes `Unknown`.

## Secrets

`DesktopSecretStore` (alias `InMemorySecretStore`) is a **session-only** `SecretStore`: values live in RAM
only, are thread-safe and are cleared on shutdown. Nothing is written to disk. OS-backed encryption
(Windows DPAPI / macOS Keychain) is intentionally deferred to a later slice. Because the desktop slice
never signs in and never starts Connect, no production token is stored. `FilePrefs` refuses secret-like
keys.

## Tests

```powershell
.\gradlew.bat :apps:desktop:compileKotlinDesktop :apps:desktop:desktopTest --rerun-tasks --console=plain
```

- `FilePrefsTest` — get/put/delete, persistence, atomic replace, corrupt quarantine, non-string values,
  write failure + flush retry, 8-thread concurrency, profile isolation, secret-key rejection.
- `DesktopGraphLifecycleTest` — real xcore engine graph with temp profile, full capability table,
  prefs restore, guest state, secrets, ticker stopped after shutdown, engine closed exactly once,
  create/shutdown twice, fallback `UnavailableAudioEngine` on engine creation failure, concurrent shutdown.
- `DesktopSupportTest` — OS detection, profile paths per OS, legacy Python profile guard, window size
  clamping, session secret store thread safety, no-op integration capabilities, system-only context snapshot.
- `SmokeArgsTest` — `--smoke-exit-ms` / `-Dxmusic.smokeExitMs` parsing, precedence, invalid values, clamping.

The tests make no network calls and create no GUI. Root build passes `xmusic.xcore.dir` to `desktopTest`
when `native/xcore/build/windows-x64` exists (or `-PxcoreDir=...` is given).

## Native xcore

Build the Windows DLL with `native/xcore/scripts/build_windows.cmd` (MSVC/Ninja) so that
`native/xcore/build/windows-x64/xcore.dll` exists, or pass `-PxcoreDir=<dir with xcore.dll>` to Gradle /
`-Dxmusic.xcore.dir=<dir>` when launching `java` directly. Without the DLL the app still starts in
catalog-only mode with the diagnostic banner; no fake playback is possible.

## Current limitations / next steps

- macOS was not runtime-tested in this slice (JVM + Skiko code path is shared; `libxcore.dylib`,
  Keychain and Now Playing are future adapters).
- Connect, account sign-in, Focus, EQ DSP, downloads, video clips, subtitle translation, updates, tray,
  global hotkeys, media session, sleep inhibition and persistence of personalization are not connected yet.
- `DesktopSecretStore` is session-only (DPAPI/Keychain deferred).
- Smoke runs measure first frame + fixed delay and exit; use the staged launcher for cold-start numbers.
