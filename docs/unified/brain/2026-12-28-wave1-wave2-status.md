# xMusic unified — статус после Wave 1 + Wave 2 (28.12.2026, перед выключением ПК)

## Что влито в `main`

- Базовые этапы: P0–P7, W1–W8 (исправления ревью P5–P7).
- **Wave 1** (перенос остатка паритета, 4 независимых пакета + фиксеры после ревью):
  - W1-A `bd82da4` + фикс `dc76deb`/`ef9be27`: нативный аудио-центр — выбор WASAPI-устройства (P6.3), `output_latency_ms` (GetStreamLatency + период, кеш на потоке-владельце, свой контроль auto-rerouting), silent-callback watchdog (3 reopen + backoff + терминальный PAUSED/DEVICE_ERROR на штатной остановке), FIR EQ 4096 taps (overlap-add FFT 8192, lock-free SPSC, generation-теги, latency-aware кроссфейд live toggle, backpressure), `xc_engine_set_eq_ir`/`list/set_output_device`, `:audio` API (`AudioOutputDevice`, default-методы `AudioEngine`).
  - W1-B `e1b91de` + фикс `fd51937`: `ChoiceOrigin.PC_LOCAL`/`HostDeviceKind`, R2-баги Player (gapless/repeat/shuffle + `Slot.queueIndex` sync, тормоз 3 ошибок без autoplay на паузе и с переоткрываемым `cur`, `setQuality(applyNow)`, `streamWarmer`/`warmTrack`, radioGeneration/контекст/take-fallback, `QueueWindow` ≤200 КБ, `Buffering→stall`), `canGoNext`.
  - W1-C `fddb03a` + фикс `8520418`: `:net` (`accountInfo`, `probePremium` 774/141, `premiumState`, `onUnauthorized` 401, гостевой circuit breaker, ad-wait `offsetStartMilliseconds==0`, LRU-кеш + in-flight dedup, `warm`), `DesktopGoogleAuth` (OIDC PKCE/implicit, plain-text `/done` до complete, cancel/ошибка браузера, stray-state не убивает вход), `DesktopYouTubeAuth` (DPAPI `youtube.v1.dpapi`, rollback к прежней сессии, сериализация/generation, 401 чистит только YouTube), `DesktopYtSyncCrypto`/`DesktopYtSyncHost` (E2EE AES-256-GCM, wipe ключа/URI по TTL/ACK, sender-check, self-transfer запрещён, фикс. коды ошибок), `DesktopJsSolver` (Deno без --allow, id-валидация, BufferedInputStream, close-race закрыт, worker `console.log→stderr`), `InnerTube` session-boundary (W2-B) + warm/inflight/health/cookie locks.
  - W1-D `7560f49` + фикс `c087e77`: SMTC remote-guard, `DesktopMoodScorer` (desktop-скоринг без правки copy-файлов, `local-desktop`, проброс CancellationException), `DesktopHotkeyPolicy` (6 действий + `media_keys`, дедуп по `HotkeySpec`, best-effort регистрация, 150 мс дедуп), `WindowsDwmTheme`, `DesktopLinkPolicy` (allowlist/экранирование), `DesktopShortcuts` (`Ctrl+а` на RU).
- **Wave 2a** W2-A `5ec6f8a` + фикс `0915264`: UI-контракты `DesktopUiBindings`/`DesktopAudioUi`/`DesktopAccountUi`/`DesktopKeysUi`, вкладка Hotkeys, блоки устройств/EQ в Playback, секция аккаунта YouTube/QR/выход, R4a-паритет (лайк в строке, topHit поиска, ПКМ-меню, hover-превью артиста с реальной достижимостью мышью, безопасные ссылки), `canGoNext` public, 80 UI-тестов.
- **Wave 2b** W2-B `870ef57`: проводка в `DesktopGraph`/`Main` — `DesktopAudioSettings` (`audio.device`, `audio.eq_preset`, `audio.eq_custom`, сериализованный контроллер), `DesktopAccountRuntime` (Google OIDC/YouTube/QR/Deno/Premium/401), `DesktopHotkeyController`, `DesktopWindowBindings` (DWM, заголовок, open_link, mood, Home), `HostDeviceKind.PC`, `streamWarmer`, поток качества, capability-статусы (`EQUALIZER`, `YOUTUBE_SIGN_IN`, `GLOBAL_HOTKEYS`, `MEDIA_SESSION`), `InnerTube` session boundary, smoke без сети/auth/Deno.

## Ревью и исправления (Wave 1 + W2-A)

- Astra 6.3 xhigh (частично, лимит) + Neon xhigh (часть 2): `2026-12-27-astra-review-wave1-w2a.md`, `2026-12-27-neon-review-wave1-w2a-part2.md`. Вердикт был REQUEST CHANGES: B1/B2, H1–H13, M1–M11, L1–L6 — **все закрыты** фиксерами (W1-A `26f44f3` + `3d1f8d0`, W1-B `6f10e31`, W1-C `62acade`, W1-D `b311117`, W2-A `b62b758`), влиты в `main`.
- Причина intermittent crash/hang `Engine` create/destroy: устаревший `xcore.cpp` объект в DLL из-за сломанного `/showIncludes` (локальная среда Ninja/MSVC). Фикс: `OBJECT_DEPENDS` на все заголовки в CMake + ABI-guard (`XCORE_ENGINE_ABI_VERSION` + `sizeof(Engine)`) + стресс-тесты (40 C++ циклов, 12 JNI); в `main` сделана чистая пересборка `xcore`.

## Гейт Wave 2 (после всех мерджей, `main` HEAD 63c0111 + docs)

- Полный `--rerun-tasks` прогон: **995 тестов, 0 падений/ошибок/скипов** (`apps/desktop` 238, `ui` 80, `audio` 43 (+4 jniSmoke), `net` 29, `connect` 15, `player` 53, `personalization` 34, `offload` 40, `ml` 76, `base` 15, `audiomood` 2, Android host-тесты модулей, `apps/android` 76; `assembleDebug` OK; 279 задач).
- `xcore_tests.exe` (чистая пересборка): `OK (0 failures)` (27 C++ функций).
- `sync-mobile -Mode Check`: PASS 114/114; `test-sync-mobile`: PASS 162 assertions.
- `stageDesktopRuntime` + `verifyDesktopArgfile` OK; smoke `xmusic.bat --smoke-exit-ms=2500` → exit 0, `audioEngine="Ready"`, disposable smoke-профиль удалён.

## Что дальше (после включения ПК)

1. Запустить воркеров **Wave 3** по готовой спецификации `docs/unified/brain/2026-12-28-astra-port-wave3-spec.md` (10 пакетов `W3-A..W3-J`: 3a нативный AAC/MP4 через Media Foundation + резолвер + metadata repair + Player + UI + downloads; 3b локальные декодеры + сканер папки + Downloads worker + финальный граф). Порядок/allowlist'ы — в §3.1 спеки.
2. Архитектурный план (модульность/опциональные паки/изоляция сбоев): `docs/unified/brain/2026-12-28-astra-modular-architecture-plan.md` (12 shared KMP + 4 platform libs + 2 hosts + 5 optional download families + 2 model slots) — применять инкрементально, начиная с `:contracts`/`FeatureService`/контроля моделей предиктов, не ломая copy-файлы.
3. После Wave 3 — ревью (Astra/Neon), затем Wave 4 (Focus DirectML + WebRTC), Wave 5 (installer + updater), Wave 6 (опционально RPC/видео).
4. Открытые вопросы владельцу (из specs): Deno bundling/on-demand, WebView2 helper для входа без телефона, подпись установщика/миграция legacy 0.3.53, состав Wave 6 (Discord RPC/TrackVideo/PhoeCord out-of-scope?).

## Worktree-ветки

Все воркеры завершены, их ветки влиты в `main` (`wt/w1..w8`, `wt/w1a..w1d`, `wt/w1af`, `wt/w1bf`, `wt/w1cf`, `wt/w1df`, `wt/w2a`, `wt/w2af`, `wt/w2b`). Worktree-каталоги можно удалить (`git worktree remove`) при необходимости.
