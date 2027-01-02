# Windows distribution layout — Wave 5a (launcher, release layout, installer, shell registration, migration)

Status: **Wave 5a implemented and review-hardened** on `feat/w5a` (built on the earlier isolated launcher prototype
`proto/w5-launcher`). This directory (`packaging/windows/`), `native/win_launcher/`,
`apps/desktop/build.gradle.kts`, the desktop integration (`DesktopRunProfile.kt`, `Main.kt`,
`DesktopInstallerCli.kt`, `WindowsShellIntegration.kt`, `DesktopLegacyMigration.kt`), matching tests and the
`.github/scripts` release validators in the plan's CI allowlist are the Wave 5a scope. The updater/relaunch/resume
work is **Wave 5b** and is not implemented here.

Wave 5a delivers:
- relocatable release layout (`xMusic.exe`, shared `runtime/`, immutable `versions/<ver>/app/`, atomic
  `current.json`, `manifest.json` with SHA-256 hashes, `xmusic-install.json` ownership marker);
- Gradle release app-image task (`stageReleaseAppImage` / `verifyReleaseAppImage`, no new plugins/dependencies)
  with JARs under `lib/` and native artifacts in the app root, plus a dedicated `stageReleaseRuntime` jlink task
  that retains `runtime/bin/javaw.exe` (no `--strip-native-commands`);
- shipped `xMusicSetup.exe` and `Uninstall xMusic.exe` production entry points implementing install/upgrade,
  quiet uninstall, confirmed wipe, legacy migration flags and shell synchronization through the desktop CLI;
- `packaging/windows/build-release.ps1` orchestrator (CMake launcher/setup/uninstaller + tests, Gradle app image +
  jlink runtime, fresh owned staging + verification + publish, unsigned zip + manifest + handoff metadata) and
  fail-closed `.github/scripts/verify-image.ps1` layout validator;
- launcher core extensions (`confirmStarted`, `validateInstallLayout`, relative `jvmArgs.txt` validation, manifest
  inventory/hash completeness, cross-process state lock, unique exclusive temporary files, transaction journal
  recovery) and portable installer transaction core (`native/win_launcher/installer_core.*`) with install/upgrade/
  rollback/uninstall/pending-upgrade/journal tests;
- desktop confirmation of pending starts only after graph + first window frame, tolerant of portable/dev launches;
- `WindowsShellIntegration.kt` (`xMusic.Player` AppUserModelID verified through IPropertyStore on created and
  repaired/pinned shortcuts, transactional HKCU uninstall registration with snapshot restore and legacy `rmdir /s`
  migration, injectable/no-op ports) and `DesktopLegacyMigration.kt` (read-only detection, explicit-consent
  validated backup, exact manifest/source/backup comparison + locked-file and concurrent-change safe wipe).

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
  Uninstall xMusic.exe        shipped native uninstaller (CMake target `xMusicUninstaller`, self-removal helper)
  xmusic.ico                  optional shell icon (copied if provided in packaging/windows/; final asset pending owner)
  manifest.json               release inventory with SHA-256 hashes (schema: release-manifest.schema.json)
  xmusic-install.json         installation ownership marker required by uninstall/confirmation/launcher
  current.json                launcher state (schema: current.schema.json)
  .xmusic-install.lock        cross-process state lock (created on first launcher/installer operation)
  runtime/                    shared relocatable JRE image built by `stageReleaseRuntime` (jlink, keeps javaw.exe)
    bin/javaw.exe             required runtime entry point
    ...
  models/                     optional shared ML models that survive app updates (preserved by installer core)
  versions/
    <ver>/
      version-manifest.json   per-version app inventory/hashes (validates previous/rollback candidates)
      app/                    immutable app image for one version
        lib/...jars
        xcore.dll, win_smtc.dll, xmusic-focus-worker.exe, xmusic-rtc-worker.exe, xmusic-video-worker.exe
                              (copied by release task when available; full Windows release requires all five)
        jvmArgs.txt           Java @argfile; non-empty, <= 256 KiB, relative classpath/native paths
```

- `xMusic.exe` resolves `<install-root>` as the directory containing the executable; no registry lookup or
  environment override is needed. The whole tree is relocatable (portable ZIP or installer directory).
- `xmusic-install.json` is shipped in release images and written by the installer before its journal. Cleanup
  operations (confirmation pruning, uninstall) refuse roots whose marker is missing or does not match
  `{"schemaVersion":1,"product":"xMusic","marker":"xmusic-install-v1"}`.
- `runtime/` is shared by all versions and only replaced by an installer/updater when needed. If the existing
  runtime tree hash equals the release manifest `runtime.sha256`, the installer keeps it untouched
  (`runtimeKeptCompatible=true`) instead of replacing/discarding a compatible runtime during a pending upgrade.
- `versions/<ver>/app` is the unit of update (~15–25 MB without JRE/models). `versions/<ver>` is promoted by
  staging into a transaction-owned directory and atomically renaming it once complete. Only owned staging names
  `.<safeVersion>.tmp` / `.<safeVersion>.old.tmp` are ever classified as staging; generic dot directories and
  unrelated `*.tmp` directories are preserved.
- The launcher/setup/uninstaller live at the root so a running version never replaces the binary currently
  executing it; updates promote them from the archive between launches. `xMusicSetup.exe` is published next to
  the release ZIP (it installs from an extracted image directory).

## 2. Launcher contract (`native/win_launcher/`)

Files:
- `launcher_core.h/.cpp` — portable C++17 state machine, tolerant/strict `current.json` parser, atomic unique
  state writes, recovery, rollback decision, launch orchestration (no Win32 dependency), manifest completeness and
  hash validation, ownership marker, cross-process state lock interface. Also provides
  `validateJvmArgsText()`, `validateInstallLayout()` and `confirmStarted(fs, root, runningVersion, now)`.
- `launcher.cpp` — Windows-only `wWinMain` entry point: Win32 filesystem (reparse-point aware, exclusive
  `CREATE_NEW` temp files, reparse-rejecting `MoveFileExW` replace, link-safe tree removal, share-mode lock file),
  `CreateProcessW` runner with explicit inherited standard handles and launcher identity environment variables
  (`XMUSIC_LAUNCH_ROOT` / `XMUSIC_LAUNCH_VERSION`), UTF-8 → UTF-16 argument conversion with standard Windows
  quoting.
- `launcher_tests.cpp` — portable tests using an injected fake filesystem and fake runner (no JVM launched) plus
  real temp-dir tests including Windows junction coverage where available.
- `installer_core.h/.cpp`, `installer_tests.cpp` — portable install/upgrade/uninstall transaction core + tests.
- `installer_main.cpp` — native installer engine (`xmusic-engine.exe`, embedded inside the wizard host) that
  performs install/upgrade/uninstall transactions and invokes the desktop shell hooks. The shipped interactive
  `xMusicSetup.exe` / `Uninstall xMusic.exe` are built from `packaging/windows/wizard/` (C# .NET Framework 4.8 +
  WebView2 host, preserving the legacy wizard design, RU/EN, dark/light themes, folder picker, desktop shortcut
  option, progress and confirmed-wipe uninstall); the native CMake targets remain the headless engine helpers.
- `sha256.h/.cpp`, `release_manifest.h/.cpp` — portable SHA-256 and strict release manifest parser/validator.
- `CMakeLists.txt` — builds `xmusic_launcher_core` and `xmusic_installer_core` everywhere, `xMusic.exe`,
  `xMusicSetup.exe`, `Uninstall xMusic.exe` on Windows, and CTest targets `launcher_tests` / `installer_tests`.

Launch invocation:

```text
<install-root>/runtime/bin/javaw.exe @<install-root>/versions/<ver>/app/jvmArgs.txt <all user args...>
cwd = <install-root>/versions/<ver>/app
env = inherited + XMUSIC_LAUNCH_ROOT=<install-root> + XMUSIC_LAUNCH_VERSION=<ver>
```

- The launcher acquires `<install-root>/.xmusic-install.lock`, reads/recovers/bookkeeps `current.json`, releases
  the lock before spawning the child, waits for the child and propagates its exit code verbatim. If the child
  cannot be created it returns `5`; launcher-only failures use the exit codes below and the JVM is never started.
- Standard input/output/error handles are duplicated as inheritable handles and passed explicitly via
  `STARTF_USESTDHANDLES` (`CreateProcessW` with `bInheritHandles=TRUE` only when handles were duplicated), so
  `--smoke-exit-ms` metrics JSON reaches redirected CI output.
- **Working directory is the selected `app/` directory.** `jvmArgs.txt` must therefore use classpath/native paths
  that are relative to `app/` (e.g. `lib/...jar` joined with `;`, `-Dxmusic.xcore.dir=.`,
  `-Dxmusic.smtc.dir=.`, `-Dxmusic.focus.worker.dir=.`, `-Dxmusic.rtc.worker.dir=.`) or absolute in dev
  staging. Release images must not contain paths baked to a build
  machine's repository/build tree. Java `@argfile` quoting rules still apply (one fully quoted option per line).
- `jvmArgs.txt` must be a plain regular non-link file, non-empty/non-whitespace, and at most `256 KiB`; otherwise
  the version is treated as incomplete. `current.json` is capped at `64 KiB`.
- `isCompleteVersion()` requires a valid relocatable `jvmArgs.txt` with a `MainKt` entry point, existing
  referenced classpath entries (`.jar` files must be plain regular files), referenced native DLLs, a link-free app
  tree, and — when the root `manifest.json` describes that exact version — exact app inventory plus SHA-256/size
  hashes. Recovery and rollback candidates use the same completeness check.

Exit codes emitted by the launcher itself (child exit codes pass through and may coincide):

| Code | Meaning |
| ---- | ------- |
| 2 | invalid install layout: root/runtime/bin/javaw.exe missing, ownership marker missing/invalid, or a link/reparse point |
| 3 | no launchable version: current.json unusable and no complete plain `versions/<v>` directory found |
| 4 | state I/O failure or installation lock failure: current.json unreadable or temp+replace write failed (old state remains intact) |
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
  a complete plain version directory triggers **recovery** (below) — except a linked/reparse `current.json`, which
  is rejected fail-closed and never replaced.

Safe version names: 1–96 characters, first character ASCII alphanumeric, remaining `[A-Za-z0-9._+-]`, must not end
with `.` or `.tmp` (case-insensitive), no leading `.`, no path separators, no Windows reserved device names
(`CON`, `PRN`, `AUX`, `NUL`, `COM1..9`, `LPT1..9`). This blocks `../`, absolute paths, drive letters, staging
directories and NTFS aliasing in one rule. `versions/`, `versions/<v>/`, `versions/<v>/app/` and `jvmArgs.txt`
must be plain (non-symlink/non-reparse-point) entries; `current.json` is only read/written as a plain regular file.
The install root itself is the trusted anchor and may be reached through a user-created junction or directory link;
every path component below it (and the selected version name) is still validated as plain. Windows version
identity comparisons (retention/rollback target) are case-insensitive.

### Pending attempts and rollback

`ATTEMPT_GAP_S = 120`, `MAX_TRIES_BEFORE_ROLLBACK = 2` (rolled back when `tries > 2`).

1. When `pending == true`, a launch is a **separated attempt** if `tries == 0`, `started_at <= 0`, or
   `now - started_at > 120` (clock moving backwards keeps the same attempt). A separated launch sets
   `tries = (tries <= 0 ? 1 : tries + 1)`, `started_at = now`, and persists the state atomically **before**
   spawning the JVM.
2. Launches within 120 s of the recorded `started_at` belong to the same attempt: `tries` and `started_at` stay
   unchanged, `current.json` is not rewritten, and rollback is not attempted even if the previous version became
   available inside the gap. Retry/rollback only happens on a separated attempt.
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
   with `pending = false, previous = ""`. Repeated pending upgrades preserve the last confirmed version as
   `previous` (or refuse when no usable confirmed target exists); pruning is deferred until confirmation.
6. `confirmStarted()` (implemented in both `launcher_core.cpp` and `DesktopLauncherProtocol`, called by the app
   from `Main.kt` only after `DesktopGraph` creation succeeded and the first Compose frame rendered) validates the
   ownership marker and running version completeness, takes the installation lock, re-reads `current.json`, sets
   `pending = false, tries = 0` and prunes old versions except `{version, previous, runningVersion}` plus owned
   `.<safeVersion>.tmp` staging directories. It prunes only complete safe-named version directories; incomplete/
   unrelated directories, generic dot/`*.tmp` directories, unrelated files and links/reparse points are left
   untouched. A missing, corrupt or mismatched `current.json` is reported honestly without rewriting state or
   pruning anything.

### Atomic writes and concurrency

Every state mutation (recovery, attempt bookkeeping, rollback, confirmation) holds
`<install-root>/.xmusic-install.lock` (Windows `CreateFileW` share-mode 0; POSIX `flock`; Kotlin `FileChannel.lock`)
and writes a unique exclusively-created sibling temporary file
(`current.json.<nonce>.tmp` / `.current.json.<pid>.<uuid>.tmp`, `CREATE_NEW`/`O_EXCL`, reparse points rejected),
flushes (`FlushFileBuffers`/`FileChannel.force(true)`), then replaces `current.json` atomically
(`MoveFileExW(MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)` on Windows,
`rename()`/`ATOMIC_MOVE` elsewhere). On any write/replace failure only that operation's temporary file is removed,
the existing `current.json` is left byte-for-byte intact, and the launcher returns 4 (or the app logs an honest
confirmation failure) without launching/claiming success. Launcher, installer and Kotlin confirmation share the
same installation lock and never clobber each other's temporary files.

### Corrupt/missing `current.json` recovery

If `current.json` is missing, unreadable-as-regular-file, oversized, corrupt, or names an unsafe/incomplete
version, the launcher scans `versions/` for plain safe `versions/<v>` directories that pass `isCompleteVersion`
(ignoring owned staging names, symlinks/reparse points, partial dirs and unsafe names). It selects the candidate
with the newest directory mtime (tie-break: numeric-aware version order, e.g. `1.0.10 > 1.0.9`), sets `previous`
to the second-newest complete version if any, writes `pending=false, tries=0, started_at=now, rolledBackFrom=""`
atomically, then launches the selected version. If no complete version exists, the launcher returns 3 without
modifying `current.json`. Unreadable `current.json` with an I/O error (not NotFound/too large/parse failure)
returns 4 rather than guessing.

### Desktop app integration

- `DesktopRunProfile.open(smoke=false)` passively detects an installed launch only when the root passes marker/
  layout validation and the running version comes from the actual app location (`cwd = <root>/versions/<ver>/app`)
  or the launcher-provided identity (`XMUSIC_LAUNCH_VERSION` + matching `XMUSIC_LAUNCH_ROOT`). Java-home and
  override-root fallbacks never derive `runningVersion` from `current.json` itself. Complete-version validation
  requires valid `jvmArgs.txt`, MainKt, classpath/native artifacts and matching manifest hashes/inventory when the
  root manifest describes the version. Portable ZIPs/dev checkouts without a marked launcher layout return
  `installedLaunch = null` and behave exactly as before.
- Smoke mode always gets its disposable profile and `installedLaunch = null`; smoke runs do **not** mutate launcher
  state or OS shell registration. Pending-start confirmation is tested separately through the shipped launcher:
  `xMusic.exe --xmusic-confirm-and-exit --expect-version <ver>` (headless CLI in `DesktopInstallerCli.kt`).
- `Main.kt` applies `xMusic.Player` before any window exists, handles headless installer CLI commands before
  touching any profile/UI, and calls `DesktopLauncherProtocol.confirmStarted()` off the UI thread only after the
  graph exists and `withFrameNanos { }` completed (graph + window readiness). Confirmation failures are logged to
  stderr without corrupting files.
- No updater implementation exists in this wave (Wave 5b).

## 4. Release build pipeline (Wave 5a)

### Gradle tasks (`apps/desktop/build.gradle.kts`)

- Existing `stageDesktopRuntime` / `verifyDesktopArgfile` remain available for dev/smoke (`build/stage`, absolute
  dev paths including `-PfocusDir`/`-PrtcDir`/`-PvideoDir` worker dirs, `xmusic.bat`).
- `stageReleaseAppImage` (Sync, no new plugins/dependencies) assembles
  `build/release/versions/<releaseVersion>/app`:
  - Sync destination is the app root; only JAR sources (app jar + runtime classpath) use `into("lib")`, so
    `lib/<app jar + runtime classpath jars>` (deduplicated by name) and root native artifacts land in the correct
    places and removed native artifacts disappear on incremental builds,
  - `xcore.dll` / `win_smtc.dll` / `xmusic-focus-worker.exe` / `xmusic-rtc-worker.exe` /
    `xmusic-video-worker.exe` copied from `-PxcoreDir` / `-PsmtcDir` / `-PfocusDir` / `-PrtcDir` /
    `-PvideoDir` (or default `native/*/build/windows-x64`) when available,
  - `jvmArgs.txt` with **relative** classpath entries (`;`-separated `lib/...jar`), relative native dirs
    (`-Dxmusic.xcore.dir=.` / `-Dxmusic.smtc.dir=.` / `-Dxmusic.focus.worker.dir=.` /
    `-Dxmusic.rtc.worker.dir=.` / `-Dxmusic.video.dir=.` when copied), the release-defaults flag
    `-Dxmusic.release=1` (production Connect broker `wss://xmusic.milmanart.win/v1/ws`), trust-store/encoding
    flags, and `win.milmanart.xmusic.desktop.MainKt`. Dev `stageDesktopRuntime` never adds the release flag.
  - `releaseVersion` default `0.5.0-unified` (override `-PreleaseVersion=...`), validated as a safe single path
    component (same rules as `current.json`).
- `verifyReleaseAppImage` validates size/whitespace of `jvmArgs.txt`, rejects absolute/repo/build paths and
  `native/...` leakage, requires exactly one `-Dxmusic.release=1` release-defaults flag, asserts every classpath
  jar exists under `lib/`, rejects unexpected/stale app-root files,
  requires the root DLLs and all native worker artifacts to agree with their `jvmArgs.txt` native properties,
  verifies referenced focus/rtc/video worker artifacts exist, and with `-PrequireReleaseNative=true` requires
  `xcore.dll`, `win_smtc.dll`, `xmusic-focus-worker.exe`, `xmusic-rtc-worker.exe` and `xmusic-video-worker.exe`.
- `stageReleaseRuntime` builds the dedicated release runtime with the running JDK's `jlink` into deterministic
  `build/release/runtime` (no `--strip-native-commands`) using explicit required modules
  (`java.base`, `java.desktop`, `java.sql`, `jdk.unsupported`, `jdk.crypto.mscapi` on Windows, etc.) and verifies
  `bin/javaw.exe` exists and is non-empty.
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
.\gradlew.bat :apps:desktop:stageReleaseAppImage :apps:desktop:verifyReleaseAppImage :apps:desktop:stageReleaseRuntime `
  -PreleaseVersion=0.5.0-unified -PrequireReleaseNative=true `
  -PxcoreDir=native\xcore\build\windows-x64 -PsmtcDir=native\win_smtc\build\windows-x64 `
  -PfocusDir=native\win_focus_worker\build\windows-x64 -PrtcDir=native\win_rtc\build\windows-x64 `
  -PvideoDir=native\win_video\build\windows-x64
```

### `packaging/windows/build-release.ps1`

Orchestrates the full unsigned dev layout on Windows:

1. CMake configure/build of `native/win_launcher` (produces `xMusic.exe`, `xMusicSetup.exe`,
   `Uninstall xMusic.exe`) and `ctest` (`launcher_tests` + `installer_tests`, MSVC, unless `-SkipTests`).
2. Gradle `stageReleaseAppImage`, `verifyReleaseAppImage` and `stageReleaseRuntime`; requires `xcore.dll` +
   `win_smtc.dll` + `xmusic-focus-worker.exe` + `xmusic-rtc-worker.exe` + `xmusic-video-worker.exe` in the app
   image unless `-AllowMissingNative` (dev only). `-FocusDir`/`-RtcDir`/`-VideoDir` map to Gradle
   `-PfocusDir`/`-PrtcDir`/`-PvideoDir`. Runtime source is the deterministic `apps/desktop/build/release/runtime`
   (or explicit `-RuntimeDir`), verified to contain non-empty `bin/javaw.exe`.
3. Assembles `xMusic-<ver>-win-x64/` inside a fresh owned staging directory (`.xmusic-stage-<guid>` under the
   output root, canonical ancestor/reparse checks fail closed): copies app image to `versions/<ver>/app`,
   `runtime/`, `xMusic.exe`, shipped `Uninstall xMusic.exe`, optional `xmusic.ico`, writes `xmusic-install.json`
   ownership marker and `current.json` via temp + rename.
4. Generates `manifest.json` per `release-manifest.schema.json`: sorted file inventory with SHA-256 + size,
   `app.files`, `launcher`, `uninstaller`, optional `icon`, and deterministic `runtime.sha256` (SHA-256 over
   ordinal-sorted lines `"<file sha256>  <relative path>\n"` in UTF-8 without BOM).
5. Runs `.github/scripts/verify-image.ps1` on the staging directory; nothing is published/removed before
   verification succeeds.
6. Builds the unsigned ZIP from staging, writes a SHA-256 sidecar and a Wave 5b handoff metadata file
   (`xMusic-<ver>-win-x64.release.json`), then publishes by renaming into place (old verified image is kept as a
   backup until the new move succeeds). `xMusicSetup.exe` is published next to the ZIP. **Unsigned**: no
   certificate/signing key/password is embedded or required.

### `.github/scripts/verify-image.ps1` (standalone, fail closed)

Validates an extracted image/archive layout without Gradle or a JDK:
- canonical image/manifest ancestors checked; attribute/lookup errors fail closed; bounded reads before
  allocation; unbounded tree walks rejected;
- `xMusic.exe`, `runtime/bin/javaw.exe`, `runtime/`, `versions/`, `versions/<ver>/app/jvmArgs.txt`,
  `current.json`, `manifest.json`, `xmusic-install.json` exist as plain files/directories and match marker content;
- no symlink/reparse point anywhere in the tree and no duplicate case-insensitive paths;
- `current.json` 1..64 KiB, strict JSON non-null object/type/range rules, safe version names, no
  `current.json.tmp`, no stale `versions/.*` / `*.tmp` staging directories;
- `jvmArgs.txt` 1..256 KiB bounded read, non-whitespace, contains `-cp`/`-classpath` and the release-defaults
  flag `-Dxmusic.release=1`, every classpath entry is a safe relative `lib/...jar` that exists, native path
  properties are safe relative paths, no absolute drive paths or repo native path leakage, referenced native
  artifacts present (`xcore.dll`, `win_smtc.dll`,
  `xmusic-focus-worker.exe`, `xmusic-rtc-worker.exe`, `xmusic-video-worker.exe`);
- `manifest.json` strict non-null object types/bounds (schemaVersion integer 1, kind, version, runtime/app/launcher
  objects, vetted optional icon/uninstaller), exact `files` inventory equality with disk and exact `app.files`
  inventory equality with the app directory, duplicate (case-insensitive) entries rejected, every listed path safe
  with matching size + SHA-256, and `runtime.sha256` matches the deterministic runtime tree hash;
- optional per-version `version-manifest.json` strict types and exact app inventory/hash equality.

```powershell
pwsh -NoProfile -File .github\scripts\verify-image.ps1 -ImageDir dist\windows\xMusic-0.5.0-unified-win-x64
```

## 5. Windows shell integration (`WindowsShellIntegration.kt`)

- `AppUserModelID = "xMusic.Player"` applied via `SetCurrentProcessExplicitAppUserModelID` before any window is
  created (`Main.kt` calls `WindowsShellIntegration.applyProcessIdentity(smoke)`); skipped in smoke/non-Windows.
- Shortcut creation uses WScript.Shell for the `.lnk` and then sets and verifies `System.AppUserModel.ID` through
  `SHGetPropertyStoreFromParsingName` + `IPropertyStore` (PKEY `9F4C2855-9F79-4B39-A8D0-E1D42DE1D5F3` pid 5),
  notifying the shell with `SHChangeNotify`. Existing owned shortcuts (Desktop, Start Menu recursively and
  `User Pinned\TaskBar` / `User Pinned\StartMenu`) are repaired by rewriting their AUMID; only shortcuts whose
  target resolves to the exact `installRoot\xMusic.exe` are touched. Removal verifies shortcut target ownership
  against the validated install root before deleting.
- HKCU-only uninstall registration under
  `HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\xMusic` with `DisplayName`, `DisplayVersion`,
  `Publisher`, `DisplayIcon`, `InstallLocation`, `UninstallString`, `QuietUninstallString`, `NoModify=1`,
  `NoRepair=1`. No HKLM writes, no admin/elevation, no secrets. Install root must carry the ownership marker;
  every write first snapshots the existing key (missing vs lookup error distinguished), refuses to overwrite
  another installation's key (but migrates legacy `cmd /c rmdir /s /q "<root>"` uninstall strings belonging to the
  same root), validates all values before writing, and restores the exact prior key values on any failure.
  Unregistration reads/validates the recorded `InstallLocation` and ownership marker before deleting the key.
- All side effects go through `WindowsShellPort`: `DefaultWindowsShellPort` is Windows-only (JNA + PowerShell with
  environment-passed/base64 values), and tests inject fakes including an isolated HKCU subkey path; smoke/non-
  Windows/unsupported ports are no-ops. Default `.lnk` names are `xMusic.lnk`; taskbar pinning is not attempted.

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
  explicitConsent=true, confirmWipe=true)` requires both flags, re-reads and validates the committed manifest, and
  requires exact equality (paths, sizes, SHA-256 hashes, including added/removed/changed/omitted files and
  directories) between the committed manifest, an independent scan of the backup tree, and a fresh scan of the
  current source. It acquires exclusive file locks for every source file, re-scans under lock after any validation
  hook, checks each file fingerprint again before deletion, and refuses links/reparse points, locked files and
  concurrent changes before deleting anything. Manifest names the exact source path; overlapping source/backup/root
  paths are rejected. Mapping of legacy prefs/history into the unified profile remains pending owner approval.

## 7. Installer / uninstall transaction core and shipped wrappers

Portable C++17 core (`InstallerFs` + `StdInstallerFs`) used for testable install/upgrade/uninstall transactions:

- **Source validation:** requires a full release image with `manifest.json` and `xmusic-install.json`; validates
  manifest strict types/schema, exact `files`/`app.files` inventories, every SHA-256/size (including runtime tree
  hash), `jvmArgs.txt` relocation/MainKt/classpath jar/native DLL structure, and rejects links/reparse points.
- **Ownership + locking:** the installation-scoped cross-process lock serializes install/uninstall/launcher/
  confirmation. Existing installations must carry a valid marker; an unmarked directory with runtime/versions/
  launcher entries is refused. Fresh installs into unrelated-file directories are allowed, writing the marker
  before the first journal so crash state is never unowned.
- **Transactions + journal:** each operation uses unique transaction-owned staging/backup names recorded in
  `.xmusic-transaction.json` (persisted atomically across phases `prepared` → `version` → `runtime` → `files` →
  `activated`). Recovery runs before validating the next requested version/source and rolls back the interrupted
  transaction using its journal; activated journals only finalize cleanup. If restoration fails, the journal and
  remaining `.old.tmp` backups are retained for a later recovery attempt instead of being deleted. Exact legacy
  `.xmusic-runtime.old.tmp`/`.xMusic.exe.old.tmp`/`.<ver>.old.tmp` backups are restored only when their target is
  missing; legacy `.<ver>.tmp` staging cleanup is limited to owned names.
- **Upgrades:** repeated pending upgrades preserve the last confirmed version as `previous` (never the pending
  version); if no usable confirmed rollback target exists the upgrade is refused. Existing versions are validated
  for completeness before use. Version pruning is deferred entirely to confirmation (install-time
  `prunedVersions` is empty). If the existing runtime tree hash equals the release manifest runtime hash, the
  runtime is kept untouched.
- **Uninstall:** requires a valid ownership marker; preflights links/locks and wipe targets before deleting
  anything; removes only managed entries (`xMusic.exe`, `Uninstall xMusic.exe`, `xmusic.ico`, `runtime/`, complete
  versions and owned staging in `versions/`, `manifest.json`, `current.json`, marker; the lock file is removed
  after unlocking), preserves unrelated files/directories (including generic dot/`*.tmp` directories) and all user
  data by default. Confirmed wipe (`wipeUserData` + `wipeConfirmed`) only accepts canonicalized directories named
  `xMusic` or `xMusic-Unified` strictly under caller-supplied recognized profile roots, rejects filesystem roots,
  links/reparse ancestors, install-root overlaps and overlapping targets, and validates links/locks inside targets.
- **Shipped wrappers:** `native/win_launcher/installer_main.cpp` builds `xMusicSetup.exe` and
  `Uninstall xMusic.exe`:
  - `xMusicSetup.exe --install <extractedImageDir> --root <dir> --version <ver> [--shortcuts desktop,startmenu]
    [--migrate-legacy <src> --profile <dir> --consent [--wipe-legacy --confirm-wipe-legacy] [--backup-id <id>]`
    runs `installRelease`, then invokes the installed JVM headlessly with `--xmusic-install-hooks` (HKCU
    registration + shortcuts/repair) and optional `--xmusic-migrate-legacy` (backup + explicit wipe).
  - `Uninstall xMusic.exe --uninstall --quiet --root <dir> [--wipe --confirm-wipe --user-data <dir>]...
    [--shortcuts desktop,startmenu]` invokes `--xmusic-uninstall-hooks` (shortcut removal + HKCU unregister, which
    verifies ownership) then `uninstallRelease` with recognized profile roots (`LOCALAPPDATA`, `APPDATA`). When the
    uninstaller runs from inside the install root it copies itself to a unique `%TEMP%` directory, launches the copy
    to wait for the parent process to exit, removes the install root (including the original executable), and
    schedules deletion of the temporary helper (`cmd` delayed delete, `MOVEFILE_DELAY_UNTIL_REBOOT` fallback).
  - Headless desktop CLI commands (`DesktopInstallerCli.kt`, handled at the very start of `Main.kt`):
    `--xmusic-install-hooks`, `--xmusic-uninstall-hooks`, `--xmusic-migrate-legacy`, `--xmusic-confirm-and-exit`.
- `StdInstallerFs` preserves UTF-8 native paths (no UTF-8→narrow round-trip; uses `u8path`/`u8string`),
  case-insensitive version identity for retention decisions, rejects reparse points in predicates/atomic replace,
  streams SHA-256, canonicalizes paths via `weakly_canonical`, and serializes operations with the shared lock file.
- `StdInstallerFs::isLocked` probes Windows files with `CreateFileW` share-mode 0 (sharing/lock violations);
  POSIX has no mandatory lock probe and tests inject locks via the fake filesystem.

## 8. Portable and installer expectations

| Aspect | Portable ZIP (`xMusic-<ver>-win-x64.zip`) | Installer (`xMusicSetup.exe`) |
| ------ | ------------------------------------------ | ------------------------------ |
| Location | user-extracted writable folder; relocatable | per-user `%LOCALAPPDATA%\Programs\xMusic` recommended; per-machine pending owner |
| State | `current.json` shipped with selected version, `previous` empty, not pending | generated by installer core (`pending=true` on upgrades, last confirmed `previous`) |
| Shell | no shortcuts/registry | `AppUserModelID = xMusic.Player`, optional Start Menu/Desktop shortcuts repaired including pinned links, transactional HKCU uninstall registration |
| Updates | portable update behavior pending Wave 5b | Wave 5b `DesktopUpdater` (Ed25519 manifest/archive, 4 h / 600 s throttle, staged activation, `confirmStarted`) |
| Uninstall | delete extracted folder (user action) | shipped `Uninstall xMusic.exe`; marker-checked core preserves user data by default; optional confirmed wipe limited to recognized profiles; self-deletion outside running uninstaller |
| Legacy data | none | optional explicit-consent validated backup/migration and exact-match locked wipe; mapping pending |

Release manifest schema: `release-manifest.schema.json` (archive metadata, file hashes and layout; no signing
keys/certs embedded). Signature policy and key material are out of scope for Wave 5a.

## 9. Wave 5b handoff (`latest.json`) — L3

Wave 5a deliberately does **not** generate or sign `latest.json`. `build-release.ps1` produces:
- `xMusic-<ver>-win-x64.zip` (full unsigned release archive for installer/portable use; **not** an OTA payload),
- `xMusic-<ver>-win-x64.zip.sha256` (lowercase hex + two spaces + filename),
- `xMusic-<ver>-win-x64.release.json` with `{ "version", "file", "size", "sha256" }`,
- `xMusic-<ver>-win-x64-update.zip` — the **only** archive accepted by the in-app `DesktopUpdater`/`SafeZipExtractor`
  as the OTA update payload: root `app/**` only (contents of `versions/<ver>/app/`), forward-slash ZIP entries,
  no root `xMusic.exe`/`xmusic.ico`/`Uninstall xMusic.exe`, `manifest.json`, `current.json`, `runtime/` or
  `versions/`; validated byte-for-byte against the verified app image by `.github/scripts/verify-update-payload.ps1`
  before publishing,
- `xMusic-<ver>-win-x64-update.zip.sha256` and `xMusic-<ver>-win-x64-update.release.json` with the same handoff
  fields plus `"kind": "update-payload"`,
- the extracted verified image with `manifest.json` and `xmusic-install.json`.

Handoff contract to Wave 5b (publisher, not run in Wave 5a):
1. Wave 5b's release job takes the `-update.zip`/sidecar/handoff metadata; `latest.json` must contain Wave 5b's
   `UpdateManifest` fields (`version`, `file`, `size`, `sha256`, optional owner-approved `notes` / `notes_en`) and
   `file` MUST name `xMusic-<ver>-win-x64-update.zip`. Publishing the full release ZIP in `latest.json` fails on
   installed builds with `ARCHIVE_UNSAFE` (the installed extractor rejects root `current.json`/`manifest.json`).
   Wave 5b's version regex requires a numeric dotted version (`^\d+(?:\.\d+){1,3}$`), so feed releases should use a
   numeric `-Version` (e.g. `0.6.3`), whereas `0.5.0-unified` remains valid for the local/dev layout.
2. `manifest.json` is the install/portable image inventory; `release.json` is the full archive metadata handoff and
   `*-update.release.json` is the OTA handoff. Wave 5b must not re-sign or rewrite these; it derives `latest.json`
   from the update handoff plus release notes and verifies the update ZIP size/SHA-256.
3. Signing is external to this repository and to this script: Wave 5b/owner release tooling signs the exact raw
   bytes of `latest.json` with the owner-approved Ed25519 key and publishes `latest.json` + `latest.json.sig`
   (hex signature). No signing key, certificate, password or token is stored here; Authenticode signing for
   `xMusic.exe`, `xMusicSetup.exe` and `Uninstall xMusic.exe` remains an owner decision outside the build script.

### Pending owner/Astra decisions (honest defaults used in Wave 5a)

1. **Code signing**: certificate/identity and timestamping for `xMusic.exe`, `xMusicSetup.exe` and
   `Uninstall xMusic.exe`. **Wave 5a ships an unsigned dev layout** and performs no Authenticode signing; no
   keys/certs/passwords are stored in the repository. CI/release must inject owner-approved secrets when decided.
2. **Publisher/identity strings**: `Publisher` registry value, company/product metadata, icon final asset
   (`xmusic.ico`) and whether executables carry a Win32 manifest for DPI/long paths. **Default used now:**
   `DisplayName = "xMusic"`, placeholder `Publisher = "xMusic"` (configurable in `UninstallRegistration`), no
   embedded icon/version resource; optional owner-provided `xmusic.ico` is copied if present.
3. **Installer technology and scope**: the shipped `xMusicSetup.exe` / `Uninstall xMusic.exe` are the C# WebView2
   wizard host (legacy design restored: folder choice, desktop shortcut option, progress/done screens, uninstall
   confirmation and optional settings/sign-in wipe) with the unified native installer engine embedded. The default
   install folder follows the existing HKCU `InstallLocation` when present (upgrades) and otherwise the unified
   per-user `%LOCALAPPDATA%\Programs\xMusic`; Program Files remains selectable via Browse and uses the legacy
   one-time `--prepare` UAC ACL grant, while files/shortcuts/HKCU registration remain per-user. Per-machine-wide
   installs and Authenticode signing remain owner decisions.
4. **Legacy migration**: exact import mapping from legacy `0.3.53` (`%LOCALAPPDATA%\xMusic`, legacy prefs/history)
   into `xMusic-Unified` and whether old uninstall registration is migrated/removed. **Default used now:**
   read-only detection, explicit-consent validated backup into `xMusic-Unified\legacy-backup\<id>`, legacy
   `rmdir /s` uninstall strings migrated on registration for the same root, never delete implicitly, optional wipe
   only after both confirmations + exact manifest/backup/source equality + locks; no automatic data import.
5. **Update feed and trust root**: feed URL/hosting, Ed25519 public key rotation/retirement policy, channel names,
   and portable update behavior. **Default used now:** no feed/trust root hardcoded; Wave 5b's concern; existing
   app verifier key (`update_config.json`) is not duplicated in packaging files. See §9 handoff.
6. **Shortcut policy**: Desktop shortcut opt-in vs default, Taskbar pin migration semantics, localized shortcut
   names. **Default used now:** `ShortcutPolicy(desktop=false, startMenu=true)` when an installer invokes the shell
   API; AUMID stored/verified via IPropertyStore and repaired on owned/pinned shortcuts; app startup creates no
   shortcuts; shortcut names are `xMusic.lnk`.
7. **Runtime sharing rules**: compatible runtime (matching manifest `runtime.sha256`) is preserved untouched;
   incompatible runtime replacement still uses one shared relocatable `runtime/` (no per-major runtime support
   yet); runtime compatibility policy for incompatible rollback targets remains an owner decision/pending.
8. **Launcher details**: exact working-directory expectation (`app/` so relative `jvmArgs.txt` works), whether
   `Uninstall xMusic.exe` shares the launcher icon/version resource, known-folder redirection for Desktop/Start Menu
   paths, and whether the launcher should write a failure log next to `current.json` (currently only
   `OutputDebugStringW`). Launcher identity env vars are implementation details used by detection/recording.

## 10. Build and test

### Linux VM (portable C++17, verified with g++ 13 + ASan/UBSan)

```bash
g++ -std=c++17 -Wall -Wextra -Werror -I native/win_launcher \
  native/win_launcher/launcher_core.cpp native/win_launcher/sha256.cpp \
  native/win_launcher/release_manifest.cpp native/win_launcher/launcher_tests.cpp \
  -o /tmp/xmusic_launcher_tests
/tmp/xmusic_launcher_tests

g++ -std=c++17 -Wall -Wextra -Werror -I native/win_launcher \
  native/win_launcher/launcher_core.cpp native/win_launcher/sha256.cpp \
  native/win_launcher/release_manifest.cpp native/win_launcher/installer_core.cpp \
  native/win_launcher/installer_tests.cpp -o /tmp/xmusic_installer_tests
/tmp/xmusic_installer_tests
```

`launcher.cpp`, `installer_main.cpp` are Windows-only (`#ifndef _WIN32 #error`); they cannot be compiled on Linux.
Kotlin changes were statically checked on Linux (no local JDK/Gradle/MSVC) and must be compiled/tested by Windows
CI/Gradle:

```powershell
.\gradlew.bat :apps:desktop:desktopTest
```

### Windows CI (CMake + MSVC, JDK not required for core tests)

```powershell
cmake -S native/win_launcher -B native/win_launcher/build -DCMAKE_BUILD_TYPE=Release
cmake --build native/win_launcher/build --config Release
ctest --test-dir native/win_launcher/build -C Release --output-on-failure
# binaries: native/win_launcher/build/Release/{xMusic.exe, xMusicSetup.exe, Uninstall xMusic.exe,
#           launcher_tests.exe, installer_tests.exe} (or build/ for single-config)
```

Release build + lifecycle gate (also run by `.github/workflows/windows-test.yml`):

```powershell
powershell -ExecutionPolicy Bypass -File packaging\windows\build-release.ps1 -Version 0.5.0-unified `
  -XcoreDir native\xcore\build\windows-x64 -SmtcDir native\win_smtc\build\windows-x64
# build a second version, extract both ZIPs and run the disposable install -> smoke -> upgrade -> confirmation ->
# malformed/partial fixtures -> quiet uninstall lifecycle through shipped xMusicSetup.exe / xMusic.exe /
# Uninstall xMusic.exe:
powershell -ExecutionPolicy Bypass -File .github\scripts\windows-release-lifecycle.ps1
```

Smoke launches (`xMusic.exe --smoke-exit-ms=3000`) verify redirected stdout metrics JSON/audio readiness through
the launcher's explicit standard handle forwarding, but smoke intentionally does not mutate launcher state (see
§3). Confirmation is verified separately in the lifecycle gate by running the shipped launcher with
`xMusic.exe --xmusic-confirm-and-exit --expect-version <ver>` after an upgrade and asserting `pending=false`.

### Test coverage

- `launcher_tests.cpp` (499 checks): parser/serializer, safe version names, pending decision table including
  inside-gap non-rewrite/non-rollback, corrupt `current.json` recovery, recovery selection/tie-break, incomplete
  jar/manifest/version-manifest/entry-point/native rejection, ownership marker/staging safety, lock failure, attempt gap windows,
  rollback/cap, atomic write failures, argument passthrough/exit codes, layout/incomplete versions/symlink rejection,
  `validateJvmArgsText`, `validateInstallLayout`, `confirmStarted` pruning/passive failure modes,
  `StdFileSystem::removeTree` link/junction safety, unique temp-dir integration.
- `installer_tests.cpp` (1791 checks): fresh install + unrelated preservation, manifest/version-manifest/inventory/hash validation,
  repeated pending upgrades preserving last confirmed version + deferred pruning, same-version reinstall,
  invalid/oversized/missing-entry sources, interrupted-staging cleanup, ownership marker/unmarked/refuse cleanup,
  locked-file detection, rollback on copy/write/replace/rename failures, transaction-journal crash recovery at
  promotion boundaries (version move/promote, runtime move/promote, root file replace, state replace), failed
  restoration retaining journal/backups, compatible runtime preservation, default uninstall preserving user
  data/unrelated/dot/tmp dirs, constrained/confirmed wipe validation (recognized roots, canonical/links/overlap),
  locked/link uninstall safety, UTF-8 (Cyrillic) native paths, case-insensitive version identity, unique temp-dir
  `StdInstallerFs` integration, Windows junction/symlink checks with explicit creation result handling.
- Kotlin tests: `DesktopRunProfileTest` (installed launch detection requires marker/layout/actual identity,
  confirm + owned-only prune + lock, missing/corrupt/mismatch passivity, manifest/completeness, parser schema,
  smoke isolation, Windows case identity), `WindowsShellIntegrationTest` (fake port only: AUMID, exact HKCU
  values, snapshot restore/rollback, lookup errors, legacy `rmdir /s` migration, ownership-checked unregister and
  shortcut removal, AUMID set/repair/notify, no-ops), `DesktopLegacyMigrationTest` (detection, consent, validated
  backup/rollback, links, double-confirm wipe, added/changed/removed/omitted file refusal, independent backup scan,
  concurrent mutation and locked-file refusal), `LauncherPackagingTest` (schema/task/script/handoff/lifecycle/README
  contracts).
