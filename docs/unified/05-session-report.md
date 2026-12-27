# 05 — итоговый отчёт миграции xMusic Unified (26–27.12.2026)

**Состояние на 27.12.2026 (после исправлений по ревью Astra 6.3 xhigh):** основной проект перенесён в корень репозитория `C:\Users\milma\RiderProjects\xMusic` (ветка `main`, локальный git без remote). Старые репозитории сохранены без потерь в `old/` (каталог в `.gitignore` основного репозитория, собственные `.git` и история не тронуты):

- `old/xmusic-desktop` — Windows-клиент (Python + WebView2 + PyAV/FFmpeg + ONNX Runtime/DirectML), версия 0.3.53, ветка `main`; там же ветка `feat/unified-multiplatform` с историей переноса.
- `old/xmusic-mobile` — Android-клиент (KMP shared + Compose + androidApp + xcore), версия 0.1.73 (versionCode 74), ветка `master`.

Все пути в основном проекте плоские: `base/`, `net/`, `connect/`, `audio/`, `personalization/`, `audiomood/`, `offload/`, `player/`, `ui/`, `ml/`, `apps/desktop/`, `native/xcore/`, `tools/`, `docs/unified/`. Префиксы `unified/...` и `mobile/...` в старых заметках заменены на корень репозитория и `old/xmusic-mobile/...`; синхронизация (`tools/sync-mobile.ps1`) поддерживает новый layout и legacy-layout для self-tests.

**OTA-архивы (27.12.2026):** скачаны с `xserver:/opt/apps/xmusic-connect/site/updates/{windows,android}` и сохранены в `old/xmusic-desktop/releases/windows/` и `old/xmusic-mobile/releases/android/` (SHA-256 всех 10 архивов/манифестов сверены с сервером до удаления; описания и подписи — в `old/xmusic-desktop/releases/RELEASES.md` и `old/xmusic-mobile/releases/RELEASES.md`). После этого каталоги `site/updates/windows/*` и `site/updates/android/*` на сервере очищены; URL `/updates/windows/latest.json` и `/updates/android/latest.json` отдают 404 (проверка 27.12.2026); `focus/` и `intermate/` не тронуты. Новые OTA-релизы не публиковались.

**Границы сохранности:** старые реализации не удалялись и не переписывались «на месте» — они остались в `old/` и в ветке `old/xmusic-desktop` `feat/unified-multiplatform`; рабочий сервер и production-фиды обновлений не менялись.

---

## 1. Что представляет собой основной проект

### 1.1. Модули KMP + Compose Multiplatform

Новый Gradle-проект в корне (Kotlin Multiplatform + Compose Multiplatform; JDK 21, Gradle 9.9.3, Kotlin 2.4.21, Compose 1.12.2, AGP 9.5.3, Ktor 3.6.2, coroutines 1.11.0, Coil 3.6.3, Haze 1.7.3, webrtc-kmp 0.125.11 только для Android `:offload`):

| Модуль | Содержимое |
|---|---|
| `:base` | `Platform`, `Lang`, `CrashLog`, `diagnostics/StructuredLog`, реестр возможностей `capability/*` (`FeatureKey` — 20 ключей, `FeatureState`, `ReasonCode`, `CapabilityRegistry`) |
| `:net` | `innertube/*` (`InnerTube`, модели, `Prefs`, `AudioQualityPolicy`, `JsonPath`, `JsChallengeSolver`), `Platform.httpClient()` |
| `:connect` | `ConnectClient` (`proto: 2`), модели, `ConnectHttp`, `SecretStore`; Android `KeystoreSecretStore`, desktop OkHttp/WSS, iOS Darwin-заготовка |
| `:audio` | `AudioEngine`/`AudioTrack`/события, `XCoreNative` (JNI), `XCoreEngine` desktop/Android, `XCoreHostBridge`, `MdxNative`, `dsp/*` (EQ-фильтры/буферы/FIR-дизайн) |
| `:personalization` | `ChoiceTracker`, `HomeSessionCoordinator`, `HomeFilterRanker`, `MoodPriorV2`, `ShadowEvaluator`, `PersonalizationStore` (`InMemoryPersonalizationStore`), `Telemetry` |
| `:audiomood` | DSP-признаки настроения (mel96, streaming aggregator) |
| `:offload` | `OffloadClient`, `IceFilter`, `LocalFocus`, `RtcLink` (интерфейсы + expect/actual), `XaFrame`, `host/*` (`FocusHostCore`, `HostGrid`, `HostLink`, `HostSeparator`, `HostSource`); desktop/iOS — `UnsupportedRtcLink/Answerer` |
| `:player` | `Player`: очередь, gapless/предзагрузка, стрим-лоадеры, Focus/offload-хуки, Connect-интеграция, загрузки, серверный resume, локальная громкость |
| `:ui` | общий Compose UI: `App`, `Pages`, `PlayerBar`, `NowPlayingPane`, `Design`/`Theme` (Onest, кастомная типографика), `Icons`, `ConnectViews`, `PersonalizationUi`, `ActionsSheet`, `UpdateCard`, `FocusModelDialog`, `WindowLayout`/`AdaptiveScaffold`, `CapabilityUi`, `DesktopShortcuts`, `TrackVideo`, `PlatformScroll`, ресурсы `composeResources` (Onest OFL, drawable) |
| `:ml` | контракты и рантайм моделей: `ComputeDevice`, `ModelDescriptor`/`Manifest`, `Sha256`, `ArtifactVerifier`, `MlModelRegistry`, `MlRuntime`/`FakeMlRuntime`, `VerificationReports` (`PlacementReport`), `FallbackPolicy`/`PlacementPinCache`, `SeparatorProvider`, audio-feature/embedding/ranker providers, платформенные bridge-заготовки |
| `:apps:desktop` | Compose Desktop приложение (`MainKt`): `Main`, `DesktopGraph`, `FilePrefs`, `DesktopOs`, `DesktopSecretStore`, `UnavailableAudioEngine`, `DesktopIntegration` (tray/hotkeys/media session/sleep inhibit + no-op реализации), `stageDesktopRuntime`, тесты |

### 1.2. Нативный движок `native/xcore`

- Перенесён из `old/xmusic-mobile/xcore` (412 файлов, third_party opus/miniaudio на месте) + MSVC-совместимость и desktop JNI.
- `XCORE_DESKTOP_JNI=ON` собирает `xcore.dll` (36 экспортов `Java_win_milmanart_xmusic_audio_XCoreNative_*`), `XCORE_BUILD_TESTS=ON` — `xcore_tests.exe` со статическим `xcore_tests_core` и тестовым `XCORE_ENABLE_TEST_NO_DEVICE` (в DLL тестовый хук не входит; тесты выставляют `XCORE_TEST_NO_DEVICE=1` в `main`).
- `desktop/xcore_jni_desktop.cpp` повторяет Android-мост (логи через `fprintf(stderr, ...)`, проверки `out != null && GetArrayLength(out) >= N`, `ExceptionCheck`).
- Исправления после ревью: `Engine::tap_start` безопасно переаллоцирует debug-буфер (сбрасывает `tap_cap_`, ждёт две генерации аудиоколбэка под `tap_mu_`, не блокирует realtime-колбэк); `Engine::play` при `XC_ERR_DEVICE` публикует событие `XC_EV_DEVICE_ERROR` (раньше ошибка только логировалась); тест `test_tap_capture`; `tests/xcore_tests.cpp` обновлён под 1.0 с вокального ramp.
- `scripts/build_windows.cmd` сам очищает устаревший `CMakeCache.txt`, если `CMAKE_HOME_DIRECTORY` указывает на старый путь (после переноса репозитория), затем конфигурирует, собирает и запускает тесты.
- Документация: `native/xcore/README.desktop.md` (актуальные пути, порядок сборки, отсутствие старых known-caveats).

### 1.3. Desktop-приложение (Windows JVM; macOS — заготовка)

- `DesktopGraph`: изолированный профиль `xMusic-Unified` (`%LOCALAPPDATA%\xMusic-Unified` / `~/Library/Application Support/xMusic-Unified`), `FilePrefs` (атомарная запись JSON, без секретов), `DesktopSecretStore` (in-memory, без персистентности), `InnerTube(http, prefs, jsSolver = null)` (гостевой каталог, без входа), `createAudioEngine()` с честным fallback на `UnavailableAudioEngine` и capability `Unavailable(RUNTIME_MISSING)`, `Player`, `InMemoryPersonalizationStore` + `ChoiceTracker`, `DesktopIntegration.noop()`.
- `DesktopGraph.shutdown(timeoutMs)`/`shutdownBlocking(timeoutMs)`: очистка выполняется в отдельной `NonCancellable`-задаче на `Dispatchers.IO` (первый вызов — владелец), поэтому отмена вызывающего или истечение общего бюджета не оставляет движок/OkHttp-потоки и не блокирует вызывающего сверх `timeoutMs`; `Player.shutdown()` при этом идемпотентен и ограничен ~2 с, `AudioEngine.close()` — ровно один раз, `closeHttpClient()`, `prefs.flush()`.
- `Main.kt`: Windows-ROOT truststore до создания HTTP-клиентов, окно с восстановлением размера, smokerun `--smoke-exit-ms=N` с JSON-строкой метрик и детерминированным выходом.
- `DesktopGraph` слушает событие ошибки аудиоустройства из `Player`: capability `AUDIO_ENGINE` переходит в `Unavailable(HARDWARE_MISSING, "Устройство вывода звука недоступно (код N)")`, при восстановлении звука возвращается в `Ready(version)`; UI показывает причину и кнопку «Повторить».
- `stageDesktopRuntime`: 88 jar в `apps/desktop/build/stage/lib`, `jvmArgs.txt`, `xmusic.bat`; объявлены Gradle inputs/outputs (`xcoreDir`, путь stage, флаги, `jvmArgs.txt`, `xmusic.bat`), поэтому перенос проекта/смена пути xcore перегенерирует stage (старые абсолютные пути `.../xMusic/unified/...` устранены).

### 1.4. UI, возможности, доступность и клавиатура

- Адаптивные раскладки: COMPACT <600dp (телефонный шелл, floating rail, `PlayerOverlay`, `QueueSheet`), MEDIUM 600–839dp (rail 76dp + мини-плеер), EXPANDED ≥840dp (rail 208/76dp + правая панель `NowPlayingPane` 300–380dp).
- `NowPlayingPane` (expanded): транспорт/seek/volume/like и первая позиция очереди видны без прокрутки на 900×640; вкладки `Очередь | Текст | О треке`; восстановлен видеокомпонент `TrackVideo` (переключатель Обложка/Видео и overlay в обложке, `onOpenVideo` из вкладки «О треке», работает и при `capabilities == null` на Android-планшете, и на desktop/Android).
- Capability-gating: при `capabilities == null` поведение легаси (всё доступно); при переданном snapshot недоступные функции скрываются или показываются честным статусом. `CONNECT_SYNC` теперь гейтит Connect-карточку, авто-Google-вход, QR-синхронизацию, Devices-действия/шит/подтверждение пары; предикаты отображения и блокировки шорткатов (`dialogOpen`/`sheetOpen`) совпадают (скрытый `FocusModelOffer` больше не блокирует клавиатуру).
- Клавиатура: `Ctrl/Cmd+F` из полноэкранного плеера закрывает overlay и переходит в поиск; `Esc` закрывает верхний слой; транспорт/громкость/поиск работают через `WindowKeyDispatcher` и `LocalRootFocus`.
- Like в гостевом режиме без доступного входа (нет callback/`YOUTUBE_SIGN_IN`) больше не предлагает войти: кнопка disabled с подписью «Нравится (вход недоступен)».
- Ошибка аудиоустройства показывается в `ExpandedPlayer` и `NowPlayingPane` (`AudioDeviceErrorLine`: причина + «Повторить»).

### 1.5. ML-контракты и EQ

- `:ml`: SHA-256/размеры, staging → атомарный commit + durable receipt в `ArtifactStore` (`commitStagedWithReceipt`), откат/rollback/resolve под `lifecycleMutex` с CAS-проверкой активной версии; `PlacementReport` нельзя подделать публичным конструктором (private + `@ConsistentCopyVisibility`, проверка сильных доказательств и активных назначений), `ProviderAssignment` валидирует `nodeCount >= 0` и `nodeFraction ∈ [0,1]`; `activeAssignments` игнорирует нулевые узлы/доли; `FallbackPolicy` сверяет `placement.requested` с кандидатом (device/backend/mode) и пересчитывает статус; `MlCapabilityStates.forPlacement` и `AndroidFocusBridge` не публикуют `Ready`/NPU без проверенного доказательства. Receipt покрывает все обязательные arch-neutral файлы и ровно одну полную arch-группу; неполный/смешанный набор отклоняется, `activate`/`verifyInstalled` не пропускают отсутствующие обязательные плагины.
- `:audio/dsp`: 10 полос 31–16000 Гц, ±12 дБ, 7 пресетов + custom, preamp, flat-bypass, `groupDelaySeconds`, линейно-фазный FIR 4096 taps (radix-2 FFT/IFFT + Hann) для 48 и 44.1 кГц; 35 тестов, сверка с эталонными замерами из `xmusic/audio/eq.py`. Аудируемый C++ FIR DSP в xcore пока не включён (честно отражено в capability).

### 1.6. Синхронизация с архивом mobile-репозитория

- `tools/sync-mobile.ps1`: режимы `Check`/`Apply`/`Generate`, `-WhatIf`, `-RepoRoot`, `-ManifestPath`; flat-layout `old/xmusic-mobile/` → корень репозитория (и legacy `mobile/` → `unified/` для self-tests).
- Безопасность (H1): `Apply`/`Check` валидируют все назначения до первой записи; разрешены только `<module>/src/<sourceSet>/...` для известных модулей (`base`, `net`, `connect`, `audio`, `personalization`, `audiomood`, `offload`, `player`, `ui`, `ml`) и source set'ов; запрещены `old/`, `.git`, `..`, абсолютные пути и прохождение через reparse points/junctions; ошибка хотя бы одной записи отменяет весь `Apply` без изменений.
- Хеширование (M10): канонический SHA-256 для текстовых расширений (CRLF/CR нормализуются в LF, поэтому свежий checkout с другим `core.autocrlf` не ломает манифест), бинарные файлы — byte-exact. Манифест перегенерирован: **114 записей (75 copy, 39 adapt)**.
- Self-tests: `tools/test-sync-mobile.ps1` — **139 assertions PASS** (включая flat-layout запреты, откат при небезопасной записи, канонические EOL-хеши, двоичные файлы).

---

## 2. Исправления по ревью Astra 6.3 xhigh

Первичное внешнее ревью (Astra 6.3 xhigh, OpenAI-субагент) дало вердикт **REQUEST CHANGES**: 0 Critical, **4 High, 10 Medium, 3 Low**. Все замечания закрыты в рабочем дереве (коммит после проверок — см. `git log`; повторное ревью запускается после коммита):

| ID | Замечание | Исправление |
|---|---|---|
| H1 | `sync-mobile.ps1` мог писать в `old/`/`.git`/служебные пути | Allowlist `<module>/src/<sourceSet>/...`, запрет reparse points и upstream-репозитория, валидация всех целей до записи, flat-layout тесты |
| H2 | Гонка `Engine::tap_start` с аудиоколбэком (`tap_.assign`) | `tap_mu_`, сброс `tap_cap_`, ожидание двух генераций колбэка перед reallocation; тест `test_tap_capture` |
| H3 | `PlacementReport` можно было создать ложным `Verified`; `activeAssignments` считал `nodeFraction=0` активным; `FallbackPolicy` не сверял placement с кандидатом | Приватный конструктор + `@ConsistentCopyVisibility`, валидация доказательств/назначений, `nodeCount/nodeFraction` validation, сверка `requested` с device/backend/mode, пересчёт статуса в `MlCapabilities`/`AndroidFocusBridge` |
| H4 | Receipt только в памяти; отсутствующий обязательный `plugin.so` при `device=null` пропускался в новом registry; неполный пакет проходил verify/activate | Durable receipt в `ArtifactStore`, атомарный `commitStagedWithReceipt`, проверка покрытия всех arch-neutral обязательных файлов и ровно одной полной arch-группы, проверка обязательных файлов устройства и в receipt; тесты |
| M1 | `ConnectClient`: close во время auth ждал 25 с, `authenticate()` после close, гонка stop/start | Ожидание auth завершается `Result.failure` сразу, проверка `closed`/`started` под lock, сериализация циклов через `loopGeneration` и `previous.join()`, `stop()` будит pending auth, CancellationException возвращает/завершает auth |
| M2 | `OffloadClient.close()` не ждал очистку и менял состояние вне dispatcher; `connectLink` мог установить link после очистки; не выключался `localFocus` | `close()` стал `suspend`: очистка на serial dispatcher в `NonCancellable`, ожидание завершения всеми вызывающими, проверки `closed`/`link` после приостановок, `localFocus.setActive(false)`; тест |
| M3 | `Player.shutdown` ставил `closed` до отменяемого `join`; повтор после отмены пропускал очистку; общий timeout `DesktopGraph.shutdown` не гарантировался | `Player.shutdown` выполняет очистку в `NonCancellable` с внутренним лимитом 2 с; `DesktopGraph` запускает очистку отдельной `NonCancellable`-задачей на IO и ждёт её не дольше `timeoutMs`; тесты на отмену и зависший `engine.close()` |
| M4 | Android `createAudioEngine()` возвращал закрытый lazy-синглтон | Возвращает новый `XCoreEngine()` на каждый вызов |
| M5 | Гонка `rollback()` и ложный `FellBack` в `resolve()` | `lifecycleMutex` вокруг install-активации/activate/rollback/resolve, CAS-проверка активной версии, при гонке — `Rejected`/`Corrupted` без ложного `FellBack` |
| M6 | `XC_ERR_DEVICE` при `play()` только логировался, capability оставался `Ready` | `Engine::play` публикует `XC_EV_DEVICE_ERROR`; `EngineEvent.DeviceError` несёт код; `Player` сохраняет ошибку в `PlayerUi.audioDeviceError`, уведомляет callback; `DesktopGraph` меняет capability на `Unavailable(HARDWARE_MISSING)` и возвращает `Ready` при восстановлении; UI показывает причину и «Повторить» |
| M7 | В expanded-режиме пропало видео (`onOpenVideo=null`, overlay отсутствовал) | `NowPlayingPane` получил `TrackVideo`, переключатель Обложка/Видео, overlay в обложке и `onOpenVideo`; работает при `capabilities==null` на Android-планшете |
| M8 | `CONNECT_SYNC` не гейтил авто Google/Connect/Devices; скрытый `focusModelOffer` блокировал шорткаты | Единый `connectAllowed` для Connect UI/авто-входа/QR/Devices/пары; `dialogOpen`/`sheetOpen` и отрисовка используют одинаковые предикаты |
| M9 | Старые абсолютные пути `.../xMusic/unified/...` в stage и CMakeCache; неверный порядок JNI-тестов в README; не объявлены inputs/outputs stage | Stage перегенерирован, объявлены inputs/outputs; `build_windows.cmd` чистит stale cache; README обновлён (сначала native xcore, потом Gradle JNI smoke) |
| M10 | Хеши манифеста зависели от LF/CRLF | Канонический текстовый SHA-256 (LF), бинарники byte-exact; манифест и тесты обновлены |
| L1 | `Ctrl+F` не закрывал fullscreen overlay | `FOCUS_SEARCH` закрывает expanded/fullscreen и переходит в поиск |
| L2 | Like в гостевом режиме предлагал вход без доступного входа | Кнопка disabled при отсутствии callback/`YOUTUBE_SIGN_IN`, подпись «Нравится (вход недоступен)» в `NowPlayingPane`/`ExpandedPlayer` |
| L3 | Устаревшие пути/описания в `05-session-report.md`, `04-mac-ios-checklist.md`, `native/xcore/README.desktop.md`, шапке `sync-mobile.ps1` | Документы и заголовок синхронизатора обновлены под новый layout, корректные ссылки `releases/RELEASES.md` |

Дополнительно обновлены `README.md`, `apps/desktop/README.md`, `docs/unified/06-review-and-verification.md`; добавлены регрессионные тесты: `ConnectLifecycleTest` (3), `PlayerDeviceErrorTest` (1), `PlayerShutdownTest` (отмена), `OffloadClientTest` (close/dispatcher), ML receipt/placement тесты, desktop lifecycle тесты (device error, timeout), xcore tap test.

---

## 3. Проверки (фактические, 27.12.2026, после исправлений)

### 3.1. Kotlin/Gradle (JDK 21.0.10, cwd = корень репозитория)

Команда: `.\gradlew.bat compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest --rerun-tasks --continue --console=plain` → **BUILD SUCCESSFUL** (166 actionable tasks, 1m39s).

| Модуль | desktopTest | testAndroidHostTest |
|---|---:|---:|
| base | 15 | 15 |
| net | 17 | 17 |
| connect | 9 | 9 |
| audio | 39 (вкл. 4 JNI smoke) | 35 |
| personalization | 34 | 29 |
| audiomood | 2 | 2 |
| offload | 40 | 40 |
| player | 23 | 23 |
| ui | 41 | 5 |
| ml | 72 | 68 |
| apps/desktop | 28 | — |
| **Итого** | **320** | **243** |

**Всего 563 теста, 0 failures, 0 errors, 0 skipped** (XML-отчёты `build/test-results/{desktopTest,testAndroidHostTest}`; было 543 до исправлений, +20 регрессионных тестов).

### 3.2. Нативный xcore и JNI

- `native\xcore\scripts\build_windows.cmd` → `xcore.dll`, `xcore_tests.exe` собраны; CMakeCache указывает на `C:/Users/milma/RiderProjects/xMusic/native/xcore` (старые пути `.../unified/...` отсутствуют).
- `xcore_tests.exe` → **OK (0 failures)** (включая `test_tap_capture`, `test_host_handoff` с ramp 1.0 с, `test_xf_track_lifetime`).
- `:audio:desktopTest` JNI smoke (4 теста, реальная `xcore.dll`, включая stress `status()/close()`, release и MDX forward/inverse) — в составе 39 desktop-тестов, все PASS.

### 3.3. Desktop stage и smoke

- `.\gradlew.bat :apps:desktop:stageDesktopRuntime` → 88 jar в `apps\desktop\build\stage\lib`; `jvmArgs.txt` содержит `-Dxmusic.xcore.dir=C:/Users/milma/RiderProjects/xMusic/native/xcore/build/windows-x64` и classpath из нового корня (без `unified`).
- `apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=3000` → **exit 0**, elapsed ~6.3 с, `firstFrameMs=2625`, `uptimeMs=5685`, `heapUsedMiB=35.7`, `xcoreVersion="xcore 0.1.0 (opus 1.6.1, miniaudio 0.11.26)"`, `audioEngine="Ready"`, профиль `C:\Users\milma\AppData\Local\xMusic-Unified`. (После smoke остаются только Gradle/Kotlin daemon java-процессы, не процесс приложения.)

### 3.4. Синхронизация

- `powershell -ExecutionPolicy Bypass -File .\tools\test-sync-mobile.ps1` → **PASS (139 assertions, 0 failed)**.
- `.\tools\sync-mobile.ps1 -Mode Generate` → 114 entries (75 copy, 39 adapt), PASS.
- `.\tools\sync-mobile.ps1 -Mode Check` → **PASS** (114 ok, 0 errors, 0 warnings, 0 unlisted).

### 3.5. Старые репозитории и baseline

- Root pytest (из `old/xmusic-desktop`, код и тесты не менялись): ранее в этой сессии — 313 passed, 3 skipped, 2 failed по среде (`test_phoecord...` из-за установленного классического `Discord.exe` 1.0.9275; `test_gpu_host...` флейк, одиночно проходил). Повторно в финальном прогоне не запускался; это среда старого Python-клиента, не unified-проект.
- `old/xmusic-desktop` и `old/xmusic-mobile` — чистые, история сохранена; `old/` игнорируется основным `.gitignore`.

---

## 4. Ограничения и честный статус

- **Windows desktop**: компилируется, 320 тестов, JNI smoke на реальной DLL, stage/smoke exit 0; реальное сетевое воспроизведение и UI проверялись ранее smoke-тестами/Compose UI-тестами; полный soak/энергия/underruns на реальном устройстве не выполнялись.
- **Android**: `compileAndroidMain` и 243 host-теста проходят; полноценный Android host (Activity/Service/Focus/QNN/LiteRT/Updater/Keystore и т.д.) остаётся в `old/xmusic-mobile/androidApp` и в основной проект ещё не перенесён; реальных Android-устройств нет (`adb devices` пуст), APK не пересобирался.
- **iOS/macOS**: нет Mac/Xcode; `iosMain` — заглушки, сборка под iOS не выполнялась; чеклист — `04-mac-ios-checklist.md`.
- **ML/EQ/Connect/Focus/RTC/Downloads/Updates**: контракты/тесты/UI-гейты есть; реальные адаптеры (QNN/LiteRT/DirectML/CoreML, C++ FIR DSP, WebRTC на desktop, Connect-вход, загрузки, OTA) в unified-срезе не подключены и честно отражаются как `Unavailable`/`NotImplemented`.
- **Внешнее ревью**: первичное ревью Astra 6.3 xhigh — REQUEST CHANGES (закрыто в этом отчёте); повторное ревью и его вердикт — см. `06-review-and-verification.md`.
