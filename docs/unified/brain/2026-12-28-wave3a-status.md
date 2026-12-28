# xMusic unified — Wave 3a status and gate evidence (2026-12-28)

## Merged on `main`

- W3-0 contracts (`dea7be4`), W3-A + review fixes 1–3 (`f8742bb`, `6b9d0fd`, `e1dfa18`, `4125cb6`; merge `5525455`), W3-B + fixes 1–2 (`7c48a12`, `2da039f`, `62554b2`), W3-C + fixes 1–3 (`f3b0d1f`, `53efcfc`, `4a97c87`, `c8f8093`), W3-D (`7a68926`), W3-E (`90e2f85`), W3-F (`4a570a3`), W3-H (`d44932e`).
- Follow-up integration fixes on main: legacy WebM validation seam for fake/smoke engines (`c7b801d`), root-safe cached probe leaf path (`5cc5955`), DesktopResumeTest terminal-state race (`4a3bec6`).
- Discord D0–D5 implemented by assistant and merged (`4ad4081`): shared policy/vectors, detection inventory, Vencord userplugin + Node tests, Vencord manager/receipts/mutex/path safety, PhoeCord TOML/legacy cleanup. D2 RPC publisher and D6 graph/UI wiring remain after W3-J.
- Planning docs: Astra partial + Neon completion for Discord dual-modloader; Astra/Neon reviews for W3-A/B/C.

## Final 3a gate (main after A fix3, native rebuilt)

- `native\xcore\scripts\build_windows.cmd` + `win_smtc\scripts\build_windows.cmd`: PASS; `xcore_tests.exe` twice **OK (0 failures)**; real-LC suite **4 rate/channel pairs** executed; mask `0x3` (`WEBM_OPUS|MP4_LC`), HE off.
- Full Kotlin/Android gate: `compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest :apps:android:testDebugUnitTest :apps:android:assembleDebug :audio:jniSmoke --rerun-tasks` → **BUILD SUCCESSFUL**, 280 tasks, 0 failures/errors/skips (1431 XML test executions; includes duplicate desktop/Android host targets and jniSmoke separately 4/4).
- `test-sync-mobile.ps1`: PASS 162 assertions; `sync-mobile.ps1 -Mode Check`: PASS 114/114 (copy=73, adapt=41).
- `stageDesktopRuntime` + `verifyDesktopArgfile`: PASS; smoke `xmusic.bat --smoke-exit-ms=3000`: exit 0, `audioEngine="Ready"`, disposable profile removed.

## Residual limits / owner decisions

- Custom 24-tap absolute-grid Kaiser-sinc resampler retained (step 10 specifies persistent `ma_resampler`); documented evidence: 86.5 dB fractional-origin SNR, 15,360 B kernel, start-position bit-identity, ~1.99–4.5 µs/frame, 1-frame boundary; needs explicit owner exception sign-off.
- HE-AAC (139/MP4_HE bit 4) disabled/unverified; no independent HE fixture.
- Progressive worst-case layouts with extreme run counts may be rejected by the 16 MiB index ceiling; 1M-AU constant/grouped fixture passes.
- Not executed on this Windows host: non-Windows/Android native compile/run, reduced/no-MF Windows rig, real pre-W3-A stale DLL binary, live allocator/missing-mfplat fault injection, deterministic mid-probe parent-swap race, dedicated giant WebM header fault fixture.
- Real-client Discord/Vencord/PhoeCord manual qualification not performed; auto tests cover synthetic fixtures only.

## Pending after 3a

1. W3-G local decoders (in progress) → W3-I downloads folder import/budget/retention → W3-J picker/settings/library/final graph.
2. Discord D2 RPC publisher + D6 graph/UI wiring (post W3-J).
3. Wave 4 (Focus/WebRTC), Wave 5 (installer/updater), Wave 6 optional features.
