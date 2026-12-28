# STOP checkpoint — 2026-12-28 (owner paused work for another task)

Main `HEAD`: `d3049e8` (`Add Neon completion review of W3-A fix3 ...`), working tree clean. Local Gradle and Kotlin daemons stopped; no active builds/tests. Background fixer workers were told to pause and their uncommitted WIP was snapshotted into their worktree branches (NOT merged into main).

## 1. Merged/current `main` state

- Wave 3 contracts/3a/3b packages merged: W3-0, **W3-A + fix1/2/3**, **W3-B + fix1/2**, **W3-C + fix1/2/3**, **W3-D**, **W3-E**, **W3-F**, **W3-H**, **W3-G**, **W3-I**.
- Main integration fixes: `c7b801d` (legacy WebM seam for fake/smoke engines), `5cc5955` (F: cached probe canonicalizes trusted downloads root only, keeps leaf), `4a3bec6` (DesktopResumeTest race stabilization), `e6768a8`/`f8ba23e` (`.gitattributes` keeps vendored stb_vorbis byte-exact LF + `-blank-at-eof`), `2a78e09` (ADTS/LC mask assertion boolean fix), `9097b5e` (stb LF + G mask test update).
- Discord D0–D5 implemented by assistant and merged (`4ad4081`): `discord/spec/*`, `discord/vencord/xmusicOnlyPresence/*` (Vencord plugin + Node tests 7/7), `apps/desktop/.../desktop/discord/*` (policy, inventory/scanner, Windows probes, Vencord manager/receipts/mutex/path safety, PhoeCord TOML/legacy cleanup; Kotlin 23/23). **Not yet wired**: D2 RPC publisher and D6 `DesktopGraph`/`Main`/`DesktopSettingsCard`/UI integration (planned after W3-J). No live Discord/Vencord/PhoeCord manual qualification.

### Last verified gates (record before pause)

- **After W3-G merge (before W3-I merge)**: full combined Kotlin/Android gate `--rerun-tasks` → BUILD SUCCESSFUL, 280 tasks, **1433 XML test executions, 0 failures/errors/skips** (includes duplicate desktop/Android-host targets; `jniSmoke` 4/4 separately), APK built (`apps/android/build/outputs/apk/debug/android-debug.apk`, 98.4 MB); `test-sync-mobile` **162 assertions PASS**; `sync-mobile -Mode Check` **114/114 PASS**; `stageDesktopRuntime`/`verifyDesktopArgfile` OK; smoke `xmusic.bat --smoke-exit-ms=3000` → **exit 0**, `audioEngine="Ready"`, disposable profile removed.
- Native `main` after W3-G rebuild: mask **`0x1fb` (507)** = WebM/Opus, MP4 LC, ADTS LC, WAV, FLAC, MP3, Ogg Opus, Ogg Vorbis; `MP4_HE` off; reduced build `0xfb`. `xcore_tests.exe` passed twice directly; one earlier build-script run had timing-sensitive failure `R4 worker backward refetch` (`xcore_tests.cpp:5413`, fixed-later test area), two direct reruns OK. `win_smtc.dll` built; dumpbin: no static mfplat/mf/fmfreadwrite, 42 JNI exports, no test hooks.
- **W3-I branch verification** (`36829e9`, merged `7c493db`): targeted 50/50, full `:apps:desktop:desktopTest` **392/392**, 50 classes; compile desktop/player/Android OK; sync PASS. **No full combined gate has been rerun on `main` after the W3-I merge yet.**
- A earlier W3-A fix3 direct evidence: `xcore_tests.exe` OK twice + stress; real-LC 4 pairs; audio 46/46 + jniSmoke 4/4.
- A native test note: some A/G native tests are timing-sensitive; fixers were investigating.

## 2. Paused worktrees / WIP snapshots (not merged)

`C:\Users\milma\RiderProjects\xMusic-wt\...`

| Branch / worktree | HEAD/SHA | State | What remains |
|---|---|---|---|
| `wt/w3a` (`w3a`) | base `4125cb6` + **WIP snapshot `27976b6`** (clean tree) | W3-A fixer round 4 paused; source/tests for Astra partial H1–H12/M1–M9/L1 + Neon extras M10–M11/L2–L6 implemented in snapshot; worker's last run had `TEST=-1` (we killed its `xcore_tests.exe`/wrapper on stop; latest rebuild had succeeded, patch at R4 test unverified); Kotlin run predates last test-only edits. | Re-run native `xcore_tests` + stress, fix/investigate `TEST=-1`/R4 test, incremental build/dumpbin, Kotlin audio `--rerun-tasks`, sync, scope audit, commit real `W3-A fix 4`, then merge + rebuild main DLL. Out-of-allowlist follow-ups: F/Graph H8/H9, Gradle M10 flags (`fullRig`/`lc` forwarding), shared `webm.cpp` M9 lacing inversion, Android JNI L4 chunking. |
| `wt/w3g` (`w3g`) | base `57cfdc7` + **WIP snapshot `7dd77b4`** (clean tree) | W3-G fixer round 2 paused; G1–G15/G17/G19/G20 code+tests mostly implemented; **debug `RUN ...`/`setvbuf` prints in `native/xcore/tests/xcore_tests.cpp` must be removed**; final `engine.cpp` EQ-generation edit unbuilt/unverified; last full native run had active-EQ gapless boundary failures; G16 Kotlin `XCoreCachedTrackTest` enhancements, G20 handoff test, G2 incremental proof pending. | Finish G16/G20/G2, remove debug prints/restore tests file, active-EQ boundary fix/verify, full native full/reduced/dumpbin + Kotlin audio/Android + sync/scope audit, commit real `W3-G fix`, merge, rebuild main DLL + gate. |
| `wt/w3i` (`w3i`) | `36829e9` merged (`7c493db`) | clean | Done; J must wire it. |
| `wt/discord` | branch `wt/discord` @ `23f1867` (merged via `4ad4081`; local worktree branch behind main) | clean | D2/D6 not implemented. |
| Earlier `w3d/e/f/h` | merged | clean | done. |

- Both fixer subagents were sent STOP and replied; do not resume them without explicit owner/brain instruction.
- **Astra usage limit** was hit mid-review of W3-A fix3 at ~21:?? (resets **Dec 29, 2026 02:57**). Per owner rule (stored in Memanto): **always Astra 6.3 xhigh first; Neon xhigh only if Astra unavailable/limit**. Partial Astra review and completed Neon fallback are committed:
  - `docs/unified/brain/2026-12-28-astra-review-w3a-fix3-partial.md` (H1–H12, M1–M9, L1; in-limit partial)
  - `docs/unified/brain/2026-12-28-neon-review-w3a-fix3.md` (complete; confirms all partial findings, adds M10/M11/L2–L6; verdict REQUEST CHANGES)
  - `docs/unified/brain/2026-12-28-astra-review-w3g.md` (REQUEST CHANGES, G1–G20)

## 3. Discord feature status (owner asked to implement while planning)

- Plan docs: `2026-12-28-astra-discord-dual-modloader-spec.md` + `2026-12-28-neon-discord-spec-completion.md`.
- Implemented/merged D0–D5 (`4ad4081`): shared activity-filter golden vectors (`discord/spec/activity-filter-vectors.v1.json`), compatibility matrix, Vencord plugin `xmusicOnlyPresence` (`index.ts` patches `LocalActivityStore`/`ActivityTrackingStore`, `policy.js/d.ts`, manifest/README/LICENSE, `node --test` 7/7), Kotlin `DiscordPolicy`/inventory scanner (Electron stable/PTB/Canary + Phoenix, Vencord/PhoeCord detection, pipe names no opens), Vencord staging manager (mutex/receipt/SHA-256/root-safe path), PhoeCord TOML parser + legacy `xmusic_only_presence` detection/safe cleanup (preserve `ca.pem`/other plugins). Kotlin 23/23; `test-sync-mobile`/`sync-mobile` on branches PASS.
- Pending: **D2** Discord RPC publisher (`DiscordRpcProtocol`/`WindowsNamedPipeTransport`/`DiscordRpcPublisher` — our own xMusic activity), **D6** wiring into `DesktopGraph`/`Main`/`DesktopSettingsCard`/UI (after W3-J to avoid file conflicts), plus manual real-client qualification (Electron+Vencord source build, Phoenix+PhoeCord). PhoeCord existing plugin is legacy Gateway-frame filter; Vencord requires source-build checkout; no auto-install/pnpm/git execution; custom status preserved by default; no account/token/MITM access.

## 4. Not started / next steps after resume

1. Finish W3-A fix4 + W3-G fix2 (see table above); use Astra first when available (limit reset 02:57) or Neon fallback; merge, **rebuild main `native/xcore/build/windows-x64` (and win_smtc if needed)**, re-run native `xcore_tests` + full combined gate + sync + stage/smoke.
2. Fix F integration findings from A fix3 reviews: **H8/R17** (cached path/handle containment, post-validation TOCTOU, legacy second path, same-size replacement), **H9/R19** (single capability query exercising both JNI exports; initial mask from latched result; graph init test missing probe export), Gradle M10 property forwarding (`-Dxmusic.require.fullRig`/`lc` → Test JVM/xcore_tests), shared `webm.cpp` M9 lacing scheme (check copy-target status before edit), Android JNI L4 chunking if needed. I merged may need minor adaptation.
3. **W3-J** (last 3b package, not started): `DesktopGraph.kt`, `Main.kt`, `DesktopFolderPicker.kt`, `ui/{App,DesktopUiBindings,Pages,DesktopDownloadControls}.kt`, tests `DesktopDownloadControlsTest`, `OfflineLibraryUiTest`, `DesktopMusicFolderGraphTest`, `DesktopOfflineEndToEndTest` — wire W3-H/I folder settings/scanner/picker, download controls/card, budget slider/settings, offline library, smoke/observability, final Wave 3 gate.
4. Discord **D2** + **D6** after W3-J; then Wave 4 (Focus DirectML/WebRTC), Wave 5 (installer/launcher/updater), Wave 6 optional (Discord RPC already separate; clips/TrackVideo; PhoeCord/Vencord).
5. Owner decisions still open: custom 24-tap Kaiser resampler exception sign-off vs `ma_resampler`; HE-AAC/139 disabled until independent fixture; Discord filter defaults/branding/manual qualification; previous open questions (Deno bundling, WebView2 login helper, installer signing/legacy migration, Wave 6 scope).

## 5. Honest residual limits

- Non-Windows/Android native C++ compile/run not executed (only Android Kotlin/host tests); reduced/no-MF Windows rig not executed; real pre-W3-A stale `xcore.dll` binary not loaded; live allocator/missing-mfplat fault injection not run; real Discord/Vencord/PhoeCord not manually qualified; Vorbis/MP3 positive fixtures mostly silent (non-silent fidelity still unverified per G review); custom resampler owner exception pending; HE bit off.
- Many native tests A/G were still being hardened by reviews; do not claim Wave 3/A/G sign-off until fixers complete and fresh combined gate + external review pass. Main is a dev branch; no push/release performed.
