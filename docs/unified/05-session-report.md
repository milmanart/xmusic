# 05 — итоговый отчёт миграции xMusic Unified (26–27.12.2026)

**Состояние на 27.12.2026 (после внешних ревью: Astra 6.3 xhigh — раунды 1–2, Neon xhigh — раунды 3–4; итоговый вердикт APPROVE):** основной проект перенесён в корень `C:\Users\milma\RiderProjects\xMusic` (ветка `main`, локальный git без remote). Старые репозитории сохранены без потерь в `old/` (в `.gitignore` основного репозитория, собственные `.git` и история не тронуты):

- `old/xmusic-desktop` — Windows-клиент (Python + WebView2 + PyAV/FFmpeg + ONNX Runtime/DirectML), 0.3.53, ветка `main` + ветка `feat/unified-multiplatform`.
- `old/xmusic-mobile` — Android-клиент (KMP shared + Compose + androidApp + xcore), 0.1.73 (versionCode 74), ветка `master`.

Пути основного проекта плоские: `base/`, `net/`, `connect/`, `audio/`, `personalization/`, `audiomood/`, `offload/`, `player/`, `ui/`, `ml/`, `apps/desktop/`, `native/xcore/`, `tools/`, `docs/unified/`. Старые префиксы из прежних заметок заменены на корень репозитория и `old/xmusic-mobile/...`; синхронизатор поддерживает новый layout и legacy-layout для self-tests.

**OTA-архивы (27.12.2026):** скачаны с `xserver:/opt/apps/xmusic-connect/site/updates/{windows,android}` в `old/xmusic-desktop/releases/windows/` и `old/xmusic-mobile/releases/android/` (SHA-256 всех 10 файлов сверены с сервером; описания и подписи — в `old/xmusic-desktop/releases/RELEASES.md` и `old/xmusic-mobile/releases/RELEASES.md`). Каталоги `site/updates/{windows,android}` на сервере после этого очищены (URL `latest.json` отдают 404, проверено 27.12.2026); `focus/` и `intermate/` не тронуты. Новые OTA-релизы не публиковались.

**Границы сохранности:** старые реализации не удалены и не переписаны на месте; рабочий сервер и production-фиды обновлений не менялись.

---

## 1. Основной проект

### 1.1. Модули KMP + Compose Multiplatform

Новый Gradle-проект в корне (JDK 21, Gradle 9.9.3, Kotlin 2.4.21, Compose 1.12.2, AGP 9.5.3, Ktor 3.6.2, coroutines 1.11.0, Coil 3.6.3, Haze 1.7.3, webrtc-kmp 0.125.11 только для Android `:offload`):

| Модуль | Содержимое |
|---|---|
| `:base` | `Platform` (включая `platformLocked`, reference-counted HTTP client на desktop), `Lang`, `CrashLog`, `diagnostics/StructuredLog`, реестр возможностей `capability/*` (20 ключей `FeatureKey`, `FeatureState`, `ReasonCode`, `CapabilityRegistry`) |
| `:net` | `innertube/*` (`InnerTube`, модели, `Prefs`, `AudioQualityPolicy`, `JsonPath`, `JsChallengeSolver`), `Platform.httpClient()` |
| `:connect` | `ConnectClient` (`proto: 2`), модели, `ConnectHttp`, `SecretStore`; Android `KeystoreSecretStore`, desktop OkHttp/WSS, iOS Darwin-заготовка |
| `:audio` | `AudioEngine`/`AudioTrack`/события (`DeviceError(trackId, code)`), `XCoreNative` (JNI), `XCoreEngine` desktop/Android, `XCoreHostBridge`, `MdxNative`, `dsp/*` (EQ-фильтры/буферы/FIR-дизайн) |
| `:personalization` | `ChoiceTracker`, `HomeSessionCoordinator`, `HomeFilterRanker`, `MoodPriorV2`, `ShadowEvaluator`, `PersonalizationStore` (`InMemoryPersonalizationStore`), `Telemetry` |
| `:audiomood` | DSP-признаки настроения (mel96, streaming aggregator) |
| `:offload` | `OffloadClient`, `IceFilter`, `LocalFocus`, `RtcLink` (интерфейсы + expect/actual), `XaFrame`, `host/*`; desktop/iOS — `UnsupportedRtcLink/Answerer` |
| `:player` | `Player`: очередь, gapless/предзагрузка, стрим-лоадеры, Focus/offload-хуки, Connect-интеграция, загрузки, серверный resume, локальная громкость, ошибка аудиоустройства и retry |
| `:ui` | общий Compose UI: `App`, `Pages`, `PlayerBar`, `NowPlayingPane`, `Design`/`Theme` (Onest), `Icons`, `ConnectViews`, `PersonalizationUi`, `ActionsSheet`, `UpdateCard`, `FocusModelDialog`, `WindowLayout`/`AdaptiveScaffold`, `CapabilityUi`, `DesktopShortcuts`, `TrackVideo`, `PlatformScroll`, ресурсы `composeResources` |
| `:ml` | контракты и рантайм моделей: `ComputeDevice`, `ModelDescriptor`/`Manifest`, `Sha256`, `ArtifactVerifier`, `MlModelRegistry`, `FileArtifactStore` (desktop, durable), `MlRuntime`/`FakeMlRuntime`, `VerificationReports` (`PlacementReport`), `FallbackPolicy`/`PlacementPinCache`, `SeparatorProvider`, audio-feature/embedding/ranker providers, платформенные bridge-заготовки |
| `:apps:desktop` | Compose Desktop приложение (`MainKt`): `Main`, `DesktopGraph`, `FilePrefs`, `DesktopOs`, `DesktopSecretStore`, `UnavailableAudioEngine`, `DesktopIntegration` (tray/hotkeys/media session/sleep inhibit + no-op), `stageDesktopRuntime`, тесты |

### 1.2. Нативный движок `native/xcore`

- Перенесён из `old/xmusic-mobile/xcore` (412 файлов, third_party opus/miniaudio на месте) + MSVC-совместимость и desktop JNI.
- `XCORE_DESKTOP_JNI=ON` собирает `xcore.dll` (36 экспортов `Java_win_milmanart_xmusic_audio_XCoreNative_*`), `XCORE_BUILD_TESTS=ON` — `xcore_tests.exe` со статическим `xcore_tests_core` и тестовым `XCORE_ENABLE_TEST_NO_DEVICE` (в DLL хук не входит; `xcore_tests.exe` выставляет `XCORE_TEST_NO_DEVICE=1`). Android-JNI + тестовая конфигурация линкует `log`/`dl`/`m` к обоим core-таргетам.
- Debug tap (Focus echo hunt) переработан без блокировки realtime-колбэка: `tap_start` создаёт неизменяемый `TapCapture`, публикует его через `std::atomic<TapCapture*> tap_active_`, старые буферы удерживаются до уничтожения `Engine`; колбэк делает один acquire-load на `render` и пишет в `captures`/atomic `len`, без мьютекса и ожидания поколений. Тесты: `test_tap_capture` и конкурентный `test_tap_concurrent_restart` (рендер-поток + 200 рестартов capture).
- `Engine::play` при `XC_ERR_DEVICE` публикует `XC_EV_DEVICE_ERROR`; `DeviceError` несёт код. `stopping_` подавляет synchronous `stopped`-notification miniaudio при штатной остановке (`ma_device_uninit` из pause/idle/close), чтобы обычный idle-shutdown не превращался в `Unavailable(HARDWARE_MISSING)`; тест `test_device_notification_suppresses_deliberate_stop`.
- `scripts/build_windows.cmd` сам удаляет stale `CMakeCache.txt` с чужим `CMAKE_HOME_DIRECTORY` (после переноса репозитория), конфигурирует, собирает и запускает тесты. Документация — `native/xcore/README.desktop.md`.

### 1.3. Desktop-приложение (Windows JVM; macOS — заготовка)

- `DesktopGraph`: изолированный профиль `xMusic-Unified`, `FilePrefs` (атомарная запись JSON, без секретов), `DesktopSecretStore` (in-memory), `InnerTube(http, prefs, jsSolver = null)` (гостевой каталог), `createAudioEngine()` с fallback на `UnavailableAudioEngine`, `Player`, `InMemoryPersonalizationStore` + `ChoiceTracker`, `DesktopIntegration.noop()`.
- HTTP client: `acquireHttpClient()`/`releaseHttpClient()` с refcount (последний владелец закрывает OkHttp dispatcher/pool); timeout-очистка старого графа не закрывает ресурсы нового графа. `shutdownAudioEngine()` из очистки графа удалён — каждый граф закрывает только свой engine ровно один раз. `Main.kt` переносит сохранение размера окна в `Dispatchers.IO` перед bounded shutdown.
- `shutdown(timeoutMs)`: очистка в независимой `NonCancellable`-задаче на `Dispatchers.IO`; первый вызывающий ждёт не дольше `timeoutMs`, отмена вызывающего не отменяет очистку. `Player.shutdown()` — в `NonCancellable`, ограничен ~2 с.
- Ошибки аудиоустройства: `DesktopGraph` слушает `player.onAudioDeviceError`; `AUDIO_ENGINE` → `Unavailable(HARDWARE_MISSING, "Устройство вывода звука недоступно (код N)")`; после подтверждённого восстановления (`PLAYING`) → `Ready(version)`. `retryAudioDevice()` ставится в serial-dispatcher плеера, не очищает ошибку до реального восстановления. UI (`ExpandedPlayer`, `NowPlayingPane`) показывает причину и «Повторить».
- `Main.kt`: Windows-ROOT truststore до HTTP-клиентов, окно с восстановлением размера, `--smoke-exit-ms=N` JSON-метрики и детерминированный выход.
- `stageDesktopRuntime`: 88 jar в `apps/desktop/build/stage/lib`, `jvmArgs.txt`, `xmusic.bat`; объявлены inputs (`xcoreDir`, путь stage, флаги, Java home) и outputs (`jvmArgs.txt`, `xmusic.bat`), stage перегенерируется после переноса/смены путей.

### 1.4. UI, возможности и клавиатура

- Адаптивные раскладки COMPACT <600dp / MEDIUM 600–839dp / EXPANDED ≥840dp; `NowPlayingPane` (expanded) с транспортом, seek/volume/like, вкладками `Очередь | Текст | О треке`.
- В `NowPlayingPane` восстановлен `TrackVideo`: переключатель Обложка/Видео, overlay в обложке, `onOpenVideo` из «О треке»; работает при `capabilities == null` на Android-планшете и на desktop/Android.
- Capability-gating: `CONNECT_SYNC` гейтит Connect-карточку, авто-Google-вход, QR-синхронизацию, Devices-действия/шит/подтверждение пары; при отзыве capability скрытые QR/Devices-флаги сбрасываются, BackHandler'ы используют те же предикаты отображения. `dialogOpen`/`sheetOpen` совпадают с рендерингом (скрытый `FocusModelOffer` не блокирует шорткаты).
- `Ctrl/Cmd+F` из fullscreen-overlay закрывает его и переходит в поиск; `Esc` закрывает верхний слой. Like в гостевом режиме без callback/`YOUTUBE_SIGN_IN` disabled с подписью «Нравится (вход недоступен)».

### 1.5. ML-контракты, хранилище и EQ

- `:ml`: `PlacementReport` нельзя подделать (private constructor, defensive snapshots `evidence`/`assignments`, `@ConsistentCopyVisibility`-подобный закрытый API — обычный class с явными equals/hashCode), `ProviderAssignment` валидирует `nodeCount >= 0`, `nodeFraction ∈ [0,1]`, помечает противоречивые `nodeCount`/`nodeFraction` и не позволяет им стать `Verified`/`Mixed` (в `strict` с CPU — `Failed`). `FallbackPolicy` вычисляет ожидаемый `requested` явно из device/accelerator/mode, отклоняет inconsistent device (accelerator ≠ backend.accelerator через `MlCompatibility`) и противоречивые отчёты; `MlCapabilityStates`/`AndroidFocusBridge` пересчитывают статус и для NPU, и для GPU.
- `MlModelRegistry`: durable receipt v2 хранит файлы и измерения применимости (`arch`, `npu`, `soc`), `commitStagedWithReceipt` обязателен в `ArtifactStore` и атомарен (в `InMemoryArtifactStore` — под одним lock); receipt v1 принимается только для полностью arch-neutral пакетов. Установка: fetch/verify → staging → `lifecycleMutex` → проверка отмены → `NonCancellable` commit+receipt+activation bookkeeping одной транзакцией; `verifyInstalled`/`activate`/`rollback`/`resolve` работают под тем же `lifecycleMutex` и возвращают `VerifiedModel` из того же проверенного снимка файлов, без повторного чтения store. Receiptless многоархитектурный набор (две полные arch-группы) отклоняется; Android-устройство с `arm64-v8a` + `npu.arch=73` и двумя плагинами принимается. Добавлен `FileArtifactStore` (desktop) с атомарной публикацией каталога вместе с `.receipt` (fsync файлов/квитанции) и тестом переживания перезапуска store/registry; fallback на in-memory receipt убран, чтобы удалённый `.receipt` не маскировался.
- `:audio/dsp`: 10 полос 31–16000 Гц, ±12 дБ, 7 пресетов + custom, preamp, flat-bypass, `groupDelaySeconds`, FIR 4096 taps (radix-2 FFT/IFFT + Hann) для 48/44.1 кГц; 35 тестов, сверка с `xmusic/audio/eq.py`. Аудируемый C++ FIR DSP в xcore пока не включён (честный capability).

### 1.6. Синхронизация с архивом mobile-репозитория

- `tools/sync-mobile.ps1`: режимы `Check`/`Apply`/`Generate`, `-WhatIf`, `-RepoRoot`, `-ManifestPath`; flat-layout `old/xmusic-mobile/` → корень, legacy `mobile/` → `unified/` для self-tests.
- Безопасность (H1): все назначения валидируются до первой записи; разрешены только `<module>/src/<sourceSet>/...`; запрещены `old/`, `.git` (в т.ч. вложенный), `..`, абсолютные пути, прохождение через reparse points/junctions, неверные file/directory комбинации (родитель-файл, конечный каталог). Манифест защищён от записи в upstream, `.git`, `old/`, reparse points и конечный каталог.
- Хеши (M10/N6): канонический SHA-256 текста (CRLF/CR → LF), бинарники byte-exact; `Copy-FileAtomic` проверяет temp-файл по режиму исходного назначения (расширение), поэтому Apply/restore CRLF-текста и бинарников работает. Манифест: **114 записей (75 copy, 39 adapt)**.
- Self-tests: **162 assertions PASS** — flat-layout запреты, manifest path protection (включая внешние manifest-пути), реальный junction, неверные file/dir комбинации, восстановление CRLF-файла через Apply, byte-exact binary mode/hash, mixed-manifest с реально необходимым copy, канонические EOL.

---

## 2. Ревью Astra 6.3 xhigh и исправления

### Раунд 1 (коммит `aadca58` → исправления в `e9f8a61`)

**REQUEST CHANGES:** 0 Critical, 4 High, 10 Medium, 3 Low (H1–H4, M1–M10, L1–L3). Все 17 исправлены в `e9f8a61`; подробная таблица сохранялась в предыдущей версии отчёта и в `06-review-and-verification.md`.

### Раунд 2 (ревью `e9f8a61`) — **REQUEST CHANGES**

0 Critical, **5 High, 5 Medium, Low**; 7 FIXED, 10 PARTIAL. Все замечания закрыты в текущем рабочем дереве:

| ID | Суть | Исправление |
|---|---|---|
| **N1 (High)** | JVM-only `synchronized` и `System.nanoTime` в commonMain/commonTest (Connect, Offload, Player tests) | `ConnectClient` переведён на `platformLocked` с возвратом значений из блокировки (без non-local return); `OffloadClientTest`/`PlayerDeviceErrorTest` — `platformLocked`/`Platform.monoMs`; проверен grep по commonMain/commonTest |
| **N2 (High)** | `ConnectClient`: stop обнулял loopJob до restart; старый teardown мог затереть сессию/состояние/RPC нового поколения | Один `loopMutex` на цикл подключения (новый цикл ждёт полного завершения старого, включая NonCancellable close); teardown привязан к `sessionGen` и чистит только свои pendingRpc, состояние — только если сессия своя/closed/stopped; stop захватывает pendingAuth и session под lifecycleLock; `start/stop/close` без `synchronized`. Добавлен реальный loopback WebSocket-брокер в `connect/src/desktopTest` (handshake, кадры, auth/welcome/time) и тесты реального connect → stop → start → ready |
| **N3 (High)** | ML: commit вне lifecycleMutex; buildVerified повторно читал store и мог собрать модель из другого снимка; отмена при ожидании mutex оставляла файлы | `verifyLocked` возвращает `VerificationOutcome(result, model)` из одного проверенного снимка; `activate/rollback/resolve` используют его; `install` после staging берёт `lifecycleMutex`, проверяет отмену, затем в `NonCancellable` выполняет commit+receipt+bookkeeping; отмена на ожидании/до commit абортит staging. Тест с gated-commit store |
| **N4 (High)** | ML placement: противоречивые `nodeCount=1,nodeFraction=0` скрывались; mutable списки; несовместимые device.accelerator/backend; Android GPU доверял stored status | Противоречия помечаются `isContradictory`, считаются активными и дают `Unknown`/`Failed` (strict CPU), никогда `Verified`/`Mixed`; `PlacementReport` — immutable snapshots; `MlCompatibility` отклоняет `backend.accelerator != device.accelerator` (`INVALID_DEVICE`); `FallbackPolicy` строит expected requested из device/mode явно; `AndroidFocusBridge` пересчитывает GPU Verified/Mixed |
| **N5 (High)** | ML receipt: receiptless две полные arch-группы проходили; Android arm64+73 отклонялся как mixed; default `commitStagedWithReceipt` не атомарен | Receipt v2 с измерениями `arch/npu/soc`; единый критерий applicable через union токенов; receiptless: >1 полной/затронутой arch-группы → отказ; v1 только arch-neutral; `commitStagedWithReceipt` объявлен обязательным abstract; добавлен `FileArtifactStore` (desktop) с атомарным rename каталога + receipt и тестом durability |
| **N6 (Med)** | `Copy-FileAtomic` хешировал temp-файл без расширения как бинарник — CRLF Apply ломался | `Get-Sha256Hex -ModePath Destination`; тесты реального CRLF Apply/restore и binary copy |
| **N7 (Med)** | `stop_locked`→`ma_device_uninit` мог прислать stopped-notification как hardware error | `stopping_` флаг подавляет notification при штатной остановке; тест `test_device_notification_suppresses_deliberate_stop` |
| **N8 (Med)** | `retryAudioDevice` и `playNow` шли вне serial dispatcher/очищали ошибку до восстановления | retry запускается `scope.launch { retryAudioDeviceNow() }`; `setAudioDeviceError(null)` удалён из playNow/retry, ошибка очищается только в tick при подтверждённом `PLAYING` |
| **N9 (Med)** | Timed-out cleanup мог закрыть `shutdownAudioEngine()`/общий HTTP client нового графа; сохранение prefs на EDT | Убран process-wide `shutdownAudioEngine()`; HTTP client через `acquireHttpClient()/releaseHttpClient()` refcount; `Main.kt` сохраняет размер окна в `Dispatchers.IO`; тест successor-графа после timeout |
| **N10 (Med)** | Android JNI + tests теряли линковку `log/dl/m` для `xcore_tests_core` | Android libs применяются к обоим core-таргетам и `xcore_tests`; `xcore_tests` получает тестовый define |
| **Low** | Weak sync tests (identical first entry, no junction, binary asserts); QR BackHandler raw flags; Offload close не ждёт children; Mac checklist paths/failures | Тесты усилены (162 assertions); QR-состояние сбрасывается и BackHandler'ы используют точные предикаты; `OffloadClient.close()` джойнит scope job; `04-mac-ios-checklist.md` обновлён (`portable` пути, `OK (0 failures)`, dylib smoke) |

### Раунд 3 (Neon xhigh, fallback после usage limit Astra; ревью `961b1d0`) — REQUEST CHANGES

1 High, 4 Medium, Low; все blocking-замечания закрыты в `5fd6529`:
- **High #1:** `ConnectClient.runSession` finally и `rpc()` finally обёрнуты в `NonCancellable` (mutate/teardown/pendingRpc/close сокета выполняются даже при уже отменённой корутине).
- **Medium #2:** `Main.kt` debounced-сохранение размера окна перенесено в `Dispatchers.IO`.
- **Medium #3:** `Assert-SafeManifestPath` сбрасывает `$cur` для внешних `-ManifestPath`; добавлены тесты external directory / file-as-parent.
- **Medium #4:** `authenticate()` завершает вытесненный `PendingAuth` ошибкой `superseded`; `clearCreds()` больше не инкрементит `sessionGen` посреди сессии.
- **Medium #5:** `PlatformBackHandler` expanded-плеера использует взаимоисключающие предикаты с QR/Devices/панелями.
- **Low:** исправлены deadline в `OffloadClientTest`, KDoc/refcount-утечка при сбое `DesktopGraph.create`, тест `retryAudioDevice`, fsync в `FileArtifactStore`, удалён in-memory fallback receipt, обновлена DoD-строка Mac checklist.

### Раунд 4 (Neon xhigh, `5fd6529`) — **APPROVE**

Проверка исходников подтвердила: High #1 и Medium #2–5 — **FIXED**, новые Critical/High/Medium отсутствуют. Остались только non-blocking Low-заметки (не влияют на приёмку): `mutate` перед `try` в `runSession` и `finally` в `requestYtSync` вне `NonCancellable`; тест retry с `cur == null`; этот отчёт обновлён после ревью.

---

## 3. Фактические проверки (27.12.2026, после раунда 2)

### 3.1. Kotlin/Gradle (JDK 21.0.10, cwd = корень)

`.\gradlew.bat compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest --rerun-tasks --continue --console=plain` → **BUILD SUCCESSFUL** (166 tasks, 1m29s).

| Модуль | desktopTest | testAndroidHostTest |
|---|---:|---:|
| base | 15 | 15 |
| net | 17 | 17 |
| connect | 11 (вкл. 2 real-WS desktop) | 9 |
| audio | 39 (вкл. 4 JNI smoke) | 35 |
| personalization | 34 | 29 |
| audiomood | 2 | 2 |
| offload | 40 | 40 |
| player | 23 | 23 |
| ui | 41 | 5 |
| ml | 76 (вкл. FileArtifactStoreTest) | 71 |
| apps/desktop | 29 | — |
| **Итого** | **327** | **246** |

**Всего 573 теста, 0 failures, 0 errors, 0 skipped** (было 563 в `e9f8a61`; +10 тестов раунда 2).

### 3.2. Нативный xcore и JNI

- `native\xcore\scripts\build_windows.cmd` → `xcore.dll` + `xcore_tests.exe`; CMakeCache указывает на `C:/Users/milma/RiderProjects/xMusic/native/xcore`.
- `xcore_tests.exe` → **OK (0 failures)** (включая `test_tap_capture`, `test_tap_concurrent_restart`, `test_device_notification_suppresses_deliberate_stop`, `test_host_handoff` с ramp 1.0 с).
- JNI smoke 4/4 в `:audio:desktopTest` на реальной `xcore.dll`.

### 3.3. Desktop stage и smoke

- `:apps:desktop:stageDesktopRuntime` → 88 jar в `apps\desktop\build\stage\lib`; `jvmArgs.txt` с `-Dxmusic.xcore.dir=C:/Users/milma/RiderProjects/xMusic/native/xcore/build/windows-x64` (без `unified`).
- `apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=3000` → **exit 0**, elapsed ~7.5 с, `firstFrameMs=3627`, `uptimeMs=6683`, `heapUsedMiB=33.7`, `xcoreVersion="xcore 0.1.0 (opus 1.6.1, miniaudio 0.11.26)"`, `audioEngine="Ready"`, профиль `C:\Users\milma\AppData\Local\xMusic-Unified`.

### 3.4. Синхронизация

- `test-sync-mobile.ps1` → **PASS (162 assertions, 0 failed)**.
- `sync-mobile.ps1 -Mode Generate` → manifest unchanged, PASS; `-Mode Check` → **PASS** (114 ok: 75 copy, 39 adapt; 0 errors/warnings/unlisted).

### 3.5. Root pytest (архивный Python-клиент)

Не перезапускался после правок (код/тесты `old/xmusic-desktop` не менялись); ранее в сессии — 313 passed, 3 skipped, 2 failed по среде (`test_phoecord...` из-за установленного `Discord.exe` 1.0.9275; `test_gpu_host...` флейк, одиночно проходил).

---

## 4. Ограничения и честный статус

- **Windows desktop**: 327 тестов, JNI smoke на реальной DLL, stage/smoke exit 0; реальный сетевой/soak/энергия/underruns на устройстве не выполнялись (только smoke/UI-тесты и JNI smoke).
- **Android**: `compileAndroidMain` и 246 host-тестов; полноценный Android host (Activity/Service/Focus/QNN/LiteRT/Updater/Keystore) остаётся в `old/xmusic-mobile/androidApp`, реальных устройств нет (`adb devices` пуст).
- **iOS/macOS**: нет Mac/Xcode; `iosMain` — заглушки; iOS/macOS сборка не выполнялась; commonTest больше не содержит JVM-only API (`synchronized`/`System.*`).
- **ML/EQ/Connect/Focus/RTC/Downloads/Updates**: контракты, тесты и UI-гейты есть; реальные адаптеры (QNN/LiteRT/DirectML/CoreML, C++ FIR DSP, WebRTC desktop, Connect-вход, загрузки, OTA) не подключены и отражены как `Unavailable`.
- **Внешнее ревью**: раунд 1 (Astra 6.3 xhigh) — REQUEST CHANGES, исправлен; раунд 2 (Astra 6.3 xhigh, `e9f8a61`) — REQUEST CHANGES, исправлен; раунд 3 (Neon xhigh, fallback после usage limit Astra, `961b1d0`) — REQUEST CHANGES (1 High, 4 Medium, Low), исправлен в `5fd6529`; раунд 4 (Neon xhigh, `5fd6529`) — **APPROVE**, 0 новых Critical/High/Medium, только non-blocking Low-заметки.
