# 06 — отчёт о ревью и проверках (27.12.2026)

## 1. Внешнее ревью

| Раунд | Ревьюер | Вердикт | Детали |
|---|---|---|---|
| 1 | **Astra 6.3 xhigh** (OpenAI-субагент, `openai/gpt-6.3-astra#xhigh`) | **REQUEST CHANGES** | 0 Critical, 4 High (H1–H4), 10 Medium (M1–M10), 3 Low (L1–L3); подтверждены перенос 642 файлов, 543 теста, OTA-архив и подписи; исправлено в `e9f8a61` |
| 2 | **Astra 6.3 xhigh** (ревью `e9f8a61`) | **REQUEST CHANGES** | 0 Critical, 5 High (N1–N5), 5 Medium (N6–N10), Low; 7 FIXED, 10 PARTIAL; исправлено в `961b1d0` |
| 3 | **Neon xhigh** (Antigravity, fallback: OpenAI usage limit у Astra) — ревью `961b1d0` | **REQUEST CHANGES** | 1 High (Connect `runSession`/`rpc` finally вне `NonCancellable`), 4 Medium (EDT-запись resize-prefs; внешний manifest `$cur`; displaced pendingAuth + `clearCreds` sessionGen++; BackHandler expanded поверх QR), Low-заметки; исправлено в `5fd6529` |
| 4 | **Neon xhigh** (Antigravity) — ревью `5fd6529` | **APPROVE** | High #1 и Medium #2–5 подтверждены FIXED; **0 новых Critical/High/Medium**; только non-blocking Low-заметки |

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
- Нет Android-устройств (`adb devices` пуст): Android host-приложение остаётся в `old/xmusic-mobile/androidApp`, в основном репозитории только `compileAndroidMain` и host-тесты; реальные QNN/LiteRT/energy/soak не проверялись.
- Desktop: реальные ML-адаптеры (ORT/DirectML), C++ FIR DSP, Connect/Focus/RTC, downloads/OTA/tray/SMTC/sleep inhibit не подключены и честно отражены как `Unavailable`.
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
