# Parity recheck draft (coordinators notes, 2026-12-27)

Goal: full parity of the unified KMP/Compose stack with old/xmusic-desktop (Windows; reference) and old/xmusic-mobile (Android host already ported in P0). Plan baseline: docs/unified/brain/2026-12-27-neon-xhigh-unfinished-audit-plan.md (P5-P10) + Astra remediation spec W1-W8 (in progress).

Migrated/planned in P5-P10 + W1-W8 (already known): capability registry, desktop Connect/DPAPI/Downloads/tray/hotkeys(3)/sleep/SMTC/power events, single instance, resume, Ed25519 config, SQLite personalization + prefs/analytics sync + backup, EQ DSP (P8 planned), output device (P6.3 planned), desktop JS solver/Google OIDC/YouTube cookies + yt.sync QR (P9 planned), Focus ORT DirectML (P10a planned), WebRTC offload/Focus host (P10b planned), jpackage/DesktopUpdater/soak (P10c planned).

Coordinator draft findings of old desktop features NOT clearly covered by P5-P10/W1-W8:
1. AAC/MP4 fallback (owner decision): old audio/decoder.py decodes WebM/Opus and MP4/AAC via PyAV; unified xcore has WebM/Opus only. No concrete phase in P5-P10; needs design (Media Foundation in xcore vs other decoder), quality popup/badges (<AAC 128>), downloads format decisions, keeping Opus primary.
2. Discord Rich Presence (old discord_rpc.py, settings discord_enabled/client_id/show_instrumental/only_xmusic/keep_custom_status).
3. PhoeCord (old phoecord.py: plugin install/update with bundled hashes, TOML edit, mutex, rollback, state snapshot, retry_discord_filter UI).
4. integration.py: desktop/start-menu shortcuts, AppUserModelID, app registration, uninstaller + legacy uninstaller migration.
5. Focus/vocal settings parity: quality presets light/balanced/max (overlap 1/2/4 + denoise), low_load (spread background work), device auto/gpu/cpu, premium detection, instant quality switch of current track (old API set_audio_quality -> requality(now=True); new UI says quality applies from next track), media_keys toggle (old settings) alongside 6 configurable hotkeys.
6. Updater detail parity: old updater.py manifest validation/diff pins/rollback/promote uninstaller/confirm_started (P10c covers concept; check fields).
7. QR generation for yt.sync on desktop and google_oauth.json client id config for P9.
8. netspeed.py (network speed indicator in old UI?) and other old UI affordances (e.g. explore/moods are already present via ExploreView; verify).
9. Android side: P0 host + P5 registry + W7 fixes; no new feature parity planned (intentional). Shared UI/ml changes affect both.
10. Old desktop personalization prefs sync/analytics upload parity: P7/W1-W3.

Questions for the architect: verify this list against old/xmusic-desktop and the current unified tree; identify anything else missing (UI surfaces, player behaviors, catalog endpoints, settings, integration, updater, connect protocol features); and produce phases/tasks for uncovered items with priorities, risks and acceptance criteria.
