# xMusic 0.3.53 Windows desktop parity audit — 2026-12-27

## Decision frame and evidence boundary

**Full Windows parity is still open.** Use the [prioritized verdict](#prioritized-verdict) and the numbered acceptance packages below as additions to the existing plan. Shipping W1–W8 alone cannot close the feature gaps.

Frozen comparison via Git objects, even if the working trees change during review. Unified `main@375fec0de01e8a6a67376376ccc17158d63384a3` includes W1 and W4. Independent nested repositories `old/xmusic-desktop@549595c` (0.3.53) and `old/xmusic-mobile@ee06474` (0.1.73) supply the reference. Only the requested [coordinator draft](2026-12-27-parity-recheck-draft.md) is read from disk as context because it is absent from that commit. Plan references mean the [Neon plan §3](2026-12-27-neon-xhigh-unfinished-audit-plan.md), [Astra work packages §2](2026-12-27-astra-p5-p7-fixes-spec.md) and [review findings](2026-12-27-astra-review-p5-p7.md). The older plan's inventory predates P5–7. Its optional mentions and open decisions are **not** scheduled implementations.

**Done** means an equivalent wired path in source, without a runtime guarantee. **Planned(P/W)** means a concrete future deliverable. **Partial** means a real gap in a related implementation or its plan. **Missing** means no desktop equivalent or committed delivery task. **Dropped-by-design** applies only to superseded mechanics or explicit boundaries. Task IDs R0–R9 below are proposals. Severity reflects Windows parity, separate from security and crash release gates.

Paths below omit `old/xmusic-desktop/xmusic/` on Python/HTML/JS/CSS, `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/` on desktop Kotlin, and the equivalent `src/commonMain/kotlin/win/milmanart/xmusic/` under each shared module. A platform suffix or host name identifies actuals. Native paths are relative to `native/xcore/` unless stated. Line numbers refer to the frozen revisions.

## Settings matrix · all 28 public fields

`settings.py:16–57,69–118` defines two unrelated qualities, six bindings and 28 public fields. `_lock` is internal. `FilePrefs.kt:34–74,105–205` is an atomic string store with a secret-key guard. A generic store alone does not count as a setting. “None” below means no desktop persistence **and** no working control. Defaults shown are the old ones.

| Old field (default) | Unified persistence and reachable surface | Status / task |
|---|---|---|
| `quality` (balanced) | None for separation preset. Playback quality selects the stream only | Missing R5 |
| `audio_quality` (auto) | `audio.quality`, DesktopGraph:608–621, App:252–254,806–811, Pages:1629–34. AUTO/HIGH/LOW. No apply-now popover | Partial R2 |
| `device` (auto) | No auto/GPU/CPU selector. Runtime backend policy alone is insufficient | Missing R5 |
| `low_load` (true) | None | Missing R5 |
| `instrumental` (false) | Player:579–610 has restore/change hooks. Desktop supplies no offload, restore or save callback | Partial P10a/b + R5 |
| `hotkey_play_pause` (empty) | Fixed Ctrl+Alt+Space, global opt-in only | Partial R6 |
| `hotkey_next` (empty) | Fixed Ctrl+Alt+Right | Partial R6 |
| `hotkey_prev` (empty) | Fixed Ctrl+Alt+Left | Partial R6 |
| `hotkey_instrumental` (Ctrl+Alt+V) | None globally | Missing R6 + R5 |
| `hotkey_volume_up`, `hotkey_volume_down` (both empty) | No global bindings. App:630–639 has in-window audio commands | Missing R6 |
| `media_keys` (true) | No independent preference. SMTC and `hotkeys.enabled` do different jobs | Missing R6 |
| `developer_mode` (false) | `ui.developer_mode`, App:253,826–34, Pages:1598–1625. Diagnostics scope below | Done |
| `discord_enabled` (true), `discord_client_id` (empty), `discord_show_instrumental` (true) | None | Missing R9a |
| `discord_only_xmusic` (false), `discord_keep_custom_status` (true) | None | Missing R9b |
| `personalization_enabled` (true) | SQLite history flag via DesktopPersonalizationService:115,210–227 and Main:426–444. Failure, ordering and delete-state issues | Partial W2/W3/W8, R0 |
| `theme` (system) | `ui.theme`, App:242,799–805, Theme:127, Pages:1558. System/light/dark content. Native frame separate | Partial R6 |
| `language` (system) | `base/AppLanguage.desktop.kt:22–80` uses profile `language.txt`, system/ru/en applied live, App:888–894. Tray localization W8 | Done for setting |
| `volume` (0.8) | `audio.volume`, DesktopGraph:612–620 and Player volume callbacks, slider/keys and remote control | Done |
| `output_device` (empty = default) | No current chooser. Planned `audio.device` and WASAPI API | Planned(P6.3) R6 |
| `eq_preset` (flat), `eq_custom` (10 zeros) | `:audio/dsp` models only. P8 covers controls and DSP, explicitly add save/restore of both even when a preset is selected | Partial P8 + R6 |
| `connect_url` (public WSS endpoint) | `connect.url` + `connect.enabled`, env override. DesktopConnectConfig:40–64, DesktopSettingsCard:113–170. Opt-in, restart required. Old UI showed URL read-only (app.js:1369–71) | Done for configuration. Different default retained |
| `connect_device_name` (hostname) | `connect.name`, App:870–880, DesktopConnect:141, ConnectViews:394–414. Editable when linked, live update | Done |
| `connect_gpu_host` (false) | No Windows owner/role persistence or controller. Shared switch alone cannot enable hosting | Planned(P10b) + R5 |

The six-field inventory in Neon §2 is useful, but P6 §3 has no binding editor task. Current DesktopSettingsCard:75–100,187–211,278–281 registers a single fixed map. Old app.py:504–557 also reapplies changes to running services. Acceptance must include those effects, beyond preference round trips.

## API and surface matrix · all 73 public Api methods

Each name below is a method in `api.py`. Multiple names in one row share the indicated result except where split explicitly. The bridge exposes more methods than the JS calls. For example, code creation, entry and history have real shared UI even though the old JS primarily used transfer, revoke and pair confirmation.

| Old method(s), lines | Actual equivalent and desktop gap | Status / task |
|---|---|---|
| `state` 34 | Player.ui/progress, Connect.ui, Theme and capability flows replace polling. Missing Discord/filter, account Premium and richer live diagnostics | Partial R2/R5/R9 |
| `queue` 51 | PlayerUi, Pages:1401–1434. Both clients deliberately render current and upcoming only (app.js:1049–52) | Done |
| `offline`, `offline_save`, `offline_remove` 54,76–81 | DesktopDownloads:130–219,471–527,580–646, Pages:1187–1224,2123–26, App:1055,1072. Snapshot, groups, manual save, removal, active-reader deferral exist. Different source and group semantics | Partial R7 |
| `offline_folder` 57 | No picker or scanner for the user's existing music | Missing R7 |
| `offline_smart`, `offline_limit` 64–74 | Pages:1704–1774, DesktopDownloads:380–390,530–579, player/Downloads:26–44,161–204. Threshold logic present, different source, caps and treatment of manual files | Partial R7 |
| `home` 95 | InnerTube:132–161, Pages:353–370,465–476,556–572. Guest, signed, filter, visitor and continuation paths. Signed reachability depends on P9 | Done guest / Planned(P9) signed |
| `home_filter_ranking`, `home_chip_impressions` 99–119 | Pages:419–460,510–532,648ff → HomeFilterRanker, Main:407–413 → recordMoodImpressions. Session refresh and generation safety pending | Partial W3/W8 + R0 |
| `personalization_erase` 121 | Main:426–444, service and SQLite. No reliable offline two-service deletion/status yet | Partial W1–3/W8, R0 |
| `explore`, `mood_playlists` 124–129 | Models:121–126, InnerTube.discovery/topicPlaylists, Pages:577–627 and App:766. All, releases, charts, moods/genres, grouped topics and deduplicated playlists | Done |
| `search` 131 | InnerTube:112–129 and SearchPage cover songs, videos, artists, albums and playlists | Done |
| `library`, `liked` 137–144 | Models:128–137, InnerTube:205–224, LibraryPage:1112–1365. Landing, playlists, songs, albums, artists, profiles, podcasts, uploads tab. Activity, added, A–Z, Z–A, pagination, VLLM via collection. Auth gate blocks live use | Planned(P9) for desktop access |
| `playlist`, `album`, `artist` 146–164 | InnerTube.collection/collectionMore incl. RD mixes, findTrackArtist/trackArtist, Pages.ArtistPage/CollectionPage | Done |
| `track_media`, `track_captions`, `track_subtitles` 166–173 | InnerTube:330–379,472–525,1320–58, PlayerBar:359–378,747–826. Clip counterpart, year, lyrics ID, timed then plain lyrics then original-language human captions on track/clip, cue seeking. Old JS calls combined subtitles, no separate language selector | Done |
| `clip_url` 175 | InnerTube.trackClip:439–470 resolves MP4 video, Player.trackClip exists. Desktop actual and capability unavailable | Partial R4 |
| `copy_text` 178 | clipboard.py → Main.copyToDesktopClipboard:505, App:432,1044–75, copyable text and feedback | Done |
| `play` 184 | App.open, Pages, Player.playSong/playQueue and SelectionMeta. Check single-item and downloads context below | Partial R7 |
| `warm` 195 | providers/ytmusic.py:542 and app.js:373–385 hover resolution. Queue preload is different | Missing R2 |
| `play_next`, `enqueue` 201–207 | App:1044–1074 song/tile actions → Player:1059,1097 | Done |
| `toggle_play`, `next`, `prev`, `seek`, `jump`, `remove` 209–225 | Player:876–1054,1136, SeekRow and QueueContent; current item protected | Done |
| `set_volume`, `set_repeat`, `set_shuffle` 227,233–239 | Player:1162–1210,1239–1356, PlayerBar, DevicesSheet and desktop keys | Done |
| `set_instrumental`, `toggle_instrumental` 230,241 | Player.toggleVocal/setVocalMode, engine mix. Null offload also blocks remote control | Partial P10a/b + R5 |
| `like` 245 | InnerTube:381, Player:262–337, PlayerBar:546–567, NowPlayingPane:213–239. Needs sign-in. No equivalent per-row heart and update of duplicate rows from app.js:382,404–422 | Partial P9 + R4 |
| `settings`, `save_settings` 249,278 | See field matrix. Devices, presets, failed bindings and live effects incomplete | Partial R2/R5/R6/R9 |
| `set_audio_quality` 265 | See current-vs-next distinction below | Partial R2 |
| `retry_discord_filter` 283 | No service or retry button | Missing R9b |
| `account` 287 | Connect profile is not the YouTube name/photo from provider.account_info. No corresponding desktop YouTube profile fetch/display found | Missing R1 |
| `login`, `login_state`, `logout` 298–307 | InnerTube.setCookie and Compose callbacks exist. No host session, login window/status, re-show or coordinated clear in Main | Partial P9 + R1 |
| `connect_status`, `connect_pair_enter`, `connect_pair_create`, `connect_pair_confirm` 310–314,339–343 | Configured ConnectClient, ConnectViews:165–270,884,988 and App:1126. Six digits, invite QR, deadline and approval | Done |
| `connect_google`, `connect_delete_account`, `connect_google_state`, `connect_google_cancel` 316–327 | ConnectClient:424–476,548, ConnectViews:123–163,431–472 have challenge, sign-in, delete confirmation and busy/error. No host picker/cancellation. P9 must include delete and account change | Partial P9 + R1 |
| `yt_sync_qr`, `yt_sync_qr_state`, `yt_sync_qr_cancel` 329–337 | ConnectClient:600–703,1227–38, Qr.kt:318, YtSyncShowSheet:813, App:1099–1115. Wire and QR renderer exist, no desktop offer/receive host | Planned(P9) R1 |
| `connect_history`, `connect_transfer`, `connect_revoke`, `connect_sign_out` 345–359 | ConnectViews:319–444,625–706,904 and ConnectClient.signOut. History 50, device picker incl. this device, revoke, unlink. UI transfer requests play; verify paused handoff separately | Done for old UI |
| `update_state`, `update_check`, `update_focus`, `update_install` 361–373 | UpdateUi/UpdateCard scaffold. Main:398 passes null. No desktop scheduling or handoff | Partial P10c + R8 |
| `open_link` 375 | App:392–394 opens the actual profile/podcast/upload links. PlayerBar:470 browser fallback. Validate/encode server IDs like app.js:445–447 and restrict future destinations | Done for existing UI, R4 check |
| `i18n` 381 | Lang, AppLanguage.desktop, tr and live RU/EN choice replace dictionary injection | Done, W7/W8 localization |
| `restart` 386 | No in-app relaunch. Language now live. Connect URL explicitly needs restart | Missing R8 |
| `ping`, `log_js` 391–396 | Bridge clock/readiness and web error forwarding obsolete. JVM logging, CrashLog and platform clocks replace infrastructure | Dropped-by-design |

**Internal surfaces.** `Api.__init__` is superseded by DesktopGraph and direct callbacks. `_err` and `_call` (24,84–93) became flow-specific error handling. Authenticated catalog 401 invalidation is still a gap (R1). The nested artist `work` is covered by the artist row. The UI-only methods and optional JS conveniences should not be reintroduced as a generic bridge.

## Playback, networking, data and audio matrix

| Reference module and contract | Evidence in unified | Status / task |
|---|---|---|
| player.py:83–119 checkpoint, choice ticks, buffering clock and metadata changes | Player.kt:478–495,645–692,2273–76,2302–10,2347–57. Serial tick, 30 s playback publication plus transitions, feature negotiation, history and listen meter. Local disk checkpoint is separate | Done |
| player.py:151–276,549–737,926–1030,1126–1222 and connect/client.py. Remote clock, full queue commands, versioned relative indexes, offline intent | Player.attachConnect, handleConnectCmdEnvelope/Cmd, syncRemoteMirror/tickRemote, QueueWindow.kt and ConnectClient. 200-item sliding window with byte shrink. Check minimum 20-item floor vs 200,000-byte bound on oversized metadata, stale revisions and context loss | Partial R2 |
| player.py:1031–1080 yield/take, server resume | Player:2103–2182 freezes transport, pauses/fades, yields window and relative index, takes with clock, repeat/shuffle, own volume. Old take can synthesize one track from state when queue missing. New take returns false if no match in shared/local list. ServerResume handles a different entry path. No queue context in normal publication (681) or yield (2135) | Partial R2 |
| player.py:304–364,441–469 and track.py:86–93,157ff. Radio near end for any non-download list, seeded by current, generation-guarded | Song.sameSongKey, dedupeSongs, Player:800–804,858,1883–1900,2358–65. Local playSong starts radio, playQueue clears radioFor, extension uses last ID. No equivalent generation check on same-seed reselection. set_queue:1994 ignores context. This changes playlists, albums and transfers | Partial R2/R7 |
| player.py:365–413, track.py:25–50, providers/ytmusic.py:383–390. Clean artists and repair old metadata after open | net/Models.Song, InnerTube list/panel parsing and trackMedia exist. No matching asynchronous repair of stale title, artist IDs and album in restored/Connect queues found. counterpartId transient | Partial R4 |
| player.py:419–439, cache.py:17–115 | Current-first, then old prefetch after completion or 20 s, previous/current/next RAM roles. New Player:1798–1900 loads local first, limits next to 30 s and starts in final 30 s. Previous is closed after handoff. Preserve bounded memory, measure back/early-next latency | Partial R2 |
| player.py:501–547,592–632. End, repeat, shuffle, previous after 3 s, three-failure stop | Player:1583–1605,1721–49,2196–2254. Manual and TrackEnded branches exist. **Risk** ready sequential next is armed regardless of repeat-one/shuffle (1858–72,2358), engine.cpp:520–542 emits TrackChanged and Player increments index directly. Old _sync_roles:294–301 also arms next. Test intended behavior, not a proven new regression. Resolve failure skips after 2.5 s without the old three-track brake. Non-login fatal loader callback can just toast (1813–25) | Partial R2 |
| player.py:798–925 local/remote volume incl. drag vs commit | Player:1239–1415,2009ff,2160–66. Coalescing, pending remote values, local gain and device-local volume retained on transfer | Done |
| providers/ytmusic.py:41–83,475–589, app.py:882–892, player.py:780–796 | InnerTube.stream:526–577, Models:160–176, Player:386–401,2034–44. Opus fallback within eligible clients only. 774 on selected stream treated as Premium. No independent probe, best format summary, equivalent timed info cache, hover warm or final extractor when all direct clients fail. Old Settings invalidates next, while popover and remote command reopen **now**. Current Settings and inbound command only invalidate next | Partial R1/R2/R3 |
| providers/resolver.py:135–171,422–495,700–732. Client health, six-hour bundles/visitor, authenticated and guest fallbacks | InnerTube:526–604,819ff,1287–1316. WEB_REMIX/TVHTML5 require cookies and solver. VISIONOS/ANDROID_VR replace visionos/ios_producer. Three-strike cooldown exists for authenticated attempts, bypassed for HIGH/refresh. No equivalent guest circuit breaker | Partial R1/R2 |
| providers/resolver.py:172–348, providers/_solver_worker.js | JsChallengeSolver contract and InnerTube.resolveFormatUrl; DesktopGraph:564 passes null. No desktop worker lifecycle yet | Planned(P9) R1 |
| providers/resolver.py:362–376,401–420,657–699. Respect wait, original captions and clip | InnerTube:792–815 sums start-kind placements and before-content slots. Old offset-zero-only config.adTimeOffset.offsetStartMilliseconds can be missed. StreamLoader:100–105,186–87 and Downloads:92,146 honor deadlines. trackClip declines delayed clips. Captions select original non-ASR tracks, try track then clip. Old optional language argument sorts eligible originals, JS never selects it | Partial R2 for wait, Done subtitles |
| netspeed.py:13–48, audio/bytestore.py and player.py:481–484 | AudioQualityPolicy:7–51 matches 1.2/0.45 Mbps, halving and ten-minute caution. StreamLoader:132,189 feeds bytes and retry stalls. EngineEvent.Buffering:2255 logs only. DesktopGraph:343 resets network estimate on foreground. No old speed gauge found | Partial R2 |
| audio/bytestore.py, audio/decoder.py:105–163,204–341, audio/track_audio.py:214–490 | StreamLoader, xcore src/bytestore.cpp, webm.cpp, track.cpp:36–276,294–390, pcmstore.cpp. Sparse ranges, seek, refill, eviction and original/instrumental PCM. StreamLoader:142–189 and Player:1827–40 reopen changed representation. Native decoder creates Opus at 48 kHz only. Old PyAV and ffmpeg path deliver stereo at 44.1 kHz | Done for Opus, Missing AAC/local formats R3/R7 |
| audio/engine.py, audio/eq.py and audio/resample.py | engine.cpp:212–278,434–694,736–763,776ff, :audio/AudioEngine.desktop and XCoreNative. Callback, fades, mix, seek, gapless, device error events. Unknown Windows output latency. No equivalent measured watchdog recovery for a silent but still-started device. No wired platform FIR or general sample-rate conversion | Partial P6.3/P8 + R3/R5/R6 |
| personalization.py:158–215,271–344,414ff,726ff and app.py:571–635 | DesktopPersonalizationStore/Service, DesktopModelRegistry, DesktopBackupCrypto, ChoiceTracker, HomeSessionCoordinator, HomeFilterRanker. Durable history, account bucket exchange, visible mood impressions, encrypted backup, action log and analytics exist. Desktop SQL ownership/deletion remains open. Old uses desktop and live Focus prior. MoodPriorV2.scoreMobile:358–375 forces mobile/false. Player:800,856,1947,2120,2180 uses phone-centric origins. Origin affects weight and eligibility (PersonalizationModels:258–267). Correct mapping needs fixtures | Partial W1–3/W8 + R0 |
| connect/client.py:682–696 signed config | DesktopConnect, Ed25519, ConnectClient verify and store. Old also stores remote params. W1 explicitly stops at storage, no evidence here requiring live overrides for legacy parity | Done for storage |
| auth.py, secure_store.py, paths.py | DesktopOs/DesktopProfile, FilePrefs, DesktopSecretStore:234,318–321. Separate unified profile, endpoint-specific Connect DPAPI and YouTube vault factory. No caller binding a YouTube session | Partial P9 + R1 |

### Offline semantics that change the product

**The old folder was an input library.** `downloads.py:44–58,207–245` walks a chosen tree, ignores ambiguous stems, looks for video ID then “artist - title”, and copies into a private cache. Its extension filter admits WebM, Opus, Ogg, MP3, FLAC, M4A, WAV and AAC. Enumeration is not a guarantee every file decodes. `cache.py:54–65` opens that cache before resolving the network. The new `DesktopDownloads.create` uses `player/Downloads.downloadTrackAudio`, hashes names and checks Opus/WebM bytes. A directory chooser for the destination alone would miss the feature.

Both implementations use four plays to add and one to keep within 30 days. Old smart-only budget defaults to 500 MiB, adjustable 100 MiB–10 GiB, with up to 1,000 smart tracks, manual copies outside that budget and 128 MiB per file. New common budget starts at 1 GiB, includes manual bytes in capacity decisions, and DesktopDownloads:477–514,544–569 uses a different track cap and merges previous group IDs instead of replacing membership. Keep the network feature independent of source selection and protect manual content from automated eviction (R7).

## Focus and hosting matrix

| Reference | Unified evidence | Status / task |
|---|---|---|
| separation/models.py:46–61, separation/mdx.py:21–80. Inst HQ 4, 59,074,342 bytes, pinned SHA-256, staged download, FP16 derivative | :ml ModelDescriptor, ArtifactVerifier, MlModelRegistry, FileArtifactStore:28–126 and FallbackPolicy are infrastructure. No Windows graph acquiring and activating this model | Planned(P10a) R5 |
| separation/stft.py and audio/resample.py. 44.1 kHz MDX, FFT 5120, 2560×256, compensation 1.019 | xcore src/mdx_stft.h:9–30 and .cpp implement fixed 48↔44.1 kHz transforms, JNI MdxNative. This specialized resampler is separate from arbitrary input decoding | Done transform primitives, Partial composed signal R5 |
| separation/mdx.py:94–181. GPU preference, optional CUDA, DirectML attempts, FP16 when available, FP32 CPU fallback, warmup and priority | WindowsDirectMlBridge:51–107 is Unwired. Neon P10a specifies ORT DirectML, sequential execution, disabled memory patterns, CPU and verified placement. No working device preference / precision report | Partial P10a + R5 |
| separation/worker.py:24–26,75–134. Lower priority child, shared buffers, bounded close. render.py:208–315 unload, repeated failure fallback | P10a leaves in-process JNI vs worker open. No running desktop separator. Require measurable resource release and supervision | Partial P10a + R5 |
| settings.py:13–20, audio/track_audio.py RenderPlan, render.py:25–30,122–201,281–315, player.py:742–774 | Light = 1× trimmed, no denoise. Balanced = 2× and max = 4× periodic Hann, both with positive/negative denoise. Urgent first pass, 4 s lead, 10 s lookahead, ~6 s next within last 20 s, optional paced work. :offload/LocalFocus states and Player:2325–2345 support progress but no Windows scheduler | Missing R5 |
| connect/host.py:33–65,101–222,496ff,984,1064ff, app.py:551–559,639ff | :offload IceFilter, XaFrame, HostGrid, FocusHostCore, OffloadClient implement much of the protocol. RtcLink.desktop:10–46 is unsupported both ways. DesktopConnect:187–191 advertises no host. Need honest load/busy, role transfer, availability, seek epochs, backpressure and LAN filtering | Planned(P10b) R5 |
| Host quality | Old host takes preset overlap and resamples on the absolute source grid. HostGrid and FocusHostCore:586–615 use fixed 278,640-frame steps with trimmed edges. OffloadClient:577 sends Opus and FocusHostCore:389 requires it | Partial R3/R5. Preserve protocol and account for overlap outside its packet grid |
| Focus UI | app.js:1552–1576 shows unloaded, idle, ready, rendering, loading, download and error with GPU, precision, ms/window and RAM. Pages:1598–1625 and Main:478 expose playback and model diagnostics, but no equivalent live separator report. OffloadClient:147–162 even has NPU-specific labels | Partial R5 |

Retain the shared 48 kHz transport and engine. Neither the ML artifact framework nor the native STFT alone constitutes a playable desktop Focus mode.

## Windows shell, release and optional integrations

| Reference | Unified evidence | Status / task |
|---|---|---|
| app.py:129–136,235–304,415–434,1085–93, __main__.py, __init__.py | Main:135–219 and DesktopGraph own startup, version, profile, activation, shutdown. Per-profile SingleInstanceLock adds activation, but fails open and a losing close can remove owner port (40–80,152). Smoke bypasses lock, touches normal profile | Partial W6/W8, R0 |
| app.py:24–53,70–109,304–352 | Local-URL checks, stale WebView cleanup and disabling external drag/drop protect the embedded shell. The old client **rejects** external drop. Compose has no old document/JS surface to navigate | Dropped-by-design for main shell. Apply isolation to new auth helper R1 |
| app.py:110,434–456, i18n.py, paths.py | Main.windowIcon/window size, XTheme, Theme.isSystemInDarkTheme, AppLanguage.desktop. No equivalent native DWM titlebar change detected | Partial R6 |
| Tray and sleep | No old tray implementation found. Main:183–188,228–258 + WindowsIntegration.AwtTrayController add open/quit/previous/play-next controls, tooltip, optional hide. DesktopIntegration.shouldInhibitSleep and Graph observer add sleep inhibition. Power adapter currently reports support only after start, graph checks before starting | Done tray/sleep, Partial power and tray language W5/W8, R0 |
| smtc.py:154–291, app.py:457–499 and player.py:1091–1098 | DesktopGraph:203–225 → DesktopIntegration.mediaSessionState → WindowsSmtcBridge → native/win_smtc/src/win_smtc_jni.cpp. Adds thumbnail, timeline and seek. Raw captured state, handle destruction and stale thumbnail concerns remain (JNI:141–147,206–221,357,422–426). Check remote ownership before sending to OS | Partial W5/W8, R0/R6 |
| hotkeys.py, settings.py:69–82, app.py:479–525 | WindowsIntegration:249–290,335–418 implements RegisterHotKey and no-repeat. Modifier required, key vocabulary narrower, registration can roll back all successes. No independent media registrations or shared 150 ms deduplication path | Partial R6 |
| integration.py:18–20,67–177,202–291 | Old process and links share `xMusic.Player`, stable icon, Start Menu repair, owned desktop/pinned link refresh, HKCU install metadata and normal/quiet uninstall. Legacy recursive uninstall string migration. Main sets a window icon only. Gradle stageDesktopRuntime:104–151 stages jars/args/bat, no equivalent installer behavior | Missing R8a. P10c mentions jpackage only |
| updater.py:42–101,269–392 | Dev/installed mode, feed + key, optional feed override, immediate/4 h check and 600 s focus throttle, manual check, localized notes, current/latest/error/progress. Shared UpdateUi and UpdateCard only. No desktop service | Partial P10c + R8b |
| updater.py:172–204,254–294,404–525 | Signed raw latest.json + detached signature, version/file/size/hash, pre-install refresh, bounded safe extraction, staged complete version, dependency diff, icon/launcher/uninstaller promotion | Partial P10c + R8b. Python pin installer Dropped-by-design |
| updater.py:526–570, tools/launcher.pyw:62–95, app.py:357–405, player.py:1313–1326 | Atomic previous/pending/tries, distinct launch attempts, rollback, started confirmation/pruning, quit_for_update and explicit restart with prior play intent. W4 DesktopResume:148–178 parks **paused** even for a pending point. Main has no updater/explicit relaunch | Partial P10c + R8b |
| discord_rpc.py:22–99,144–307, discord_app.json | Bundled/override ID, IPC discovery, title, artist, artwork, linked album, Focus badge, listen button, timestamps, coalescing, reconnect and clear. No desktop adapter or settings | Missing R9a, optional Windows feature |
| phoecord.py:36–66,102–166,223–410,476–494,592–849 and bundled plugin resources | Separate third-party presence filter. Hash/receipt ownership, mutex, TOML/CLI reconciliation, recovery, status, retry and uninstall cleanup have no unified counterpart | Missing R9b, optional and higher risk |

The P5–7 review's B2, H1, H8–9, M7–8, M11 and L1–5 remain relevant at this commit. W5 addresses native lifetime and adapter behavior, W6 owns isolation/locking and exports, W8 owns graph startup, resume policy, observation and shutdown. None adds six editable global actions, a Windows installer or release confirmation.

