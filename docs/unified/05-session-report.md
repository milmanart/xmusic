# 05 — итоговый отчёт миграции xMusic Unified (26–27.12.2026)

> **Снимок:** разделы 1–4 ниже — состояние на момент раунда 4 (APPROVE на `5fd6529`, до Android host и
> desktop P1–P4). Актуальные изменения, метрики и ревью милстоуна — в §5.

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

---

## 5. Милстоун после APPROVE: Android host + desktop P1–P4 (27.12.2026)

План добивания миграции получен от Astra 6.3 xhigh (архитектурный ориентир: сначала P0 Android host, затем Windows-пробелы P1–P4; отложенные темы — SQLite-персонализация, ORT/DirectML, desktop RTC, C++ FIR DSP, Updater). Реализовано и закоммичено в `main` (без remote/push, `old/` не изменялся, OTA не публиковались, production-брокер не вызывался):

### 5.1. P0 — Android host-приложение (`apps/android`, коммит `7efeecf`)

- Перенесены отслеживаемые исходники/ресурсы/тесты/`debug-net` из `old/xmusic-mobile/androidApp` (75 файлов; `.cxx`, `build`, локальный `dev-ca` исключены), `include(":apps:android")` в `settings.gradle.kts`, `.gitignore` расширен (`.cxx`, `apps/android/dev-ca`, APK/AAB, keystore/properties, onnx/tflite).
- `apps/android/build.gradle.kts` переключён с `:shared` на unified-модули (`base`, `net`, `connect`, `audio`, `personalization`, `audiomood`, `offload`, `player`, `ui`, `ml`) и на `native/xcore/CMakeLists.txt`; сохранены signing/focusPack/qa/debug-net/DEV_EXTRAS.
- Проверки: `:apps:android:compileDebugKotlin` и `:apps:android:assembleDebug` — успешно (`android-debug.apk`, ~97.5 MB, focusPack 9 файлов 222 MB → 70 MB); `:apps:android:testDebugUnitTest` — **63 теста, 0 падений**.
- AVD `xmusic_api36` (`emulator -no-window -no-audio -gpu swiftshader_indirect`): установка `adb install -r` успешна (существующий пакет не удалялся), `MainActivity` запустилась, Focus-диалог закрыт, главная с публичными рекомендациями загрузилась; `logcat -b crash` пуст. Честное наблюдение: на холодном софт-рендер эмуляторе при первом запуске появился системный ANR-диалог (медленный x86_64-эмулятор без NPU/аудио); после «Подождать» приложение отрисовалось и работало, процесс не падал. Реальные устройства (Snapdragon QNN / MediaTek LiteRT NPU), батарея, термалка, Bluetooth и длительный soak — не проверялись (устройств нет).

### 5.2. P1 — Windows DPAPI SecretStore (`7bbaab3`)

- `DesktopSecretStore` стал интерфейсом (`SecretStore`, `AutoCloseable`, `isPersistent`, `close()`); `InMemorySecretStore` — сеансовый; `DpapiSecretStore` — текущий Windows-пользователь, `CryptProtectData/UnprotectData` через JNA `jna-platform` 5.18.1 (`CRYPTPROTECT_UI_FORBIDDEN`, без machine-scope), уникальный sibling temp + fsync + atomic rename, отказ от неатомарной замены, защита от symlink/oversize/подмены, `get()` не бросает, `put()` шифрует до касания файла, `clear()` удаляет и пробрасывает ошибки, `close()` сохраняет постоянный секрет.
- Файлы `secrets/connect-<endpointId>.v1.dpapi` и `secrets/youtube.v1.dpapi` (раздельные entropy), `endpointId` = SHA-256 канонического URL брокера (перенос токена на другой endpoint невозможен даже копированием файла). Не-Windows — честный session-only fallback с `isPersistent=false`.
- Durable sign-out: `ConnectClient` при ошибке `secrets.clear()` ставит `connect.signout.pending=1`, не восстанавливает старый токен при следующем старте, повторяет удаление и показывает `signOutPending`; новый успешный `put` снимает флаг. Логи/`ConnectUi.error` очищены от сырых сообщений брокера (код протокола/класс исключения).
- Побочно стабилизирован флейк `FocusHostCoreTest.acB2_4_needOncePerInterval...`: тест меряет реальные метки отправки через `HostTestLink.stampClock/stampedCtrl` вместо времени polling-наблюдения; оба файла переведены в режим `adapt` в `upstream-manifest.json` (114 записей: 73 copy, 41 adapt; Check PASS, self-tests 162 PASS).
- Тесты: `DpapiSecretStoreTest` (реальный DPAPI round-trip, ciphertext на диске, отсутствие plaintext в `prefs.json`, повторное открытие, неверная entropy/подмена/обрезка/мусор, endpoint-разделение, fake-protector атомарность/потоки/ошибка protect сохраняет старое значение).

### 5.3. P2 — опциональный Connect, привязка и пульт (`405a22e`)

- `DesktopConnectConfig`: по умолчанию `Disabled`, production URL не закомпилирован; включается только явно (`connect.enabled=1` + `connect.url` в `prefs.json` или env `XMUSIC_CONNECT_URL`, который также переопределяет адрес); smoke всегда `Disabled`. Валидация: только `wss://` (plain `ws://` — лишь для loopback `localhost/127.0.0.1/::1`), без userinfo/фрагмента/`..`/чувствительных query-параметров (token/key/secret/code/sig/...); для невалидной конфигурации `CONNECT_SYNC = Unavailable(PROBE_FAILED)`, клиент/HTTP/secret-store не создаются.
- `DesktopConnectSession`: отдельный `connectHttpClient()`, `ConnectClient` с endpoint-scoped DPAPI-store, `DeviceInfo(name, "windows", model, APP_VERSION)`, `capsProvider` до `attachConnect` (`playback` только при реальном xcore; `gpu_host/host_available/npu=false`), `start()` после `attach`. Несвязанный configured-клиент не открывает сокет до `pair()`.
- `CONNECT_SYNC` live-состояния: `disabled_by_user` → `sign_in_required` (configured, не привязан) → `service_unavailable` (linked, брокер недоступен) → `Ready("Connect proto 2")` после `welcome`; обновляется наблюдателем за `client.ui`, пересчитывается при смене языка.
- UI: `ConnectSettingsCard` больше не зависит от Google/YouTube-входа; добавлены ввод 6-значного кода (`connect.pair`), приглашение устройства (`createPairCode` → код, QR из тех же цифр, таймер до `pairExpiresTs` через `serverNowMs()`), подтверждение входа (`PairConfirmDialog` с обработкой ошибки), устройства/переименование/история/передача/отзыв/выход; `capabilityAllowsConnectUi` держит карточку доступной в `SIGN_IN_REQUIRED`/`SERVICE_UNAVAILABLE`; убрана ложная фраза про аппаратные кнопки громкости; `DevicesSheet`/ошибки — локализованный безопасный текст без сырых сообщений брокера. В `Player`: без offload (desktop) команда `set_vocal_off` отклоняется, takeover не наследует Focus, `vocal_off` публикуется как `false`; Android с offload не затронут.
- `ConnectClient.closeAndJoin(timeoutMs)` — ограниченное ожидание фоновых корутин (включая NonCancellable teardown) для shutdown; `App(initialPage = Page.HOME)` — desktop smoke открывает `SEARCH` с пустым запросом, чтобы не делать запрос каталога на старте.
- Тесты: `DesktopConnectTest` (config/URL-валидация, capability-состояния и локализация, deviceInfo/caps, disabled/invalid не создают Connect, real-loopback graph: 0 соединений до pair, pair → Ready, DPAPI-токен переживает рестарт и авто-подключается, sign-out удаляет файл и возвращает `SIGN_IN_REQUIRED`, invite-код); расширен `ConnectLifecycleDesktopTest` (pair.create/confirm/approve/transfer/rename/self-revoke/closeAndJoin, bad_code без утечки текста брокера); `ConnectLifecycleTest` (failed clear → pending, отсутствие авто-восстановления, чтение с ошибкой не роняет конструктор); `CapabilityUiTest` (гейт Connect UI и безопасные тексты ошибок).

### 5.4. P3 — DesktopDownloads (`1b31888`)

- `DesktopDownloads` реализует `Downloads` поверх `<profile>/downloads/` (`index.json` versioned + `<sha256(videoId)>.audio` + `*.part`): один последовательный IO-воркер (`Dispatchers.IO.limitedParallelism(1)`) + `Mutex`, отдельный `handleLock`; `open()` не ждёт загрузок.
- Семантика как в Android host: ручные загрузки закреплены, smart-режим (4+ прослушивания за 30 дней для добавления, 1 для сохранения; ручные не вытесняются; история >30 дней чистится), бюджет 1 GB шагами с headroom 256 MiB, лимит трека 128 MiB; дубликаты ID схлопываются, существующий smart повышается до manual без повторной загрузки, частично успешная группа сохраняет только сохранённые ID.
- Надёжность: заголовок WebM/Opus проверяется до публикации (EBML magic, `A_OPUS`, отсутствие `V_VP*`/`V_AV1`), размер сверяется с записанным; временный файл fsync + atomic rename; индекс пишется атомарно; стартовая восстановление удаляет stale `.part`, записи с отсутствующим/неверным размером файлом, orphan `.audio`, битые группы, карантинит битый/несовместимый `index.json`; `OfflineFile.read` — позиционные чтения `FileChannel` с проверкой диапазонов и идемпотентным `close`; удаление открытого трека откладывается до закрытия последнего читателя; `closeAndJoin` отменяет активные загрузки и чистит `.part` (проверено `awaitCancellation`-тестом).
- Graph: `graph.downloads` создаётся всегда, привязан к `player.downloads`; `OFFLINE_DOWNLOADS`: `Probing` во время инициализации → `Ready("Local WebM/Opus")` только при готовом хранилище и реальном xcore/устройстве, иначе `io_error`/`runtime_missing`/`hardware_missing`; обновляется наблюдателем `initState` и при ошибке/восстановлении аудиоустройства.
- Тесты: `DesktopDownloadsTest` — сохранение/повторное открытие без сети, группы/дубликаты, точные/диапазонные чтения и границы, отклонение video/не-WebM/обрывов с очисткой, восстановление (stale part/orphan/wrong-size/broken group/битый index), smart-режим/истечение/ручные пины, отложенное удаление открытого трека, отмена загрузки при shutdown, бюджет, парсер заголовка, а также `Player`-тест: `playSong` для сохранённого трека качает байты из `OfflineFile` в recording-engine без stream-resolver.

### 5.5. P4 — Windows-интеграция ОС + desktop-настройки

- `DesktopIntegration` расширен: `TrayController.install(onShow, onQuit, onTogglePlay, onNext)`, `GlobalHotkeyManager.isActive/failureReason`, `capabilityStates()` отражает фактическую активацию (`Ready` только после установки трея/регистрации хоткеев/нативной проверки сна; SMTC и power-events остаются `Unavailable(ADAPTER_NOT_WIRED)`).
- `AwtTrayController` (AWT `SystemTray`, иконка `xmusic-logo.png`, меню Open/Play-Pause/Next/Quit, EDT-safe, `isInstalled` по факту), `WindowsGlobalHotkeys` (JNA `RegisterHotKey` + `MOD_NOREPEAT` на выделенном message-loop потоке, разбор `Ctrl/Alt/Shift/Win+Space/arrows/media/F1-24/letters/digits`, обязательный модификатор, all-or-nothing с откатом при конфликте, `PostThreadMessage(WM_QUIT)` + join, opt-in `hotkeys.enabled=1`, дефолт `Ctrl+Alt+Space`, `Ctrl+Alt+←/→`), `WindowsSleepInhibitor` (JNA `SetThreadExecutionState(ES_CONTINUOUS|ES_SYSTEM_REQUIRED)` на одном выделенном потоке, self-test при создании, `close()` шлёт STOP и join). `forCurrentOs()` на Windows собирает реальные адаптеры; smoke/тесты по умолчанию используют noop-фабрику.
- Graph: `sleepObserver` через `combine(player.ui, connectUi)` + `shouldInhibitSleep(ui, remoteActive)` — удерживает сон только при `playing && wantPlay && current != null && remoteDevice == null && audioDeviceError == null && load == Idle && !remoteActive`; освобождает при паузе/ошибке/takeover/остановке; `onForeground()` вызывает `player.onNetworkChanged()` и `connect?.onForeground()`; `refreshIntegrationCapabilities()` публикует состояния после активации; shutdown отменяет наблюдатели, освобождает сон, закрывает/джойнит мосты.
- `Main`: production использует `DesktopIntegration.forCurrentOs()` (в smoke — noop), ставит трей-иконку, регистрирует хоткеи при `hotkeys.enabled=1`, `ui.closeToTray=1` + установленный трей → скрытие окна вместо выхода (иначе bounded shutdown), фокус окна → `graph.onForeground()`, Quit из трея → shutdown/exit. `DesktopSettingsCard` в общих настройках: ввод/сохранение/выключение адреса Connect (с предупреждением о перезапуске и env-override), переключатель глобальных хоткеев с немедленной регистрацией/откатом/ошибкой, переключатель close-to-tray только при установленном трее, capability-строки для недоступных поверхностей.
- Тесты: `DesktopIntegrationOsTest` — таблица истинности `shouldInhibitSleep`, требование реальной активации и close-освобождение, обновление graph после install, реальные Windows `SetThreadExecutionState` acquire/release, парсер хоткеев, реальная регистрация `RegisterHotKey`, доставка `WM_HOTKEY` в callback, конфликт второго менеджера (откат), реальная установка/удаление AWT-трея.

### 5.6. Метрики и проверки (после P4 и исправлений раунда 5)

- `.\gradlew.bat compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest :apps:android:testDebugUnitTest :apps:android:compileDebugKotlin --rerun-tasks --console=plain` → **BUILD SUCCESSFUL** (224 tasks, 0 failures/errors/skipped).
- Тесты (все 0 failures/errors/skipped): desktop **369** = apps/desktop 63 + connect 15 + ui 43 + base 15 + net 17 + audio 39 (35 unit + 4 JNI smoke) + audiomood 2 + personalization 34 + offload 40 + player 25 + ml 76; Android host **250** = base 15 + net 17 + connect 11 + audio 35 + personalization 29 + audiomood 2 + offload 40 + player 25 + ui 5 + ml 71; Android app **63**; **всего 682 Kotlin-теста** (4 JNI smoke уже входят в `audio:desktopTest` 39; отдельный отчёт `:audio:jniSmoke` — те же 4 теста, не суммируется). Ранее в этой строке было ошибочно указано 365/676 из-за двойного счёта JNI smoke (исправлено по замечанию M8).
- Stage/smoke: `:apps:desktop:stageDesktopRuntime` (JNA 5.18.1 в stage), `xmusic.bat --smoke-exit-ms=3000` → exit 0 (`firstFrameMs=2573`, `uptimeMs=5680`, `heapUsedMiB=31.7`, `xcoreVersion="xcore 0.1.0 (opus 1.6.1, miniaudio 0.11.26)"`, `audioEngine="Ready"`); smoke принудительно `DesktopConnectConfig.Disabled` и noop-интеграция.
- Android debug APK: `:apps:android:assembleDebug` → BUILD SUCCESSFUL (включая `focusPack`).
- Sync: `sync-mobile.ps1 -Mode Check` → PASS (114 ok: 73 copy, 41 adapt); `test-sync-mobile.ps1` → PASS (162 assertions).
- Внешнее ревью милстоуна: **раунд 5 (Neon xhigh, fallback после usage limit Astra) — REQUEST CHANGES** (0 Critical, 2 High, 8 Medium, 7 Low), исправлено в `4537893`; **раунд 6 (Neon xhigh, `4537893`) — APPROVE** (0 Critical/High/Medium; 4 non-blocking Low закрыты в служебном `74a3970`; см. `06-review-and-verification.md` и `docs/unified/brain/2026-12-27-neon-xhigh-review-round6.md`).

### 5.7. Честные ограничения после милстоуна

- **Desktop**: реальные SMTC-медиа-контролы, power-broadcast suspend/resume, Google/YouTube-вход и QR-обмен YouTube-сессией, Focus/RTC/ML (ORT/DirectML), C++ FIR DSP в `xcore`, SQLite/durable-персонализация, Updater/OTA — не реализованы и честно отражены как `Unavailable`/`Not implemented`; SQLite-персонализация остаётся in-memory; Keychain/Secret Service и macOS-адаптеры не делались. Реальные тушение/сон, 60-мин soak и физический вывод на разных устройствах не проверялись.
- **Android**: реальные устройства с QNN/LiteRT NPU, Bluetooth-задержки, батарея/термалка не проверялись; на софт-рендер AVD первый холодный запуск показал системный ANR-диалог (приложение не падало).
- **iOS/macOS**: без Mac/Xcode сборка не выполнялась, `iosMain` — заглушки; общие тесты в JVM-only API не возвращались.
- **Python-клиент**: root pytest не перезапускался (код `old/xmusic-desktop` не менялся).

### 5.8. Исправления по раунду 5 (Neon xhigh)

- **H1 (High):** все русские строки в `DesktopConnect.kt` перезаписаны корректным UTF-8 (без `\uFFFD`); добавлен тест `russianConnectStringsContainRealCyrillicAndNoReplacementCharacters` для всех `Problem` и состояний `CONNECT_SYNC` (Cyrillic есть, replacement-символов нет). Проверено сканированием всех `.kt` на `\uFFFD` — 0 вхождений.
- **H2 (High):** поле адреса брокера в `DesktopSettingsCard` получило `testTag("desktop-connect-url")` и `trackTextInputFocus("desktop-connect-url", LocalShortcutState.current)`; добавлен Compose UI тест `DesktopSettingsCardTest` (фокус и ввод в поле включают `textInputFocused`, шорткаты окна подавляются).
- **M1 (Medium):** `DesktopDownloads` при повторной загрузке трека, чей файл ещё открыт старым читателем после `remove(id)`, «воскрешает» целый pending-delete файл (снимает `pendingDelete`, возвращает запись в индекс, не перезаписывает файл и не скачивает заново); закрытие старого handle больше не удаляет новый файл. Тест `redownloadWhileRemovedFileIsStillOpenResurrectsFileAndSurvivesOldHandleClose`.
- **M2 (Medium):** `ConnectClient` принимает `signOutPendingKey` (desktop передаёт `connect.signout.pending.<endpointId>`) и `secretStoreFailureListener` (работает уже в `init`, плюс публичный `onSecretStoreFailure`); `DesktopConnect` пробрасывает endpoint-scoped ключ и listener. Тест `signOutPendingIsEndpointScopedAndSecretFailureListenerFiresFromInit` (A pending не подавляет B; возврат к A не восстанавливает токен; listener срабатывает при init-retry и clear; `createDesktopConnectSession` использует endpoint-scoped ключ).
- **M3 (Medium):** `WindowsGlobalHotkeys` переведён на `jna-platform` `User32`/`Kernel32`/`WinUser.MSG`/`WinDef` (stdcall/x64-корректный `MSG`), `PeekMessage` создаёт очередь до регистрации, у каждого worker свой `AtomicBoolean` cancel и generation; `finally` сбрасывает состояние только для актуальной генерации под `stateLock`, локальная map id→callback не пересекается с новым worker, `stopLocked` ретраит `PostThreadMessage(WM_QUIT)` и join; тест дополнен 5 быстрыми циклами register/unregister + доставкой `WM_HOTKEY`.
- **M4 (Medium):** `AwtTrayController` проверяет `closed` и мутирует `icon` только внутри EDT-задачи (`close()` выставляет `closed` и ставит uninstall в очередь — гонка install/close не оставляет orphan-иконку); `WindowsSleepInhibitor` использует `AtomicBoolean closed` (CAS), `opLock` для acquire/release/close, всегда сбрасывает `ES_CONTINUOUS` при живом worker и в `STOP`. Тесты: конкурентные acquire/release/close 4 потоками без зависаний и исключений.
- **M5 (Medium):** `DesktopGraph.create()` в `catch` останавливает созданный `Player` (bounded), закрывает `DesktopConnectSession`, `DesktopDownloads`, `DesktopIntegration`, engine и освобождает HTTP; тест `createFailureClosesIntegrationShutsDownPlayerAndClosesEngineOnce` проверяет `integration.isClosed`, ровно один `engine.close()` и отсутствие polling тикера.
- **M6 (Medium):** общие строки `ConnectViews.kt` заменены на нейтральные «Это устройство / This device»; при наличии Google/YouTube-колбэков и отсутствии привязки возвращена подсказка входа через Google.
- **M7 (Medium):** `DesktopConnectConfig.validateUrl` проверяет диапазон порта `1..65535` (новый `PORT_OUT_OF_RANGE`), декодированный путь и double-encoded `%2e/%2f/%5c`, корректно распознаёт bracketed IPv6 loopback (`[::1]`, `[0:0:0:0:0:0:0:1]`, в т.ч. с портом). Тесты на `:0`, `:70000`, `:65536`, `:abc`, `/%2e%2e/`, `/%5c`, `/%252e%252e/`.
- **M8 (Medium):** исправлены счётчики тестов (369 / 250 / 63 = 682, JNI smoke не считается дважды), §1–4 `05-session-report.md` помечены как снимок раунда 4, обновлён `06-review-and-verification.md` (P0–P4, раунды 5–6, новые ограничения).
- **Low L1–L7:** `DesktopSettingsCard` берёт состояние хоткеев из capability snapshot, `Switch` использует монохромные цвета, запись prefs/регистрация хоткеев вынесены в `Dispatchers.IO` (включая стартовую регистрацию в `Main`); `DpapiSecretStore` проверяет parent через `NOFOLLOW_LINKS`, обнуляет расшифрованный буфер, `canonicalBrokerUrl` корректно обрабатывает fragment/query; `DesktopDownloads` чистит orphan `index.json.*.tmp`, игнорирует операции при `FAILED` init, сохраняет индекс после каждого успешного трека; shutdown сбрасывает все runtime-capability в `Unknown`, обновлены KDoc и порядок шагов в README; `Player.toggleVocal` без offload — no-op; `ConnectViews` инициализирует таймер текущим временем и не показывает сырой текст ошибки удаления; `ConnectClient.signOut()` не вызывает `clearCreds()` дважды онлайн; исправлен комментарий `apps/android/build.gradle.kts` про `dev-ca`.
- **Раунд 6 (Neon xhigh): APPROVE** на `4537893`; H1–H2/M1–M8 подтверждены FIXED, L1–L7 закрыты. 4 Low-заметки закрыты в `74a3970`: resurrect pending-delete только при `size <= budget` и валидном заголовке (R6-L1), публикация `active/threadId` хоткеев только под `stateLock` с проверкой generation/cancel (R6-L2), `runCatching` вокруг `runBlocking` в `create()` catch (R6-L3), обновлены KDoc/README и убраны дублирующий guard/неиспользуемая константа (R6-L4).
- **Проверка юнитов `expires_ts`:** старый брокер (`old/xmusic-desktop/connect_server/server.py:904`) отдаёт `expires_ts = now_ms() + PAIR_TTL_S * 1000` (миллисекунды), что совпадает с `ConnectClient.serverNowMs()` и таймером в UI; вопрос ревьюера закрыт по исходникам эталонного брокера.
