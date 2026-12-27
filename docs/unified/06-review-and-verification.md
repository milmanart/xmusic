# 06 — отчёт о ревью и проверках (27.12.2026)

> **Снимок:** разделы 1–5 — история первых четырёх раундов (срез `5fd6529`). Актуальные проверки, ревью
> милстоуна P0–P4 и текущие ограничения — в §6.

## 1. Внешнее ревью

| Раунд | Ревьюер | Вердикт | Детали |
|---|---|---|---|
| 1 | **Astra 6.3 xhigh** (OpenAI-субагент, `openai/gpt-6.3-astra#xhigh`) | **REQUEST CHANGES** | 0 Critical, 4 High (H1–H4), 10 Medium (M1–M10), 3 Low (L1–L3); подтверждены перенос 642 файлов, 543 теста, OTA-архив и подписи; исправлено в `e9f8a61` |
| 2 | **Astra 6.3 xhigh** (ревью `e9f8a61`) | **REQUEST CHANGES** | 0 Critical, 5 High (N1–N5), 5 Medium (N6–N10), Low; 7 FIXED, 10 PARTIAL; исправлено в `961b1d0` |
| 3 | **Neon xhigh** (Antigravity, fallback: OpenAI usage limit у Astra) — ревью `961b1d0` | **REQUEST CHANGES** | 1 High (Connect `runSession`/`rpc` finally вне `NonCancellable`), 4 Medium (EDT-запись resize-prefs; внешний manifest `$cur`; displaced pendingAuth + `clearCreds` sessionGen++; BackHandler expanded поверх QR), Low-заметки; исправлено в `5fd6529` |
| 4 | **Neon xhigh** (Antigravity) — ревью `5fd6529` | **APPROVE** | High #1 и Medium #2–5 подтверждены FIXED; **0 новых Critical/High/Medium**; только non-blocking Low-заметки |
| 5 | **Neon xhigh** (Antigravity, fallback: OpenAI usage limit у Astra) — ревью `7efeecf..8428382` (Android host + desktop P1–P4 + settings/docs) | **REQUEST CHANGES** | 0 Critical, **2 High** (H1: битые русские строки `\uFFFD` в `DesktopConnect.kt`; H2: поле адреса брокера в `DesktopSettingsCard` без `trackTextInputFocus` — шорткаты перехватывают ввод), **8 Medium** (M1: гонка deferred-delete + повторная загрузка; M2: глобальный `connect.signout.pending` и мёртвый listener в `init`; M3: гонки/утечка/JNA ABI в `WindowsGlobalHotkeys`; M4: гонки `AwtTrayController`/`WindowsSleepInhibitor`; M5: утечка `Player`/`DesktopIntegration` при ошибке `DesktopGraph.create`; M6: формулировка «этот компьютер» на Android; M7: порт/encoded-path/IPv6-loopback в `validateUrl`; M8: двойной счёт JNI smoke и устаревший `06`), Low L1–L7; исправлено в коммите после `8428382` |
| 6 | **Neon xhigh** (Antigravity) — проверка исправлений раунда 5 (`4537893`) | **APPROVE** | H1–H2 и M1–M8 подтверждены FIXED, L1–L7 закрыты; **0 Critical/High/Medium**, 4 non-blocking Low-заметки (R6-L1…R6-L4), закрыты служебным коммитом `74a3970` |

Рабочий канал ревью — OpenAI-субагент Astra 6.3 xhigh (Opus недоступен по квоте; Neon xhigh/Antigravity упирался в квоту; Codex-flow не видел локальных файлов без явных прав).

## 2. Исправления

### Раунд 1 (17 замечаний)

Закрыты в `e9f8a61`; краткий перечень:
- **H1/M10:** allowlist target-путей, защита `old/`/`.git`/traversal/junction, валидация всех назначений до записи; канонический текстовый SHA-256 (LF), бинарники byte-exact; 114 записей (75 copy, 39 adapt).
- **H2/M6:** tap-захват переработан; `Engine::play` публикует `XC_EV_DEVICE_ERROR`; `Player`/`DesktopGraph`/UI показывают причину и меняют `AUDIO_ENGINE`; кнопка «Повторить».
- **H3/H4/M5:** закрытый `PlacementReport`, валидация `ProviderAssignment`, сверка placement с кандидатом; durable receipt, проверка arch-покрытия, `lifecycleMutex`/CAS, отсутствие ложного `FellBack`.
- **M1/M2/M3/M4:** Connect auth/close/stop; Offload close на dispatcher; shutdown с NonCancellable/bounded; Android factory.
- **M7/M8:** видео в `NowPlayingPane`; `CONNECT_SYNC` гейтит авто-Google/Connect/Devices/QR; согласованные предикаты `dialogOpen`/`sheetOpen`.
- **M9/M10/L1/L2/L3:** stage inputs/outputs и чистый stage, stale CMakeCache, порядок сборки в README; Ctrl+F закрывает overlay; Like без ложного sign-in; документация и заголовок sync обновлены.

### Раунд 2 (N1–N10 + Low)

Закрыты в текущем рабочем дереве (коммит после проверок):

- **N1 (High, Kotlin/Native portability):** убраны `synchronized`/`System.nanoTime` из commonMain/commonTest. `ConnectClient` использует `platformLocked` с возвратом значений (без non-local return), тесты Offload/Player — `platformLocked`/`Platform.monoMs`. Grep по commonMain/commonTest не находит JVM-only API.
- **N2 (High, Connect lifecycle):** один `loopMutex` на цикл подключения: новый цикл не стартует сессию, пока предыдущий не завершил NonCancellable-закрытие и teardown. `teardown(sessionGen)` очищает только RPC своего поколения; состояние сбрасывается только если сессия принадлежит этому циклу/закрытию/остановке; `stop()` захватывает pendingAuth и session под `lifecycleLock`. Добавлен реальный loopback WebSocket-брокер (`connect/src/desktopTest/.../ConnectLifecycleDesktopTest.kt`) и тесты connect → stop → start → ready, а также pair() по реальному WebSocket. Common-тест pending auth использует `HttpClient { install(WebSockets) }` и проверяет, что pair() действительно ждёт до close.
- **N3 (High, ML snapshot/transaction):** `verifyLocked` возвращает `VerificationOutcome(result, model)` — модель строится из того же проверенного снимка файлов, store повторно не читается. `activate/rollback/resolve` работают под `lifecycleMutex`; `install` после staging берёт `lifecycleMutex`, проверяет отмену, затем в `NonCancellable` выполняет atomic commit+receipt+bookkeeping. Отмена на ожидании mutex/до commit абортит staging (gated-commit тест).
- **N4 (High, placement evidence):** `ProviderAssignment` помечает противоречивые `nodeCount`/`nodeFraction`, считает их активными; `PlacementReport` — immutable snapshots (обычный class, defensive copy evidence/assignments), противоречия не дают `Verified`/`Mixed` (strict CPU → `Failed`). `MlCompatibility` отклоняет inconsistent `backend.accelerator != device.accelerator` (`INVALID_DEVICE`); `FallbackPolicy` строит expected requested из device/accelerator/mode; `AndroidFocusBridge` пересчитывает GPU Verified/Mixed.
- **N5 (High, receipt semantics):** receipt v2 (`arch=`, `npu=`, `soc=`, `file=`) фиксирует измерения применимости; один критерий applicable для install/verify; Android `arm64-v8a` + `73` принимается. Receiptless с двумя arch-группами/неполной группой отклоняется; legacy v1 принимается только для arch-neutral. `commitStagedWithReceipt` обязателен (abstract) и атомарен в `InMemoryArtifactStore`; добавлен `FileArtifactStore` (desktop) с atomically published directory+`.receipt` и тестом durability/перезапуска.
- **N6 (Med, CRLF Apply):** `Get-Sha256Hex -ModePath Destination` в `Copy-FileAtomic`; тесты реального CRLF Apply/restore и binary copy.
- **N7 (Med, idle shutdown):** `stopping_` подавляет miniaudio stopped-notification при штатной остановке; native-тест на intentional/unexpected notification.
- **N8 (Med, retry):** `retryAudioDevice()` ставится в serial dispatcher (`scope.launch { retryAudioDeviceNow() }`); ошибка не очищается до подтверждённого `PLAYING` (убрано раннее очищение из playNow/retry).
- **N9 (Med, process-wide cleanup):** `DesktopGraph` больше не вызывает `shutdownAudioEngine()`; HTTP client через `acquireHttpClient()/releaseHttpClient()` refcount; `Main.kt` сохраняет размер окна в `Dispatchers.IO`; тест successor-графа после timeout-очистки.
- **N10 (Med, Android CMake):** `log`/`dl`/`m` линкуются к `xcore_tests_core`/`xcore_tests` в Android-конфигурации; тестовый define добавлен и `xcore_tests`.
- **Low:** sync-тесты усилены (реальный junction, manifest path protection, invalid file/dir combos, binary mode/hash asserts, mixed-manifest с реально необходимой записью); QR-флаги сбрасываются при отзыве capability, BackHandler'ы используют точные предикаты; `OffloadClient.close()` джойнит scope job; `04-mac-ios-checklist.md` обновлён (пути от корня, `OK (0 failures)`, dylib smoke).


### Раунд 3–4 (Neon xhigh, fallback; `961b1d0` → `5fd6529`)

- **High #1:** `runSession` finally (state reset, `teardown(gen)`, bounded close/cancel) и `rpc()` finally (`pendingRpc.remove(id)`) обёрнуты в `withContext(NonCancellable)`.
- **Medium #2:** debounced resize prefs в `Main.kt` — `withContext(Dispatchers.IO)`.
- **Medium #3:** `Assert-SafeManifestPath` сбрасывает `$cur` в external-ветке; тесты external directory и file-as-parent добавлены (162 assertions).
- **Medium #4:** `authenticate()` под `closeLock` забирает предыдущий `pendingAuth` и завершает его `ConnectException("superseded", ...)`; `clearCreds()` больше не меняет `sessionGen`.
- **Medium #5:** `PlatformBackHandler(enabled = ...)` expanded-плеера исключает открытые QR/Devices/панели (взаимоисключающие предикаты).
- **Low:** `OffloadClientTest` deadline 3 с; `DesktopGraph` KDoc обновлён, HTTP refcount освобождается при исключении в `create`, engine закрывается; тест `retryAudioDevice()` проверяет отсутствие преждевременного сброса ошибки; `FileArtifactStore` пишет файлы/квитанцию с `force(true)`; in-memory fallback receipt удалён; Mac checklist DoD исправлен.

## 3. Фактические проверки (27.12.2026, после раунда 2)

- **Gradle:** `.\gradlew.bat compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest --rerun-tasks --continue --console=plain` → **BUILD SUCCESSFUL** (166 tasks, 1m29s). Desktop **327** (base 15, net 17, connect 11 [вкл. 2 real-WS desktop], audio 39, personalization 34, audiomood 2, offload 40, player 23, ui 41, ml 76 [вкл. FileArtifactStoreTest], apps/desktop 29), Android host **246** (base 15, net 17, connect 9, audio 35, personalization 29, audiomood 2, offload 40, player 23, ui 5, ml 71). **Итого 573 теста, 0 failures / 0 errors / 0 skipped.**
- **xcore:** `native\xcore\scripts\build_windows.cmd` → `xcore.dll` + `xcore_tests.exe`; `xcore_tests.exe` → **OK (0 failures)** (`test_tap_capture`, `test_tap_concurrent_restart`, `test_device_notification_suppresses_deliberate_stop`, `test_host_handoff`). CMakeCache указывает на новый путь.
- **JNI smoke:** 4 теста в `:audio:desktopTest` на реальной `xcore.dll` — PASS.
- **Desktop stage/smoke:** `:apps:desktop:stageDesktopRuntime` → 88 jar; `apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=3000` → **exit 0**, elapsed ~7.5 с, `firstFrameMs=3627`, `uptimeMs=6683`, `heapUsedMiB=33.7`, `xcore 0.1.0 (opus 1.6.1, miniaudio 0.11.26)`, `audioEngine="Ready"`.
- **Sync:** `test-sync-mobile.ps1` → **PASS (162 assertions, 0 failed)**; `sync-mobile.ps1 -Mode Check` → **PASS** (114 ok, 0 errors/warnings/unlisted; 75 copy / 39 adapt).
- **Root pytest (`old/xmusic-desktop`):** не перезапускался (старый код/тесты не менялись); ранее 313 passed, 3 skipped, 2 failed по среде (Discord.exe 1.0.9275; флейк GPU-таймера).

## 4. Известные ограничения / блокеры

- Нет Mac/Xcode: iOS/macOS сборка и реальные проверки не выполнялись (commonTest очищен от JVM-only API; `04-mac-ios-checklist.md` обновлён).
- Android host-приложение перенесено в `apps/android` (см. §6); реальные Android-устройства с QNN/LiteRT NPU, энергопотребление/soak не проверялись (проверка на софт-рендер AVD).
- Desktop: подключены опциональный Connect (DPAPI + привязка), офлайн-загрузки, tray/глобальные хоткеи/sleep inhibit (см. §6); SMTC, power events, ORT/DirectML, C++ FIR DSP, RTC, SQLite-персонализация, OTA/Updater, YouTube-вход/QR остаются честно `Unavailable`.
- Root pytest упирается в окружение (установленный Discord.exe).

## 5. Как воспроизвести проверки

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21.0.10'
cd C:\Users\milma\RiderProjects\xMusic

# 1) Нативный xcore (DLL + тесты) — до Gradle JNI smoke
.\native\xcore\scripts\build_windows.cmd
.\native\xcore\build\windows-x64\xcore_tests.exe

# 2) Полный прогон Kotlin (desktop + Android host)
.\gradlew.bat compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest --rerun-tasks --continue --console=plain

# 3) Stage и smoke рабочего desktop-приложения
.\gradlew.bat :apps:desktop:stageDesktopRuntime --console=plain
.\apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=3000

# 4) Синхронизация с архивным mobile-репозиторием
powershell -ExecutionPolicy Bypass -File .\tools\test-sync-mobile.ps1
powershell -ExecutionPolicy Bypass -File .\tools\sync-mobile.ps1 -Mode Check
```

---

## 6. Милстоун P0–P4: проверки и ревью (27.12.2026, после раунда 4)

### 6.1. Что проверено

- **Код:** `7efeecf` (Android host `apps/android`), `7bbaab3` (DPAPI SecretStore + стабилизация флака FocusHostCoreTest), `405a22e` (опциональный Connect, привязка/QR-панель, endpoint-scoped DPAPI, durable sign-out), `1b31888` (DesktopDownloads), `0cb6496` (Windows tray/RegisterHotKey/SetThreadExecutionState, close-to-tray), `8428382` (DesktopSettingsCard + документация), плюс коммит исправлений раунда 5.
- **Gradle (rerun-tasks):** `.\gradlew.bat compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest :apps:android:testDebugUnitTest :apps:android:compileDebugKotlin --rerun-tasks --console=plain` → **BUILD SUCCESSFUL** (224 tasks).
- **Тесты (0 failures/errors/skipped):** desktop **369** = apps/desktop 63 + connect 15 + ui 43 + base 15 + net 17 + audio 39 (35 unit + 4 JNI smoke) + audiomood 2 + personalization 34 + offload 40 + player 25 + ml 76; Android host **250** = base 15 + net 17 + connect 11 + audio 35 + personalization 29 + audiomood 2 + offload 40 + player 25 + ui 5 + ml 71; Android app **63**; **всего 682** Kotlin-теста. Отчёт `:audio:jniSmoke` (4) — те же JNI smoke-тесты, что уже входят в `audio:desktopTest` 39, поэтому отдельно не суммируется.
- **Android APK:** `:apps:android:assembleDebug` → BUILD SUCCESSFUL (`android-debug.apk`, focusPack 9 файлов/70 MB); AVD `xmusic_api36`: установка `adb install -r`, запуск `MainActivity`, главная загрузилась, `logcat -b crash` пуст; на холодном software-render эмуляторе был системный ANR-диалог (после «Подождать» приложение работало, не падало).
- **Stage/smoke:** `:apps:desktop:stageDesktopRuntime` → JNA 5.18.1 в stage; `xmusic.bat --smoke-exit-ms=3000` → exit 0 (`firstFrameMs=2573`, `uptimeMs=5680`, `heapUsedMiB=31.7`, `xcoreVersion="xcore 0.1.0 (opus 1.6.1, miniaudio 0.11.26)"`, `audioEngine="Ready"`); smoke использует `DesktopConnectConfig.Disabled` и noop-интеграцию.
- **Sync:** `sync-mobile.ps1 -Mode Check` → PASS (114 ok: 73 copy, 41 adapt; два offload-теста переведены в adapt для стабилизации замера времени отправки `job.need`); `test-sync-mobile.ps1` → PASS (162 assertions).
- **Живые Win32-проверки в тестах:** `SetThreadExecutionState` self-test/acquire/release и конкурентный close; `RegisterHotKey` + `PeekMessage`/`GetMessage` + `PostMessage(WM_HOTKEY)` callback + конфликт второго менеджера + 5 быстрых циклов register/unregister; AWT tray install/uninstall (на сессии с треем).
- **Root pytest (`old/xmusic-desktop`):** не перезапускался, код `old/` не менялся.

### 6.2. Раунд 5 (Neon xhigh, fallback после usage limit Astra; ревью `8428382`) — REQUEST CHANGES

Найдено: 0 Critical, 2 High, 8 Medium, 7 Low. Исправлено:

- **H1:** `DesktopConnect.kt` — все русские строки переписаны валидным UTF-8 (0 `\uFFFD` во всех `.kt`), добавлен тест на кириллицу и отсутствие replacement-символов для всех `Problem`/состояний `CONNECT_SYNC`.
- **H2:** поле адреса брокера в `DesktopSettingsCard` получило `testTag` и `trackTextInputFocus(...)`; добавлен Compose UI тест фокуса/ввода (`DesktopSettingsCardTest`).
- **M1:** `DesktopDownloads` восстанавливает целый pending-delete файл при повторной загрузке во время открытого старого handle, не перезаписывает его и не удаляет при закрытии старого читателя (тест `redownloadWhileRemovedFileIsStillOpenResurrectsFileAndSurvivesOldHandleClose`).
- **M2:** `ConnectClient` принимает `signOutPendingKey` и `secretStoreFailureListener` (работает в `init`); desktop использует ключ `connect.signout.pending.<endpointId>`; добавлен тест endpoint-изоляции, listener при init-retry и проброса ключа из `createDesktopConnectSession`.
- **M3:** `WindowsGlobalHotkeys` переведён на `jna-platform` `User32`/`Kernel32`/`WinUser.MSG`/`WinDef`; `PeekMessage` создаёт очередь; cancel-флаг + generation + `stateLock`; локальная map callback; ретраи `PostThreadMessage(WM_QUIT)` + join; тесты быстрых циклов и доставки `WM_HOTKEY`.
- **M4:** `AwtTrayController` — `closed` и мутация `icon` только внутри EDT-задачи; `WindowsSleepInhibitor` — `AtomicBoolean closed` (CAS), `opLock`, безусловный сброс `ES_CONTINUOUS` при живом worker, STOP/join; тест конкурентных acquire/release/close.
- **M5:** `DesktopGraph.create()` в `catch` останавливает `Player`, закрывает session/downloads/integration/engine/HTTP; тест проверяет `integration.isClosed`, ровно один `engine.close()` и отсутствие polling тикера.
- **M6:** общие строки `ConnectViews.kt` → «Это устройство / This device»; возвращена подсказка входа через Google, когда Google/YouTube-колбэки есть, а привязки нет.
- **M7:** `validateUrl` проверяет порт `1..65535` (`PORT_OUT_OF_RANGE`), декодированный и raw путь (включая `%2e%2e`, `%5c`, double-encoded), bracketed IPv6 loopback; тесты на `:0`, `:70000`, `:65536`, `:abc`, `/%2e%2e/`, `/%5c`, `/%252e%252e/`.
- **M8:** счётчики исправлены (369 / 250 / 63 = 682; JNI smoke не учитывается дважды); §1–4 `05-session-report.md` помечены как снимок раунда 4; этот файл обновлён.
- **Low L1–L7:** состояние хоткеев из capability snapshot, монохромные Switch, prefs/регистрация хоткеев в `Dispatchers.IO` (включая `Main`); `DpapiSecretStore` parent `NOFOLLOW_LINKS`, обнуление plain-буфера, канонизация URL с fragment/query; `DesktopDownloads` чистит `index.json.*.tmp`, игнорирует операции при `FAILED`, сохраняет индекс после каждого трека; shutdown сбрасывает runtime-capability в `Unknown`, обновлены KDoc/README; `Player.toggleVocal` без offload — no-op; таймер приглашения инициализируется текущим временем, ошибка удаления без сырого текста; `signOut()` не вызывает `clearCreds()` дважды онлайн; комментарий `apps/android/build.gradle.kts` исправлен.
- **Открытый вопрос `expires_ts`:** эталонный брокер (`old/xmusic-desktop/connect_server/server.py:904`) отдаёт миллисекунды (`now_ms() + PAIR_TTL_S * 1000`), что соответствует `ConnectClient.serverNowMs()` и UI-таймеру.

### 6.3. Раунд 6 (Neon xhigh) — **APPROVE**

Ревью `4537893` (транскрипт: `docs/unified/brain/2026-12-27-neon-xhigh-review-round6.md`): **APPROVE** — 0 Critical, 0 High, 0 Medium; H1–H2 и M1–M8 подтверждены FIXED, L1–L7 закрыты; 4 non-blocking Low-заметки:
- **R6-L1** (гонка бюджета/валидности при resurrect pending-delete файла): исправлено в `74a3970` — файл воскрешается только если `size <= budget` и заголовок валиден; иначе возврат 0 без перезаписи открытого файла.
- **R6-L2** (`active/threadId` worker-хоткеев при таймауте): исправлено в `74a3970` — запись `threadId` и `active = true` только под `stateLock` при совпадении generation и отсутствии cancel.
- **R6-L3** (`runBlocking` в `catch` при прерывании потока): исправлено в `74a3970` — обёрнуто в `runCatching`, остальная очистка выполняется всегда.
- **R6-L4** (KDoc/комментарии/README): обновлены два property-KDoc `DesktopGraph`, убран дублирующий guard в `Player.toggleVocal`, удалена неиспользуемая константа `KEY_SIGNOUT_PENDING`, README приведён к `connect.signout.pending.<endpointId>=1`.

После `74a3970` прогнаны профильные тесты (`:apps:desktop:desktopTest`, `:connect:desktopTest`, `:connect:testAndroidHostTest`, `:player:desktopTest`, `:player:testAndroidHostTest`) — BUILD SUCCESSFUL, 0 падений.

### 6.4. Текущие ограничения / блокеры (после милстоуна)

- **Desktop:** SMTC (`MEDIA_SESSION`) и power-broadcast suspend/resume (`PowerEventMonitor`) — честные no-op (`ADAPTER_NOT_WIRED`), нужен проверенный WinRT/COM-адаптер; Google/YouTube-вход и QR-обмен YouTube-сессией не реализованы; Focus/ML (ORT/DirectML), C++ FIR DSP в `xcore`, desktop WebRTC, SQLite/durable-персонализация, OTA/Updater не подключены. Реальный сон/пробуждение, 60-мин soak и физический вывод на разных устройствах не проверялись.
- **Android:** реальные устройства с QNN/LiteRT NPU, Bluetooth-задержки, батарея/термалка не проверялись; на software-render AVD первый холодный запуск дал системный ANR-диалог (приложение не падало).
- **iOS/macOS:** без Mac/Xcode сборка не выполнялась, `iosMain` — заглушки; Keychain/Now Playing/macOS-трей — будущие адаптеры.
- **Root pytest (`old/xmusic-desktop`):** не перезапускался; старый код не менялся.

### 6.5. Как воспроизвести

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21.0.10'
cd C:\Users\milma\RiderProjects\xMusic

# 1) Kotlin: desktop + Android host + Android app (с Android SDK)
.\gradlew.bat compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest :apps:android:testDebugUnitTest :apps:android:compileDebugKotlin --rerun-tasks --console=plain

# 2) Android debug APK
.\gradlew.bat :apps:android:assembleDebug --console=plain

# 3) Stage/smoke desktop
.\gradlew.bat :apps:desktop:stageDesktopRuntime --console=plain
.\apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=3000

# 4) Синхронизация с архивным mobile-репозиторием
powershell -ExecutionPolicy Bypass -File .\tools\test-sync-mobile.ps1
powershell -ExecutionPolicy Bypass -File .\tools\sync-mobile.ps1 -Mode Check
```
