# Windows distribution layout — Wave 5a launcher prototype

Status: **isolated prototype** on branch `proto/w5-launcher` (base `03680e0`). This directory and
`native/win_launcher/` are new files only; no Gradle, app, installer, `old/`, `tools/` or dependency files were
changed. The installer, shell integration (`xMusic.Player`), legacy migration and updater are **not** implemented
here; this package defines the on-disk contract the launcher expects and the decisions still pending owner
approval.

Authoritative background:
- `docs/unified/brain/2026-12-29-astra-full-port-plan.md` — Wave 5a (§ ~416–445)
- `docs/unified/brain/2026-12-27-neon-parity-audit-part2.md` — R8a/R8b (§ ~415–475)
- `docs/unified/brain/2026-12-27-neon-port-waves-spec.md` — Wave 5a (~659–670)
- `docs/unified/brain/2026-12-28-astra-modular-architecture-plan.md` — signed packs / independent rollback,
  core update staging and `confirmStarted()`

## 1. Installed / portable directory layout

```text
<install-root>/
  xMusic.exe                  stable native launcher (CMake target `xMusic`, ~Win32 GUI exe, no .NET/Python)
  Uninstall xMusic.exe        planned: installer-owned uninstaller (not in this prototype)
  xmusic.ico                  planned: shell icon promoted from the release archive
  current.json                launcher state (schema: current.schema.json)
  runtime/                    shared relocatable JRE image (built by jpackage app-image / jlink)
    bin/javaw.exe             required runtime entry point
    ...
  models/                     planned: shared ML models that survive app updates
  versions/
    <ver>/
      app/                    immutable app image for one version
        lib/...jars
        xcore.dll, win_smtc.dll
        jvmArgs.txt           Java @argfile; non-empty, <= 256 KiB
```

- `xMusic.exe` resolves `<install-root>` as the directory containing the executable; no registry lookup or
  environment override is needed. The whole tree is relocatable (portable ZIP or installer directory).
- `runtime/` is shared by all versions and only replaced by an updater when `runtime_sha256` changes. It is not
  duplicated per version.
- `versions/<ver>/app` is the unit of update (~15–25 MB without JRE/models). `versions/<ver>` is promoted by
  staging into `versions/.<ver>.tmp` and atomically renaming the directory once complete. Staging names with a
  leading dot or a `.tmp` suffix are never launchable.
- The launcher itself (and the planned uninstaller/icon) live at the root so a running version never replaces the
  binary currently executing it; updates promote them from the archive between launches.

## 2. Launcher contract (`native/win_launcher/`)

Files:
- `launcher_core.h/.cpp` — portable C++17 state machine, tolerant/strict `current.json` parser, atomic state
  writes, recovery, rollback decision, launch orchestration (no Win32 dependency).
- `launcher.cpp` — Windows-only `wWinMain` entry point: Win32 filesystem (reparse-point aware, `MoveFileExW`
  replace), `CreateProcessW` runner, UTF-8 → UTF-16 argument conversion with standard Windows quoting.
- `launcher_tests.cpp` — portable tests using an injected fake filesystem and fake runner (no JVM launched).
- `CMakeLists.txt` — builds `xmusic_launcher_core` everywhere, `xMusic.exe` + tests on Windows, tests everywhere.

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
  that are either relative to `app/` (preferred for relocatability, e.g. `lib/...jar`, `xcore.dll`) or absolute.
  Paths baked to a build machine's repository (`C:/Users/.../build/...`) break relocation and must not appear in
  release `jvmArgs.txt`. Java `@argfile` quoting rules still apply (one fully quoted option per line, as
  `verifyDesktopArgfile` already checks for the dev staging task).
- `jvmArgs.txt` must be a regular non-link file, non-empty/non-whitespace, and at most `256 KiB`; otherwise the
  version is treated as incomplete. `current.json` is capped at `64 KiB`.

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

Parser tolerance/limits (`launcher_core.cpp`):
- accepts field reordering, unknown fields (locking a value type is still validated syntactically), missing
  optional fields, `null` for strings, UTF-8 BOM, surrounding whitespace, fractional/`1e3` numeric spellings.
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
5. Updater activation sets `pending = true, tries = 0, started_at = 0` (or now). Either way the first launch is
   counted as attempt 1 because `tries == 0` is always a separated launch.
6. `confirmStarted()` (Wave 5b app side, not in this prototype) sets `pending = false, tries = 0` and prunes old
   versions except `{version, previous, runningVersion}` plus stale `.*.tmp` staging dirs. It does not use
   `rolledBackFrom`; the UI may display it after a rollback.

### Atomic writes

Every state mutation (recovery, attempt bookkeeping, rollback) writes
`<install-root>/current.json.tmp` (truncate + flush/`FlushFileBuffers`), then replaces `current.json` atomically
(`MoveFileExW(MOVEFILE_REPLACE_EXISTING | MOVEFILE_WRITE_THROUGH)` on Windows; POSIX `rename()` in the portable
`StdFileSystem`). On any write/replace failure the temp file is removed best-effort, the existing `current.json`
is left byte-for-byte intact, the launcher returns 4 and does **not** launch the JVM.

### Corrupt/missing `current.json` recovery

If `current.json` is missing, unreadable-as-regular-file, oversized, corrupt, or names an unsafe/incomplete
version, the launcher scans `versions/` for plain safe `versions/<v>` directories whose `app/jvmArgs.txt` is
complete (ignoring `.*`/`*.tmp` staging names, symlinks/reparse points, partial dirs and unsafe names). It selects
the candidate with the newest directory mtime (tie-break: numeric-aware version order, e.g. `1.0.10 > 1.0.9`),
sets `previous` to the second-newest complete version if any, writes `pending=false, tries=0, started_at=now,
rolledBackFrom=""` atomically, then launches the selected version. If no complete version exists, the launcher
returns 3 without modifying `current.json`. Unreadable `current.json` with an I/O error (not NotFound/too large/
parse failure) returns 4 rather than guessing.

### Updater staging protocol (Wave 5b, documented here as the counterpart)

1. Verify signed manifest/archive; extract into `versions/.<ver>.tmp` (bounded, no zip-slip/symlinks/duplicate
   case-insensitive names).
2. Validate `app/jvmArgs.txt` exists and release layout is complete, then atomically rename
   `versions/.<ver>.tmp` → `versions/<ver>` (split rename or `MoveFileEx`; same volume).
3. Promote root `xMusic.exe`, `xmusic.ico`, `Uninstall xMusic.exe` if present in the archive, and replace
   `runtime/` only when `runtime_sha256` changed (stage runtime separately first).
4. Atomically write `current.json` with `version=<ver>, previous=<old>, pending=true, tries=0, started_at=0`
   (use the previous successful version, not a pending one, as `previous`).
5. Save resume record with `kind="update"` and actual `playing`, launch `xMusic.exe --after-update`, cleanly
   release the single-instance lock and exit. The new app confirms start via `confirmStarted()` after graph and
   window readiness (not gated on network/Focus/Deno).

## 4. Portable and installer expectations

| Aspect | Portable ZIP (`xMusic-<ver>-win-x64.zip`) | Installer (`xMusicSetup.exe`) |
| ------ | ------------------------------------------ | ------------------------------ |
| Location | user-extracted writable folder; relocatable | per-machine `Program Files\xMusic` or per-user install (pending owner) |
| State | `current.json` shipped with selected version, `previous` empty, not pending | generated during install/upgrade |
| Shell | no shortcuts/registry by default (planned) | `AppUserModelID = xMusic.Player`, Start Menu/Desktop/Taskbar shortcuts, `HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\xMusic` (`DisplayName`, `DisplayVersion`, `Publisher`, `DisplayIcon`, `InstallLocation`, `UninstallString`, `QuietUninstallString`, `NoModify=1`, `NoRepair=1`) |
| Updates | portable says unavailable unless explicit feed override | Wave 5b `DesktopUpdater` (Ed25519 manifest/archive, 4 h / 600 s throttle, staged activation, `confirmStarted`) |
| Uninstall | delete extracted folder (user action) | `--uninstall --quiet`, self-delete helper, preserve profile data; legacy `rmdir /s` migration |
| Legacy data | none | preserve existing legacy profile (`%LOCALAPPDATA%\xMusic` vs `xMusic-Unified` decision pending) until migration is validated; optional wipe only with explicit consent |

Release manifest schema: `release-manifest.schema.json` (prototype for archive metadata, file hashes and layout;
no signing keys/certs are embedded). Signature policy and key material are out of scope for this prototype.

### Pending owner/Astra decisions (not hardcoded here)

1. **Code signing**: certificate/identity and timestamping for `xMusic.exe`, installer and uninstaller. No real
   keys/certs/passwords are stored in this repository; CI must inject them from owner-approved secrets.
2. **Publisher/identity strings**: `Publisher` registry value, company/product metadata, icon final asset and
   whether `xMusic.exe` carries a Win32 manifest for DPI/long paths.
3. **Installer technology and scope**: adapt existing C# `xMusicSetup.exe`/`Uninstall xMusic.exe` vs native;
   per-machine vs per-user default; elevation flow (`--prepare <root> <sid>` in legacy installer).
4. **Legacy migration**: what is imported from legacy `0.3.53` (`%LOCALAPPDATA%\xMusic`, legacy prefs/history
   vs new isolated `xMusic-Unified` profile), whether old uninstall registration is migrated/removed, and
   rollback window before legacy data is touched.
5. **Update feed and trust root**: feed URL/hosting, Ed25519 public key rotation/retirement policy, channel names,
   and portable update behavior. The existing app verifier key (`update_config.json`) is Wave 5b's concern and
   should not be duplicated in packaging files.
6. **Shortcut policy**: Desktop shortcut opt-in vs default, Taskbar pin migration semantics, localized shortcut
   names.
7. **Runtime sharing rules**: whether runtime replacement is allowed while an older app version remains as
   `previous` (launcher contract assumes compatibility; updater must validate `runtime_sha256`/Java compatibility
   or stage a runtime per major version if not).
8. **Launcher details**: exact working-directory expectation of the app image (`app/` chosen here so relative
   `jvmArgs.txt` paths work), whether `Uninstall xMusic.exe` should share the launcher's icon/version resource,
   and whether the launcher should write a small failure log next to `current.json` (currently only
   `OutputDebugStringW`).

## 5. Build and test

### Linux VM (verified for this prototype)

```bash
g++ -std=c++17 -Wall -Wextra -Werror -I native/win_launcher \
  native/win_launcher/launcher_core.cpp native/win_launcher/launcher_tests.cpp \
  -o /tmp/xmusic_launcher_tests
/tmp/xmusic_launcher_tests
```

`launcher.cpp` is Windows-only (`#ifndef _WIN32 #error`); it cannot be compiled on Linux. `launcher_core.cpp` and
`launcher_tests.cpp` are portable and were compiled and run with ASan/UBSan on Linux.

### Windows CI (CMake + MSVC or MinGW, JDK not required for core tests)

```powershell
cmake -S native/win_launcher -B native/win_launcher/build -DCMAKE_BUILD_TYPE=Release
cmake --build native/win_launcher/build --config Release
ctest --test-dir native/win_launcher/build -C Release --output-on-failure
# binary: native/win_launcher/build/Release/xMusic.exe (or build/xMusic.exe for single-config generators)
```

Smoke test after Wave 5a packaging tasks exist (not added in this prototype): build/stage a release layout, run
`xMusic.exe --smoke-exit-ms=3000` against a real `versions/<ver>/app/jvmArgs.txt`, assert exit 0 and a repaired
`current.json`.

### Test coverage in `launcher_tests.cpp` (360 checks)

- `testParserAndSerializer` — tolerant fields, BOM/whitespace, null strings, fractional timestamps, round-trip,
  oversized/wrong-type/trailing-garbage/deep-nesting/control-char/surrogate rejections.
- `testSafeVersionNames` — traversal, absolute paths, drive letters, leading/trailing dots, `.tmp`, spaces,
  device names, length bounds.
- `testPendingDecisionTable` — pure state transition: first launch = attempt 1, within 120 s = one attempt,
  boundary at exactly 120 s, clock rollback, attempt 2, rollback at tries > 2 with `rolledBackFrom`, unavailable
  previous cap/retry.
- `testCorruptCurrentJsonRecovery` — corrupt JSON, newest complete version chosen, incomplete and `.tmp`
  directories ignored, atomic rewrite, exact runtime/argfile/cwd invocation.
- `testRecoverySelectionRules` — mtime ordering, numeric version tie-break, missing/oversized/link `current.json`,
  `../evil` and `/evil` version names never escape the install root.
- `testTwoLaunchesWithinGapOneAttempt` — two launches within 120 s and at the 120 s boundary stay attempt 1;
  121 s is attempt 2; pre-seeded `started_at` still counts first launch as attempt 1.
- `testThirdSeparatedAttemptRollsBack` — 3 separated attempts trigger rollback to `previous`, write
  `rolledBackFrom`, clear `pending`/`tries`/`previous`, persist atomically, launch previous version; steady state
  does not rewrite state.
- `testRollbackUnavailableKeepsPendingVersion` — missing/incomplete/unsafe/self `previous` never launched, stays
  pending with capped tries, rolls back once previous becomes complete.
- `testAtomicWriteFailureLeavesPreviousIntact` — replace failure, write failure, recovery write failure, rollback
  write failure all leave old `current.json` intact, remove temp file and launch nothing; read-error path returns 4.
- `testArgumentPassthroughAndExitCode` — `--after-update`, `--smoke-exit-ms=3000`, spaces/empty args forwarded
  after argfile; cwd/runtime/executable; child exit code propagated; spawn failure returns 5; non-pending launch
  does not write state.
- `testMissingLayoutAndIncompleteVersions` — missing runtime (2), incomplete current version recovery, no complete
  version (3), empty/oversized `jvmArgs.txt`, symlinked app/version dirs, symlinked `versions/` rejected, `.tmp`
  version directories ignored, install root reached through a junction still launches.
- `testStdFileSystemIntegration` — real temp directory with spaces: corrupt `current.json` recovered atomically
  through `StdFileSystem`, then steady-state launch works.
