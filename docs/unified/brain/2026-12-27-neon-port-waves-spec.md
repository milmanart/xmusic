<!-- gemini-flow plan | model: gemini-4-neon-xhigh | utc: 20261227T184710Z | complete: True | workdir: C:\Users\milma\RiderProjects\xMusic -->

# План переноса остатка паритета Windows-клиента xMusic (Roadmap Wave 1..N + спецификация Wave 1)

Режим: read-only анализ и архитектурное планирование по состоянию репозитория [xMusic](file:///C:/Users/milma/RiderProjects/xMusic) (`main` HEAD `2555f26`, с учётом принятого контракта W8 как влитого до старта Wave 1). Исходники не изменялись.

---

## 1. Анализ проблемы и архитектуры

### 1.1 Текущее состояние кодовой базы и контракт W3/W8

База unified KMP + Compose Desktop уже содержит рабочие модули `:base`, `:net`, `:connect`, `:audio`, `:personalization`, `:audiomood`, `:offload`, `:player`, `:ui`, `:ml`, нативное ядро `native/xcore` (WebM/Opus + miniaudio + MDX STFT), SMTC (`win_smtc.dll`), tray/hotkeys/sleep/power-events и пакеты P0–P7 + W1–W7.

Неочевидные активы, которые **уже есть в репозитории** и должны быть переиспользованы вместо дублирования:
- В `:audio/dsp` уже полностью реализованы и покрыты тестами [EqBands.kt](file:///C:/Users/milma/RiderProjects/xMusic/audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/dsp/EqBands.kt), [EqGains.kt](file:///C:/Users/milmanart/xmusic/audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/dsp/EqGains.kt) ([EqGains.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/dsp/EqGains.kt)), [EqPresets.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/dsp/EqPresets.kt), [EqProfile.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/dsp/EqProfile.kt), [EqFirDesigner.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/dsp/EqFirDesigner.kt) (`DEFAULT_TAPS = 4096`, `design(gainsDb, sampleRate, taps)` — точный порт `eq.py`) и [Radix2Fft.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/dsp/Radix2Fft.kt). В `native/xcore` не нужно дублировать расчёт кривой EQ — достаточно принимать готовый FIR-импульс (`FloatArray` из `EqFirDesigner.design`) и выполнять lock-free overlap-add FFT-свёртку.
- В [DesktopSecretStore.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopSecretStore.kt#L318-L322) уже есть `DesktopSecretStores.youtubeSession(profileDir)` (`secrets/youtube.v1.dpapi`, purpose `youtube`).
- В [ConnectClient.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/connect/src/commonMain/kotlin/win/milmanart/xmusic/connect/ConnectClient.kt#L599-L705) уже реализованы `requestYtSync`, `sendYtSyncAck`, `sendYtSyncRes`, `onYtSyncRequest`, `onYtSyncAck`, а в [QrSync.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/apps/android/src/main/kotlin/win/milmanart/xmusic/app/QrSync.kt#L18-L111) и [YtSyncHost.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/apps/android/src/main/kotlin/win/milmanart/xmusic/app/YtSyncHost.kt#L22-L160) — эталонный протокол `xmusic://yt-sync` (AES-256-GCM на стандартном `javax.crypto`).
- В [MoodPriorV2.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/personalization/src/commonMain/kotlin/win/milmanart/xmusic/personalization/MoodPriorV2.kt) метод `scoreBase(...)` **уже** поддерживает параметры `deviceKind: String = "mobile"` (`"desktop"` отключает `commute + 1.1` и бустит `focus`) и `focusMode: Boolean = false` (`focus + 1.4`, `relax + 0.4`).

**Контракт W3/W8 (считается влитым до старта Wave 1):**

| Компонент | Внутренние/публичные API контракта W3/W8 | Использование в Wave 1 / Wave 2 |
|---|---|---|
| [DesktopPersonalizationService.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopPersonalizationService.kt) | `internal fun configureEndpoint(endpointId: String?)`, `internal fun bindTracker(install: (ChoiceTracker) -> Unit)`, `internal fun attachSession(client: ConnectClient?)`, `internal val status: StateFlow<DesktopHistoryStatus>`, `internal val home: StateFlow<HomeSessionCoordinator>`, `internal val confirmedErase: StateFlow<Long?>`, `internal fun requestHistory(on: Boolean): Deferred<Result<Boolean>>`, `internal fun requestErase(): Deferred<Result<Long>>`, `internal suspend fun stopSync()`, `internal suspend fun closeAndDrain(): Boolean`, `internal suspend fun awaitIdle()`, `val store: PersonalizationStore` | Wave 1 (`W1-D`) **не правит** `DesktopPersonalizationService.kt`; использует публичный `store: PersonalizationStore` + `MoodPriorV2`. Wave 2b вызывает `onBackground()` / `onWindowVisible()` и подключает `DesktopMoodScorer`. |
| [DesktopGraph.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt) (после W8) | `DesktopGraph.create(...)` уже вызывает `configureEndpoint`/`attachSession`/`bindTracker`, запускает `powerEvents.start` без preflight, имеет `powerResumeCount`, сетевой resume без `retryAudioDevice`, W4 `restorePending`/`saveCurrentSerial`, `onBackground()`, `onWindowVisible()`. | **Ни один пакет Wave 1 не трогает `DesktopGraph.kt`!** Вся проводка Wave 1 в граф делается централизованно в Wave 2b. |
| [Main.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt) (после W8) | Использует `DesktopRunProfile`/`DesktopExportFiles`, коллектит `status`/`home`/`confirmedErase`, локализованный tray tooltip. | **Ни один пакет Wave 1 не трогает `Main.kt`!** Проводка DWM-темы, динамического заголовка, 6 хоткеев и `DesktopYouTubeAuth` — в Wave 2b. |

### 1.2 Ограничения `tools/upstream-manifest.json` (`mode=copy` vs `mode=adapt`)

Проверка [upstream-manifest.json](file:///C:/Users/milma/RiderProjects/xMusic/tools/upstream-manifest.json) (114 записей: 75 `copy`, 39 `adapt`) выявила **5 критических ограничений**, где часть черновых рекомендаций из [2026-12-27-neon-parity-audit-part2.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-27-neon-parity-audit-part2.md) нельзя выполнять напрямую, не сломав `tools/sync-mobile.ps1 -Mode Check`:

1. **[AudioEngine.ios.kt](file:///C:/Users/milma/RiderProjects/xMusic/audio/src/iosMain/kotlin/win/milmanart/xmusic/audio/AudioEngine.ios.kt) = `copy`** (при том что [AudioEngine.kt](file:///C:/Users/milma/RiderProjects/xMusic/audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/AudioEngine.kt), [AudioEngine.android.kt](file:///C:/Users/milma/RiderProjects/xMusic/audio/src/androidMain/kotlin/win/milmanart/xmusic/audio/AudioEngine.android.kt) и [XCoreNative.kt (android)](file:///C:/Users/milma/RiderProjects/xMusic/audio/src/androidMain/kotlin/win/milmanart/xmusic/audio/XCoreNative.kt) = `adapt`).
   - **Решение:** все новые методы в `interface AudioEngine` (P6.3 выбор устройства, P8 EQ) обязаны иметь **реализации по умолчанию** (`= emptyList()`, `= false`), чтобы `AudioEngine.ios.kt` компилировался и оставался байт-в-байт равным upstream.
2. **[ChoiceTracker.kt](file:///C:/Users/milma/RiderProjects/xMusic/personalization/src/commonMain/kotlin/win/milmanart/xmusic/personalization/ChoiceTracker.kt) = `copy`**, тогда как [PersonalizationModels.kt](file:///C:/Users/milma/RiderProjects/xMusic/personalization/src/commonMain/kotlin/win/milmanart/xmusic/personalization/PersonalizationModels.kt) = `adapt`.
   - **Скрытая ловушка:** в `ChoiceTracker.kt` строки `83, 106, 256, 437` жёстко проверяют `origin == ChoiceOrigin.PC_REMOTE` (для `INELIGIBLE` / weight `0`) и строки `108, 257` — `origin == ChoiceOrigin.PHONE_TO_PC` (для `UNVERIFIED_REMOTE`). Если добавить `PHONE_REMOTE` или `PC_TO_PHONE` и передать их в замороженный `ChoiceTracker.kt`, удалённые выборы с телефона на ПК **ошибочно** пройдут квалификацию как локальные!
   - **Аддитивное решение без правки `copy`-файла (в Wave 1):** добавить `ChoiceOrigin.PC_LOCAL` в `PersonalizationModels.kt` (`adapt`) и `enum class HostDeviceKind { PHONE, PC }` в `Player.kt` (`adapt`). При `HostDeviceKind.PC`:
     - локальные выборы (`playSong`, `playQueue`, `startAt(automatic)`, `TrackChanged`, локальный `takeOver`) передают `ChoiceOrigin.PC_LOCAL` — в `ChoiceTracker.kt` они проходят как локальные (`PENDING` → `QUALIFIED`, вес `1.0`/`0.5`), и в `DesktopPersonalizationStore` корректно не отбрасываются (там фильтруется только `PC_REMOTE`);
     - входящие удалённые команды (`handleConnectCmdEnvelope set_queue` от другого устройства) продолжают передавать `ChoiceOrigin.PC_REMOTE` (`INELIGIBLE`, вес `0`, без снимка — эквивалент неквалифицируемого удалённого выбора на этом хосте);
     - исходящие удалённые команды с ПК на телефон и `handleConnectYield` передают `ChoiceOrigin.PHONE_TO_PC` (`UNVERIFIED_REMOTE`, вес `0` до подтверждения) — семантически «outgoing remote control».
   - **Развилка владельцу (раздел 5):** если для аналитической телеметрии нужны отдельные enum-значения `PHONE_REMOTE` и `PC_TO_PHONE` в таблице `choices`, потребуется явное решение перевести `ChoiceTracker.kt` из `copy` в `adapt`.
3. **[MoodPriorV2.kt](file:///C:/Users/milma/RiderProjects/xMusic/personalization/src/commonMain/kotlin/win/milmanart/xmusic/personalization/MoodPriorV2.kt), [HomeSessionCoordinator.kt](file:///C:/Users/milma/RiderProjects/xMusic/personalization/src/commonMain/kotlin/win/milmanart/xmusic/personalization/HomeSessionCoordinator.kt), [HomeFilterRanker.kt](file:///C:/Users/milma/RiderProjects/xMusic/personalization/src/commonMain/kotlin/win/milmanart/xmusic/personalization/HomeFilterRanker.kt) и [Telemetry.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/personalization/src/commonMain/kotlin/win/milmanart/xmusic/personalization/Telemetry.kt) = `copy`.**
   - **Аддитивное решение без правки `copy`-файлов:** создать новый класс `DesktopMoodScorer` в `apps/desktop`, который вызывает публичные методы `MoodPriorV2.mergeAccountBuckets(...)` и `MoodPriorV2.scoreBase(..., deviceKind = "desktop", focusMode = focusMode)` и подмешивает рассчитанные `moodProbs` в `HomeRecommendationUi` перед передачей в `App(homeRec = ...)` (именно `rec.moodProbs` читает `HomeFilterRanker.rank(titles, rec)`). Ограничение: `PredictionRecord.moodProbs` внутри `HomeSessionCoordinator` останется с `mobile`-приором, пока владелец не решит перевести `HomeSessionCoordinator.kt` в `adapt` (вынесено в раздел 5).
4. **[LocalFocus.kt](file:///C:/Users/milma/RiderProjects/xMusic/offload/src/commonMain/kotlin/win/milmanart/xmusic/offload/LocalFocus.kt), [MdxNative.kt (android)](file:///C:/Users/milmanart/RiderProjects/xMusic/audio/src/androidMain/kotlin/win/milmanart/xmusic/audio/MdxNative.kt), [AnswererHostLink.kt (android)](file:///C:/Users/milmanart/RiderProjects/xMusic/offload/src/androidMain/kotlin/win/milmanart/xmusic/offload/host/AnswererHostLink.kt) = `copy`.**
   - **Аддитивное решение (Wave 4):** не менять `LocalFocus.kt`; добавить новый субинтерфейс `DesktopLocalFocusControl : LocalFocus` в новом неманифестном файле `offload/src/commonMain/kotlin/win/milmanart/xmusic/offload/DesktopFocusControl.kt` и desktop-реализации `MdxNative.desktop.kt` / `AnswererHostLink.desktop.kt`.
5. **[UpdateCard.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/UpdateCard.kt) и [UpdateUi.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/update/UpdateUi.kt) = `copy`**, а также все существующие upstream-тесты (`AudioQualityPolicyTest`, `InnerTubePremiumTest`, `DownloadsTest`, `PlayerVolumeTest`, `QueueWindowTest`, `ServerResumeTest`, `PersonalizationCoreTest`, `HomeFilterRankerTest`, `ConnectHostTest`, `RemotePlaybackTest`).
   - **Аддитивное решение:** `DesktopUpdater` (Wave 5) никогда не эмитит `UpdateUi.State.PERMISSION` (только `ERROR` с текстом ошибки), поэтому `UpdateCard.kt` работает без изменений; все новые тесты кладутся в **новые** тестовые файлы.

---

## 2. Найденные баги, риски и пограничные случаи

Верифицированы непосредственно в коде на `main`:

1. **SMTC публикует чужое устройство ([DesktopIntegration.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopIntegration.kt#L297-L314)):** `mediaSessionState(ui, progress)` проверяет только `ui.current`, игнорируя `ui.remoteDevice != null`. Когда играет телефон, Windows SMTC захватывает системный оверлей на ПК и при нажатии аппаратной кнопки шлёт локальный `player.play()`.
2. **Персонализация на ПК маркирует локальный выбор как `PHONE_LOCAL` ([Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L800-L2212)):** 10 жёстких вхождений `ChoiceOrigin.PHONE_LOCAL` / `PHONE_TO_PC` / `PC_REMOTE`.
3. **Сломанные `repeat="one"` и `shuffle` при gapless-предзагрузке ([Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L1858-L1881), [Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L2196-L2216)):**
   - `maybePreload` всегда грузит `u.index + 1`, игнорируя `repeatMode` и `shuffleOn`.
   - `EngineEvent.TrackChanged` слепо делает `index = it.index + 1` вместо `n.queueIndex`, ломая переход при `repeat="one"`, `repeat="all"` на последнем треке и `shuffle=true`.
   - `setRepeat` / `setShuffle` и Connect-команды `set_repeat` / `set_shuffle` не вызывают `dropNext()`, оставляя устаревший `nxt` в `xcore`.
4. **Кнопка Next заблокирована на последнем треке при `repeat="all"` и `shuffle`:** [PlayerBar.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L283-L284), [L573-574](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L573-L574), [L1329-1330](file:///C:/Users/milmanart/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L1329-L1330) и [NowPlayingPane.kt](file:///C:/Users/milmanart/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/NowPlayingPane.kt#L317-L323) жёстко проверяют `ui.index + 1 < ui.queue.size`.
5. **Бесконечный цикл скипов и «повисший» `StreamLoader` ([Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L1745-L1750), [L1813-1826](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L1813-L1826)):**
   - В `startAt` нет счётчика `failedInRow` / тормоза `MAX_FAILED_IN_ROW = 3` — при потере сети плеер перебирает всю очередь до конца.
   - В `open()` обработчик `StreamLoader.onFatal` для не-login ошибок лишь шлёт toast и оставляет плеер в зависшем состоянии (не останавливает, не дропает `nxt`, не пропускает трек).
6. **Удалённый `play_next` ломает FIFO-порядок ([Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L2073-L2088)):** локальный `playNext` использует `nextInsertAt` ([L1094-1134](file:///C:/Users/milmanart/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L1094-L1134)), но `insertConnectItem` всегда вставляет в `u.index + 1`, переворачивая очередь при повторных удалённых `play_next`.
7. **Смена качества не применяется к текущему треку ([Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L385-L402), [L2034-2045](file:///C:/Users/milmanart/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L2034-L2045)):** `quality` только вызывает `dropNext()` и не переоткрывает текущий трек с сохранением позиции; `EngineEvent.Buffering` ([L2255](file:///C:/Users/milmanart/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L2255)) только пишет лог и не вызывает `audioNetwork.stall(...)` при `>= 2` заиканиях.
8. **Connect-передача и очередь ([Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L681-L685), [L1905-1920](file:///C:/Users/milmanart/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L1905-L1920), [L1994-2000](file:///C:/Users/milmanart/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L1994-L2000), [L2135-2183](file:///C:/Users/milmanart/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L2135-L2183)):**
   - `publishState` и `handleConnectYield` теряют `context` (`"radio"` / `null`), а `set_queue` не восстанавливает `radioFor` при `context == "radio"`.
   - `launchRadio` не имеет счётчика поколения (`radioGeneration`) — запоздалый ответ предыдущего радио может дописаться в новую очередь.
   - `handleConnectTake` возвращает `false`, если `state.trackId` отсутствует в `queue.items`, вместо синтеза однотрековой очереди с последующим дообогащением метаданных.
   - `connectQueueWindow` останавливает сжатие на `CONNECT_QUEUE_MIN_ITEMS = 20`, даже если сериализованный JSON всё ещё превышает `CONNECT_QUEUE_MAX_BYTES = 200_000`.
9. **Пробелы `:net` ([InnerTube.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/InnerTube.kt#L550-L576), [L792-815](file:///C:/Users/milmanart/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/InnerTube.kt#L792-L815), [L901](file:///C:/Users/milmanart/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/InnerTube.kt#L901)):**
   - `isClientHealthy` / `recordClientFail` применяются только к auth-клиентам, но не к guest-клиентам (`VISIONOS`, `ANDROID_VR`).
   - `adWaitMs` не проверяет `config.adTimeOffset.offsetStartMilliseconds == 0` и не ограничивает ожидание `30_000 ms` (как в [resolver.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/providers/resolver.py#L375)).
   - Нет LRU-кэша потоков, in-flight дедупликации и `warm(videoId)`.
   - `remix()` бросает `InnerTubeException` при HTTP 401 без вызова колбэка истечения сессии (`onUnauthorized`).
   - Нет методов `accountInfo()` (`account/account_menu`) и `probePremium()`.
10. **Пробелы `native/xcore` ([engine.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/engine.cpp#L112-L128), [L762](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/engine.cpp#L762), [L799](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/engine.cpp#L799)):**
    - Нет `ma_context` для перечисления и выбора WASAPI-устройств вывода.
    - `output_latency_ms()` возвращает `-1` на всех не-Android платформах (на Windows нужно читать WASAPI latency + период + EQ delay).
    - Watchdog проверяет только `!ma_device_is_started(&dev_)` — при «тихом зависании» WASAPI-колбэка (BT/USB/sleep) воспроизведение молчит бесконечно.
    - Нет C++ FIR EQ и реального конвейера DSP вне `data_cb`.
11. **Пробелы Windows Shell ([WindowsIntegration.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/WindowsIntegration.kt#L252-L370), [DesktopShortcuts.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/DesktopShortcuts.kt#L48-L58)):**
    - `parseHotkey` требует `>= 2` частей и `mods != 0` — отклоняет голые `MediaPlayPause`/`MediaNext`/`MediaPrev`/`MediaStop` и `F1..F24`, а также не знает `esc`/`backspace`/`insert`/`delete`/`home`/`end`/`pageup`/`pagedown`/`pause`.
    - `WindowsGlobalHotkeys.register` откатывает все хоткеи при конфликте одного (например, если системная медиа-клавиша уже занята).
    - Нет 150 ms дедупликации между `RegisterHotKey(Media*)` и SMTC.
    - Нет `DwmSetWindowAttribute(20/19)` для тёмного заголовка окна.
    - Внешние ссылки открываются напрямую через `LocalUriHandler` без allowlist `http://`/`https://`.
    - `shortcutKeyOf(event.key)` в [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt#L603) не учитывает кириллицу `Ctrl+а` (RU-раскладка).
12. **Баг в [OffloadClient.kt](file:///C:/Users/milma/RiderProjects/xMusic/offload/src/commonMain/kotlin/win/milmanart/xmusic/offload/OffloadClient.kt#L156-L158) (для Wave 4):** `focusBadge()` захардкодил `"НПУ · ..."` / `"NPU · ..."` для `Downloading`/`Loading`/`Compiling`, что неверно на Windows GPU/CPU.

---

## 3. Детальный исполнимый план

### 3.1 Roadmap волн (Wave 1 .. Wave 5 + опциональная Wave 6)

**Правило инвариантности волн:** внутри каждой волны каждый изменяемый и новый файл принадлежит **ровно одному** пакету (пересечение множеств файлов = ∅), и каждый пакет компилируется и проходит тесты **изолированно** поверх результата предыдущей волны.

```mermaid
flowchart TD
    M["main 2555f26 + W8"] --> W1A["Wave 1: W1-A\nNative Audio Core\nP6.3 + P8 + R2-watchdog"]
    M --> W1B["Wave 1: W1-B\nPlayer & Personalization\nR0-origin + R2-player + canNext"]
    M --> W1C["Wave 1: W1-C\nNet & Auth Core\nR1/P9 + R2-net + Deno"]
    M --> W1D["Wave 1: W1-D\nWin Shell & Mood Scorer\nR0-SMTC/Mood + R6-core"]

    W1A --> W2A["Wave 2a: W2-A\nShared UI Parity\nApp/Pages/ConnectViews/Design"]
    W1B --> W2A
    W1C --> W2A
    W1D --> W2A

    W2A --> W2B["Wave 2b: W2-B\nDesktop Wiring\nDesktopGraph/Main/SettingsCard"]

    W2B --> W3A["Wave 3a: W3-A\nR3 AAC/MP4 + Quality Popover\nxcore/net/player/PlayerBar"]
    W2B --> W3B["Wave 3a: W3-B\nR4a Track Metadata Repair\n+ Per-Row Likes (UI/net/cache)"]
    W3A --> W3C["Wave 3b: W3-C\nR7 Offline Library\nminiaudio decode + Folder Scanner"]

    W2B --> W4A["Wave 4a: W4-A\nP10a Focus Worker + DirectML\nnative/win_focus_worker + :ml"]
    W2B --> W4B["Wave 4a: W4-B\nP10b WebRTC JNI + Host\nnative/win_rtc + :offload/desktop"]
    W4A --> W4C["Wave 4b: W4-C\nR5 Focus Integration\nDesktopGraph/Pages/PlayerBar"]
    W4B --> W4C

    W3C --> W5A["Wave 5a: W5-A\nR8a Launcher + Installer + Shell"]
    W4C --> W5A
    W5A --> W5B["Wave 5b: W5-B\nR8b Updater + Relaunch + Soak"]

    W5B -. "owner decision" .-> W6["Wave 6 (opt): R9a Discord RPC\n+ R4b TrackVideo"]
```

#### Карта владения хотспотами по волнам (строго 1 владелец в волне)

| Хотспот | Wave 1 | Wave 2a | Wave 2b | Wave 3a | Wave 3b | Wave 4a | Wave 4b | Wave 5a | Wave 5b |
|---|---|---|---|---|---|---|---|---|---|
| `native/xcore/src/engine.cpp` | **W1-A** | — | — | — | — | — | — | — | — |
| `native/xcore/src/track.cpp` | — | — | — | **W3-A** | **W3-C** | — | — | — | — |
| `net/.../InnerTube.kt` | **W1-C** | — | — | **W3-A** | — | — | — | — | — |
| `player/.../Player.kt` | **W1-B** | — | — | **W3-A** | — | — | — | — | — |
| `ui/.../PlayerBar.kt` | **W1-B** | — | — | **W3-A** | — | — | **W4-C** | — | — |
| `ui/.../App.kt` | — | **W2-A** | — | — | — | — | **W4-C** | — | — |
| `ui/.../Pages.kt` | — | **W2-A** | — | — | — | — | **W4-C** | — | — |
| `ui/.../ConnectViews.kt` | — | **W2-A** | — | — | — | — | — | — | — |
| `apps/desktop/.../DesktopGraph.kt` | — | — | **W2-B** | — | **W3-C** | — | **W4-C** | — | **W5-B** |
| `apps/desktop/.../Main.kt` | — | — | **W2-B** | — | — | — | — | **W5-A** | **W5-B** |
| `apps/desktop/build.gradle.kts` | — | — | — | — | — | — | **W4-C** | **W5-A** | — |

**Почему именно такой состав Wave 1:**
Все 4 пакета Wave 1 (`W1-A`, `W1-B`, `W1-C`, `W1-D`) **на 100% независимы** по файлам и компиляции, добавляют **0 новых внешних зависимостей**, не трогают ни одного `mode=copy` файла, закрывают все блокеры R0, основную часть R1/P9, весь R2, всё аудио-ядро P6.3+P8 и всё ядро Windows Shell R6. После их параллельного слияния Wave 2a/2b быстро и без конфликтов подключает их в `App`/`Pages`/`DesktopGraph`/`Main`.

---

### 3.2 Полная детальная спецификация Wave 1 (worker-ready)

#### Decisions (зафиксированные решения для всех воркеров Wave 1)

1. **Новые сторонние зависимости:** **0**. Используются только существующие библиотеки в `gradle/libs.versions.toml` (`jna-platform`, `ktor-client-*`, `kotlinx-serialization-json`, `kotlinx-coroutines-*`), стандартный JDK (`com.sun.net.httpserver.HttpServer`, `javax.crypto`), `miniaudio` и Windows SDK (`audioclient.h`, `dwmapi.dll`, `advapi32.dll`).
2. **Политика `upstream-manifest.json`:** запрещено редактировать любые файлы с `mode=copy`. Любой новый метод в `interface AudioEngine` обязан иметь default-реализацию (чтобы `AudioEngine.ios.kt` оставался неизменным). Все новые тесты кладутся в новые файлы (кроме неманифестного `DesktopIntegrationOsTest.kt`).
3. **Ключи `Prefs` (зафиксированы окончательно для совместимости с Wave 2):**
   - `audio.device` — строка stable device ID (`""` или отсутствует = системное устройство по умолчанию).
   - `audio.eq_preset` — один из `EqPresets`: `flat` (default), `clarity`, `bass`, `loud`, `vocal`, `acoustic`, `electronic`, `custom`.
   - `audio.eq_custom` — 10 значений dB через запятую (`EqProfile.serializeGains()`, default `0,0,0,0,0,0,0,0,0,0`).
   - `hotkeys.enabled` — `"1"` / `"0"` (существующий ключ).
   - `hotkeys.media_keys` — `"1"` (default при отсутствии ключа) / `"0"`.
   - `hotkeys.play_pause`, `hotkeys.next`, `hotkeys.prev`, `hotkeys.instrumental` (default `Ctrl+Alt+V`), `hotkeys.volume_up`, `hotkeys.volume_down` — строки комбинаций (`""` = не назначено).
4. **Договорённость по `ChoiceOrigin` (без правки `copy`-файла `ChoiceTracker.kt`):**
   - В `PersonalizationModels.kt` (`adapt`) добавить `PC_LOCAL` в `enum class ChoiceOrigin { PHONE_LOCAL, PHONE_TO_PC, PC_REMOTE, PC_LOCAL }`.
   - В `Player.kt` (`adapt`) добавить `enum class HostDeviceKind { PHONE, PC }` и параметр конструктора `private val hostDeviceKind: HostDeviceKind = HostDeviceKind.PHONE` (значение по умолчанию сохраняет 100% совместимость с Android и всеми существующими тестами).
   - Хелперы внутри `Player`: `private fun localOrigin() = if (hostDeviceKind == HostDeviceKind.PC) ChoiceOrigin.PC_LOCAL else ChoiceOrigin.PHONE_LOCAL`; исходящие удалённые команды/yield по-прежнему передают `ChoiceOrigin.PHONE_TO_PC` (`UNVERIFIED_REMOTE`); входящий `set_queue` от другого устройства — `ChoiceOrigin.PC_REMOTE` (`INELIGIBLE`).
5. **Договорённость по FIR EQ в `xcore` (P8):**
   - Расчёт 4096-tap FIR-ядра выполняется в Kotlin через уже существующий `EqFirDesigner.design(gainsDb, sampleRate, EqFirDesigner.DEFAULT_TAPS)` — в C++ формулы кривой не дублируются.
   - `xcore` принимает готовый массив `float` через `xc_engine_set_eq_ir(xc_engine* e, const float* taps, int32_t count)` (`taps == NULL || count == 0` → flat bypass с 50 ms кроссфейдом).
   - `data_cb` в `engine.cpp` **никогда** не берёт мьютексы, не аллоцирует память, не вызывает FFT и не делает системных вызовов.
   - Пока EQ выключен (`!eq_active`), `data_cb` идёт по старому прямому пути с нулевой доп. задержкой. При включённом EQ `data_cb` передаёт выход микшера через lock-free SPSC-кольцо `eq_in_ring_` в выделенный поток `eq_thread_` (`xcore-eq`, overlap-add radix-2 FFT N=8192, блок B=2048, кроссфейд 50 ms на time-aligned dry/wet) и забирает обработанный PCM из lock-free SPSC-кольца `eq_out_ring_`.
   - `output_latency_ms()` на Windows (WASAPI) читает `IAudioClient::GetStreamLatency` (fallback: `internalPeriodSizeInFrames * internalPeriods * 1000 / sr`), прибавляет текущую задержку EQ-конвейера (заполнение колец + `(taps - 1) / 2` фреймов при активном EQ) и ограничивает в `0..2000` ms.
6. **UI-строки RU/EN (настоящая кириллица, единый стиль `tr(ru, en)`):**
   - `DesktopGoogleAuth`:
     - Успех в HTML-ответе браузера: `tr("Вход выполнен — вкладку можно закрыть", "Signed in — you can close this tab")`
     - Ошибка/отмена в HTML: `tr("Ошибка входа — вернитесь в xMusic", "Sign-in failed — return to xMusic")`
     - Сообщения исключений: `tr("Вход отменён", "Sign-in cancelled")`, `tr("Время ожидания входа истекло", "Sign-in timed out")`, `tr("OAuth не настроен", "Google sign-in is not configured")`, `tr("Не удалось запустить локальный сервер входа", "Could not start the local sign-in server")`.
   - `DesktopYouTubeAuth`:
     - Истечение сессии (401): `tr("Сессия YouTube Music истекла — войдите снова", "YouTube Music session expired — sign in again")`
     - Нет кук: `tr("Куки YouTube Music не найдены или неполные", "YouTube Music cookies are missing or incomplete")`
     - Успешная QR-синхронизация: `tr("YouTube Music синхронизирован", "YouTube Music synced")`
   - `DesktopJsSolver`:
     - Причина недоступности Deno: `tr("Deno не найден — вход в YouTube Music работает в ограниченном режиме", "Deno was not found — YouTube Music sign-in runs in limited mode")`
   - `Player` (R2 brake):
     - После 3 подряд ошибок резолва/потока: `tr("Воспроизведение остановлено после нескольких ошибок подряд", "Playback stopped after consecutive track errors")`
   - `DesktopIntegration` (R6 hotkeys):
     - Частичный конфликт: `tr("Заняты другим приложением: %s", "Already in use by another app: %s")`
7. **Межпакетный шов `warmTrack` (W1-B ↔ W1-C):**
   - Чтобы `W1-B` и `W1-C` компилировались параллельно без взаимных зависимостей, `W1-B` добавляет в `Player` колбэк `var streamWarmer: (suspend (videoId: String, quality: Quality, tier: AudioTier) -> Unit)? = null` и метод `fun warmTrack(videoId: String)` (с отменой предыдущей задачи и дедупликацией по `videoId`), а `W1-C` добавляет `suspend fun warm(videoId: String, quality: Quality, tier: AudioTier)` в `InnerTube`. В Wave 2b `DesktopGraph` связывает их одной строкой: `p.streamWarmer = { vid, q, tier -> yt.warm(vid, q, tier) }`.

---

#### Пакет W1-A: Native Audio Core (P6.3 Device Selection + WASAPI `output_latency_ms` + R2 Watchdog + P8 FIR EQ DSP/JNI + `:audio` API)

**Эксклюзивный список файлов (18 файлов; 0 `mode=copy`):**
- Изменяемые (14):
  1. [native/xcore/CMakeLists.txt](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/CMakeLists.txt)
  2. [native/xcore/include/xcore.h](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/include/xcore.h)
  3. [native/xcore/src/engine.h](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/engine.h)
  4. [native/xcore/src/engine.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/engine.cpp)
  5. [native/xcore/src/xcore.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/xcore.cpp)
  6. [native/xcore/desktop/xcore_jni_desktop.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/desktop/xcore_jni_desktop.cpp)
  7. [native/xcore/android/xcore_jni.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/android/xcore_jni.cpp)
  8. [native/xcore/tests/xcore_tests.cpp](file:///C:/Users/milmanart/xMusic) → [native/xcore/tests/xcore_tests.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/tests/xcore_tests.cpp)
  9. [audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/AudioEngine.kt](file:///C:/Users/milma/RiderProjects/xMusic/audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/AudioEngine.kt)
  10. [audio/src/desktopMain/kotlin/win/milmanart/xmusic/audio/XCoreNative.kt](file:///C:/Users/milma/RiderProjects/xMusic/audio/src/desktopMain/kotlin/win/milmanart/xmusic/audio/XCoreNative.kt)
  11. [audio/src/desktopMain/kotlin/win/milmanart/xmusic/audio/AudioEngine.desktop.kt](file:///C:/Users/milma/RiderProjects/xMusic/audio/src/desktopMain/kotlin/win/milmanart/xmusic/audio/AudioEngine.desktop.kt)
  12. [audio/src/androidMain/kotlin/win/milmanart/xmusic/audio/XCoreNative.kt](file:///C:/Users/milma/RiderProjects/xMusic/audio/src/androidMain/kotlin/win/milmanart/xmusic/audio/XCoreNative.kt)
  13. [audio/src/androidMain/kotlin/win/milmanart/xmusic/audio/AudioEngine.android.kt](file:///C:/Users/milma/RiderProjects/xMusic/audio/src/androidMain/kotlin/win/milmanart/xmusic/audio/AudioEngine.android.kt)
  14. [apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/UnavailableAudioEngine.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/UnavailableAudioEngine.kt)
- Новые (4):
  15. `native/xcore/src/eq_fir.h`
  16. `native/xcore/src/eq_fir.cpp`
  17. `audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/AudioOutputDevice.kt`
  18. `audio/src/desktopTest/kotlin/win/milmanart/xmusic/audio/XCoreEqDeviceTest.kt`

**Пошаговая инструкция:**
1. **C ABI ([xcore.h](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/include/xcore.h), [xcore.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/xcore.cpp)):**
   - Добавить структуру `xc_output_device`:
     ```c
     #define XC_DEVICE_ID_MAX 256
     #define XC_DEVICE_NAME_MAX 256
     typedef struct xc_output_device {
         char id[XC_DEVICE_ID_MAX];
         char name[XC_DEVICE_NAME_MAX];
         int32_t is_default;
     } xc_output_device;
     ```
   - Добавить функции:
     - `int32_t xc_engine_list_output_devices(xc_engine* e, xc_output_device* out, int32_t cap);`
     - `int xc_engine_set_output_device(xc_engine* e, const char* device_id);`
     - `int xc_engine_set_eq_ir(xc_engine* e, const float* taps, int32_t count);`
   - Реализовать прокси-вызовы в `xcore.cpp` с проверкой `e == nullptr` → `XC_ERR_ARG`.
2. **FIR EQ DSP (`native/xcore/src/eq_fir.h`, `native/xcore/src/eq_fir.cpp`, `CMakeLists.txt`):**
   - Добавить `src/eq_fir.cpp` в `XCORE_SOURCES` в `CMakeLists.txt`.
   - Класс `xc::EqFir`:
     - Параметры: `kBlock = 2048` фреймов, `kMaxTaps = 4096`, `kFftSize = 8192` (`kBlock + kMaxTaps - 1 = 6143 <= 8192`).
     - Превычисленные таблицы bit-reversal и twiddle-факторов для 8192-точечного комплексного итеративного radix-2 FFT в конструкторе (никаких динамических аллокаций в `process_block`).
     - Методы:
       - `bool set_ir(const float* taps, int32_t count, int32_t sample_rate);` — проверяет `count == 0` (disable) или степень двойки в `[64..4096]` и конечность всех значений (`std::isfinite`). При `count > 0` делает zero-pad до `kFftSize` и forward FFT в слот спектра `H_target_`; запускает кроссфейд `xfade_len_ = max(1, sample_rate * 50 / 1000)` (2400 фреймов при 48 kHz) между `H_cur_` и `H_target_` (при переходе из bypass использует единичный импульс в позиции `half = count / 2` как `H_cur_` для time-aligned кроссфейда без гребенчатого фильтра!).
       - `void reset();` — обнуляет буферы overlap-add (`ola_l_`, `ola_r_`, `ola_prev_l_`, `ola_prev_r_`), сбрасывает незавершённый кроссфейд.
       - `void process_block(const float* in_interleaved, float* out_interleaved);` — обрабатывает ровно `kBlock` (2048) стереофреймов: при активном кроссфейде вычисляет оба фильтра `H_cur_` и `H_target_` (или time-aligned delay на `half` фреймов для bypass) и смешивает линейной рампой по фреймам; по завершении рампы переводит `H_cur_ = H_target_`, а при переходе в bypass выставляет `active_ = false`.
       - `bool active() const`, `int32_t group_delay_frames() const` (`active_ ? (taps_ - 1) / 2 : 0`).
3. **Engine: `ma_context`, WASAPI device selection, latency, 3s watchdog, lock-free EQ pipeline ([engine.h](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/engine.h), [engine.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/engine.cpp)):**
   - **Контекст и устройства (P6.3):**
     - Добавить в `Engine` поля `ma_context ctx_{}`, `bool ctx_inited_ = false`, `std::string selected_device_id_` (под `mu_`).
     - Метод `ensure_context_locked()` инициализирует `ma_context_init(nullptr, 0, nullptr, &ctx_)` один раз; в `~Engine()` после `stop_locked()` вызывает `ma_context_uninit(&ctx_)`.
     - Вспомогательная функция `encode_device_id(ma_backend backend, const ma_device_id& id)`:
       - `ma_backend_wasapi`: `WideCharToMultiByte(CP_UTF8, 0, id.wasapi, -1, ...)` под `#ifdef _WIN32`.
       - `ma_backend_coreaudio`: `id.coreaudio`.
       - Прочие бэкенды: hex-кодировка `sizeof(ma_device_id)` байт.
     - `list_output_devices(xc_output_device* out, int32_t cap)`: под `mu_` вызывает `ensure_context_locked()` + `ma_context_get_devices(&ctx_, &play, &nplay, nullptr, nullptr)` и заполняет `out[0..min(cap, nplay))`. Возвращает `nplay`.
     - `set_output_device(const char* device_id)`: под `mu_` нормализует `nullptr`/пустую строку в `""`. Если строка изменилась, сохраняет `selected_device_id_`. Если `running_.load()`, вызывает `stop_locked()` и `start_locked()` (позиция и `cb_.cur`/`cb_.state` сохраняются). Если сохранённый `selected_device_id_` не найден среди текущих устройств в `start_locked()`, логирует предупреждение и открывает системное устройство по умолчанию (`cfg.playback.pDeviceID = nullptr`) — без падения.
     - В `start_locked()` передавать `&ctx_` вместо `nullptr` в `ma_device_init(&ctx_, &cfg, &dev_)`.
   - **WASAPI `output_latency_ms()`:**
     - Под `#if defined(_WIN32)` подключить `<audioclient.h>`.
     - В `Engine::output_latency_ms()` с `std::unique_lock<std::mutex> lk(mu_, std::try_to_lock)`: при `dev_inited_ && running_.load() && dev_.pContext && dev_.pContext->backend == ma_backend_wasapi`:
       - Попробовать `IAudioClient* client = reinterpret_cast<IAudioClient*>(dev_.wasapi.pAudioClient);` → `REFERENCE_TIME hns = 0; HRESULT hr = client->GetStreamLatency(&hns);`.
       - Базовая задержка: `base_ms = (SUCCEEDED(hr) && hns > 0) ? (hns / 10000) : 0` + `period_ms = (dev_.playback.internalPeriodSizeInFrames * 1000LL) / sr`. Если `base_ms == 0`, взять `period_ms * std::max<uint32_t>(1u, dev_.playback.internalPeriods)`.
       - Прибавить `eq_latency_ms_.load(std::memory_order_relaxed)`. Ограничить в `0..2000`, сохранить в `latency_ms_`.
     - Под `#if defined(__ANDROID__)` прибавлять `eq_latency_ms_.load(std::memory_order_relaxed)` к вычисленному AAudio `ms` (если `ms >= 0`), зажимая в `0..2000`.
   - **3-секундный watchdog зависшего колбэка (R2):**
     - Добавить поля `uint64_t wd_last_gen_ = 0`, `int64_t wd_last_progress_ms_ = 0`, `int wd_reopens_ = 0`, `int64_t wd_next_try_ms_ = 0` и константы `kSilentWatchdogMs = 3000`, `kMaxWatchdogReopens = 3`.
     - В `housekeeping_locked()`: если `running_.load() && dev_inited_ && !pub_silent_.load() && pub_state_.load() == XC_PLAYING` (и не `test_no_device`), сравнивать `sh_->gen.load(acquire)` с `wd_last_gen_`. При заморозке `>= 3000 ms` и `now >= wd_next_try_ms_`: до 3 попыток с backoff `1000ms << (wd_reopens_ - 1)` вызывать `stop_locked(); start_locked()`. После 3 неудач — `cb_.state = XC_PAUSED; cb_.fade = 0.f; publish(); push_event(XC_EV_DEVICE_ERROR, XC_ERR_DEVICE, pub_track_id_.load())`. При успешном прогрессе `sh_->gen` сбрасывать `wd_reopens_ = 0`.
     - Добавить `#ifdef XCORE_ENABLE_TEST_NO_DEVICE` хук `test_run_housekeeping_at(int64_t fake_now_ms)` (или инъекцию часов `now_ms_fn_`), чтобы детерминированно тестировать watchdog за миллисекунды.
   - **Lock-free EQ-поток в `Engine` (P8):**
     - Вынести текущее тело `Engine::render(float* out, uint32_t frames)` в `render_mixer(float* out, uint32_t frames)`.
     - Добавить lock-free SPSC-кольца на float-стереофреймах (power-of-two `kEqRingFrames = 16384`, фиксированный массив без heap в `data_cb`): `eq_in_ring_`, `eq_out_ring_`, атомарные флаги `eq_enabled_{false}`, `eq_bypass_ready_{true}`, `eq_reset_req_{0}`, `eq_latency_ms_{0}`, а также поток `eq_thread_` (`xcore-eq`) и защищённый `eq_cfg_mu_` pending-IR буфер (читается ТОЛЬКО потоком `eq_thread_`, **никогда** `data_cb`!).
     - В `Engine::render(float* out, uint32_t frames)`:
       1. Если `!eq_enabled_.load(acquire) && eq_bypass_ready_.load(acquire)`: напрямую `render_mixer(out, frames); return;`.
       2. Иначе: отрендерить чанками по `<= kChunk` через `render_mixer(tmp_raw_, n)` и записать в `eq_in_ring_`; прочитать `frames` стереофреймов из `eq_out_ring_` в `out` (при нехватке — дозаполнить нулями и инкрементировать `underruns_` только если `pub_state_ == XC_PLAYING && !pub_buffering_`).
     - Поток `eq_thread_`: когда `!eq_enabled_ && eq_bypass_ready_`, спит на `eq_cv_` до смены IR или `quit_`. Когда активен: применяет новый IR из pending-буфера (под `eq_cfg_mu_`), при смене `eq_reset_req_` (после seek/track-switch) очищает `eq_in_ring_` / `eq_out_ring_` и вызывает `eq_fir_.reset()`, затем пока в `eq_in_ring_` есть `>= 2048` фреймов — прогоняет `eq_fir_.process_block` и кладёт результат в `eq_out_ring_`, обновляя `eq_latency_ms_` = `(in_avail + out_avail + eq_fir_.group_delay_frames()) * 1000 / sample_rate_`. Когда `eq_fir_.active()` стал `false` после кроссфейда в flat — выставляет `eq_bypass_ready_.store(true, release)`.
     - При `SetTrack` / `Seek` в `apply()` инкрементировать `eq_reset_req_.fetch_add(1, release)`.
4. **JNI и `:audio` ([xcore_jni_desktop.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/desktop/xcore_jni_desktop.cpp), [xcore_jni.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/android/xcore_jni.cpp), [AudioEngine.kt](file:///C:/Users/milma/RiderProjects/xMusic/audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/AudioEngine.kt), [AudioOutputDevice.kt](file:///C:/Users/milma/RiderProjects/xMusic/audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/AudioOutputDevice.kt), [XCoreNative.kt](file:///C:/Users/milma/RiderProjects/xMusic/audio/src/desktopMain/kotlin/win/milmanart/xmusic/audio/XCoreNative.kt), [AudioEngine.desktop.kt](file:///C:/Users/milma/RiderProjects/xMusic/audio/src/desktopMain/kotlin/win/milmanart/xmusic/audio/AudioEngine.desktop.kt), [AudioEngine.android.kt](file:///C:/Users/milma/RiderProjects/xMusic/audio/src/androidMain/kotlin/win/milmanart/xmusic/audio/AudioEngine.android.kt), [UnavailableAudioEngine.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/UnavailableAudioEngine.kt)):**
   - Новый файл `AudioOutputDevice.kt`:
     ```kotlin
     package win.milmanart.xmusic.audio
     data class AudioOutputDevice(val id: String, val name: String, val isDefault: Boolean = false)
     ```
   - В `AudioEngine.kt` добавить **методы с реализациями по умолчанию** (обязательно для `copy`-файла `AudioEngine.ios.kt`!):
     - `fun listOutputDevices(): List<AudioOutputDevice> = emptyList()`
     - `fun setOutputDevice(deviceId: String?): Boolean = false`
     - `fun setEqTaps(taps: FloatArray?): Boolean = false`
     - `fun setEqProfile(profile: EqProfile, sampleRate: Int = 48_000): Boolean = setEqTaps(if (profile.isFlat) null else EqFirDesigner.design(profile.gainsDb, sampleRate, EqFirDesigner.DEFAULT_TAPS))`
   - В `XCoreNative.kt` (и desktop, и android) + `xcore_jni_desktop.cpp` + `xcore_jni.cpp`:
     - `external fun engineListOutputDevices(e: Long): Array<String>` — возвращает плоский массив троек `[id, name, "1"|"0", ...]` (простой JNI без кастомных FindClass-сигнатур, минимальный риск ошибок ProGuard/R8!).
     - `external fun engineSetOutputDevice(e: Long, deviceId: String?): Int`
     - `external fun engineSetEqIr(e: Long, taps: FloatArray?): Int`
   - Реализовать `listOutputDevices()`, `setOutputDevice(deviceId)`, `setEqTaps(taps)` в `AudioEngine.desktop.kt` (под `synchronized(lock)`, проверка `h != 0L`) и `setEqTaps(taps)` в `AudioEngine.android.kt` (на Android `listOutputDevices`/`setOutputDevice` оставляют default или возвращают пустой список / `false`).
   - `UnavailableAudioEngine.kt`: явно убедиться, что `listOutputDevices()` возвращает `emptyList()`, `setOutputDevice`/`setEqTaps` возвращают `false` (не бросают).

**Тесты W1-A:**
- C++ ([xcore_tests.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/tests/xcore_tests.cpp)):
  - `test_eq_fir_flat_and_gain_accuracy`: `EqFir` на синусоидах 62 Hz / 1 kHz / 8 kHz с пресетом `bass` (+6/+4 dB низ, 0 dB верх) даёт отклонение амплитуды в пределах `±0.5 dB` от `EqFirDesigner.idealResponseDb` (с учётом preamp `-6 dB`), а после `set_ir(nullptr, 0)` возвращает `active() == false`.
  - `test_eq_fir_crossfade_no_click`: смена кривой во время непрерывной синусоиды 440 Hz даёт max sample-to-sample jump `< 0.15` (без щелчка/разрыва).
  - `test_eq_fir_rejects_invalid_taps`: `count = 3000` (не степень двойки), `NaN`/`Inf` → `XC_ERR_ARG`, прежний фильтр не испорчен.
  - `test_silent_watchdog_reopens_and_caps`: при `running=true`, `pub_state=XC_PLAYING`, `!pub_silent`, замороженном `sh_->gen` > 3000 ms watchdog пытается переоткрыть устройство с backoff и после 3 неудач эмитит `XC_EV_DEVICE_ERROR` и ставит `XC_PAUSED`.
- JVM JNI (`audio/src/desktopTest/kotlin/win/milmanart/xmusic/audio/XCoreEqDeviceTest.kt`):
  - `listOutputDevicesReturnsWellFormedEntriesAndNoThrow`: на Windows список не падает, у каждого элемента непустые `id`/`name`, не более одного `isDefault = true`.
  - `setOutputDeviceUnknownFallsBackCleanly`: `setOutputDevice("non-existent-device-id")` не падает, `setOutputDevice(null)` возвращает `true`.
  - `setEqProfileAppliesAndClearsWithoutError`: `setEqProfile(EqProfile.preset(EqPresets.BASS))` → `true`, `setEqProfile(EqProfile.preset(EqPresets.FLAT))` → `true`, `setEqTaps(FloatArray(123))` → `false`, повторный вызов после `close()` → `false` (no crash).

---

#### Пакет W1-B: Playback & Personalization Core (R0 `ChoiceOrigin.PC_LOCAL` + R2 `Player`/`QueueWindow`/`StreamLoader` + R2 UI `canNext`)

**Эксклюзивный список файлов (13 файлов; 0 `mode=copy`):**
- Изменяемые (6):
  1. [personalization/src/commonMain/kotlin/win/milmanart/xmusic/personalization/PersonalizationModels.kt](file:///C:/Users/milma/RiderProjects/xMusic/personalization/src/commonMain/kotlin/win/milmanart/xmusic/personalization/PersonalizationModels.kt)
  2. [player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt)
  3. [player/src/commonMain/kotlin/win/milmanart/xmusic/player/QueueWindow.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/QueueWindow.kt)
  4. [player/src/commonMain/kotlin/win/milmanart/xmusic/player/StreamLoader.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/StreamLoader.kt)
  5. [ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt)
  6. [ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/NowPlayingPane.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/NowPlayingPane.kt)
- Новые (7):
  7. `player/src/commonTest/kotlin/win/milmanart/xmusic/player/PlayerDesktopOriginTest.kt`
  8. `player/src/commonTest/kotlin/win/milmanart/xmusic/player/PlayerRepeatShuffleGaplessTest.kt`
  9. `player/src/commonTest/kotlin/win/milmanart/xmusic/player/PlayerFailureBrakeTest.kt`
  10. `player/src/commonTest/kotlin/win/milmanart/xmusic/player/PlayerRequalityNowTest.kt`
  11. `player/src/commonTest/kotlin/win/milmanart/xmusic/player/PlayerRadioAndTakeTest.kt`
  12. `player/src/commonTest/kotlin/win/milmanart/xmusic/player/QueueWindowBytesTest.kt`
  13. `ui/src/desktopTest/kotlin/win/milmanart/xmusic/ui/CanNextPolicyTest.kt`

**Пошаговая инструкция:**
1. **`PersonalizationModels.kt` (R0):**
   - Расширить `ChoiceOrigin`: `enum class ChoiceOrigin { PHONE_LOCAL, PHONE_TO_PC, PC_REMOTE, PC_LOCAL }` (сохраняет обратную сериализацию для всех существующих значений).
2. **`Player.kt` — `HostDeviceKind` (R0):**
   - Добавить `enum class HostDeviceKind { PHONE, PC }` в `package win.milmanart.xmusic.player`.
   - В конструктор `Player` добавить параметр с дефолтом: `private val hostDeviceKind: HostDeviceKind = HostDeviceKind.PHONE`.
   - Заменить 6 локальных вызовов `ChoiceOrigin.PHONE_LOCAL` (L800, L856, L1708, L2180, L2209) на `localOrigin()`.
3. **`Player.kt` — `repeat`/`shuffle`/gapless (R2):**
   - Добавить `val queueIndex: Int` в `private class Slot` (хранит целевой индекс в `queue` на момент создания слота).
   - Выделить чистую функцию `internal fun nextIndexFor(size: Int, index: Int, repeatMode: String, shuffleOn: Boolean, randomInt: (Int) -> Int = { Random.nextInt(it) }): Int?`:
     - `size <= 0` → `null`
     - `repeatMode == "one"` → `index.coerceIn(0, size - 1)`
     - `shuffleOn && size > 1` → случайный индекс из `(0 until size) - index`
     - `index + 1 < size` → `index + 1`
     - `repeatMode == "all"` → `0`
     - иначе `null`.
   - В `maybePreload`: вычислять `nextIdx`:
     - если `repeatMode == "one"` → `u.index`;
     - если `shuffleOn` → не предзагружать случайный индекс заранее (`return`), чтобы не расходиться с рандомом, ИЛИ предвыбрать детерминированный `plannedShuffleNext: Int?` (рекомендуется `plannedShuffleNext: Int?` — сбрасывается при смене очереди/трека/`setShuffle(false)`/`dropNext()`, тогда даже при `shuffle=true` сохраняется gapless!).
     - иначе `if (u.index + 1 < u.queue.size) u.index + 1 else if (repeatMode == "all" && u.queue.isNotEmpty()) 0 else null`.
     - Сохранять `queueIndex = nextIdx` в `Slot`.
   - В `EngineEvent.TrackChanged`: устанавливать `index = n.queueIndex.coerceIn(0, it.queue.lastIndex)` вместо `it.index + 1`! Сбрасывать `plannedShuffleNext = null`, `failedInRow = 0`, `stallsInTrack = 0`.
   - В `setRepeat(...)`, `setShuffle(...)`, а также в `handleConnectCmd("set_repeat" / "set_shuffle")`: вызывать `dropNext()` и сбрасывать `plannedShuffleNext = null`.
4. **`Player.kt` — тормоз ошибок `MAX_FAILED_IN_ROW = 3` и `StreamLoader.onFatal` (R2):**
   - Поля `private var failedInRow = 0`, `private const val MAX_FAILED_IN_ROW = 3`.
   - Сбрасывать `failedInRow = 0` при явном действии пользователя (`playSong`, `playQueue`, `next`, `prev`, `jump`, `play`) и при успешном `install(slot, ...)` после получения аудио (`framesPlayed` растёт или `Load.Idle` при `playing == true`).
   - В `startAt` catch (не-`loginRequired`): инкрементировать `failedInRow`. Если `failedInRow < MAX_FAILED_IN_ROW` и есть следующий индекс (`nextIndexFor(...)` при `repeatMode != "one"`), ждать `2500 ms` и вызывать `startAt(nextIdx, 0, autoplay = true, automatic = true)`. Иначе — остановить (`wantPlay = false`, `load = Load.Error(msg)`), эмитить toast `tr("Воспроизведение остановлено после нескольких ошибок подряд", "Playback stopped after consecutive track errors")`, вызвать `publishState(playingOverride = false)`.
   - В `open()` обработчик `StreamLoader.onFatal` (не-`loginRequired`): запускать на `scope`:
     - если `nxt?.track === t` → `dropNext()` (не ломать текущий трек);
     - если `cur?.track === t && !remoteMirror && opening?.isActive != true`: логировать `stream_fatal`, ставить `load = Load.Error(msg)`, эмитить toast, инкрементировать `failedInRow`, и либо скипать к следующему треку (если `failedInRow < MAX_FAILED_IN_ROW` и есть следующий трек), либо останавливать (`engine.pause(60); wantPlay = false; publishState(playingOverride = false)`).
5. **`Player.kt` — `setQuality(q, applyNow)`, `audioNetwork.stall`, `warmTrack`, FIFO remote `play_next` (R2):**
   - Добавить `fun setQuality(q: Quality, applyNow: Boolean = false)`:
     - Если `remoteActive`: отправить `connect.sendCmd("set_quality", buildJsonObject { put("quality", q.name.lowercase()) })`, обновить `quality = q`, `onQualityChanged?.invoke(q)`.
     - Локально: установить `quality = q`, `onQualityChanged?.invoke(q)`. Если `applyNow && cur != null && !remoteMirror && u.current != null`, переоткрыть текущий трек с текущей позицией: `val pos = currentPositionMs(); startAt(u.index, pos, autoplay = u.wantPlay)`.
     - В `handleConnectCmd("set_quality")`: вызывать `setQuality(q, applyNow = cur != null)` (чтобы смена качества с телефона сразу применялась на ПК).
   - Добавить `private var stallsInTrack = 0` и `private var lastStallCountedMs = 0L`: в `EngineEvent.Buffering`: если `ev.on && cur?.track?.id == ev.trackId && !remoteMirror && _ui.value.load == Load.Idle` (после первичного старта): инкрементировать `stallsInTrack`; при `stallsInTrack >= 2` и `now - lastStallCountedMs >= 5_000L` вызвать `audioNetwork.stall(audioNetwork.generation)`.
   - Добавить `var streamWarmer: (suspend (videoId: String, quality: Quality, tier: AudioTier) -> Unit)? = null` и `fun warmTrack(videoId: String)` (отменяет предыдущий `warmJob`, игнорирует дубликат того же `videoId` в последние 30 s, запускает на `ioScope`).
   - В `insertConnectItem(raw, asNext = true)`: использовать ту же FIFO-логику `nextInsertAt`/`nextInsertTrackId`, что и локальный `playNext` (выделить общий `private fun insertPlayNextLocal(song: Song)`).
6. **`Player.kt` & `QueueWindow.kt` — `radioContext`, `radioGeneration`, `handleConnectTake` fallback, byte-cap очереди (R2):**
   - Добавить `private var radioGeneration = 0L`. При `playSong` / `setQueue` / `playQueue`: инкрементировать `radioGeneration`; `launchRadio(videoId, gen)` отбрасывает результат, если `gen != radioGeneration`.
   - В `publishState` и `handleConnectYield`: передавать `context = if (radioFor != null) "radio" else null` в `RemoteQueue` и yield-JSON.
   - В `handleConnectCmd("set_queue")`: читать `val ctx = (args["queue"] as? JsonObject)?.str("context")`; если `ctx == "radio"`, выставлять `radioFor = items.lastOrNull()?.videoId`, иначе `radioFor = null`.
   - В `handleConnectTake`: если `items.remoteTrackIndex(state) < 0` и `state.trackId != null`: синтезировать однотрековую очередь `listOf(Song(videoId = state.trackId, title = state.trackId, durationMs = state.playbackMeta?.durationMs ?: 0L))`, `idx = 0`, чтобы takeover не падал с `false` (метаданные подтянутся в Wave 3a/R4a).
   - В `QueueWindow.kt`: добавить `fun <T> fitConnectWindow(queue: List<T>, index: Int, prevStart: Int?, maxItems: Int = 200, maxBytes: Int = 200_000, measureBytes: (List<T>) -> Int): Pair<Int, List<T>>` — сжимает окно вдвое от `maxItems` вплоть до **1 элемента** (текущего трека), никогда не останавливаясь на `20`, если байтовый лимит всё ещё превышен! Заменить `connectQueueWindow` в `Player.kt` на вызов `fitConnectWindow`.
7. **`StreamLoader.kt` (R2):**
   - Добавить `internal const val STALL_STUB_CHECK` не нужен — проверить, что при `onFatal` (`MAX_FAILURES` или `NO_PROGRESS_DEADLINE_MS`) цикл гарантированно завершается и вызывает `reportFatal` ровно 1 раз (уже есть `fatalReported`, убедиться, что `cancel()` не вызывает `onFatal`).
8. **`PlayerBar.kt` & `NowPlayingPane.kt` (`canNext`, R2):**
   - В `PlayerBar.kt` добавить публичную/внутреннюю чистую функцию:
     ```kotlin
     internal fun canGoNext(ui: PlayerUi): Boolean {
         if (ui.queue.isEmpty()) return false
         if (ui.repeat == "all" || ui.repeat == "one") return true
         if (ui.shuffle && ui.queue.size > 1) return true
         return ui.index + 1 < ui.queue.size
     }
     ```
   - Заменить все 4 вхождения `ui.index + 1 < ui.queue.size` (`PlayerBar.kt:284, 574, 1330` и `NowPlayingPane.kt:322`) на `canGoNext(ui)`.

**Тесты W1-B:**
- `PlayerDesktopOriginTest.kt`:
  - `desktopPlayerRecordsPcLocalForLocalPlayAndAutoplay`: `Player(..., hostDeviceKind = HostDeviceKind.PC)` при `playSong` и `TrackChanged` передаёт `ChoiceOrigin.PC_LOCAL`, а `ChoiceTracker` квалифицирует его как `QUALIFIED` с весом `1.0`.
  - `phonePlayerKeepsPhoneLocalDefault`: `Player(...)` с дефолтом передаёт `ChoiceOrigin.PHONE_LOCAL`.
- `PlayerRepeatShuffleGaplessTest.kt`:
  - `repeatOneGaplessKeepsSameIndex`: `maybePreload` при `repeat="one"` ставит `queueIndex = currentIndex`, `TrackChanged` сохраняет `ui.index`.
  - `repeatAllWrapsToZeroOnLastTrack`: на последнем треке `maybePreload` грузит индекс `0`, `TrackChanged` переводит `ui.index` в `0`.
  - `changingRepeatOrShuffleDropsPreloadedNext`: `setRepeat`/`setShuffle` вызывают `engine.setNext(null)`.
- `PlayerFailureBrakeTest.kt`:
  - `stopsAfterThreeConsecutiveResolveErrors`: 5 треков с ошибкой резолва → ровно 3 попытки, затем `wantPlay == false`, `load is Load.Error`.
  - `streamLoaderFatalNonLoginTriggersSkipOrStop`: вызов `onFatal(IOException)` на текущем треке не оставляет плеер повисшим; на `nxt` — лишь дропает `nxt`.
- `PlayerRequalityNowTest.kt`:
  - `setQualityApplyNowReopensAtCurrentPosition`: `setQuality(Quality.HIGH, applyNow = true)` переоткрывает текущий трек на текущей позиции.
  - `twoBufferingStallsInvokeAudioNetworkStall`: 2 события `EngineEvent.Buffering(on = true)` понижают `AudioNetworkSpeed`.
  - `remotePlayNextPreservesFifoOrder`: два последовательных `handleConnectCmd("play_next")` вставляют `[A, B]` в порядке FIFO.
- `PlayerRadioAndTakeTest.kt`:
  - `staleRadioResponseIgnoredAfterNewPlay`: инкремент `radioGeneration` отбрасывает ответ старого радио.
  - `takeOverSynthesizesSingleTrackWhenMissingFromQueue`: `handleConnectTake` с `trackId = "xyz"` и пустой очередью возвращает `true` и ставит `queue = [Song("xyz", ...)]`.
  - `publishStatePreservesRadioContext`: при активном `radioFor` `RemoteQueue.context == "radio"`.
- `QueueWindowBytesTest.kt`:
  - `fitConnectWindowShrinksBelowTwentyWhenJsonExceeds200Kb`: очередь из 25 треков с огромными строками сжимается ниже 20 элементов (вплоть до 1) и укладывается в `<= 200_000` байт, сохраняя текущий трек.
- `CanNextPolicyTest.kt`:
  - `canGoNextRespectsRepeatAllOneAndShuffle`: проверка всех 5 комбинаций (`off`/`all`/`one`/`shuffle`/пустая очередь).

---

#### Пакет W1-C: Networking & Auth Core (R1/P9 `:net` Account/Premium/401 + R2 `:net` Health/AdWait/Cache/Warm + Desktop OIDC/YouTube/QR/Deno Solver)

**Эксклюзивный список файлов (15 файлов; 0 `mode=copy`):**
- Изменяемые (2):
  1. [net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/Models.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/Models.kt)
  2. [net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/InnerTube.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/InnerTube.kt)
- Новые (13):
  3. `net/src/commonTest/kotlin/win/milmanart/xmusic/innertube/InnerTubeAccountPremiumTest.kt`
  4. `net/src/commonTest/kotlin/win/milmanart/xmusic/innertube/InnerTubeHealthAdWarmTest.kt`
  5. `apps/desktop/src/desktopMain/resources/google_oauth.json`
  6. `apps/desktop/src/desktopMain/resources/yt_solver_worker.js`
  7. `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGoogleAuth.kt`
  8. `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopYtSyncCrypto.kt`
  9. `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopYtSyncHost.kt`
  10. `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopYouTubeAuth.kt`
  11. `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopJsSolver.kt`
  12. `apps/desktop/src/desktopTest/kotlin/win/milmanart/xmusic/desktop/DesktopGoogleAuthTest.kt`
  13. `apps/desktop/src/desktopTest/kotlin/win/milmanart/xmusic/desktop/DesktopYtSyncTest.kt`
  14. `apps/desktop/src/desktopTest/kotlin/win/milmanart/xmusic/desktop/DesktopYouTubeAuthTest.kt`
  15. `apps/desktop/src/desktopTest/kotlin/win/milmanart/xmusic/desktop/DesktopJsSolverTest.kt`

**Пошаговая инструкция:**
1. **`:net` — модели и API ([Models.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/Models.kt), [InnerTube.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/InnerTube.kt)):**
   - В `Models.kt` добавить:
     ```kotlin
     @Serializable
     data class YouTubeAccountInfo(
         val name: String,
         val email: String? = null,
         val handle: String? = null,
         val avatarUrl: String? = null,
     )
     ```
   - В `InnerTube.kt`:
     - **401 hook:** добавить `var onUnauthorized: (() -> Unit)? = null`. В `remix(...)`: если `resp.status.value == 401 && authenticated && ck != null && sid != null`, однократно вызвать `onUnauthorized?.invoke()` (с дебаунсом 10 s, чтобы 5 параллельных запросов не спамили) перед выбросом `InnerTubeException`.
     - **`accountInfo(): YouTubeAccountInfo?`:** POST `account/account_menu` (авторизованный `remix("account/account_menu") {}`); извлечь `activeAccountHeaderRenderer` (`accountName`, `email`, `channelHandle`, `accountPhoto.thumbnails.last().url`). Если `!signedIn.value` → `null`.
     - **`probePremium(probeVideoId: String = "rrTMQweIUzs"): Boolean`:** при `!signedIn.value || jsSolver == null` → `false`; иначе запросить `stream(probeVideoId, Quality.HIGH, AudioTier.HIGH)` и вернуть `info.itag == 774 || info.itag == 141` (перехватывая ошибки → `false`).
     - **Guest client health (R2):** в `stream()` проверять `isClientHealthy(client.name)` и вызывать `recordClientOk` / `recordClientFail` для **всех** клиентов, включая `VISIONOS` и `ANDROID_VR` (если все клиенты в cooldown — всё равно пробовать их как fallback, чтобы не остаться без звука).
     - **`adWaitMs` (R2):** дополнить проверку `adPlacements` условием `config.adTimeOffset.offsetStartMilliseconds == 0L` (из `old/xmusic-desktop/xmusic/providers/resolver.py:364-376`), ограничить итоговое ожидание `minOf(totalMs, 30_000L)`.
     - **LRU-кэш потоков + in-flight dedup + `warm(...)` (R2):**
       - `streamCache`: `LinkedHashMap<StreamCacheKey, StreamInfo>` под `streamCacheMutex`, максимум `40` записей, ключ `(videoId, quality, tier)`.
       - TTL: `20 * 60_000L` (20 мин), но для `signedIn.value && tier == AudioTier.HIGH && info.itag != 774 && info.itag != 141` — короткий TTL `30_000L` (30 с, чтобы быстро повторить попытку получить Premium), и всегда не позже `info.expiresAtMs - 60_000L`.
       - In-flight map `inflightStreams: MutableMap<StreamCacheKey, CompletableDeferred<StreamInfo>>`: параллельные вызовы `stream(...)` (например, `warm()` + `startAt()`) с одинаковым ключом и `skip.isEmpty() && sameFileAs == null` разделяют один запрос.
       - При `setCookie(...)` очищать `streamCache`.
       - Добавить `suspend fun warm(videoId: String, quality: Quality, tier: AudioTier)`: вызывает `runCatching { stream(videoId, quality, tier) }` (результат ложится в `streamCache`).
2. **Ресурсы (`google_oauth.json`, `yt_solver_worker.js`):**
   - `apps/desktop/src/desktopMain/resources/google_oauth.json`: скопировать публичный конфиг из [old/xmusic-desktop/xmusic/connect/google_oauth.json](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/connect/google_oauth.json) (`web_client_id`, `ports: [53682, 53683, 53684]` — секрет клиента отсутствует).
   - `apps/desktop/src/desktopMain/resources/yt_solver_worker.js`: перенести worker из `old/xmusic-desktop/xmusic/providers/_solver_worker.js` (NDJSON stdin/stdout: `{"id":N,"js":...,"n":[...],"sig":[...]}` → `{"id":N,"n":{...},"sig":{...}}`).
3. **`DesktopGoogleAuth.kt` (Google OIDC для Connect, P9):**
   - Порт [google_signin.py](file:///C:/Users/milmanart/xMusic) → [google_signin.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/connect/google_signin.py) на `com.sun.net.httpserver.HttpServer` (`InetAddress.getByName("127.0.0.1")`):
     - `data class GoogleOAuthConfig(val webClientId: String?, val desktopClientId: String?, val ports: List<Int>)` — читает `google_oauth.json` из ресурсов (или тестовый override).
     - `suspend fun signIn(nonce: String? = null, timeoutMs: Long = 300_000L, openBrowser: (String) -> Boolean = ::openSystemBrowser): Result<String>`:
       - По умолчанию выбирает `"code"` + PKCE (RFC 8252), если задан `desktopClientId`, иначе `"implicit"` (`response_type=id_token`) с `webClientId`.
       - Перебирает порты `[53682, 53683, 53684]` на `127.0.0.1`, поднимает одноразовый `HttpServer` (`GET /` отдаёт HTML-страницу, извлекающую `#id_token`/`state` и отправляющую `POST /done`, или обрабатывает `?code=&state=` для PKCE).
       - Проверяет `state` (constant-time `MessageDigest.isEqual`), декодирует JWT payload и проверяет `nonce` (если был передан challenge от брокера). Никогда не логирует `id_token`.
       - Корректно закрывает `HttpServer` в `finally`, поддерживает отмену корутины (`CancellationException` → `SignInError("Вход отменён")`).
4. **`DesktopYtSyncCrypto.kt` и `DesktopYtSyncHost.kt` (E2E QR-синхронизация YouTube Music, P9/R1):**
   - `DesktopYtSyncCrypto.kt`: точный wire-совместимый порт [QrSync.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/android/src/main/kotlin/win/milmanart/xmusic/app/QrSync.kt#L18-L111) (`YtSyncPayload`, `YtSyncOffer`, `parseYtSyncUri`, `createYtSyncOffer`, `sealYtSync`, `decryptYtSync`: `xmusic://yt-sync?d=...&s=...&k=...`, AES-256-GCM 12B nonce, AAD `"$sid:$senderDeviceId:$receiverDeviceId:$challenge"`, Base64 URL without padding).
   - `DesktopYtSyncHost.kt`:
     - **Режим отправителя (PC → Phone):** порт [YtSyncHost.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/android/src/main/kotlin/win/milmanart/xmusic/app/YtSyncHost.kt) (TTL `180_000 ms`, `ui: StateFlow<YtSyncOfferUi>`, `show()`, `cancel()`, одноразовый ключ с затиранием `key.fill(0)` в `finally`, подписка на `connect.onYtSyncRequest` и `connect.onYtSyncAck`).
     - **Режим получателя (Phone → PC, вход на ПК по QR с телефона):** `suspend fun receiveFromUri(rawUri: String): Result<String>`: парсит URI через `parseYtSyncUri`, генерирует 16B `challenge`, вызывает `connect.requestYtSync(payload.deviceId, payload.sid, challenge)`, расшифровывает через `decryptYtSync`, применяет через `onCookiesReceived`, отправляет `connect.sendYtSyncAck(payload.deviceId, payload.sid, ok, error)`.
5. **`DesktopYouTubeAuth.kt` (оркестратор YouTube-сессии на ПК, R1/P9):**
   - Конструктор: `(private val yt: InnerTube, private val secrets: DesktopSecretStore, private val solver: DesktopJsSolver, private val scope: CoroutineScope)`.
   - `data class YouTubeAuthState(val signedIn: Boolean = false, val account: YouTubeAccountInfo? = null, val premium: Boolean = false, val loading: Boolean = false, val sessionExpiredNotice: Boolean = false)` + `val state: StateFlow<YouTubeAuthState>`.
   - Методы:
     - `suspend fun restore()`: читает `secrets.get()`, валидирует наличие `__Secure-3PAPISID=` или `SAPISID=`, вызывает `yt.setCookie(sanitized)`, асинхронно обновляет `accountInfo()` и `probePremium()`.
     - `suspend fun applyCookies(rawCookieHeader: String): Result<YouTubeAccountInfo?>`: санитизирует куки (удаляет управляющие символы, ограничивает размер `<= 32 KiB`, проверяет `SAPISID`/`__Secure-3PAPISID`), сохраняет в `secrets.put(...)`, вызывает `yt.setCookie(...)`, верифицирует через `yt.accountInfo()` (при отказе — откатывает `setCookie(null)` и `secrets.clear()`), обновляет `premium`.
     - `suspend fun signOut()`: `yt.setCookie(null)`, `secrets.clear()`, сброс `state`.
     - `fun onSessionUnauthorized()`: вызывается из `yt.onUnauthorized` — выполняет `signOut()` и выставляет `sessionExpiredNotice = true`.
     - `fun capabilityState(): FeatureState`: `Ready("youtube-auth")` если `secrets.isPersistent` (или `Degraded(RUNTIME_MISSING, ...)` если Deno отсутствует и доступен только базовый/не-auth режим — честно без фальшивого `Ready`).
6. **`DesktopJsSolver.kt` (`JsChallengeSolver` поверх Deno, R1/P9):**
   - Реализует `JsChallengeSolver` ([JsChallengeSolver.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/JsChallengeSolver.kt) — `copy`, не трогаем!).
   - Поиск бинарника `deno.exe` (порядок: системное свойство `-Dxmusic.deno.path`, соседний `runtime/deno/deno.exe` рядом с приложением, `%LOCALAPPDATA%\xMusic\deno\deno.exe`, `%USERPROFILE%\.deno\bin\deno.exe`, `PATH`).
   - Свойство `val isAvailable: Boolean`.
   - Персистентный дочерний процесс `deno run --no-prompt --no-remote --allow-none <temp_worker.js>` (распаковывает `yt_solver_worker.js` в temp-файл один раз, `Mutex` сериализует запросы, таймаут `15_000 ms` на запрос, кэш скомпилированного `playerKey` в памяти воркера, до 1 автоматического перезапуска при падении процесса, `close()` завершает процесс).

**Тесты W1-C:**
- `InnerTubeAccountPremiumTest.kt`:
  - `accountInfoParsesActiveHeaderRenderer` (Ktor `MockEngine`),
  - `remixHttp401TriggersOnUnauthorizedOnceWithDebounce`,
  - `probePremiumReturnsTrueForItag774AndFalseFor251`.
- `InnerTubeHealthAdWarmTest.kt`:
  - `guestClientDemotedAfterThreeConsecutiveFailures`,
  - `adWaitMsRecognizesOffsetStartZeroAndCapsAt30Seconds`,
  - `streamCacheDeduplicatesConcurrentInflightAndHonorsShortSignedInFallbackTtl`,
  - `setCookieClearsStreamCache`.
- `DesktopGoogleAuthTest.kt`:
  - `implicitFlowVerifiesStateAndNonceOverRealLoopback`,
  - `rejectsMismatchedStateOrNonce`,
  - `pkceCodeFlowExchangesCodeWithVerifier` (с мок-HTTP сервером token endpoint).
- `DesktopYtSyncTest.kt`:
  - `sealAndDecryptRoundTripMatchesAndroidAadContract` (проверка AAD `"$sid:$sender:$receiver:$challenge"` и отказ при подмене любого поля),
  - `hostOfferIsSingleUseAndWipesKeyOnCancel`,
  - `receiveFromUriRequestsDecryptsAndSendsAck`.
- `DesktopYouTubeAuthTest.kt`:
  - `applyCookiesValidatesPersistsAndRestoresViaDpapiOrMemoryStore`,
  - `unauthorizedCallbackClearsSessionAndRaisesNotice`.
- `DesktopJsSolverTest.kt`:
  - `missingDenoReportsUnavailableWithoutThrow`,
  - `workerProtocolTimeoutAndSingleRestart` (через инъекцию fake command/process stream; при наличии `deno` в системе — реальный smoke round-trip).

---

#### Пакет W1-D: Windows Shell & Desktop Personalization Parity (R0 SMTC + R0 Desktop Mood Scorer + R6 6 Hotkeys/`media_keys`/150ms Dedup + R6 DWM Theme + R6 `open_link` + R6 `Ctrl+а`)

**Эксклюзивный список файлов (16 файлов; 0 `mode=copy`):**
- Изменяемые (4):
  1. [apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopIntegration.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopIntegration.kt)
  2. [apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/WindowsIntegration.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/WindowsIntegration.kt)
  3. [apps/desktop/src/desktopTest/kotlin/win/milmanart/xmusic/desktop/DesktopIntegrationOsTest.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopTest/kotlin/win/milmanart/xmusic/desktop/DesktopIntegrationOsTest.kt)
  4. [ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/DesktopShortcuts.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/DesktopShortcuts.kt)
- Новые (12):
  5. `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopHotkeyPolicy.kt`
  6. `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/WindowsDwmTheme.kt`
  7. `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopLinkPolicy.kt`
  8. `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopMoodScorer.kt`
  9. `ui/src/desktopMain/kotlin/win/milmanart/xmusic/ui/DesktopShortcuts.desktop.kt`
  10. `ui/src/androidMain/kotlin/win/milmanart/xmusic/ui/DesktopShortcuts.android.kt`
  11. `ui/src/iosMain/kotlin/win/milmanart/xmusic/ui/DesktopShortcuts.ios.kt`
  12. `apps/desktop/src/desktopTest/kotlin/win/milmanart/xmusic/desktop/WindowsHotkeysParityTest.kt`
  13. `apps/desktop/src/desktopTest/kotlin/win/milmanart/xmusic/desktop/DesktopDwmThemeTest.kt`
  14. `apps/desktop/src/desktopTest/kotlin/win/milmanart/xmusic/desktop/DesktopLinkPolicyTest.kt`
  15. `apps/desktop/src/desktopTest/kotlin/win/milmanart/xmusic/desktop/DesktopMoodScorerTest.kt`
  16. `ui/src/desktopTest/kotlin/win/milmanart/xmusic/ui/DesktopShortcutsCyrillicTest.kt`

**Пошаговая инструкция:**
1. **`DesktopIntegration.kt` (R0 SMTC + R6 `failedCombos`):**
   - В `mediaSessionState(ui: PlayerUi, progress: Progress): MediaSessionState?` (L297): первой строкой добавить `if (ui.remoteDevice != null) return null` (R0 — не перехватывать SMTC при удалённом воспроизведении на другом устройстве).
   - В `interface GlobalHotkeyManager`: добавить defaulted-свойство `val failedCombos: List<String> get() = emptyList()`.
   - В `DesktopIntegration.capabilityStates()`: если `hotkeys.isActive` и среди `hotkeys.failedCombos` есть не-медиа комбинации (`!it.startsWith("Media", ignoreCase = true)`), публиковать `FeatureState.Degraded(ReasonCode.PROBE_FAILED, tr("Заняты другим приложением: %s", "Already in use by another app: %s").format(nonMedia.joinToString(", ")), fallbackDetail = "global-hotkeys")`, иначе `FeatureState.Ready("global-hotkeys")`.
2. **`WindowsIntegration.kt` (R6 парсер клавиш + best-effort регистрация):**
   - Расширить `vkCode(key: String)`: добавить `"esc" -> 0x1B`, `"escape" -> 0x1B`, `"backspace" -> 0x08`, `"insert" -> 0x2D`, `"delete" -> 0x2E`, `"home" -> 0x24`, `"end" -> 0x23`, `"pageup" -> 0x21`, `"pagedown" -> 0x22`, `"pause" -> 0x13`.
   - В `parseHotkey(combo: String)`: разрешить **0 модификаторов** ТОЛЬКО для безопасных спецклавиш (`vk in 0xB0..0xB3` — `MediaNext`/`MediaPrev`/`MediaStop`/`MediaPlayPause`, и `vk in 0x70..0x87` — `F1..F24`). Обычные клавиши без модификатора (`"Space"`, `"A"`, `"Enter"`) по-прежнему возвращают `null` (сохраняет тест `DesktopIntegrationOsTest.hotkeyParserHandlesModifiersAndRejectsUnsafeCombos`!).
   - В `WindowsGlobalHotkeys.register(bindings)`:
     - Валидировать все комбо; если любое не парсится (`parseHotkey(combo) == null`), как и прежде сразу вернуть `false` с `failure = "unsupported shortcut: $combo"` (сохраняет существующие тесты!).
     - На Win32-потоке регистрировать **best-effort по каждой комбинации**: успешные кладутся в `registered`, отклонённые добавляются в `refused: MutableList<String>`.
     - Если `registered.isEmpty()` → вернуть `false`, `active = false`, `failedCombos = refused`, `failure = "shortcut is already in use or refused: ${refused.first()}"` (сохраняет тест `windowsGlobalHotkeysRegisterDispatchCallbackAndRefuseConflicts`!).
     - Если `registered.isNotEmpty()` → `active = true`, `failedCombos = refused`, `failure = refused.filterNot { it.startsWith("Media", ignoreCase = true) }.takeIf { it.isNotEmpty() }?.let { "shortcut is already in use or refused: ${it.joinToString(", ")}" }`, вернуть `true`.
3. **`DesktopHotkeyPolicy.kt` (R6 — 6 действий, дедуп, 150 ms медиа-дебаунс):**
   - `enum class DesktopHotkeyAction(val prefKey: String, val defaultCombo: String)` — 6 действий 1-в-1 с `old/xmusic-desktop/xmusic/settings.py`:
     - `PLAY_PAUSE("hotkeys.play_pause", "")`
     - `NEXT("hotkeys.next", "")`
     - `PREV("hotkeys.prev", "")`
     - `INSTRUMENTAL("hotkeys.instrumental", "Ctrl+Alt+V")`
     - `VOLUME_UP("hotkeys.volume_up", "")`
     - `VOLUME_DOWN("hotkeys.volume_down", "")`
   - `const val PREF_HOTKEYS_MEDIA_KEYS = "hotkeys.media_keys"` (default `"1"`).
   - `object DesktopHotkeyPolicy`:
     - `fun load(prefs: Prefs): DesktopHotkeyConfig` (миграция: если ключ `hotkeys.instrumental` отсутствует, подставляет `"Ctrl+Alt+V"`, если явно `""` — оставляет пустым).
     - `fun normalizeAndDedupe(bindings: Map<DesktopHotkeyAction, String>, preferredAction: DesktopHotkeyAction? = null): Map<DesktopHotkeyAction, String>` — отбрасывает непарсимые, case-insensitive дедуп (последнее отредактированное действие побеждает, конфликтующее очищается).
     - `fun buildRegistrationMap(config: DesktopHotkeyConfig, onToggle: () -> Unit, onNext: () -> Unit, onPrev: () -> Unit, onInstrumental: () -> Unit, onVolumeUp: () -> Unit, onVolumeDown: () -> Unit): Map<String, () -> Unit>` — при `config.mediaKeys == true` добавляет `"MediaPlayPause"`, `"MediaNext"`, `"MediaPrev"`, если они ещё не заняты явной пользовательской привязкой.
   - `class MediaActionDeduplicator(private val windowMs: Long = 150L, private val nowMs: () -> Long = { System.nanoTime() / 1_000_000L })`:
     - `fun shouldRun(action: String): Boolean` — потокобезопасно (`synchronized`) отбрасывает повтор того же `action` (`"toggle"`, `"next"`, `"previous"`) в пределах `150 ms`.
4. **`WindowsDwmTheme.kt` (R6 — тёмный заголовок окна Windows):**
   - JNA-интерфейс `DwmApi : StdCallLibrary` (`Native.load("dwmapi", DwmApi::class.java)`): `DwmSetWindowAttribute(hwnd: WinDef.HWND, dwAttribute: Int, pvAttribute: Pointer, cbAttribute: Int): Int`.
   - `fun isWindowsSystemDark(nowMs: () -> Long = ...): Boolean` — читает `Advapi32Util.registryGetIntValue(WinReg.HKEY_CURRENT_USER, "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize", "AppsUseLightTheme") == 0` с кэшем `2_000 ms` (fallback `true` при ошибке).
   - `fun resolveEffectiveDark(themePref: String, systemDark: () -> Boolean = ::isWindowsSystemDark): Boolean`.
   - `fun applyWindowTheme(window: java.awt.Window, dark: Boolean): Boolean` — на Windows получает `HWND` через `WinDef.HWND(Native.getComponentPointer(window))`, применяет `DwmSetWindowAttribute` сначала для `attr = 20` (`DWMWA_USE_IMMERSIVE_DARK_MODE`), при ненулевом HRESULT — fallback на `attr = 19`; на не-Windows возвращает `false` без ошибок.
5. **`DesktopLinkPolicy.kt` (R6 — безопасное открытие ссылок):**
   - `fun isAllowedExternalUrl(raw: String): Boolean` — парсит `java.net.URI`, разрешает строго `scheme in setOf("http", "https")` с непустым `host` и длиной `<= 2048` (отклоняет `file:`, `javascript:`, `cmd:`, `mailto:`, UNC `\\server\share`, управляющие символы).
   - `fun openExternalUrl(raw: String, opener: (URI) -> Unit = { Desktop.getDesktop().browse(it) }): Boolean` — проверяет `isAllowedExternalUrl`, вызывает `opener` в `runCatching`.
6. **`DesktopMoodScorer.kt` (R0 — desktop+Focus скоринг приоров без правки `copy`-файлов):**
   - `object DesktopMoodScorer`:
     - `suspend fun scoreMoodProbs(store: PersonalizationStore, ownDeviceId: String?, focusMode: Boolean, nowUtcMs: Long = Platform.nowMs(), tzOffsetMin: Int = Platform.tzOffsetMinutes()): Map<String, Double>`:
       - Читает `store.loadAccountMoodBuckets()` (или пустую карту при сбое), вызывает `MoodPriorV2.mergeAccountBuckets(ownBuckets, otherBuckets)` и `MoodPriorV2.scoreBase(cal = localCalendarOf(nowUtcMs, tzOffsetMin), mergedBuckets = merged, deviceKind = "desktop", focusMode = focusMode)` (проверить точные имена параметров `MoodPriorV2.scoreBase` при реализации).
     - `fun applyToRecommendation(rec: HomeRecommendationUi, desktopProbs: Map<String, Double>): HomeRecommendationUi` — возвращает `rec.copy(moodProbs = desktopProbs)` при непустых `desktopProbs`.
7. **`DesktopShortcuts*.kt` (R6 — `Ctrl+а` на русской раскладке):**
   - В `DesktopShortcuts.kt` (`commonMain`):
     - `expect fun platformShortcutKey(event: KeyEvent): ShortcutKey`
     - `fun shortcutKeyOf(event: KeyEvent): ShortcutKey`: сначала `shortcutKeyOf(event.key)`, если `OTHER` — проверяет `event.utf16CodePoint` (`'а'.code`, `'А'.code`, `'f'.code`, `'F'.code` → `ShortcutKey.F`; `'ь'.code`, `'Ь'.code`, `'m'.code`, `'M'.code` → `ShortcutKey.M`), если всё ещё `OTHER` — вызывает `platformShortcutKey(event)`.
   - В `DesktopShortcuts.desktop.kt`: проверяет `val awt = event.nativeKeyEvent as? java.awt.event.KeyEvent`: `awt?.keyCode == VK_F || awt?.extendedKeyCode == VK_F` → `ShortcutKey.F`, `VK_M` → `ShortcutKey.M`, плюс проверку `awt?.keyChar` на `'а'/'А'/'ь'/'Ь'`.
   - В `DesktopShortcuts.android.kt` и `DesktopShortcuts.ios.kt`: возвращают `ShortcutKey.OTHER`.
   - *(Подключение `shortcutKeyOf(event)` вместо `shortcutKeyOf(event.key)` в `App.kt:603` выполняется в Wave 2a.)*

**Тесты W1-D:**
- `DesktopIntegrationOsTest.kt`: дополнить `mediaSessionStateReturnsNullWhenRemoteDeviceActive` (`ui.remoteDevice = "Phone"` → `mediaSessionState(...) == null`).
- `WindowsHotkeysParityTest.kt`:
  - `parseHotkeySupportsBareMediaAndFunctionKeysAndNewNamedKeys`,
  - `parseHotkeyStillRejectsPlainTypingKeys`,
  - `bestEffortRegistrationKeepsFreeCombosWhenOneConflicts` (на Windows с двумя инстансами `WindowsGlobalHotkeys`),
  - `hotkeyPolicyDeduplicatesCaseInsensitivelyAndAppliesLegacyInstrumentalDefault`,
  - `mediaActionDeduplicatorDropsDuplicateWithin150MsAndAllowsDifferentActions`.
- `DesktopDwmThemeTest.kt`:
  - `resolveEffectiveDarkRespectsExplicitAndSystemModes`,
  - `systemDarkCacheReturnsStableValueWithoutCrash`.
- `DesktopLinkPolicyTest.kt`:
  - `allowsHttpAndHttpsAndRejectsDangerousSchemes` (`https://music.youtube.com` → `true`; `file:///C:/Windows/calc.exe`, `javascript:alert(1)`, `\\\\evil\\share`, `cmd://x` → `false`).
- `DesktopMoodScorerTest.kt`:
  - `desktopModeBoostsFocusAndDropsMobileCommuteBias`,
  - `focusModeAddsExtraFocusProbability`,
  - `applyToRecommendationUpdatesMoodProbsPreservingOtherFields`.
- `DesktopShortcutsCyrillicTest.kt`:
  - `ctrlCyrillicAMapsToFocusSearchOnRussianLayout`,
  - `cyrillicSoftSignMapsToToggleMuteWhenNoTextInputFocused`.

---

### 3.3 Краткая спецификация последующих волн (Wave 2 .. Wave 5 + опциональная Wave 6)

#### Wave 2a — Shared UI Parity (1 пакет, после мержа W1-A..W1-D)
- **Пакет W2-A (`Shared UI Parity`):**
  - **Файлы:** `ui/.../App.kt`, `ui/.../Pages.kt`, `ui/.../ConnectViews.kt`, `ui/.../Design.kt` (+ новые тесты в `ui/src/desktopTest/.../DesktopSettingsUiParityTest.kt`, `SearchAndTrackUxTest.kt`).
  - **Задачи:**
    - Все новые параметры `App(...)` / `SettingsPage(...)` / `ConnectSettingsCard(...)` с дефолтами (0 поломок Android):
      - R1 UI: `ytAccount: YouTubeAccountInfo?`, `ytPremium: Boolean`, `onOpenYtQrReceive: (() -> Unit)?` (ввод/вставка URI `xmusic://yt-sync?...` или показ QR), отображение имени/аватара/бейджа Premium в `ConnectSettingsCard`.
      - P6.3/P8 UI: `outputDevices`, `selectedOutputDeviceId`, `onSelectOutputDevice`, `eqProfile`, `onEqProfileChange` — выпадающий список устройств вывода и 10-полосный EQ с 7 пресетами + Custom в `SettingsTab.PLAYBACK` (убираем заглушку `CapabilityStatusRow(EQUALIZER)` когда `EQUALIZER = Ready`).
      - R6 UI: новая вкладка `SettingsTab.HOTKEYS` (6 действий с key-recorder + сброс + `media_keys` switch), `onOpenExternalLink: ((String) -> Unit)?` вместо прямого `LocalUriHandler`, `onThemeChanged: ((String) -> Unit)?`, переключение `App.kt:603` на `shortcutKeyOf(event)` (`Ctrl+а`).
      - R4a UI: синхронизация состояния лайков в строках треков (`likedVideoIds` / `onToggleTrackLike`), промоушн topHit-видео в `SearchPage`, правый клик (`onSecondaryClick`) на `TileCard` в `Design.kt`, ховер-карточка артиста и кликабельные имена артистов в списке.
  - **Критерий приёмки:** `:ui:desktopTest` и `:apps:android:assembleDebug` зелёные; `sync-mobile.ps1 -Mode Check` зелёный.

#### Wave 2b — Desktop Wiring (1 пакет, после мержа W2-A)
- **Пакет W2-B (`Desktop Graph/Main/Settings Wiring`):**
  - **Файлы:** `apps/desktop/.../DesktopGraph.kt`, `Main.kt`, `DesktopSettingsCard.kt`, `DesktopPersonalizationService.kt` (+ новый `DesktopWave2WiringTest.kt`).
  - **Задачи:**
    - Проводка W1-A: восстановление `audio.device` и `audio.eq_preset`/`audio.eq_custom` при старте, публикация `FeatureKey.EQUALIZER = Ready("xcore-fir-4096")` при доступном `xcore`, сохранение при изменении.
    - Проводка W1-B: `Player(..., hostDeviceKind = HostDeviceKind.PC)`, `player.streamWarmer = { vid, q, tier -> yt.warm(vid, q, tier) }`.
    - Проводка W1-C: создание `DesktopJsSolver`, `InnerTube(http, prefs, jsSolver)`, `DesktopYouTubeAuth` (с `DesktopSecretStores.youtubeSession(profileDir)`), `DesktopGoogleAuth`, `DesktopYtSyncHost`; подписка `yt.onUnauthorized`; честная публикация `FeatureKey.YOUTUBE_SIGN_IN`.
    - Проводка W1-D: `DesktopMoodScorer` в `homeRec`-потоке `Main.kt` (учитывает `player.ui.value.vocalOff` как `focusMode`), 6 хоткеев + `media_keys` + `MediaActionDeduplicator` (150 ms) для SMTC и `WindowsGlobalHotkeys`, `WindowsDwmTheme.applyWindowTheme` на старте и при смене темы, `DesktopLinkPolicy.openExternalUrl`, динамический заголовок окна `"$title — $artist · xMusic"`.
    - Завершение жизненного цикла `DesktopJsSolver.close()`, `DesktopYtSyncHost.cancel()`, `youtubeSecrets.close()` в `DesktopGraph.runCleanup()`.
  - **Критерий приёмки:** полный E2E-прогон на Windows: выбор аудиоустройства, реальный звук EQ, вход в Connect через Google OIDC, вход в YouTube через QR с телефона, `Ctrl+а`, тёмный DWM titlebar, `PC_LOCAL` в SQLite.

#### Wave 3a — Codecs ADR-008 + Player Metadata Repair (2 параллельных пакета, после Wave 2b)
- **Пакет W3-A (`R3 Native AAC/MP4 + Quality Popover`):**
  - **Файлы:** `native/xcore/src/{track.h, track.cpp, mp4_demux.h/.cpp [new], aac_mf_decoder.h/.cpp [new]}`, `native/xcore/CMakeLists.txt`, `net/.../{AudioQualityPolicy.kt, InnerTube.kt, Models.kt}`, `player/.../Player.kt`, `ui/.../{PlayerBar.kt, NowPlayingPane.kt}`, новые тесты.
  - **Задачи:** сниффинг контейнера в `Track` (EBML vs ISO-BMFF `ftyp`/`moov`/`sidx`/`moof`), Windows Media Foundation `CLSID_CMSAACDecMFT` + `ma_resampler` → 48 kHz stereo (без внешних кодек-лицензий!), `AudioQualityPolicy` с AAC itags `141`/`140`/`139` за флагом `allowAacMp4`, `StreamInfo.codec`/`isPremium` (`774 || 141`), кликабельный Quality Popover в `PlayerBar`/`NowPlayingPane` (`setQuality(q, applyNow = true)`).
  - **Критерий приёмки:** воспроизведение и seek MP4/AAC (`140`/`141`) в `xcore_tests.exe`, автоматический fallback WebM/Opus → MP4/AAC, корректный бейдж `AAC 256` / `Opus 251`.
- **Пакет W3-B (`R4a Track Metadata Repair Helper` — без пересечения с `Player.kt`):**
  - **Файлы:** `net/.../TrackMetadataEnricher.kt [new]`, `ui/.../TrackHoverPreview.kt [new]`, `apps/desktop/.../DesktopTrackEnricher.kt [new]`, новые тесты.
  - **Задачи:** асинхронный ремонт метаданных треков после `takeOver` / `history` (название, артисты, обложка, `durationMs`), кэш превью артистов для ховер-карточек.

#### Wave 3b — R7 Offline Library & Local Music Scanner (1 пакет, после Wave 3a)
- **Пакет W3-C (`R7 Offline Library & Local Audio Files`):**
  - **Файлы:** `native/xcore/src/{miniaudio_impl.c, track.h, track.cpp, file_decoder.h/.cpp [new]}`, `player/.../Downloads.kt`, `apps/desktop/.../{DesktopDownloads.kt, DesktopMusicFolderScanner.kt [new], DesktopGraph.kt}`, новые тесты.
  - **Задачи:** снять `MA_NO_DECODING` в `miniaudio_impl.c` (открывает WAV/FLAC/MP3) + добавить декодер локальных файлов в `xcore`; разделить бюджет умного кэша (`500 MiB`, диапазон `100 MiB..10 GiB`) и защиту ручных загрузок от эвикции; точная замена `saveGroup`; удаление `history[vid]` в `remove(id)`; сканер локальной папки музыки `DesktopMusicFolderScanner`.
  - **Критерий приёмки:** воспроизведение локальных MP3/FLAC/WAV/Opus/M4A; ручные треки не вытесняются smart-кэшем.

#### Wave 4a — Focus/ML Worker & WebRTC Native Transport (2 параллельных пакета, после Wave 2b)
- **Пакет W4-A (`P10a Native Focus Worker + DirectML + Desktop MdxNative`):**
  - **Файлы:** `native/win_focus_worker/{CMakeLists.txt, main.cpp, ort_session.cpp, shm_ring.cpp, gpu_probe.cpp} [new]`, `audio/src/desktopMain/.../{MdxNative.desktop.kt, XCoreHostBridge.desktop.kt} [new]`, `ml/src/desktopMain/.../{WindowsDirectMlBridge.kt, DesktopFocusModelCatalog.kt} [new]`, новые тесты.
  - **Задачи:** отдельный дочерний процесс `xmusic-focus-worker.exe` (ORT + DirectML, изоляция GPU-драйвера и VRAM, `UNLOAD_AFTER_S = 300`, Named Shared Memory для PCM/STFT, `D3DKMT` GPU-probe), скачивание/SHA-256 верификация модели Focus.
- **Пакет W4-B (`P10b Native WebRTC DataChannel + Desktop Host Transport`):**
  - **Файлы:** `native/win_rtc/{CMakeLists.txt, win_rtc_jni.cpp} [new]`, `offload/src/commonMain/.../DesktopFocusControl.kt [new]`, `offload/src/desktopMain/.../{RtcLink.desktop.kt, XcoreHostSource.desktop.kt [new], AnswererHostLink.desktop.kt [new]}`, новые тесты.
  - **Задачи:** JNI-обёртка над `libdatachannel` (MPL-2.0) для `RtcLink`/`RtcAnswerer` на JVM, desktop-реализация `XcoreHostSource` и `AnswererHostLink` (не трогая `copy`-файл в `androidMain`).

#### Wave 4b — R5 Focus Integration (1 пакет, после W4-A + W4-B)
- **Пакет W4-C (`R5 Focus Local & Host Integration`):**
  - **Файлы:** `offload/src/commonMain/.../OffloadClient.kt` (фикс `focusBadge()` без хардкода `"НПУ"`), `apps/desktop/build.gradle.kts`, `apps/desktop/.../{DesktopLocalFocus.kt [new], DesktopFocusHostController.kt [new], DesktopGraph.kt}`, `ui/.../{App.kt, Pages.kt, PlayerBar.kt}`, новые тесты.
  - **Задачи:** пресеты `light`/`balanced`/`max`, выбор устройства (`auto`/`dml`/`cpu`), `low_load`, urgent fast-start + `1.25 s` grace, сегменты готовности инструментала на полосе перемотки (`#seekInst` в `SeekRow`), диагностическая карточка Focus, публикация `FOCUS_LOCAL`/`FOCUS_GPU`/`FOCUS_HOST`.
  - **Критерий приёмки:** локальный Focus на Windows GPU/CPU + трансляция Focus Host на Android по WebRTC, откат на CPU при ошибке DirectML, выгрузка модели через 300 с простоя.

#### Wave 5a & 5b — Packaging, Installer, Updater & Soak (последовательно, после Wave 3b + Wave 4b)
- **Пакет W5-A (`R8a Native Launcher + Installer + Shell Integration`):**
  - **Файлы:** `native/win_launcher/{CMakeLists.txt, launcher.cpp} [new]`, `tools/installer/* [new]`, `apps/desktop/build.gradle.kts`, `apps/desktop/.../{WindowsShellIntegration.kt [new], Main.kt}`.
  - **Задачи:** нативный `xMusic.exe` (читает `current.json`, rollback при `ATTEMPT_GAP_S = 120s` и `tries > 2`), `jlink`/app-image + release zip, `AppUserModelID = xMusic.Player`, ярлыки Пуск/Рабочий стол/Панель задач, запись `HKCU\...\Uninstall\xMusic`, чистая миграция поверх legacy `0.3.53`.
- **Пакет W5-B (`R8b DesktopUpdater + Relaunch + Resume/Lock + 60m Soak`):**
  - **Файлы:** `apps/desktop/.../{DesktopUpdater.kt [new], DesktopRelaunch.kt [new], DesktopResume.kt, SingleInstanceLock.kt, DesktopGraph.kt, Main.kt}`, новые тесты.
  - **Задачи:** `DesktopUpdater` (Ed25519 проверка манифеста, 4h/600s расписание, безопасная распаковка zip с защитой от ZipSlip, `confirmStarted`), `DesktopResume` с `kind = "restart" | "update"` (TTL `600 s`, `-1000 ms`, сохраняет `playing = true`, тогда как `kind = "auto"` остаётся на паузе), `SingleInstanceLock` с `--after-update` (ожидание 60 с), 60-минутный soak-тест на Windows (RSS/handles/restarts/sleep-wake).

#### Wave 6 (опционально, по решению владельца)
- **R9a (`WindowsDiscordRpc.kt`):** локальный Named Pipe `\\.\pipe\discord-ipc-0..9` через JNA без пробного open/close, выключен по умолчанию или управляется настройкой.
- **R4b (`TrackVideo.desktop.kt`):** декодирование видеоклипа через Windows Media Foundation `IMFSourceReader` с синхронизацией по `output_latency_ms()` + `#npHover`.
- **Вне скоупа (Out-of-Scope):** R9b (`PhoeCord`) явно исключён.

---

## 4. План верификации и тестирования

Все команды выполняются в Windows PowerShell из корня репозитория `C:\Users\milma\RiderProjects\xMusic` (перед Gradle/CMake должен быть выставлен `JAVA_HOME` на JDK 21).

### 4.1 Верификация пакетов Wave 1 (запускается воркером пакета перед PR)

**W1-A (Native Audio Core + `:audio`):**
```powershell
& .\native\xcore\build_windows.cmd
& .\native\xcore\build-win\Release\xcore_tests.exe
.\gradlew.bat :audio:desktopTest :audio:testDebugUnitTest --tests "win.milmanart.xmusic.audio.*" -PxcoreDir="$PWD\native\xcore\build-win\Release"
```

**W1-B (Player & Personalization Core + `canNext`):**
```powershell
.\gradlew.bat :personalization:desktopTest :player:desktopTest :ui:desktopTest --tests "win.milmanart.xmusic.ui.CanNextPolicyTest"
```

**W1-C (Net & Auth Core):**
```powershell
.\gradlew.bat :net:desktopTest :apps:desktop:desktopTest --tests "win.milmanart.xmusic.desktop.DesktopGoogleAuthTest" --tests "win.milmanart.xmusic.desktop.DesktopYtSyncTest" --tests "win.milmanart.xmusic.desktop.DesktopYouTubeAuthTest" --tests "win.milmanart.xmusic.desktop.DesktopJsSolverTest"
```

**W1-D (Windows Shell & Desktop Mood Scorer):**
```powershell
.\gradlew.bat :ui:desktopTest --tests "win.milmanart.xmusic.ui.DesktopShortcutsCyrillicTest" :apps:desktop:desktopTest --tests "win.milmanart.xmusic.desktop.DesktopIntegrationOsTest" --tests "win.milmanart.xmusic.desktop.WindowsHotkeysParityTest" --tests "win.milmanart.xmusic.desktop.DesktopDwmThemeTest" --tests "win.milmanart.xmusic.desktop.DesktopLinkPolicyTest" --tests "win.milmanart.xmusic.desktop.DesktopMoodScorerTest"
```

### 4.2 Интеграционный гейт после слияния Wave 1 (обязателен до старта Wave 2)

```powershell
# 1. Нативные тесты и DLL
& .\native\xcore\build_windows.cmd
& .\native\xcore\build-win\Release\xcore_tests.exe

# 2. Все KMP/Desktop тесты + проверка сборки Android (чтобы не сломать эталон)
.\gradlew.bat :base:desktopTest :audio:desktopTest :net:desktopTest :connect:desktopTest :personalization:desktopTest :player:desktopTest :ui:desktopTest :apps:desktop:desktopTest :apps:android:compileDebugKotlin -PxcoreDir="$PWD\native\xcore\build-win\Release"

# 3. Smoke-запуск desktop-приложения
.\gradlew.bat :apps:desktop:run --args="--smoke-ms=3000" -PxcoreDir="$PWD\native\xcore\build-win\Release"

# 4. Строгая проверка манифеста upstream (0 изменённых copy-файлов)
powershell -ExecutionPolicy Bypass -File .\tools\sync-mobile.ps1 -Mode Check
powershell -ExecutionPolicy Bypass -File .\tools\test-sync-mobile.ps1
```

### 4.3 Приёмочные гейты последующих волн
- **После Wave 2b:** ручная/автопроверка реального переключения WASAPI-устройства, переключения пресетов EQ без щелчков, входа Google OIDC + YouTube QR sync, `Ctrl+а`, тёмного DWM-заголовка, проверки `SELECT origin FROM choices` = `PC_LOCAL`.
- **После Wave 3a/3b:** тест воспроизведения/seek MP4/AAC и локальных WAV/FLAC/MP3, тест сохранности ручных загрузок при переполнении smart-кэша.
- **После Wave 4b:** бенчмарк DirectML Focus на Windows GPU (< real-time), тест падения `xmusic-focus-worker.exe` (перезапуск без падения UI), тест WebRTC Focus Host с реальным Android-клиентом.
- **После Wave 5b:** тест отката `xMusic.exe` при краше новой версии, тест обновления с `--after-update`, 60-минутный soak-тест на Windows (стабильный RSS, без утечки Win32 handles/threads, корректный sleep/wake).

---

## 5. Рекомендации и открытые вопросы владельцу

Ниже собраны только реальные архитектурные развилки, которые влияют на Wave 2–6 (Wave 1 ни одной из них не заблокирована и может стартовать сразу после влития W8):

1. **Пересмотр `upstream-manifest.json` для `ChoiceTracker.kt` и `HomeSessionCoordinator.kt` (R0):**
   - *Сейчас в Wave 1* реализован 100% аддитивный вариант без изменения `copy`-файлов (`ChoiceOrigin.PC_LOCAL` + `DesktopMoodScorer` поверх `HomeRecommendationUi`).
   - *Вопрос:* достаточно ли этого, или нужно перевести `ChoiceTracker.kt` и `HomeSessionCoordinator.kt` из `copy` в `adapt`, чтобы: (а) писать в SQLite отдельные `PHONE_REMOTE`/`PC_TO_PHONE`, (б) сохранять `deviceKind="desktop"` и `focusMode` непосредственно внутрь `PredictionRecord` и `RulesCountsPrior`?
2. **Интерактивный вход в YouTube Music на ПК (R1/P9, Wave 2b):**
   - В Wave 1 закрываются Google OIDC (для Connect) и E2E QR-синхронизация YouTube-сессии с Android (как основной безопасный способ без WebView).
   - *Вопрос:* нужен ли отдельный встроенный WebView2-хелпер (маленький Win32/C++ процесс на системном Edge WebView2 ~100 KB, лицензия BSD/Windows SDK) для прямого входа в `music.youtube.com` на ПК без телефона, или достаточно QR с телефона + ручного/браузерного импорта?
3. **Поставка Deno для `DesktopJsSolver` (R1/P9, Wave 5a):**
   - `DesktopJsSolver` в Wave 1 автоматически находит локальный `deno.exe` (рядом с приложением / `%LOCALAPPDATA%` / `PATH`) и честно деградирует при его отсутствии.
   - *Вопрос:* в релизном zip (Wave 5a) бандлить `deno.exe` (~110 МБ, MIT) прямо в дистрибутив, скачивать on-demand с проверкой SHA-256 при первом входе в YouTube Music, или требовать установку через `winget`?
4. **Объём AAC/MP4 декодера (R3, Wave 3a):**
   - Рекомендуемый путь (0 сторонних лицензий, 0 МБ веса): на Windows использовать системный Media Foundation `CLSID_CMSAACDecMFT` + `ma_resampler` внутри `xcore`.
   - *Вопрос:* подтверждаете ли Media Foundation на Windows (и `AudioToolbox` на macOS позже), без включения `fdk-aac`/FFmpeg в `native/xcore`?
5. **Поставка ONNX Runtime + DirectML и FP16-артефакт модели Focus (P10a/R5, Wave 4a):**
   - `Microsoft.ML.OnnxRuntime.DirectML` (MIT, ~35–45 МБ DLL) и `DirectML.dll` (Microsoft Redistributable).
   - *Вопрос:* распространять ли `xmusic-focus-worker.exe` + ORT/DirectML как отдельный скачиваемый модуль по согласию пользователя (как модель Focus, чтобы базовый дистрибутив оставался компактным), и публиковать ли на сервере готовый FP16 ONNX-артефакт вместо клиентской конвертации FP32→FP16?
6. **WebRTC-библиотека на JVM/Windows (P10b/R5, Wave 4a):**
   - Выбор между тонким C++ JNI поверх `libdatachannel` (MPL-2.0, ~2–4 МБ, нужен только DataChannel + ICE/DTLS — никаких видеокодеков!) и `dev.onvoid.webrtc:webrtc-java` (Apache-2.0, ~25–35 МБ, полный Chromium WebRTC).
   - *Рекомендация:* `libdatachannel` через собственный минимальный `native/win_rtc` (~300 строк C++), т.к. протокол Focus Host использует исключительно бинарный DataChannel (`XaFrame`). Нужен аппрув лицензии MPL-2.0 и выбора библиотеки.
7. **Скоуп опциональных функций (Wave 6):**
   - **R4b (TrackVideo):** делать ли декодер клипов через Media Foundation `IMFSourceReader` или оставить на ПК только обложку/метаданные?
   - **R9a (Discord RPC):** включать ли в Wave 6 (по умолчанию выключен в настройках)?
   - **R9b (PhoeCord):** подтверждаете окончательный статус Out-of-Scope?
8. **Установщик, подпись кода и миграция legacy `0.3.53` (R8a/R8b, Wave 5):**
   - Есть ли сертификат подписи (Authenticode / EV / Trusted Signing) для `xMusic.exe` и установщика?
   - При обновлении поверх `old/xmusic-desktop 0.3.53`: переносить ли настройки (`settings.json` → `prefs`) и офлайн-кэш автоматически, или начинать чистый профиль `unified` с одноразовым импортом только `youtube`/настроек?
