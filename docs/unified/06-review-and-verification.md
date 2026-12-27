# 06 — отчёт о ревью и проверках (27.12.2026)

## 1. Внешнее ревью

| Раунд | Ревьюер | Вердикт | Детали |
|---|---|---|---|
| 1 | **Astra 6.3 xhigh** (OpenAI-субагент, `openai/gpt-6.3-astra#xhigh`) | **REQUEST CHANGES** | 0 Critical, **4 High, 10 Medium, 3 Low**; подтверждены перенос 642 файлов без потерь, 543 теста, OTA-архив и подписи |
| 2 | Astra 6.3 xhigh (повторно после исправлений) | *ожидает запуска/фиксации* | Запускается после коммита исправлений; итог будет дополнен |

Предыдущие попытки: Opus 5.5 недоступен по квоте; Neon xhigh (Antigravity) прерывался квотой (`Individual quota reached`, сброс ~02:00 27.12.2026); Codex-flow не видел локальных файлов без явных прав. Рабочий канал ревью — OpenAI-субагент Astra 6.3 xhigh.

## 2. Замечания раунда 1 и исправления

Все 17 замечаний (H1–H4, M1–M10, L1–L3) исправлены в рабочем дереве перед повторным ревью; подробная таблица — в `05-session-report.md` §2. Кратко:

- **H1 / M10 (sync-mobile):** allowlist `<module>/src/<sourceSet>/...`, защита `old/`/`.git`/traversal/reparse points, валидация всех назначений до первой записи; канонический SHA-256 для текста (LF), бинарники byte-exact; flat-layout self-tests; манифест 114 записей (75 copy, 39 adapt), 139 assertions PASS.
- **H2 / M6 (xcore):** `tap_start` синхронизирован с аудиоколбэком через `tap_mu_` + две генерации `sh->gen`; `Engine::play` публикует `XC_EV_DEVICE_ERROR`; `DeviceError` несёт код; `Player`/`DesktopGraph`/UI показывают причину, меняют capability `AUDIO_ENGINE` на `Unavailable(HARDWARE_MISSING)` и возвращают `Ready` после восстановления; кнопка «Повторить».
- **H3 (ML placement):** приватный конструктор `PlacementReport` + `@ConsistentCopyVisibility`, проверка доказательств, валидация `ProviderAssignment` (`nodeCount >= 0`, `nodeFraction` конечная в `0..1`), `activeAssignments` исключает нулевые доли/узлы, `FallbackPolicy` сверяет `requested` с кандидатом (device/backend/mode), `MlCapabilities`/`AndroidFocusBridge` пересчитывают статус.
- **H4 / M5 (ML registry):** durable receipt в `ArtifactStore`, атомарный `commitStagedWithReceipt`, при `device=null` проверяется покрытие обязательных arch-neutral файлов и ровно одной полной arch-группы; смешанные/неполные наборы отклоняются; `lifecycleMutex` сериализует activate/install-активацию/rollback/resolve, CAS защищает от ложного `FellBack`.
- **M1 (ConnectClient):** close/stop завершают ожидающий auth сразу (`Result.failure`), `authenticate()` после close не ждёт 25 с, циклы сериализованы (`loopGeneration`, ожидание предыдущего job), CancellationException не теряет pending auth.
- **M2 (OffloadClient):** `close()` стал `suspend`: очистка на serial dispatcher в `NonCancellable`, ожидание всеми вызывающими, проверки `closed`/`link` после приостановок, `localFocus.setActive(false)`.
- **M3 (shutdown):** `Player.shutdown` очищает в `NonCancellable` с лимитом ~2 с; `DesktopGraph.shutdown` запускает очистку отдельной `NonCancellable`-задачей на IO и ждёт её не дольше `timeoutMs`; отмена вызывающего не отменяет очистку.
- **M4:** Android `createAudioEngine()` возвращает новый `XCoreEngine()`.
- **M7:** `NowPlayingPane` вернул `TrackVideo` + переключатель Обложка/Видео + `onOpenVideo`.
- **M8:** `CONNECT_SYNC` гейтит Connect-карточку, авто-Google, QR-синхронизацию, Devices-действия/шит/пару; `dialogOpen`/`sheetOpen` совпадают с фактической отрисовкой (скрытый `FocusModelOffer` не блокирует шорткаты).
- **M9:** stage перегенерирован, Gradle inputs/outputs объявлены; `build_windows.cmd` очищает stale CMakeCache; README обновлён (сначала native xcore, затем Gradle JNI smoke).
- **L1 / L2 / L3:** Ctrl+F закрывает fullscreen overlay; Like в гостевом режиме без входа disabled без ложного предложения входа; документы и шапка `sync-mobile.ps1` обновлены (пути, корректные `releases/RELEASES.md`).

## 3. Фактические проверки после исправлений (27.12.2026)

- **Gradle:** `.\gradlew.bat compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest --rerun-tasks --continue --console=plain` → **BUILD SUCCESSFUL** (166 actionable tasks, 1m39s). Desktop **320** (base 15, net 17, connect 9, audio 39, personalization 34, audiomood 2, offload 40, player 23, ui 41, ml 72, apps/desktop 28), Android host **243** (base 15, net 17, connect 9, audio 35, personalization 29, audiomood 2, offload 40, player 23, ui 5, ml 68). **Итого 563 теста, 0 failures / 0 errors / 0 skipped.**
- **xcore:** `native\xcore\scripts\build_windows.cmd` → `xcore.dll` + `xcore_tests.exe`; `xcore_tests.exe` → **OK (0 failures)** (включая новый `test_tap_capture`). CMakeCache указывает на новый путь `C:/Users/milma/RiderProjects/xMusic/native/xcore`.
- **JNI smoke:** 4 теста в `:audio:desktopTest` на реальной `xcore.dll` — PASS.
- **Desktop stage/smoke:** `:apps:desktop:stageDesktopRuntime` → 88 jar, `jvmArgs.txt` без старых путей `unified/`; `apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=3000` → **exit 0**, elapsed ~6.3 с, `firstFrameMs=2625`, `uptimeMs=5685`, `heapUsedMiB=35.7`, `xcoreVersion="xcore 0.1.0 (opus 1.6.1, miniaudio 0.11.26)"`, `audioEngine="Ready"`.
- **Sync:** `test-sync-mobile.ps1` → **PASS (139 assertions, 0 failed)**; `sync-mobile.ps1 -Mode Check` → **PASS** (114 ok, 0 errors, 0 warnings, 0 unlisted); манифест 75 copy / 39 adapt.
- **Root pytest (`old/xmusic-desktop`):** не перезапускался после правок (старый код/тесты не менялись); ранее 313 passed, 3 skipped, 2 failed по среде (Discord.exe 1.0.9275; флейк GPU-таймера, одиночно проходит).

## 4. Известные ограничения / блокеры

- Нет Mac/Xcode: iOS/macOS сборка и реальные проверки не выполнялись.
- Нет Android-устройств (`adb devices` пуст): Android host-приложение остаётся в `old/xmusic-mobile/androidApp`, в основном репозитории только `compileAndroidMain` и JVM host-тесты; реальные QNN/LiteRT/energy/soak не проверялись.
- Desktop: реальные ML-адаптеры (ORT/DirectML), C++ FIR DSP, Connect/Focus/RTC, downloads/OTA/tray/SMTC/sleep inhibit не подключены и честно отражены как `Unavailable`.
- Полный root pytest упирается в окружение (установленный Discord.exe).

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
