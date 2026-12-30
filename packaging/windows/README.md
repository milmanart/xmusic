# Windows distribution layout — Wave 5a (launcher, release layout, shell registration, migration)

Status: **Wave 5a implemented** on `feat/w5a` (built on the earlier isolated launcher prototype `proto/w5-launcher`).
This directory (`packaging/windows/`), `native/win_launcher/`, `apps/desktop/build.gradle.kts`, the desktop
integration (`DesktopRunProfile.kt`, `Main.kt`, `WindowsShellIntegration.kt`, `DesktopLegacyMigration.kt`) and
matching tests are the Wave 5a scope. The updater/relaunch/resume work is **Wave 5b** and is not implemented here.

Wave 5a delivers:
- relocatable release layout (`xMusic.exe`, shared `runtime/`, immutable `versions/<ver>/app/`, atomic
  `current.json`, `manifest.json` with SHA-256 hashes);
- Gradle release app-image task (`stageReleaseAppImage` / `verifyReleaseAppImage`, no new plugins/dependencies)
  alongside the unchanged dev `stageDesktopRuntime` task;
- `packaging/windows/build-release.ps1` orchestrator (CMake launcher + tests, Gradle app image + jpackage runtime,
  unsigned image/zip + manifest) and standalone `.github/scripts/verify-image.ps1` layout validator;
- launcher core extensions (`confirmStarted`, `validateInstallLayout`, relative `jvmArgs.txt` validation) and
  portable installer transaction core (`native/win_launcher/installer_core.*`) with install/upgrade/uninstall tests;
- desktop confirmation of pending starts only after graph + first window frame, tolerant of portable/dev launches;
- `WindowsShellIntegration.kt` (`xMusic.Player` AppUserModelID, HKCU uninstall registration, optional shortcuts,
  injectable/no-op ports) and `DesktopLegacyMigration.kt` (read-only detection, explicit-consent validated backup,
  double-confirmed optional wipe).

Authoritative background:
- `docs/unified/brain/2026-12-29-astra-full-port-plan.md` — Wave 5a (§ ~416–445)
- `docs/unified/brain/2026-12-27-neon-parity-audit-part2.md` — R8a/R8b (§ ~415–475)
- `docs/unified/brain/2026-12-27-neon-port-waves-spec.md` — Wave 5a (~659–670)
- `docs/unified/brain/2026-12-28-astra-modular-architecture-plan.md` — signed packs / independent rollback,
  core update staging and `confirmStarted()`

## 1. Installed / portable directory layout

```text
<install-root>/
  xMusic.exe                  stable native launcher (CMake target `xMusic`, Win32 GUI exe, no .NET/Python)
  Uninstall xMusic.exe        planned/optional installer-owned uninstaller (copied if provided; not yet built)
  xmusic.ico                  planned/optional shell icon (copied if provided; final asset pending owner)
  manifest.json               release inventory with SHA-256 hashes (schema: release-manifest.schema.json)
  current.json                launcher state (schema: current.schema.json)
  runtime/                    shared relocatable JRE image (jpackage app-image runtime / jlink)
    bin/javaw.exe             required runtime entry point
    ...
  models/                     optional shared ML models that survive app updates (preserved by installer core)
  versions/
    <ver>/
      app/                    immutable app image for one version
        lib/...jars
        xcore.dll, win_smtc.dll, xmusic-focus-worker.exe, xmusic-rtc-worker.exe, xmusic-video-worker.exe
                              (copied by release task when available; full Windows release requires all five)
        jvmArgs.txt           Java @argfile; non-empty, <= 256 KiB, relative classpath/native paths
```

- `xMusic.exe` resolves `<install-root>` as the directory containing the executable; no registry lookup or
  environment override is needed. The whole tree is relocatable (portable ZIP or installer directory).
- `runtime/` is shared by all versions and only replaced by an installer/updater when needed. It is not
  duplicated per version (runtime sharing policy remains a pending owner decision below).
- `versions/<ver>/app` is the unit of update (~15–25 MB without JRE/models). `versions/<ver>` is promoted by
  staging into `versions/.<ver>.tmp` and atomically renaming the directory once complete. Staging names with a
  leading dot or a `.tmp` suffix are never launchable.
- The launcher itself (and optional uninstaller/icon) live at the root so a running version never replaces the
  binary currently executing it; updates promote them from the archive between launches.

## 2. Launcher contract (`native/win_launcher/`)

Files:
- `launcher_core.h/.cpp` — portable C++17 state machine, tolerant/strict `current.json` parser, atomic state
  writes, recovery, rollback decision, launch orchestration (no Win32 dependency). Also provides
  `validateJvmArgsText()`, `validateInstallLayout()` and `confirmStarted(fs, root, runningVersion, now)`.
- `launcher.cpp` — Windows-only `wWinMain` entry point: Win32 filesystem (reparse-point aware, `MoveFileExW`
  replace, link-safe tree removal), `CreateProcessW` runner, UTF-8 → UTF-16 argument conversion with standard
  Windows quoting.
- `launcher_tests.cpp` — portable tests using an injected fake filesystem and fake runner (no JVM launched).
- `installer_core.h/.cpp`, `installer_tests.cpp` — portable install/upgrade/uninstall transaction core + tests.
- `CMakeLists.txt` — builds `xmusic_launcher_core` and `xmusic_installer_core` everywhere, `xMusic.exe` on
  Windows, tests everywhere.

Launch invocation:

```text
<install-root>/runtime/bin/javaw.exe @<install-root>/versions/<ver>/app/jvmArgs.txt <all user args...>
cwd = <install-root>/versions/<ver>/app
```

- All command-line arguments are forwarded unchanged and in order, including `--after-update`,
  `--smoke-exit-ms=<N>` and arguments containing spaces/empty strings. `--after-update` is not consumed by the
  launcher; the JVM app's `SingleInstanceLock` owns the lock wait.
- The launcher waits for the child and propagates its exit code verbatim. If the child cannot be created it
  returns `5`; launcher-only failures use the exit codes below and the JVM is never started.
- **Working directory is the selected `app/` directory.** `jvmArgs.txt` must therefore use classpath/native paths
  that are relative to `app/` (e.g. `lib/...jar` joined with `;`, `-Dxmusic.xcore.dir=.`,
  `-Dxmusic.smtc.dir=.`, `-Dxmusic.focus.worker.dir=.`, `-Dxmusic.rtc.worker.dir=.`) or absolute in dev
  staging. Release images must not contain paths baked to a build
  machine's repository/build tree. Java `@argfile` quoting rules still apply (one fully quoted option per line).
- `jvmArgs.txt` must be a plain regular non-link file, non-empty/non-whitespace, and at most `256 KiB`; otherwise
  the version is treated as incomplete. `current.json` is capped at `64 KiB`.

Exit codes emitted by the launcher itself (child exit codes pass through and may coincide):

| Code | Meaning |
| ---- | ------- |
| 2 | invalid install layout: root/runtime/bin/javaw.exe missing, not a plain file, or a link/reparse point |
| 3 | no launchable version: current.json unusable and no complete plain `versions/<v>` directory found |
| 4 | state I/O failure: current.json unreadable or temp+replace write failed (old state remains intact) |
| 5 | `CreateProcessW`/runner failed to start `javaw.exe` |

## 3. `current.json` schema and state machine

Schema: `current.schema.json` (JSON Schema 2020-12, for tooling/updater authors; launcher validation is stricter
about the version-name rule and numeric bounds).

```json
{"version":"0.4.0","previous":"0.3.53","pending":false,"tries":0,"started_at":1790000000,"rolledBackFrom":""}
```

| Field | Type | Meaning |
| ----- | ---- | ------- |
| `version` | string, required | selected safe version directory name under `versions/` |
| `previous` | string (empty/null if absent) | last known good version used as rollback target |
| `pending` | bool (default false) | `true` until the app calls `confirmStarted()` after graph/window readiness |
| `tries` | integer 0..1000 (default 0) | separated launch attempts observed while `pending` |
| `started_at` | number >= 0 (default 0) | Unix epoch seconds of the current attempt group (fractional legacy values truncate) |
| `rolledBackFrom` | string (empty/null if absent) | version that was rolled back after failed pending attempts |

Parser tolerance/limits (`launcher_core.cpp` and `DesktopLauncherProtocol.parseCurrentJson`):
- accepts field reordering, unknown fields, missing optional fields, `null` for strings, UTF-8 BOM, surrounding
  whitespace, fractional/`1e3` numeric spellings.
- rejects files > 64 KiB, non-object JSON, malformed/trailing data, wrong field types, `tries` negative/fractional/
  > 1000, negative or non-finite `started_at`, unpaired surrogates, nesting deeper than 16.
- Any parse error, missing file, oversized file, symlink/reparse `current.json`, or a selected version that is not
  a complete plain version directory triggers **recovery** (below).

Safe version names: 1–96 characters, first character ASCII alphanumeric, remaining `[A-Za-z0-9._+-]`, must not end
with `.` or `.tmp` (case-insensitive), no leading `.`, no path separators, no Windows reserved device names
(`CON`, `PRN`, `AUX`, `NUL`, `COM1..9`, `LPT1..9`). This blocks `../`, absolute paths, drive letters, staging
directories and NTFS aliasing in one rule. `versions/`, `versions/<v>/`, `versions/<v>/app/` and `jvmArgs.txt`
must be plain (non-symlink/non-reparse-point) entries; `current.json` is only read/written as a plain regular file.
The install root itself is the trusted anchor and may be reached through a user-created junction or directory link;
every path component below it (and the selected version name) is still validated as plain.

### Pending attempts and rollback

`ATTEMPT_GAP_S = 120`, `MAX_TRIES_BEFORE_ROLLBACK = 2` (rolled back when `tries > 2`).

1. When `pending == true`, a launch is a **separated attempt** if `tries == 0`, `started_at <= 0`, or
   `now - started_at > 120` (clock moving backwards keeps the same attempt). A separated launch sets
   `tries = (tries <= 0 ? 1 : tries + 1)`, `started_at = now`, and persists the state atomically **before**
   spawning the JVM.
2. Launches within 120 s of the recorded `started_at` belong to the same attempt: `tries` and `started_at` stay
   unchanged and `current.json` is not rewritten. Thus any number of quick relaunches (e.g. two launches within
   120 s) count as one attempt.
3. Attempt 1 → `tries = 1`, attempt 2 → `tries = 2`, attempt 3 → `tries = 3 > 2`:
   - if `previous` is a safe, complete, distinct version → roll back: `version = previous`, `previous = ""`,
     `pending = false`, `tries = 0`, `started_at = now`, `rolledBackFrom = <failed version>`; persist atomically,
     then launch the previous version.
   - if `previous` is missing/incomplete/unsafe (or equals `version`) → stay on the pending version, keep
     `pending = true`, cap stored `tries` at 3, and retry rollback on a later separated launch. A permanent missing
     target cannot overflow the counter.
4. Non-pending launches perform no bookkeeping and never rewrite `current.json`.
5. Updater/installer activation for an upgrade sets `pending = true, tries = 0, started_at = 0`; the first launch
   is counted as attempt 1 because `tries == 0` is always a separated launch. Fresh installs/portable ZIPs ship
   with `pending = false, previous = ""`.
6. `confirmStarted()` (implemented in both `launcher_core.cpp` and `DesktopLauncherProtocol`, called by the app
   from `Main.kt` only after `DesktopGraph` creation succeeded and the first Compose frame rendered) sets
   `pending = false, tries = 0` and prunes old versions except `{version, previous, runningVersion}` plus stale
   `.*.tmp` staging directories. It prunes only complete safe-named version directories; incomplete/unrelated
   directories, unrelated files and links/reparse points are left untouched. A missing, corrupt or mismatched
   `current.json` is reported honestly without rewriting state or pruning anything.

### Atomic writes

Every state mutation (recovery, attempt bookkeeping, rollback, confirmation) writes
`<install-root>/current.json.tmp` (truncate + flush/`FlushFileBuffers`/`FileChannel.force(true)`), then replaces
`current.json` atomically (`MoveFileExW(MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)` on Windows,
`rename()`/`ATOMIC_MOVE` elsewhere). On any write/replace failure the temp file is removed best-effort, the
existing `current.json` is left byte-for-byte intact, the launcher returns 4 (or the app logs an honest
confirmation failure) and does **not** launch/claim success.

### Corrupt/missing `current.json` recovery

If `current.json` is missing, unreadable-as-regular-file, oversized, corrupt, or names an unsafe/incomplete
version, the launcher scans `versions/` for plain safe `versions/<v>` directories whose `app/jvmArgs.txt` is
complete (ignoring `.*`/`*.tmp` staging names, symlinks/reparse points, partial dirs and unsafe names). It selects
the candidate with the newest directory mtime (tie-break: numeric-aware version order, e.g. `1.0.10 > 1.0.9`),
sets `previous` to the second-newest complete version if any, writes `pending=false, tries=0, started_at=now,
rolledBackFrom=""` atomically, then launches the selected version. If no complete version exists, the launcher
returns 3 without modifying `current.json`. Unreadable `current.json` with an I/O error (not NotFound/too large/
parse failure) returns 4 rather than guessing.

### Desktop app integration

- `DesktopRunProfile.open(smoke=false)` passively detects an installed launch via cwd
  `<root>/versions/<ver>/app`, `java.home == <root>/runtime`, or the test/override property
  `-Dxmusic.install.root=<root>`; it never creates/repairs state. Portable ZIPs/dev checkouts without a launcher
  layout return `installedLaunch = null` and behave exactly as before.
- Smoke mode always gets its disposable profile and `installedLaunch = null`; it never reads or mutates launcher
  state or OS shell registration.
- `Main.kt` applies `xMusic.Player` before any window exists and calls `DesktopLauncherProtocol.confirmStarted()`
  off the UI thread only after the graph exists and `withFrameNanos { }` completed (graph + window readiness).
  Confirmation failures (missing/corrupt `current.json`, selected version changed) are logged to stderr without
  mutating files; the native launcher normally recovers before the JVM starts.
- No updater implementation exists in this wave (Wave 5b).

## 4. Release build pipeline (Wave 5a)

### Gradle tasks (`apps/desktop/build.gradle.kts`)

- Existing `stageDesktopRuntime` / `verifyDesktopArgfile` remain available for dev/smoke (`build/stage`, absolute
  dev paths including `-PfocusDir`/`-PrtcDir`/`-PvideoDir` worker dirs, `xmusic.bat`).
- `stageReleaseAppImage` (Sync, no new plugins/dependencies) assembles
  `build/release/versions/<releaseVersion>/app`:
  - `lib/<app jar + runtime classpath jars>` (deduplicated by name),
  - `xcore.dll` / `win_smtc.dll` / `xmusic-focus-worker.exe` / `xmusic-rtc-worker.exe` /
    `xmusic-video-worker.exe` copied from `-PxcoreDir` / `-PsmtcDir` / `-PfocusDir` / `-PrtcDir` /
    `-PvideoDir` (or default `native/*/build/windows-x64`) when available,
  - `jvmArgs.txt` with **relative** classpath entries (`;`-separated `lib/...jar`), relative native dirs
    (`-Dxmusic.xcore.dir=.` / `-Dxmusic.smtc.dir=.` / `-Dxmusic.focus.worker.dir=.` /
    `-Dxmusic.rtc.worker.dir=.` / `-Dxmusic.video.dir=.` when copied), trust-store/encoding flags, and
    `win.milmanart.xmusic.desktop.MainKt`.
  - `releaseVersion` default `0.5.0-unified` (override `-PreleaseVersion=...`), validated as a safe single path
    component (same rules as `current.json`).
- `verifyReleaseAppImage` validates size/whitespace of `jvmArgs.txt`, rejects absolute/repo/build paths and
  `native/...` leakage, asserts every classpath jar exists under `lib/`, verifies referenced focus/rtc/video worker
  artifacts exist, and with `-PrequireReleaseNative=true` requires `xcore.dll`, `win_smtc.dll`,
  `xmusic-focus-worker.exe`, `xmusic-rtc-worker.exe` and `xmusic-video-worker.exe`.
- Native Focus/RTC/Video workers are built by `native\win_focus_worker\scripts\build_windows.cmd`,
  `native\win_rtc\scripts\build_windows.cmd` and `native\win_video\scripts\build_windows.cmd` into
  `native\...\build\windows-x64` (CMake Ninja + `ctest`;
  Focus also builds the portable fake `onnxruntime.dll`, RTC defaults to the honest unavailable backend without
  libdatachannel, Video defaults to the honest unavailable backend without Media Foundation/libmpv; none downloads
  ORT/DirectML/libdatachannel). Packaged discovery accepts only existing,
  absolute, normalized, regular non-symlink worker files with the exact expected name via explicit
  `-Dxmusic.focus.worker.dir`/`-Dxmusic.rtc.worker.dir`/`-Dxmusic.video.dir` (or file override properties/env) and packaged candidates
  next to the app (`user.dir`, jar/codeSource dir and its parent app dir, Compose resources dir,
  `jpackage.app-path` parent); missing or invalid candidates stay honestly Unavailable.

```powershell
.\gradlew.bat :apps:desktop:stageReleaseAppImage :apps:desktop:verifyReleaseAppImage `
  -PreleaseVersion=0.5.0-unified -PrequireReleaseNative=true `
  -PxcoreDir=native\xcore\build\windows-x64 -PsmtcDir=native\win_smtc\build\windows-x64 `
  -PfocusDir=native\win_focus_worker\build\windows-x64 -PrtcDir=native\win_rtc\build\windows-x64 `
  -PvideoDir=native\win_video\build\windows-x64
```

### `packaging/windows/build-release.ps1`

Orchestrates the full unsigned dev layout on Windows:

1. CMake configure/build of `native/win_launcher` (produces `xMusic.exe`) and `ctest` (`launcher_tests` +
   `installer_tests`, unless `-SkipTests`).
2. Gradle `stageReleaseAppImage`, `verifyReleaseAppImage`, `createDistributable` (jpackage runtime image);
   requires `xcore.dll` + `win_smtc.dll` + `xmusic-focus-worker.exe` + `xmusic-rtc-worker.exe` +
   `xmusic-video-worker.exe` in the app image unless `-AllowMissingNative` (dev only). `-FocusDir`/`-RtcDir`/`-VideoDir`
   map to Gradle `-PfocusDir`/`-PrtcDir`/`-PvideoDir`.
3. Assembles `xMusic-<ver>-win-x64/`: copies the app image to `versions/<ver>/app`, copies the relocatable
   `runtime/` from the jpackage image (or `-RuntimeDir`), copies `xMusic.exe`, optional owner-provided
   `xmusic.ico` / `Uninstall xMusic.exe` from `packaging/windows/`, writes `current.json` atomically via temp +
   rename (`version=<ver>, previous="", pending=false, tries=0, started_at=<now>, rolledBackFrom=""`).
4. Generates `manifest.json` per `release-manifest.schema.json`: sorted file inventory with SHA-256 + size,
   `app.files`, `launcher`, optional `icon`/`uninstaller`, and deterministic `runtime.sha256` (SHA-256 over
   ordinal-sorted lines `"<file sha256>  <relative path>\n"` in UTF-8 without BOM).
5. Runs `.github/scripts/verify-image.ps1` on the assembled image; fails on any problem.
6. Writes `xMusic-<ver>-win-x64.zip` (archive root = image contents) and `.zip.sha256` sidecar. **Unsigned**:
   no certificate/signing key/password is embedded or required.

### `.github/scripts/verify-image.ps1` (standalone, no workflow edits)

Validates an extracted image/archive layout without Gradle or a JDK:
- `xMusic.exe`, `runtime/bin/javaw.exe`, `runtime/`, `versions/`, `versions/<ver>/app/jvmArgs.txt`,
  `current.json`, `manifest.json` exist as plain files/directories;
- no symlink/reparse point anywhere in the tree and no duplicate case-insensitive paths;
- `current.json` <= 64 KiB, schema/type/range rules, safe version names, no `current.json.tmp`, no stale
  `versions/.*` / `*.tmp` staging directories;
- `jvmArgs.txt` 1..256 KiB, non-whitespace, contains `-cp`/`-classpath`, every classpath entry is a safe relative
  `lib/...jar` that exists, native path properties are safe relative paths, no absolute drive paths or repo native
  path leakage, referenced native artifacts present (`xcore.dll`, `win_smtc.dll`, `xmusic-focus-worker.exe`,
  `xmusic-rtc-worker.exe`, `xmusic-video-worker.exe`);
- `manifest.json` schemaVersion/kind/version/app/runtime/launcher consistency, every listed path safe and
  existing with matching size + SHA-256, every image file except `manifest.json` listed (complete inventory), and
  `runtime.sha256` matches the deterministic runtime tree hash.

```powershell
pwsh -NoProfile -File .github\scripts\verify-image.ps1 -ImageDir dist\windows\xMusic-0.5.0-unified-win-x64
```

## 5. Windows shell integration (`WindowsShellIntegration.kt`)

- `AppUserModelID = "xMusic.Player"` applied via `SetCurrentProcessExplicitAppUserModelID` before any window is
  created (`Main.kt` calls `WindowsShellIntegration.applyProcessIdentity(smoke)`); skipped in smoke/non-Windows.
- HKCU-only uninstall registration under
  `HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\xMusic` with `DisplayName`, `DisplayVersion`,
  `Publisher`, `DisplayIcon`, `InstallLocation`, `UninstallString`, `QuietUninstallString`, `NoModify=1`,
  `NoRepair=1`. No HKLM writes, no admin/elevation, no secrets; all values validated (safe version, absolute
  in-root paths, no newlines/NUL/quotes) before the first registry write. A failure on a newly created key
  deletes the partial key.
- Optional desktop/Start Menu `.lnk` creation via `ShortcutPolicy(desktop=false, startMenu=true)` (installer
  invocation; the app itself creates no shortcuts at startup). Taskbar pinning is not attempted (Windows does not
  support programmatic pinning reliably; owner policy pending). Default `.lnk` names are `xMusic.lnk` (localized
  names pending).
- All side effects go through `WindowsShellPort`: `DefaultWindowsShellPort` is Windows-only (JNA + WScript.Shell
  via PowerShell with environment-passed values), and tests inject fakes; smoke/non-Windows/unsupported ports are
  no-ops. `DefaultWindowsShellPort` uses `%USERPROFILE%\Desktop` and
  `%APPDATA%\Microsoft\Windows\Start Menu\Programs` (known-folder redirection pending).

## 6. Legacy 0.3.53 migration (`DesktopLegacyMigration.kt`)

- **Detection is read-only.** Candidates on Windows: `%LOCALAPPDATA%\xMusic`, `%APPDATA%\xMusic` (legacy
  profile trees) and `%LOCALAPPDATA%\Programs\xMusic` (legacy install); plain directories only, links/reparse
  points are skipped. Non-Windows returns no legacy candidates.
- **Explicit consent required.** `backupLegacyData(source, destinationProfile, consent=true)` copies the legacy
  tree into `<destinationProfile>/legacy-backup/<backupId>` through a staging directory, writes a manifest with
  per-file SHA-256/size, validates every staged file against the source snapshot, verifies the source was not
  mutated during the copy, then commits by atomic directory rename. Any failure deletes only the staging directory
  and reports rollback; the source and existing unified-profile files are never modified or overwritten.
- **No implicit deletion.** The app/installer never wipes legacy data. `wipeLegacyData(source, backupDir,
  explicitConsent=true, confirmWipe=true)` requires both flags, re-validates the committed backup manifest and
  every backup file hash, confirms the manifest names the exact source, refuses links/reparse points anywhere in
  the tree, and only then deletes the legacy directory. Overlapping source/backup/root paths are rejected.
- The exact import mapping from legacy 0.3.53 prefs/history into the unified profile (vs backup-only) is still
  pending owner approval; current code intentionally preserves a validated backup rather than guessing.

## 7. Installer / uninstall transaction core (`native/win_launcher/installer_core.*`)

Portable C++17 core (`InstallerFs` + `StdInstallerFs`) used for testable install/upgrade/uninstall transactions:

- **Install/upgrade** validates the version name, source layout (`xMusic.exe`, `runtime/bin/javaw.exe`,
  `versions/<ver>/app/jvmArgs.txt` with relative paths) and rejects links before mutating anything; preflights
  locks on existing `xMusic.exe`, `runtime/` files, the target version tree and `current.json`; copies app
  version -> `versions/.<ver>.tmp`, runtime -> `.xmusic-runtime.new.tmp`, launcher files -> temp files; promotes
  version dir, swaps runtime, atomically replaces root files, then atomically writes `current.json` last. Any
  failure rolls back all promoted pieces and removes staging; stale staging from an interrupted install is
  cleaned safely (plain dirs only); backup entries left by a crash mid-commit (missing runtime/version/launcher
  with our `.old.tmp` entry present) are restored before preflight and the install is completed.
- Fresh install writes `version=<ver>, previous="", pending=false, started_at=<now>`. Upgrade keeps the previous
  complete version as rollback target and writes `pending=true, tries=0, started_at=0` so the launcher verifies
  the new version and rolls back after failed attempts. Repeated upgrades keep `{version, previous}` and prune
  old complete safe-named versions only; unrelated files/directories and `models/` are preserved. Reinstalling
  the same version preserves the existing rollback target.
- **Uninstall** preflights links + locks and validates optional wipe targets before deleting anything; removes
  only managed entries (`xMusic.exe`, `Uninstall xMusic.exe`, `xmusic.ico`, `runtime/`, managed entries in
  `versions/`, `manifest.json`, `current.json[.tmp]`), preserves unrelated files (removes the root only when it
  becomes empty), preserves user profile data by default, and wipes user data only when both `wipeUserData` and
  `wipeConfirmed` are explicitly true (wipe targets must be absolute plain directories outside the install root).
- `StdInstallerFs::isLocked` probes Windows files with `CreateFileW` share-mode 0 (sharing/lock violations);
  POSIX has no mandatory lock probe and tests inject locks via the fake filesystem.
- **Not yet implemented in this wave:** an end-user `xMusicSetup.exe` / uninstaller UI and the shell registration
  wrapper around this core. The core, Kotlin migration/shell APIs, `build-release.ps1` and `verify-image.ps1` are
  ready for whichever installer technology the owner selects.

## 8. Portable and installer expectations

| Aspect | Portable ZIP (`xMusic-<ver>-win-x64.zip`) | Installer (`xMusicSetup.exe`) |
| ------ | ------------------------------------------ | ------------------------------ |
| Location | user-extracted writable folder; relocatable | per-user default recommended (`%LOCALAPPDATA%\Programs\xMusic`); per-machine pending owner |
| State | `current.json` shipped with selected version, `previous` empty, not pending | generated by installer core (`pending=true` on upgrades) |
| Shell | no shortcuts/registry | `AppUserModelID = xMusic.Player`, optional Start Menu/Desktop shortcuts, HKCU uninstall registration |
| Updates | portable update behavior pending Wave 5b | Wave 5b `DesktopUpdater` (Ed25519 manifest/archive, 4 h / 600 s throttle, staged activation, `confirmStarted`) |
| Uninstall | delete extracted folder (user action) | uninstall core preserves user data by default; optional confirmed wipe; self-delete helper pending |
| Legacy data | none | validated backup of legacy `0.3.53` profile before any opt-in wipe/import; mapping pending |

Release manifest schema: `release-manifest.schema.json` (archive metadata, file hashes and layout; no signing
keys/certs embedded). Signature policy and key material are out of scope for Wave 5a.

### Pending owner/Astra decisions (honest defaults used in Wave 5a)

1. **Code signing**: certificate/identity and timestamping for `xMusic.exe`, installer and uninstaller. **Wave 5a
   ships an unsigned dev layout** and performs no Authenticode signing; no keys/certs/passwords are stored in the
   repository. CI/release must inject owner-approved secrets when this decision is made.
2. **Publisher/identity strings**: `Publisher` registry value, company/product metadata, icon final asset
   (`xmusic.ico`) and whether `xMusic.exe` carries a Win32 manifest for DPI/long paths. **Default used now:**
   `DisplayName = "xMusic"`, placeholder `Publisher = "xMusic"` (configurable in `UninstallRegistration`), no
   embedded icon/version resource; optional owner-provided `xmusic.ico`/`Uninstall xMusic.exe` are copied if
   present in `packaging/windows/`.
3. **Installer technology and scope**: adapt existing C# `xMusicSetup.exe`/`Uninstall xMusic.exe` vs a native
   wrapper; per-machine vs per-user default; elevation flow (`--prepare <root> <sid>` in legacy installer).
   **Default used now:** per-user HKCU registration, no admin/elevation, portable C++ transaction core +
   PowerShell orchestrator; no installer executable/UI is built yet.
4. **Legacy migration**: what is imported from legacy `0.3.53` (`%LOCALAPPDATA%\xMusic`, legacy prefs/history vs
   new isolated `xMusic-Unified` profile), whether old uninstall registration is migrated/removed, and rollback
   window before legacy data is touched. **Default used now:** read-only detection, explicit-consent validated
   backup into `xMusic-Unified\legacy-backup\<id>`, never delete implicitly, optional wipe only after both
   confirmations + backup re-validation; no automatic data import mapping.
5. **Update feed and trust root**: feed URL/hosting, Ed25519 public key rotation/retirement policy, channel names,
   and portable update behavior. **Default used now:** no feed/trust root hardcoded; Wave 5b's concern; existing
   app verifier key (`update_config.json`) is not duplicated in packaging files.
6. **Shortcut policy**: Desktop shortcut opt-in vs default, Taskbar pin migration semantics, localized shortcut
   names. **Default used now:** `ShortcutPolicy(desktop=false, startMenu=true)` when an installer invokes the shell
   API; app startup creates no shortcuts; taskbar pinning is not attempted; shortcut names are `xMusic.lnk`.
7. **Runtime sharing rules**: whether runtime replacement is allowed while an older app version remains as
   `previous` (launcher contract assumes compatibility; updater/installer must validate `runtime_sha256`/Java
   compatibility or stage a runtime per major version if not). **Default used now:** one shared relocatable
   `runtime/` validated by `runtime/bin/javaw.exe`; no per-major runtime support yet.
8. **Launcher details**: exact working-directory expectation of the app image (`app/` chosen so relative
   `jvmArgs.txt` paths work), whether `Uninstall xMusic.exe` should share the launcher's icon/version resource,
   known-folder redirection for Desktop/Start Menu paths, and whether the launcher should write a failure log next
   to `current.json` (currently only `OutputDebugStringW`).

## 9. Build and test

### Linux VM (portable C++17, verified with g++ 13 + ASan/UBSan)

```bash
g++ -std=c++17 -Wall -Wextra -Werror -I native/win_launcher \
  native/win_launcher/launcher_core.cpp native/win_launcher/launcher_tests.cpp \
  -o /tmp/xmusic_launcher_tests
/tmp/xmusic_launcher_tests

g++ -std=c++17 -Wall -Wextra -Werror -I native/win_launcher \
  native/win_launcher/launcher_core.cpp native/win_launcher/installer_core.cpp \
  native/win_launcher/installer_tests.cpp -o /tmp/xmusic_installer_tests
/tmp/xmusic_installer_tests

# ASan/UBSan: add -g -fsanitize=address,undefined -fno-omit-frame-pointer to both commands.
```

`launcher.cpp` is Windows-only (`#ifndef _WIN32 #error`); it cannot be compiled on Linux. `launcher_core.cpp`,
`installer_core.cpp`, `launcher_tests.cpp` and `installer_tests.cpp` are portable. Kotlin changes in this wave
were statically checked on Linux (no local JDK/Gradle/MSVC) and must be compiled/tested by Windows CI/Gradle:

```powershell
.\gradlew.bat :apps:desktop:desktopTest
```

### Windows CI (CMake + MSVC or MinGW, JDK not required for core tests)

```powershell
cmake -S native/win_launcher -B native/win_launcher/build -DCMAKE_BUILD_TYPE=Release
cmake --build native/win_launcher/build --config Release
ctest --test-dir native/win_launcher/build -C Release --output-on-failure
# binaries: native/win_launcher/build/Release/{xMusic.exe,launcher_tests.exe,installer_tests.exe} (or build/ for single-config)
```

Release smoke test (after building the image):

```powershell
powershell -ExecutionPolicy Bypass -File packaging\windows\build-release.ps1 -Version 0.5.0-unified
# extract dist\windows\xMusic-0.5.0-unified-win-x64.zip (or run from the image dir) and launch:
#   xMusic.exe --smoke-exit-ms=3000
# assert exit 0, pending/tries cleared in current.json, and smoke metrics JSON on stdout with audioEngine=Ready.
```

### Test coverage

- `launcher_tests.cpp` (430 checks): parser/serializer, safe version names, pending decision table, corrupt
  `current.json` recovery, recovery selection/tie-break, attempt gap windows, rollback/cap, atomic write failures,
  argument passthrough/exit codes, layout/incomplete versions/symlink rejection, `validateJvmArgsText`,
  `validateInstallLayout`, `confirmStarted` pruning/passive failure modes, `StdFileSystem::removeTree` link safety,
  real temp-dir integration.
- `installer_tests.cpp` (699 checks): fresh install + unrelated preservation, repeated upgrades + pruning +
  same-version reinstall, invalid versions/sources/absolute jvmArgs/source links, interrupted install stale
  staging cleanup, locked-file detection (launcher/runtime/current/same-version), rollback on copy/write/replace/
  rename failures, default uninstall preserving user data/unrelated files, explicit confirmed wipe/overlap/relative
  wipe rejection, locked/link uninstall safety, `StdInstallerFs` temp-dir integration.
- Kotlin tests: `DesktopRunProfileTest` (installed launch detection, confirm + prune, missing/corrupt/mismatch
  passivity, parser schema, smoke isolation), `WindowsShellIntegrationTest` (fake port only, never touches the
  real registry/shell: AUMID, exact HKCU values, validation/failure rollback, no-ops, shortcuts),
  `DesktopLegacyMigrationTest` (detection, consent, validated backup/rollback, links, double-confirm wipe),
  `LauncherPackagingTest` (schema/task/script/README contracts).
