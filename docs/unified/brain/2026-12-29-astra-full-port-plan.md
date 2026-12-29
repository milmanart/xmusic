## 1. Problem reading

**Verdict — REQUEST CHANGES.** The unified client has substantial working Windows functionality, but it is still several integration and release stages away from replacing 0.3.53. Completing Wave 3 alone will produce a listening candidate.

I reviewed the eight requested planning/review documents, the Discord specifications, the parity audit, both WIP snapshots, the current implementation, legacy sources and CI workflows.

### Verified repository state

| Item | Finding |
|---|---|
| `main` | `6b79daf`, including both CI workflows |
| Legacy desktop / mobile | `549595c` / `ee06474`, confirmed locally |
| W3-A fix4 | `27976b6`, parent `4125cb6`, 14 changed files |
| W3-G fix2 | `7dd77b4`, parent `57cfdc7`, 20 changed files |
| Manifest | 73 copy, 41 adapt. Direct byte comparison against `legacy/mobile` found zero copy differences on all three branches |
| Validation | Historical checkpoint evidence only. No builds, tests, workflow dispatches or mutations performed during this audit |

The checkpoint's 1,433 test executions predate the final W3-I merge. The current GitHub baseline result remains unverified here.

### Parity inventory

| Area | Actual status | Remaining work |
|---|---|---|
| Core KMP architecture, Compose shell, catalog, search, exploration, playlists, albums, artists, library | **Implemented** | Signed-in and live-provider qualification |
| Queue, radio, repeat/shuffle, transport, metadata repair, quality controls, likes, artist previews | **Implemented, qualification pending** | Verify early Next/Previous, recovery, remote queue contexts, stale sessions and actual latency against legacy |
| WASAPI, output selection, FIR EQ, watchdog, SMTC, DWM, tray, shortcuts | **Implemented, partial acceptance** | Active-EQ gapless defect, hardware switching, sleep/wake, hotkey conflicts and Focus action |
| Personalization, SQLite history, Connect sync, desktop mood ranking | **Implemented, partial** | Account-generation and deletion scenarios, real Focus context and distinction between displayed ranking and stored prediction features |
| Connect pairing, device management, remote playback, handoff | **Implemented, partial** | Real Android interoperability, Focus roles, broker configuration and independent account qualification |
| Google OIDC, YouTube session vault, Premium evidence, QR protocol, Deno solver | **Partial** | Independent PC YouTube login, usable phone-to-PC transfer, Deno delivery and provider fallback qualification |
| WebM/Opus → MP4/AAC-LC streaming | **Partial** | A fix4, F integration, malformed/sparse media, stale DLL, no-MF and fidelity gates. HE-AAC remains disabled |
| Local WAV/FLAC/MP3/ADTS/Ogg Opus/Vorbis | **Partial** | G fix2, actual waveform and lifetime evidence, integration through the private cache |
| Downloads, smart retention, folder scanning | **Backend implemented, end-to-end incomplete** | H8/H9, W3-J folder picker/settings, availability restoration, offline UI and end-to-end matrix |
| Discord | **Partial** | D0, D1, D3–D5 present. D2 publisher and D6 application integration absent. PhoeCord filtering remains unqualified |
| Local Focus, DirectML/CPU separation, Focus Host, RTC receiver | **Absent as Windows functionality** | Wave 4a/4b |
| App-image distribution | **Development scaffolding** | Relocatable, independently verified application image |
| Installer, launcher, uninstall, updater, relaunch, rollback | **Absent** | Wave 5a/5b |
| Clip playback and now-playing hover | **Absent/partial** | Wave 6 video implementation and synchronization |
| Release qualification | **Absent** | Installed-product testing, hardware matrix and 60-minute soak |

Keep the existing **28 settings fields and 73 public legacy API methods** from `docs/unified/brain/2026-12-27-astra-parity-audit.md` as the acceptance ledger. Add behavioral rows for device loss, sleep, packaging, recovery, authentication and background services. Each row needs an implementation path, acceptance scenario, tested SHA and evidence.

### Additional gaps easily missed

- Legacy `xmusic/app.py:674–743` supports independent YouTube Music sign-in. The unified Google OIDC implementation authenticates Connect. `DesktopAccountControls.kt` currently provides session URI reception. Full standalone login remains open.
- Legacy `providers/ytmusic.py:475–494` has a final extractor fallback. Unified direct-client resolution needs measured coverage where all direct clients fail. Preserve the behavior through an approved alternative if necessary.
- Legacy retains previous/current/next audio roles. Unified `Player.kt:2935–2956` still restricts next preload to the final 30 seconds. Measure early-next and previous latency before declaring equivalence.
- `TrackVideo.desktop.kt` returns false. The old `ui/app.js:1630–2012` includes both an expanded track view and now-playing hover with synchronized video.
- Legacy installer functionality includes drive selection, custom directory, ownership-safe upgrades, optional desktop shortcut, uninstall with optional data removal, and dependency handling.
- Desktop subtitle translation, widgets and learned audio-mood inference are unavailable. Track these separately from demonstrated 0.3.53 requirements. Original-language captions and lyrics already have shared implementations.

---

## 2. Plan / recommendation

### 2.1 Establish a trustworthy CI baseline first

Create an integration base `B0` descending from `6b79daf` after repairing CI and recording its baseline.

I found four concrete CI weaknesses.

1. **Android wrapper permissions.** Git records `gradlew` as `100644`. `android-test.yml` invokes `./gradlew`. Use `bash ./gradlew` in the workflow.
2. **Missing Android application unit gate.** Add `:apps:android:testDebugUnitTest` explicitly. The current workflow requests only `testAndroidHostTest` and assembly.
3. **Missing manifest gates.** Both workflows omit the sync checks. The ignored `old/xmusic-mobile` directory will be absent on a clean runner. Supply a separate, pinned, read-only reference checkout of `ee0647432ddeb3074f42023ca17d18821e19f67c` from unified `legacy/mobile` in the expected CI layout. Never run Apply or Generate.
4. **Windows smoke can give misleading confidence.** `windows-smoke.ps1:95–109` records `audioEngine` and `xcoreVersion` without requiring successful native loading. `apps/desktop/build.gradle.kts:96–110` also injects absolute build-machine native directories. Test the extracted ZIP in a separate clean job without the original build tree.

Additionally, replace CMD `if errorlevel 1` handling with explicit nonzero checks. A negative process exit can escape the current test.

**CI package allowlist**

```text
.github/workflows/{windows-test,android-test}.yml
.github/scripts/{windows-smoke.ps1,android_adb_tests.py}
.github/scripts/{verify-mobile,verify-native,verify-image}.ps1  [new]
```

**M10 package allowlist**

```text
build.gradle.kts
```

The existing root `tasks.withType<Test>().configureEach` already reaches `jniSmoke`. Forward the `xmusic.require.fullRig` and `xmusic.require.lc` Gradle project/system properties there. This is a justified test correctness change. No plugin or dependency change is needed.

### 2.2 W3-A fix4 and W3-G fix2

**Do not assign both complete WIP snapshots to parallel implementers.** Their committed changes overlap in seven files.

For the following allowlists, use these abbreviations.

```text
K  = kotlin/win/milmanart/xmusic
D  = apps/desktop/src/desktopMain/K/desktop
A  = audio/src/desktopMain/K/audio
U  = ui/src/commonMain/K/ui
P  = player/src/commonMain/K/player
X  = native/xcore/src
T  = native/xcore/tests
XC = native/xcore
```

`DT`, `AT`, `UT`, `PT` denote the corresponding desktopTest or commonTest roots.

**Shared exclusive allowlist S**

```text
A/DesktopDecoders.kt
XC/desktop/xcore_jni_desktop.cpp
X/engine.cpp
X/media_probe.cpp
X/track.cpp
X/track.h
T/xcore_tests.cpp
```

**W3-G fix2 allowlist**

```text
S
A/{AudioEngine.desktop,XCoreNative}.kt
AT/XCoreCachedTrackTest.kt
XC/{CMakeLists.txt,include/xcore.h}
X/engine.h
X/{local_decoder,ogg_decoder}.{cpp,h}
X/{miniaudio_impl.c,vorbis_backend.cpp}
T/{local_cases,local_fixtures}.h
```

**W3-A fix4 allowlist**

```text
S
AT/XCoreDecoderProbeTest.kt
X/{aac_mf_decoder,mp4_demux}.{cpp,h}
X/media_probe.h
T/mp4_cases.h
```

Permit `X/engine.h` additionally for A only if a deterministic test hook requires it, after G relinquishes ownership.

#### Recommended branch strategy

Preserve both paused branches unchanged as recovery references. Create fresh integration worktrees and replay their single WIP commits. Avoid restarting the implementation from scratch.

| Order | Branch | Base and operation |
|---|---|---|
| 1 | `fix/w3g2` | `B0`, replay `7dd77b4` only |
| 2 | `fix/w3a4` | Corrected G integration SHA, replay `27976b6` only |
| 3 | `integration/w3-native` | Combined corrected G+A, followed by shared WebM/JNI corrections |
| 4 | `main` | Orchestrator merges reviewed, green integration candidate |

**G first** is preferable because none of its 20 WIP files changed between its parent and current main. Nine of A's 14 files changed upstream. A must reconcile against the current G implementation anyway.

If inherited R4 prevents a green intermediate G candidate, keep G on the integration stack and proceed with A. Do not waive R4 or merge a known-red candidate into main.

#### Genuine parallelism available immediately

A second native worker can prepare **only** these A-exclusive files while G owns S.

```text
X/{aac_mf_decoder,mp4_demux}.{cpp,h}
T/mp4_cases.h
```

Use a separate branch based on `B0`, extract only those five files' WIP deltas, and incorporate its reviewed changes during the A integration phase. Never replay those changes twice.

My preference is one native integrator with sequential G→A ownership and two independent workers on CI/M10 and Discord D2. This minimizes native reconciliation risk.

### 2.3 W3-A fix4 triage

The paused snapshot contains substantial remediation, but it cannot be accepted as closing the review.

**Priority 0 — R4 and TEST=-1**

The checkpoint identifies `TEST=-1` as an interrupted process. Classify it as **aborted/unverified**. There is insufficient evidence to call it an engine crash.

A fresh static finding explains an important weakness in the latest R4 test.

- `wt/w3a:T/xcore_tests.cpp:5615–5815` constructs a small first fragment followed by approximately 49 MiB of padding.
- `ranges.front().first` is in the initial header page for this fixture.
- `X/bytestore.cpp:69–79` explicitly never evicts page zero.
- The new wait for fragment-zero byte eviction therefore cannot establish its intended precondition. Its timeout also falls through without asserting successful eviction.
- The subsequent range check accepts intersection with **any** AU range, which does not prove refetch of fragment zero.

Correct the fixture by placing the first audio payload beyond page zero, asserting its initial location, explicitly confirming eviction of both the intended compressed range and old PCM, and checking the backward fetch against only that fragment's AU ranges.

Use deterministic worker barriers and monotonic deadlines. Record playhead, readiness, error, requested intervals, PCM coverage and pin ownership on timeout. A test passing after a longer sleep is inadequate evidence.

**Priority 1 — bounded parser work**

`wt/w3a:X/mp4_demux.cpp:684–690,2428,2465–2466` resets `work_ops` on quota exhaustion. That hides accumulated work. It does not implement M2's resumable scheduling requirement.

Require:

- A real per-call work ceiling with resumable state.
- A distinct continuation result or equivalent scheduler mechanism for CPU-only yielding.
- No fabricated byte request and no permanent invalidation of valid input.
- Separate cumulative and peak-per-call counters.
- Warm, cold and split-feed tests for the two 500,000-AU case.

**Priority 2 — review closure**

| Findings | Acceptance required |
|---|---|
| H1/H2 | Physical fragment provenance, ignored forged hints, deterministic multi-mdat ranges, sparse/full/LRU equivalence |
| H3/H12/M1 | Independent header, fetch and decode pins. Large pre-ready moov/sidx. Peak compressed residency ≤48 MiB |
| H4/M2/M3 | Bounded lookup and allocation, real yielding, comprehensive 16 MiB retained-index accounting |
| H5–H7/M4 | Shared edit origin, integral AU lengths, exact coarse timelines, withheld unproven padding, 24-hour capacity |
| M5–M7 | MF negotiation error classification, meaningful readiness race, genuine stream-change injection, allocation and handle cleanup |
| H8/H9 | Native protections plus the separate F integration below |
| H10/H11/M8/M9 | Strict endpoint proof, sparse cue compatibility, packet/work limits, checked timestamps and consistent lacing |
| M10/M11/L1–L6 | Enforced full gates, meaningful prefix test, FullBox checks, POSIX paths, probe caps, JNI chunking, host out-of-order feeds and legacy scanner |

Two important merge traps:

- A's `DesktopDecoders.kt` introduces `capabilityMask()`. G's missing-local-factory suppression is implemented in `mask()`. Consolidate both into one authoritative capability path.
- A's new parent-handle walker must also serve G's `probe_open_private_readonly`. Preserve both cached playback and cached probe protections.

Retain main's corrected 3b mask assertions. A's snapshot still contains the obsolete assertion that all local decoder bits are zero.

### 2.4 W3-G fix2 triage

| Priority | Findings | Required work |
|---|---|---|
| P0 | G19, G3, G7, G12 | Verify portable definitions, exception containment, ADTS MTA ownership, both CRC race fixes |
| P0 | G6, G20 | Bounded decoder work, cancellation, unlocked destruction, deterministic readiness publication race |
| P0 | G16 | Correct active-EQ gapless reference and full native/JNI playback evidence |
| P1 | G1, G4, G5, G17 | Runtime-proven masks, stale symbols, typed asynchronous failures, reduced configurations |
| P1 | G8–G15 | Absolute-grid seeks, Xing/footer correctness, Vorbis setup validation, Opus granules/durations, bounded Ogg indexing and mapped fault handling |
| P1 | G2, G18 | Incremental vendor verification and preservation of existing `.gitattributes` fixes |

**Active EQ needs both an engine review and a test correction.**

`wt/w3g:T/local_cases.h:2223–2302` compares the active FIR path directly against undelayed dry PCM, stops capture at `TrackEnded`, and relies on a 1 ms sleep after each manual render.

The engine has asynchronous 2,048-frame FIR processing, prefill, a live handoff ramp and buffered output. An identity FIR still passes through that scheduling pipeline.

Recommended correction:

1. Establish deterministic wet-path readiness before the measurement window.
2. Measure actual pipeline delay using markers.
3. Compare rendered transitions against a continuously processed concatenated reference with the same FIR and latency.
4. Drain pending wet frames after the final mixer event.
5. Test identity and nontrivial FIR, both slot orders and mixed sparse/local tracks.
6. Verify one change, one end, correct IDs, zero missing samples at the boundary, and no stale generation after explicit seek or replacement.

The WIP removes the EQ reset on gapless promotion. Continuous FIR history is reasonable for seamless playback, but this edit remains unverified. Keep resets for discontinuous operations.

Other required G corrections:

- Remove all `RUN ...`, `run_instrumented` and `setvbuf` debugging changes from `xcore_tests.cpp`.
- Bump `XCORE_ENGINE_ABI_VERSION`. G added `garbage_` to `Engine` while leaving version 2 unchanged.
- Complete G20 with a test forcing delayed next-slot publication and proving promotion cannot occur before positive duration and sufficient PCM.
- Complete `XCoreCachedTrackTest.kt` for every supported kind, asynchronous runtime failure, held handles, cleanup, foreign engines and release races.
- Use the WIP's new non-silent MP3/Vorbis fixtures in the native fixture writer and JNI integration. The current writer still emits the previous synthetic silent fixtures for those cases.
- Guard the new `trackErrorCode` JNI call against mixed/stale DLLs.
- Prove G2's `CMAKE_CONFIGURE_DEPENDS` behavior through an isolated incremental CI fixture.

### 2.5 Subsequent parallel batches

Use separate worktrees and explicit file ownership. Every package receives an Astra 6.3 xhigh review before integration. DeepSeek V4.1 max handles implementation. The orchestrator owns merging and CI.

**Recommended concurrency is three implementation workers plus the orchestrator.** More file-disjoint packages exist, but three is a practical dispatch width. Never allocate overlapping graph, Player, native runner or build files to simultaneous owners.

| Batch | Worker 1 | Worker 2 | Worker 3 |
|---|---|---|---|
| 0 | CI hardening | M10 | D2 |
| 1 | G fix2 | A-exclusive parser work | Android L4 |
| 2 | A integration | W4 worker/pack contracts | W5 launcher prototype |
| 3 | F/I integration | M9 shared WebM | W4a Focus backend |
| 4 | W3-J | W4a RTC transport | W5 installer prototype |
| 5 | D6 | Standalone login prototype | Video backend prototype |
| 6 | W4b Local → Host | Updater fixture/transaction tests | Remaining isolated backend work |
| 7 | W5a → W5b → Wave 6 integration | Release test fixtures | Parity evidence and review |

Graph and UI integration always proceed serially. Workers may develop prototypes against agreed interfaces while waiting for prerequisites.

#### Package F — H8/R17, H9/R19 and I handoff

**Depends on combined A/G.**

```text
D/{DesktopDownloads,DesktopCachedFormats,DesktopGraph,
   WindowsMusicFileAccess,DesktopCacheAccess}.kt
DT/{DesktopDownloadsFormatTest,DesktopReaderRaceTest,
    DesktopWave3GraphTest,DesktopCacheIdentityTest}.kt
A/DesktopDecoders.kt
P/{Player,StreamLoader}.kt
PT/PlayerLocalDecoderFailureTest.kt
```

`DesktopCacheAccess` and new tests are proposed additions.

The merged I code addresses much of the earlier G handoff, including local factory dispatch and generation-bound deletion. Do not rebuild it.

Remaining changes:

- Replace `validatedRows` metadata-only trust with verified file identity and generation.
- Reuse the existing Windows file-stamp/handle infrastructure. Pin the verified file through probe, reader acquisition and asynchronous native open. Prevent replacement while establishing that handoff.
- Avoid following untrusted paths during startup cleanup, size checks and resurrection.
- Remove the secondary `inspectLegacyWebm` fallback triggered by generic runtime failure. Restrict structural fallback to proven private files and confirmed missing symbols.
- Replace `DesktopGraph.kt:1714–1726` synthetic relative-path detection with one latched, zero-I/O capability snapshot.
- Preserve G's local-factory missing-symbol suppression and typed late failures. `Player.kt:2623` currently notifies decoder failure only for AAC.
- Add an explicit refresh path that can restore confirmed capability bits. `requestDecoderReprobe` currently performs only `current and fresh`.
- Expand `DESKTOP_3A_BASELINE_KINDS` into the actual supported 3b matrix, excluding optional HE. Label MP4/AAC separately from ADTS.

Acceptance includes same-size replacement, junction/hardlink, parent swap, two readers, pending deletion and resave, missing probe-only DLL, missing factory-only DLL, unavailable MF and restoration, corrupt single-file isolation.

If a Kotlin handle lease cannot prove continuity through native open, return the native identity-binding extension to the exclusive audio owner before F acceptance.

#### Package M9 — shared WebM

```text
X/webm.cpp
T/webm_lacing_cases.h  [new]
T/xcore_tests.cpp
```

`webm.cpp` is outside the manifest copy targets.

Correct shared playback lacing to match A's strict probe and Kotlin legacy interpretation. Fixed-size mode is 2, EBML mode is 3. Require exact fixed divisibility, signed successive deltas, bounds checks and rejection of malformed packets.

Test fixed, Xiph, decreasing EBML lengths, truncated headers, invalid totals and Windows/Android playback agreement.

#### Package L4 — Android JNI

```text
XC/android/xcore_jni.cpp
```

The current implementation allocates `vector(len)` upfront. Use bounded 256 KiB copies, validate offsets before arithmetic and stop on first native error. Preserve the JNI signature.

Exercise small, multi-page, partial-final-chunk, invalid-range and host-track feeds. Verify the equivalent desktop chunk loop for signed counter overflow at extreme lengths.

#### Package W3-J — final offline integration

```text
D/{DesktopGraph,Main,DesktopFolderPicker}.kt
U/{App,DesktopUiBindings,Pages,DesktopDownloadControls}.kt
UT/{DesktopDownloadControlsTest,OfflineLibraryUiTest}.kt
DT/{DesktopMusicFolderGraphTest,DesktopOfflineEndToEndTest}.kt
```

`Main.kt` currently supplies `folder = null`. `Pages.kt:1964` still uses the legacy whole-GB settings controls.

Wire the existing settings, scanner and store. Implement EDT directory selection, cancellation, protected persistence, explicit hybrid fallback, rescan, and session-only degradation. Preserve mobile controls when desktop bindings are absent.

Acceptance:

- Desktop smart target 100–10,240 MiB, default 500 MiB, exact presets and single slider commit.
- Manual downloads unaffected by smart eviction.
- All eight source extensions, including both Ogg codecs.
- Unicode folder, ambiguous matches, denied access, unplugged root, paused restart, unavailable rows and corrected filtered indexes.
- Zero catalog, HTTP, warming, radio and Focus transport calls during Downloads-context playback.
- No source mutation, leaked paths or unowned temporary files.
- Combined native, desktop, Android, manifest and extracted-image gates.

**W3-J is the first listening-candidate milestone.**

#### Discord D2 and D6

**D2 can start immediately.**

```text
D/discord/{DiscordRpcProtocol,WindowsNamedPipeTransport,
           DiscordRpcPublisher}.kt
DT/discord/{DiscordRpcProtocolTest,WindowsDiscordRpcTest}.kt
```

Use existing JNA. Validate framing, bounded partial reads/writes, peer identity, handshake, nonce responses, connection selection, stable timestamps, rate limiting, disconnect, pause, takeover and shutdown clearing.

**D6 follows W3-J and D2.**

```text
D/{DesktopGraph,Main,DesktopSettingsCard}.kt
D/discord/{DesktopDiscordService,DesktopDiscordCard}.kt
DT/discord/{DesktopDiscordGraphTest,DesktopDiscordCardUiTest}.kt
```

Wire inventory, opt-in RPC, persistent preferences, filter status, retries and cleanup. Keep statuses local to desktop initially. Include the reviewed Vencord source bundle in the distribution through the packaging owner.

Require independent real-client qualification for Electron/Vencord and Phoenix/PhoeCord. Existing PhoeCord inventory and cleanup do not reproduce the legacy active filter. Keep `NO_LOCAL_HOOK` visible until a supported implementation exists.

#### Wave 4a — three independent backend packages

| Package | Exclusive allowlist | Acceptance |
|---|---|---|
| 4a-P | `D/packs/**`, `D/workers/**`, matching new DT directories | Verified pack inventory, staging, rollback, version compatibility, worker cancellation/crash isolation |
| 4a-W | `native/win_focus_worker/**`, `ml/src/desktopMain/K/ml/{WindowsDirectMlBridge,DesktopFocusModelCatalog,WindowsSeparatorSession}.kt`, `A/{MdxNative.desktop,XCoreHostBridge.desktop}.kt`, corresponding tests | Verified model, CPU and DirectML inference, actual placement, throughput, fallback, cancellation, 300-second unload |
| 4a-T | `native/win_rtc/**`, `offload/src/desktopMain/K/offload/RtcLink.desktop.kt`, its `host/{XcoreHostSource,AnswererHostLink}.kt`, matching tests | Offerer/answerer, XA/XC interoperability, LAN-only ICE policy, reconnect, malformed traffic and worker termination |

Freeze worker protocol and model contracts before branching W and T. Reuse existing `MlRuntime`, `ResourceSessionGate`, `FileArtifactStore`, desktop JNI MDX and headless track exports.

Prefer isolated Focus and RTC processes following the modular architecture plan. ORT/DirectML and the selected WebRTC implementation require explicit dependency justification and approval.

#### Wave 4b — serialized integration

```text
D/{DesktopLocalFocus,DesktopFocusHostController,DesktopConnect,
   DesktopGraph,Main,DesktopHotkeyController}.kt
offload/src/commonMain/K/offload/OffloadClient.kt
P/Player.kt
U/{App,Pages,PlayerBar,NowPlayingPane,DesktopUiBindings}.kt
Corresponding new Focus, host, integration and UI tests
```

Implement Local first, then Host and receiver.

Require legacy `light/balanced/max`, device selection, low-load mode, persisted instrumental preference, urgent scheduling, 1.25-second grace behavior, readiness visualization, developer diagnostics, Ctrl+Alt+V, and dry-audio fallback.

Use actual capability publication through `DesktopGraph` and `ConnectClient.updateCaps`.

A key correction is needed here. `Player.transportEligible()` currently combines local Focus eligibility with WebM-only transport eligibility. Separate these policies. Evaluate local PCM separation for AAC and private cached formats while preventing folder files and unsupported media from entering offload transport.

Verify Local without Connect, Host without local playback, role takeover, worker failure, resource contention, and both Windows↔Android directions.

#### Wave 5a — installer and distribution

```text
native/win_launcher/**
packaging/windows/**  [new]
apps/desktop/build.gradle.kts
D/{WindowsShellIntegration,DesktopLegacyMigration,
   DesktopRunProfile,Main}.kt
Matching installer, migration and launcher tests
```

Use `packaging/windows/` because the previous specification's `tools/installer/` conflicts with the owner's exclusion.

Deliver a relocatable runtime image, stable launcher, version directories, atomic `current.json`, pending-version verification and rollback, installation/upgrade/uninstall flows, shortcuts, `xMusic.Player` shell identity and HKCU registration.

Preserve legacy data until migration is validated. Test interrupted installation, invalid versions, unrelated files, optional wipe, locked files and repeated upgrades.

#### Wave 5b — updater, relaunch and soak

```text
D/{DesktopUpdater,DesktopRelaunch,DesktopResume,
   SingleInstanceLock,DesktopGraph,Main}.kt
D/update/**  [new]
Matching DT updater, recovery and restart tests
```

Implement the existing copied `UpdateControl` contract without editing `UpdateUi.kt` or `UpdateCard.kt`.

Require signed manifest and archive validation, bounded safe extraction, manual checks, four-hour schedule, 600-second foreground throttle, localized notes, staged activation and successful-start confirmation.

Preserve the legacy restart/update behavior of a 600-second resume TTL, one-second position rewind and prior playing state. Automatic restore remains paused. `DesktopResume.kt:167` currently forces paused restoration.

Exercise failed launches, rollback after the legacy attempt threshold, old-process lock release, second-instance activation, interrupted updates and installed-image soak.

#### Wave 6 — remaining desktop experiences

```text
native/win_video/**
ui/src/desktopMain/K/ui/{TrackVideo.desktop,DesktopClipSurface}.kt
U/{PlayerBar,NowPlayingPane,TrackHoverPreview}.kt
D/{DesktopGraph,Main}.kt
Matching video, synchronization and UI tests
```

Implement muted clip rendering synchronized against audible position, including output latency and EQ delay, seek correction, hover lifecycle, teardown, poster fallback and missing video runtime.

Complete explicitly approved Discord filter functionality separately. Independent prediction model controls and optional learned audio mood can follow the same modular contracts, with separate acceptance from legacy parity.

Repeat packaging and soak after adding any distributed Wave 6 component.

---

## 3. Risks, edge cases, failure modes

| Risk | Mitigation |
|---|---|
| A replay silently removes G functionality | Compare combined symbols, local factory, ADTS context handling, probe paths, mask assertions and all native runner registrations |
| Native timing bugs become falsely green | Deterministic barriers, causal preconditions, bounded deadlines, repeated runs and captured failure diagnostics |
| Full-rig tests silently skip | Forward flags through Gradle and child processes. Require zero expected-positive skips and compare test inventory |
| Reduced Vorbis confused with unavailable MF | Separate configurations. `0xfb` demonstrates Vorbis-disabled with working LC. It does not demonstrate Windows N |
| Cache validation race | Handle-bound identity, private root provenance, generation fencing and delayed physical removal |
| Offline playback leaks network activity | Instrument every resolver, metadata, artwork, warming and offload boundary in end-to-end tests |
| Optional backend crashes affect playback | Isolated workers, bounded IPC, session epochs, resource arbitration and dry fallback |
| False capability Ready | One graph-owned publisher using measured operations, with explicit loss and restoration paths |
| Packaged application depends on checkout | Extract and launch the artifact in a clean Windows job |
| Android regression through shared native code | Explicit NDK test target, APK ABI verification, emulator execution and unchanged copy bytes |
| Large module refactor delays parity | Apply interfaces and lifecycle owners incrementally inside existing modules |

Neither hosted Windows CI nor an Android emulator establishes physical WASAPI behavior, actual DirectML performance, real-account availability or real-device WebRTC interoperability. Maintain separate qualification rows for those.

---

## 4. What to inspect

### Highest-value source locations

| Location | Check |
|---|---|
| `wt/w3a:native/xcore/tests/xcore_tests.cpp:5615–5815` | R4 fixture, impossible page-zero eviction wait and broad refetch assertion |
| `wt/w3a:native/xcore/src/mp4_demux.cpp:684–690,2428–2466` | Counter resets masquerading as bounded work |
| `wt/w3g:native/xcore/tests/local_cases.h:2223–2302` | Incorrect zero-delay active-EQ comparison |
| `wt/w3g:native/xcore/src/engine.cpp:1285–1318` | Ready-first handoff and removed EQ reset |
| `wt/w3g:native/xcore/src/engine.h:179,324` | ABI version and new layout |
| `D/DesktopDownloads.kt:973–981,1649–1654,1961–2058` | Startup cleanup, fallback, identity and asynchronous local open |
| `D/DesktopCachedFormats.kt:188–241,245–283` | Weak legacy fallback and incomplete local availability matrix |
| `D/DesktopGraph.kt:478–514,1256–1273,1714–1726` | Revocation-only mask and invalid synthetic symbol probe |
| `P/Player.kt:607,875–883,2623,2935–2956` | Focus eligibility, late error propagation and preload policy |
| `D/DesktopConnect.kt:190–196` | Hardcoded unavailable host capabilities |
| `offload/.../OffloadClient.kt:148–159` | Hardcoded NPU labels |
| `old/xmusic-desktop/tools/launcher.pyw:74–90` | Actual rollback algorithm |
| `old/xmusic-desktop/tools/installer/csharp/Bridge.cs` | Installer and uninstall behavioral reference |

### Exact validation commands

The following are proposed **orchestrator/Actions-only commands**, not commands executed during this audit.

**Dispatch and track both workflows per reviewed candidate ref**

```bash
gh workflow run windows-test.yml --ref <candidate-ref>
gh workflow run android-test.yml --ref <candidate-ref>

gh run list --workflow windows-test.yml --branch <candidate-ref> --limit 3
gh run list --workflow android-test.yml --branch <candidate-ref> --limit 3

gh run watch <run-id> --exit-status
gh run view <run-id> --log-failed
```

Record actual head SHA for each run. Both workflows are dispatch-only and cancel older runs of the same ref.

**Windows full gate**

```powershell
$env:XMUSIC_REQUIRE_FULL_RIG = "1"
$env:XMUSIC_REQUIRE_LC = "1"

.\native\xcore\scripts\build_windows.cmd
.\native\win_smtc\scripts\build_windows.cmd

1..3 | ForEach-Object {
    .\native\xcore\build\windows-x64\xcore_tests.exe
    if ($LASTEXITCODE -ne 0) { throw "Native repeat failed" }
}

dumpbin.exe /DEPENDENTS native\xcore\build\windows-x64\xcore.dll
dumpbin.exe /EXPORTS native\xcore\build\windows-x64\xcore.dll

.\gradlew.bat --console=plain --stacktrace --rerun-tasks `
  "-PxcoreDir=native/xcore/build/windows-x64" `
  "-PsmtcDir=native/win_smtc/build/windows-x64" `
  "-Dxmusic.require.fullRig=true" `
  "-Dxmusic.require.lc=true" `
  compileKotlinDesktop desktopTest :audio:jniSmoke `
  :apps:desktop:stageDesktopRuntime `
  :apps:desktop:verifyDesktopArgfile `
  :apps:desktop:createDistributable

.\apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=3000
```

Run under the configured VS developer environment and enforce a nonzero failure check after every external command.

Require mask `0x1fb` on a qualified full rig, four LC rate/channel pairs, zero required-suite skips, expected JNI exports, no production test hooks and no static MF runtime imports.

The historical 42-export count needs updating if G's new `trackErrorCode` export is retained.

**Windows reduced gate**, in an independent job without full-rig variables:

```powershell
cmake -S native/xcore -B native/xcore/build/windows-reduced `
  -G Ninja -DCMAKE_BUILD_TYPE=Release `
  -DXCORE_BUILD_TESTS=ON -DXCORE_DESKTOP_JNI=ON `
  -DXCORE_WITH_VORBIS=OFF "-DJAVA_HOME=$env:JAVA_HOME"

cmake --build native/xcore/build/windows-reduced
.\native\xcore\build\windows-reduced\xcore_tests.exe

.\gradlew.bat --rerun-tasks `
  "-PxcoreDir=native/xcore/build/windows-reduced" `
  :audio:desktopTest :audio:jniSmoke
```

Add separate missing-MF, stale-DLL, allocation-failure and incremental-reconfiguration scenarios. Require an actual Windows N qualification before closing the unavailable-MF hardware row.

**Android gate**

```bash
bash ./gradlew --console=plain --stacktrace --rerun-tasks \
  compileAndroidMain testAndroidHostTest \
  :apps:android:testDebugUnitTest \
  :apps:android:assembleDebug

python3 .github/scripts/android_adb_tests.py \
  --apk apps/android/build/outputs/apk/debug/android-debug.apk \
  --out-dir results
```

Add the currently missing native emulator gate after boot.

```bash
cmake -S native/xcore -B native/xcore/build/android-tests \
  -G Ninja \
  -DCMAKE_TOOLCHAIN_FILE="$ANDROID_HOME/ndk/27.0.12077973/build/cmake/android.toolchain.cmake" \
  -DANDROID_ABI=x86_64 -DANDROID_PLATFORM=android-26 \
  -DANDROID_STL=c++_static \
  -DXCORE_ANDROID_JNI=ON -DXCORE_BUILD_TESTS=ON \
  -DCMAKE_BUILD_TYPE=Release

cmake --build native/xcore/build/android-tests
adb push native/xcore/build/android-tests/xcore_tests /data/local/tmp/xcore_tests
adb shell chmod 755 /data/local/tmp/xcore_tests
adb shell /data/local/tmp/xcore_tests
```

Also compile with JNI disabled in a separate build directory to verify the standalone test target. Android assembly alone cannot expose G19.

**Manifest, scope and Discord gates**

```powershell
git diff --check <base-sha> HEAD
git diff --name-status <base-sha> HEAD
git diff --exit-code <base-sha> HEAD -- old tools

powershell -NoProfile -ExecutionPolicy Bypass `
  -File .\tools\test-sync-mobile.ps1

powershell -NoProfile -ExecutionPolicy Bypass `
  -File .\tools\sync-mobile.ps1 -Mode Check

node --test discord/vencord/xmusicOnlyPresence/test/policy.test.mjs
```

Require **114/114, 162 assertions, 73 byte-identical copies**, allowlist compliance and no changed vendor bytes. Validate all 73 raw file hashes independently because the sync checker normalizes text line endings.

---

## 5. Open questions and assumptions

### Strategic owner decisions

| Decision | Recommended default pending approval |
|---|---|
| Custom 24-tap absolute-grid resampler | Retain provisionally. Require explicit exception, repeatable 60 dB+ aligned-seek evidence, performance and memory comparison. Otherwise implement the specified persistent `ma_resampler` |
| HE-AAC / itag 139 | Keep disabled until an independent HE fixture proves decode, timing and seek |
| Progressive MP4 limits | Retain bounded limits and document unsupported extreme layouts |
| Independent YouTube sign-in | Pursue a provider-supported isolated WebView2 feasibility prototype. Preserve QR and existing account separation |
| Deno delivery | Verified optional runtime with explicit external-runtime support |
| DirectML, ORT, model distribution | Separately installable, verified Focus pack with approved model artifacts |
| WebRTC dependency | Evaluate an isolated libdatachannel worker subject to licensing and dependency approval |
| Discord defaults | RPC opt-in, filters independently opt-in, preserve custom status, explicit multiple-client selection. Legacy RPC default was enabled |
| PhoeCord | Inventory and safe legacy cleanup until an acceptable local hook exists. Record the remaining parity gap |
| Installer signing and distribution | Decide signing identity, update trust keys, installation defaults and release channel before production packaging |
| Legacy migration | Opt-in, transactional import with recovery and preserved originals. Decide settings, cache, history and account-session scope |
| Wave 6 | Include legacy video, hover and presence functionality by default under the full-port directive. Require an explicit owner exception for omissions |

### Corrections to previous plans before dispatch

1. Replace the old Windows-local execution instructions with the GitHub Actions gates above.
2. Supersede the older Wave 3 A/B/C ownership table with the December 28 A–J specification and current WIP deltas.
3. Remove every proposed `tools/installer` write from the plan.
4. Treat the modular architecture's new Gradle projects as a future extraction target. Introduce lightweight contracts, one capability reducer and lifecycle owners within existing modules first.
5. Preserve every copied file, including `LocalFocus.kt`, `RtcLink.kt`, `HostGrid.kt`, `ChoiceTracker.kt`, `HomeSessionCoordinator.kt`, `FocusModelDialog.kt` and `UpdateUi.kt`.
6. Move D2 earlier. Its files are independent of W3-J. D6 remains serialized after J.
7. Replace the hardcoded decoder-export count and 3a-only availability assumptions with generated or explicitly reviewed expected inventories.
8. Keep the hardware, live-account and real-peer qualification matrix separate from synthetic CI success.

**Recommended critical path**

`B0 → G fix2 → A fix4 → F + M9 + L4 → J → D6 → 4b Local → 4b Host → 5a → 5b → final Wave 6 integration → installed-product qualification`

Run D2, Wave 4a, authentication feasibility, launcher and video prototypes alongside this path within their isolated allowlists.

Full migration should be declared only when the legacy acceptance ledger is closed, Android remains green, the installed Windows client survives update and rollback, and every remaining exclusion has an explicit owner decision.