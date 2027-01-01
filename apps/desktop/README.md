# xMusic Unified - Desktop (`:apps:desktop`)

Windows/macOS JVM desktop client of xMusic Unified on top of the shared KMP modules (`:base`, `:net`,
`:audio`, `:connect`, `:player`, `:ui`, `:personalization`, `:offload`, `:ml`). Catalog browsing, search
and streaming playback work as a guest. Connect device sync is enabled out of the box with the production broker
in the Windows release image and remains **opt-in** in dev/test runs; offline downloads are stored durably inside
the isolated profile, and the Windows build wires real tray, global-hotkey and sleep-inhibitor adapters.
Everything not genuinely implemented is reported as `Unavailable` in `CapabilityRegistry`.

## Requirements

- JDK 21 (`JAVA_HOME`), Windows 10/11 x64 (or macOS with the matching `libxcore.dylib`).
- Native audio core `xcore` built into `native/xcore/build/windows-x64` (or pass
  `-PxcoreDir=<dir>` / `-Dxmusic.xcore.dir=<dir>`). Without it catalog browsing still works, a non-blocking
  banner reports the missing engine, and playback is never faked.
- No Android SDK is needed for the desktop target.

## Run

From the repository root:

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21.0.10'

# 1) Normal run through Gradle (Compose Desktop `run` task):
.\gradlew.bat :apps:desktop:run --console=plain

# 2) Direct launch without the Gradle daemon in the measured path (cold-start metrics / smoke):
.\gradlew.bat :apps:desktop:stageDesktopRuntime --console=plain
.\apps\desktop\build\stage\xmusic.bat
# or:
& 'C:\Program Files\Java\jdk-21.0.10\bin\java.exe' "@apps\desktop\build\stage\jvmArgs.txt"
```

`stageDesktopRuntime` writes `build/stage/lib/*.jar` (app + runtime classpath, including JNA 5.18.1),
`build/stage/jvmArgs.txt` (`-Dxmusic.xcore.dir=...`, `-Djavax.net.ssl.trustStoreType=Windows-ROOT`,
`-Dfile.encoding=UTF-8`, `-cp ...`, main class `win.milmanart.xmusic.desktop.MainKt`) and
`build/stage/xmusic.bat`.

### Smoke / metrics mode

`--smoke-exit-ms=<N>` (or `-Dxmusic.smokeExitMs=<N>`) opens the real window, waits for the first rendered
frame, keeps the window open for `N` ms (clamped to 250 ms : 600 000 ms; invalid values are ignored), prints
one JSON line to stdout, shuts the graph down and exits with code 0:

```powershell
.\apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=3000
```

Example line:

```json
{"event":"xmusic.desktop.smoke","pid":23052,"firstFrameMs":2862,"smokeMs":3000,"uptimeMs":6074,"heapUsedMiB":31.4,"heapMaxMiB":8124.0,"xcoreVersion":"xcore 0.1.0 (opus 1.6.1, miniaudio 0.11.26)","audioEngine":"Ready","profileDir":"C:\\Users\\milma\\AppData\\Local\\xMusic-Unified"}
```

Smoke runs force Connect off, use no-op OS integration (no tray/hotkey/sleep registrations), start on
`Page.SEARCH` with an empty query so no catalog request fires at boot, and never touch a broker. No secrets,
cookies, tokens or broker URLs are written to the JSON or logs.

### TLS trust store

On Windows the app sets `javax.net.ssl.trustStoreType=Windows-ROOT` as the first action of `main()` unless
already provided (needed with TLS interception such as Norton; harmless otherwise).

## Profile and data isolation

- Windows: `%LOCALAPPDATA%\xMusic-Unified` (fallback `%USERPROFILE%\.xmusic-unified` when `LOCALAPPDATA` is missing).
- macOS: `~/Library/Application Support/xMusic-Unified`.
- Other JVMs: `~/.local/share/xMusic-Unified`.
- Override for tests/portable runs: `-Dxmusic.desktop.profileDir=<abs or relative dir>`.

The unified client **never** reads or writes the existing Python client profiles
(`%APPDATA%\xMusic`, `%LOCALAPPDATA%\xMusic`); the override is rejected if it points there.

Profile layout:

```text
prefs.json                                  non-secret service preferences (atomic replace, corrupt quarantine)
language.txt                                AppLanguage choice
secrets/connect-<endpoint-id>.v1.dpapi      Connect device token, Windows DPAPI (current user), endpoint-scoped
secrets/youtube.v1.dpapi                    reserved for a future YouTube session cookie (separate entropy)
downloads/index.json                        versioned offline library index (atomic replace)
downloads/<sha256(videoId)>.audio           validated WebM/Opus offline files
downloads/<sha256(videoId)>.*.part          in-flight downloads (cleaned on failure/cancel/startup)
```

`FilePrefs` is a flat JSON object of non-secret preferences (`ui.theme`, `ui.window.w/h`, `audio.volume`,
`audio.quality`, `connect.enabled`, `connect.url`, `hotkeys.enabled`, `ui.closeToTray`, `connect.name`, ...),
thread-safe, atomic, with corrupt-file quarantine. Keys that look like secrets
(cookie/password/token/secret/credential/authorization) are rejected.

## Implemented

- **Catalog and playback**: guest InnerTube (no cookies, no JS solver), search/home/artist/album/playlist,
  queue, adaptive UI, shared `:player`/`:audio`/xcore playback at 48 kHz.
- **DesktopGraph**: `FilePrefs`, platform secret store, `CapabilityRegistry`, shared ref-counted OkHttp client,
  `InnerTube`, `createAudioEngine()` with honest `UnavailableAudioEngine` fallback, one `Player` with restored
  quality/volume, `DesktopDownloads` attached to `player.downloads`, in-memory personalization +
  `ChoiceTracker`, optional opt-in Connect session, OS integration bridges. No telemetry upload, no offload/RTC.
- **Windows DPAPI SecretStore** (`DpapiSecretStore`): current-user `CryptProtectData`/`CryptUnprotectData`
  with `CRYPTPROTECT_UI_FORBIDDEN` via JNA `jna-platform`, purpose- and endpoint-specific entropy, unique
  sibling temp + fsync + atomic rename, symlink/oversize/corruption rejection, `close()` keeps the credential
  while `clear()` deletes it and surfaces errors. Non-Windows stays session-only (`InMemorySecretStore`) until
  Keychain/Secret Service adapters exist; `isPersistent=false` makes that visible to callers.
- **Connect** (`DesktopConnectConfig`, `DesktopConnectSession`): the Windows release app image
  (`-Dxmusic.release=1` in `jvmArgs.txt`) defaults to `wss://xmusic.milmanart.win/v1/ws`; dev/test runs without
  that flag stay disabled by default with no production broker. The broker address is not a user setting: release
  works by account out of the box. Dev/diagnostic overrides remain through `connect.enabled=1` + `connect.url` in
  `prefs.json` or the `XMUSIC_CONNECT_URL` environment override (and are surfaced only in developer-mode
  diagnostics); explicit `connect.enabled=0` disables the release default, and `XMUSIC_CONNECT_URL` still wins.
  URLs must be `wss://`
  (plain `ws://` only for loopback development), without embedded credentials, fragments, `..` path segments or
  sensitive query parameters. A fresh unconfigured dev profile opens no socket; the client is created only for a
  validated configuration, uses a separate WebSocket HTTP client, advertises real capabilities (`playback` only
  when xcore works; never `gpu_host`/`host_available`/`npu`), attaches to the player before `start()`, and stores
  its token in the endpoint-scoped DPAPI file. Pairing UI supports a
  6-digit code entry (`pair`), inviting another device (`createPairCode` + code/QR/expiry panel), pair-confirm
  dialogs, device rename/transfer/revoke, history and sign-out. Broker error text never reaches `ConnectUi.error`
  or logs (protocol code/class only). Failed durable sign-out keeps
  `connect.signout.pending.<endpointId>=1` (scoped to the broker endpoint), suppresses auto-restore and retries
  the deletion, surfacing `signOutPending` in the UI.
- **Offline downloads** (`DesktopDownloads`): single-lane IO worker; manual saves are pinned; smart mode keeps
  tracks heard 4+ times in 30 days (1 play keeps existing smart tracks) and prunes expired ones/manual pins are
  never evicted; 1 GB budget steps with 256 MiB headroom and 128 MiB per-track ceiling; temp file + fsync +
  atomic rename; WebM/Opus audio-only header validation (EBML magic, `A_OPUS`, no `V_VP*`/`V_AV1`); startup
  recovery of stale `.part`, missing/wrong-size entries, orphan `.audio` files, broken groups and corrupt index
  (quarantined); positional `OfflineFile` reads with bounds checks; removal of an open track is deferred until
  the last reader closes; interrupted transfers are cancelled and cleaned on shutdown. Contract-level playback
  uses the existing `Player.open()` offline path (no streaming resolver when the file exists).
- **OS integration** (`DesktopIntegration.forCurrentOs` on Windows; no-op elsewhere):
  - `AwtTrayController`: AWT `SystemTray` icon with Open / Play-pause / Next / Quit menu (EDT-safe);
    `SYSTEM_TRAY` is Ready only after the icon is really installed. Tray icon is installed at startup.
  - `WindowsGlobalHotkeys`: JNA `RegisterHotKey` + `MOD_NOREPEAT` on a dedicated message-loop thread;
    opt-in with `hotkeys.enabled=1`; default bindings `Ctrl+Alt+Space` (toggle), `Ctrl+Alt+Left/Right`
    (prev/next); all-or-nothing registration with rollback and `PROBE_FAILED` reason on conflicts; clean
    unregister via `PostThreadMessage(WM_QUIT)`.
  - `WindowsSleepInhibitor`: JNA `SetThreadExecutionState` on one dedicated native thread (`ES_CONTINUOUS |
    ES_SYSTEM_REQUIRED`, never display); native self-test during construction; graph acquires only while
    local audio is actually playing without Connect mirror/device error/loading and releases on
    pause/error/takeover/shutdown.
  - Close-to-tray is always active whenever the tray icon is really installed (no user setting): the window close
    button hides the window and playback continues; explicit exit is the tray menu's Quit item. Without a tray
    (or in smoke) closing quits with bounded shutdown. Window focus calls `graph.onForeground()` (network preload
    reset + Connect probe).
  - SMTC (`MEDIA_SESSION`) and `WM_POWERBROADCAST` (`PowerEventMonitor`) intentionally remain honest no-ops
    (`ADAPTER_NOT_WIRED`); a verified WinRT/COM bridge is future work.
- **Desktop settings card** (`DesktopSettingsCard` inside shared Settings): the normal user UI shows no technical
  Connect broker/tray/SMTC/sleep-inhibit settings or status rows — those behaviors are automatic (and the desktop
  card keeps only user-facing Discord controls). When developer mode (`ui.developer_mode`, existing Settings
  toggle) is enabled, the card additionally exposes the Connect broker override/save/disable diagnostics, the
  environment-override notice, and tray/hotkeys/SMTC/sleep capability rows. The broker URL field registers with
  `trackTextInputFocus` so window shortcuts (Space, arrows, `m`) never steal typing; prefs writes run on
  `Dispatchers.IO`, and states derive from the live capability snapshot.
- **Settings cleanup (owner, release UX):** normal users see no audio output-device picker: playback always
  starts on the OS/WASAPI default output, and legacy `audio.device` selections are ignored and cleared on
  restore. Device selection/enumeration remains a developer-mode diagnostic (`DesktopPlaybackControls`), as do
  Focus capability status rows and the legacy low-load switch. The duplicate Focus-mode switch was removed from
  Settings (Focus is controlled from the player/Now Playing); Focus render/preparation defaults to full speed
  (`lowLoad=false`, old `focus.low_load` cleared/ignored). Normal Focus UI keeps only useful controls when Focus
  is usable and hides raw host reasons; developer mode shows localized Focus diagnostics.
- **10-band equalizer UI** (`EqualizerUi.kt`, design consulted with Neon): compact vertical faders with a smooth
  response curve, dashed 0 dB line, +12/+6/0/−6/−12 dB axis, frequency labels, one-line scrollable preset chips
  (`[Выкл] [Свой] | presets`), Reset in the header (keeps the remembered Custom curve), hover/focus/keyboard
  arrows/Home/End/0/PageUp/PageDown and pointer/touch dragging. Wide cards fit all 10 bands; narrow `<380 dp`
  layouts pin the dB axis and horizontally scroll accessible 42 dp touch targets. Existing test tags and the
  host coalescing/awaiting-echo drag barrier are preserved; `ShortcutState.arrowInputFocused` keeps window
  volume/seek shortcuts from stealing fader arrows.
- **Capability registry**: every `FeatureKey` has an explicit state. `AUDIO_ENGINE`, `CONNECT_SYNC`,
  `OFFLINE_DOWNLOADS`, `SYSTEM_TRAY`, `GLOBAL_HOTKEYS`, `SLEEP_INHIBIT` follow live runtime state; language
  switches recompute localized messages without resetting dynamic states.
- **Shutdown**: deterministic, bounded, idempotent, thread-safe (`shutdown()` / `shutdownBlocking()`):
  stop player (<= 3 s) -> cancel/join downloads (<= 2.5 s) -> join/close opt-in Connect (<= 2.5 s) ->
  cancel capability observers and release any held sleep inhibitor -> close integration bridges (uninstall tray,
  unregister hotkeys, stop native threads) -> close engine exactly once -> close secret store session state ->
  reset runtime-backed capabilities (`AUDIO_ENGINE`, `OFFLINE_DOWNLOADS`, `CONNECT_SYNC`, integration keys)
  to `Unknown` -> release HTTP client -> flush prefs. The same cleanup runs (player shutdown + integration
  close + engine close + HTTP release) when `DesktopGraph.create()` fails halfway.
- **Window**: restored size (`ui.window.w/h`, clamped 420x560 : 4096x2400), debounced save, theme-matched
  background, `WindowKeyDispatcher` in-window shortcuts, tray hide/show.

## Deliberately not wired (reported as `Unavailable` in `CapabilityRegistry`)

| Capability | State / reason | Why |
|---|---|---|
| `CONNECT_SYNC` | `disabled_by_user` for unconfigured dev/test or explicit opt-out; `probe_failed` invalid config; `sign_in_required` configured/unlinked; `service_unavailable` linked but offline; `Ready("Connect proto 2")` after welcome | Windows release defaults to the production broker; dev/test/smoke stay isolated and opt-in. |
| `YOUTUBE_SIGN_IN` | `adapter_not_wired` | No desktop Google OAuth/YouTube cookie flow yet; catalog/search work as guest. |
| `FOCUS_LOCAL`, `FOCUS_NPU`, `FOCUS_GPU`, `FOCUS_HOST` | `adapter_not_wired` / `not_implemented` | No desktop ML/ORT/DirectML bridge; offload/RTC not attached. Remote `set_vocal_off` and Focus state on takeover are refused/ignored without an offload path. |
| `EQUALIZER` | `not_implemented` | EQ profile/presets/FIR design exist in `:audio`, audible C++ FIR DSP is not wired into xcore. |
| `AUDIO_MOOD`, `AUDIO_FEATURES` | `adapter_not_wired` |Streaming mood/audio feature pipeline not wired on desktop. |
| `PERSONALIZATION_SYNC` | `not_implemented` | Needs durable account-aware CRDT personalization; local store is still in-memory. |
| `OFFLINE_DOWNLOADS` | `Probing` during scan; `Ready("Local WebM/Opus")` when storage initialized and xcore/device works; `io_error` / `runtime_missing` / `hardware_missing` otherwise | Desktop downloads are implemented, but only advertised Ready with a working playback engine. |
| `TRACK_VIDEO`, `SUBTITLE_TRANSLATION` | `not_implemented` | Desktop actuals are stubs. |
| `UPDATES` | `not_implemented` | No desktop update feed/installer; no production OTA URLs. |
| `WIDGETS` | `not_implemented` | Not implemented. |
| `SYSTEM_TRAY` | `Ready("tray")` after real installation; `adapter_not_wired` otherwise | AWT tray on Windows; other OSes no-op. |
| `GLOBAL_HOTKEYS` | `Ready("global-hotkeys")` while registered; `disabled_by_user` when supported but off; `probe_failed` on conflict; `adapter_not_wired` unsupported | Opt-in `hotkeys.enabled=1`; Win32 `RegisterHotKey`. |
| `MEDIA_SESSION` | `adapter_not_wired` | SMTC/WinRT bridge not implemented. |
| `SLEEP_INHIBIT` | `Ready("sleep-inhibit")` after real native verification; `adapter_not_wired` otherwise | JNA `SetThreadExecutionState` on Windows. |

`AUDIO_ENGINE` is `Ready(<xcore version>)` when native engine creation succeeds, otherwise
`Unavailable(runtime_missing, ...)`; after shutdown it becomes `Unknown`.

## Secrets and Connect safety

- Secrets live only in `DpapiSecretStore` (Windows) or `InMemorySecretStore` (elsewhere); `prefs.json` rejects
  secret-looking keys; logs contain only exception class names / protocol codes, never tokens, URLs or broker text.
- The Connect credential is bound to a canonical broker endpoint fingerprint (SHA-256 of canonical URL) in both
  file name and DPAPI entropy, so a token from one broker cannot be replayed against another.
- A failed durable sign-out (`secrets.clear()` throwing) sets `connect.signout.pending.<endpointId>=1` (scoped to
  the broker endpoint, never suppressing another endpoint's token); the next start retries deletion and refuses
  to restore the old token until it succeeds. Secret-store failures are also reported through the constructor
  failure listener (class name only) as well as the assignable hook.

## Tests

```powershell
.\gradlew.bat :apps:desktop:compileKotlinDesktop :apps:desktop:desktopTest --rerun-tasks --console=plain
```

- `FilePrefsTest`, `SmokeArgsTest`, `DesktopSupportTest` (OS detection, profile isolation, legacy guard, window
  size, in-memory secret store, no-op integration capabilities, context snapshot).
- `DpapiSecretStoreTest` - real Windows DPAPI round trip (ciphertext on disk, fresh instance decrypt, overwrite,
  clear, wrong entropy/purpose, tamper/truncation/garbage rejected), endpoint-scoped files, non-Windows
  session-only fallback, fake-protector atomicity/thread-safety/failed-protection-keeps-old-value.
- `DesktopGraphLifecycleTest` - real xcore graph, full capability table (including `Connect` disabled and
  `OFFLINE_DOWNLOADS` Ready after initialization), prefs restore, shutdown twice/concurrently, engine failure
  fallback, device-error capability transitions.
- `DesktopConnectTest` - disabled/invalid config never creates HTTP/client/secret store, URL validation,
  capability states/localization, device info/caps, real loopback broker: opt-in graph opens no socket until
  pairing, pairing flips capability to Ready, DPAPI token persists encrypted and auto-links after restart,
  durable sign-out removes the file and returns to `SIGN_IN_REQUIRED`, invite code flow.
- `DesktopDownloadsTest` - manual save/persist/restart, range reads and bounds, duplicate ids/groups,
  invalid video/container/partial downloads rejected and cleaned, startup recovery (stale part, orphan audio,
  wrong-size entry, broken group, corrupt index quarantine), smart retention/expiry/manual pinning, deferred
  deletion of an open track, shutdown mid-transfer cancels/cleans, budget clamping, header validation, and
  `Player` streaming exact saved bytes from the offline file into a recording engine without the stream resolver.
- `DesktopIntegrationOsTest` - `shouldInhibitSleep` truth table, capability activation requirements/close
  releases, graph refresh after install, real Windows `SetThreadExecutionState` acquire/release, hotkey parser,
  real `RegisterHotKey` registration/callback dispatch/conflict rollback, real tray install/uninstall when a
  desktop tray exists.
- `DesktopSettingsCardTest` - Compose UI tests: technical Connect broker, tray and capability rows are absent
  from the normal UI; developer mode reveals diagnostics and the broker URL field still marks text-input focus so
  window shortcuts stay suppressed.
- `DesktopSettingsUiParityTest` / `AdaptiveUiTest` also cover hidden normal output-device/Focus/low-load controls,
  developer-mode diagnostics, the redesigned equalizer (presets, vertical drag, semantics SetProgress, narrow
  340 dp layout and keyboard arrows).
- `DesktopAudioSettingsTest` covers ignoring/clearing legacy saved output devices on restore;
  `DesktopLocalFocusTest` covers the full-speed default and ignored legacy `low_load` preference.
- `DesktopWindowBindingsTest` / `DesktopIntegrationOsTest` cover automatic close-to-tray with an installed tray,
  missing-tray quit, smoke isolation and release Connect defaults.
- `:connect` tests: lifecycle/teardown/superseded auth/real loopback WebSocket (pair/create/approve/transfer/
  rename/revoke/bad-code sanitization), failed durable sign-out pending/auto-restore suppression, endpoint-scoped
  pending keys and constructor failure listener.
- `:player` `PlayerFocusGuardTest` - remote `set_vocal_off` and Focus inheritance on takeover are refused without
  offload and honoured when `OffloadClient` is attached.

The tests make no production network calls; native Windows tests exercise real Win32 APIs and skip gracefully
on non-Windows.

## Native xcore

Build the Windows DLL with `native/xcore/scripts/build_windows.cmd` (MSVC/Ninja) so that
`native/xcore/build/windows-x64/xcore.dll` exists, or pass `-PxcoreDir=<dir with xcore.dll>` / `-Dxmusic.xcore.dir`.
Without the DLL the app starts in catalog-only mode with the diagnostic banner.

## Current limitations / next steps

- macOS runtime is untested; Keychain, Now Playing and a macOS tray/status item adapter are future work.
- SMTC (Windows media controls) and power-broadcast suspend/resume require a verified WinRT/COM adapter; both
  remain unavailable. Real suspend/resume and long playback soak were not tested on physical hardware.
- Still deferred: SQLite/durable account-aware personalization (currently in-memory), ORT/DirectML Focus
  bridge, desktop WebRTC, C++ FIR DSP in xcore, updater/OTA and YouTube/Google sign-in + QR session exchange.
- README deliberately does not claim a full parity with the Python desktop or Android host; `old/` remains the
  behavioural reference.
