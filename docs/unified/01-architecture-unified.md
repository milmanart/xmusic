# 01 — Архитектура unified xMusic (KMP + Compose Multiplatform)

> **Актуальное состояние (27.12.2026):** проект перенесён из `unified/` в корень ветки `main`; Android host — в `apps/android`; desktop P0–P4 (DPAPI SecretStore, опциональный Connect, DesktopDownloads, Windows tray/hotkeys/sleep inhibit, DesktopSettingsCard) и последующие фазы — см. `05-session-report.md` и `06-review-and-verification.md`. Разделы ниже — исторический снимок архитектуры на 26.12.2026.

Статус: рабочий документ от 26.12.2026, ветка `feat/unified-multiplatform`, аддитивная сборка `unified/`.
Источники: `docs/unified/00-audit-matrix.md` (аудит платформ), `docs/unified/02-baseline-metrics.md` (baseline и пороги приёмки),
`docs/unified/brain/2026-12-26-astra-6.3-plan.md` (план) и `docs/unified/brain/2026-12-26-neon-xhigh-review.md` (ревью и уточнения).
Фактическое состояние кода подтверждается чтением `mobile/shared/src`, `mobile/xcore`, `unified/native/xcore`, `xmusic/`.
Результаты прогонов unified-сборки в этом документе не выдумываются: они фиксируются в `docs/unified/05-session-report.md`.

---

## 1. Назначение, цели и не-цели

**Цель.** Один xMusic для Android, Windows, iOS и macOS на Kotlin Multiplatform + Compose Multiplatform с нативными модулями там, где без них нельзя (аудиоядро `xcore`, WebRTC, ML-ускорители, сервисы ОС). Существующие реализации не переписываются «на лету»:

- `xmusic/` — Windows Python 0.3.53 (эталон поведения и референс для EQ/Focus/стриминга);
- `mobile/` — Android 0.1.73 (`versionCode 74`, эталон и источник истины KMP-кода, локальный git-репозиторий);
- `connect_server/` — брокер Connect `proto: 2` (менять протокол запрещено).

**Цели первого этапа (вертикальный срез):**

1. Исполняемый Windows-клиент на Compose Desktop (JVM) с гостевым каталогом InnerTube и реальным аудиотрактом `xcore` (Opus/WebM, 48 кГц, WASAPI через miniaudio) либо честным экраном недоступности движка.
2. Проверяемые Android-библиотеки: те же KMP-модули компилируются под Android (`compileAndroidMain`) и проходят host-JVM тесты.
3. Единые контракты аудио, ML/возможностей, адаптивного UI и честный реестр возможностей (`CapabilityRegistry`) без фиктивных переключателей.

**Не-цели и явные ограничения:**

- Никакой упрощённой замены звука: поток и PCM — только в RAM, без записи на диск; офлайн-загрузки — отдельный контур.
- Не переносить целиком `androidApp` (PlaybackService, FocusHostService, QNN/LiteRT, подпись, FocusPack) в этом срезе — это следующий этап (см. `04-mac-ios-checklist.md`).
- Не реализовывать в этом срезе: production-Connect-брокер и вход, WebRTC/Focus Host, реальный FIR-DSP EQ в C++, офлайн-загрузки, видео-клип, перевод субтитров, OTA-обновления, tray/автозапуск/sleep inhibit. Всё перечисленное — честно `Unavailable`/`Degraded` в `CapabilityRegistry`, а не работающая кнопка.
- Релиз, OTA-фиды, серверная часть, подпись/нотаризация и магазины приложений — вне среза (чеклист — в `04-mac-ios-checklist.md`).
- Не утверждать, что NPU/GPU реально исполняют модель, без профилировщика или строгого запрета тихого CPU-фолбэка (см. §6).

---

## 2. Правила владельца и ограничения

| Правило | Следствие для кода и сборки |
|---|---|
| Локальный `mobile/` — источник истины (не git-подмодуль, исключён из корневого `.gitignore`) | `unified/` — самостоятельный Gradle-проект со своими `settings.gradle.kts`, wrapper, `libs.versions.toml`. Никаких `includeBuild`/`srcDirs` на `mobile/`. Обычная сборка работает без `mobile/`. |
| Только аддитивно в `unified/` | Не менять `mobile/`, `xmusic/`, `connect_server/`, `docs/ARCHITECTURE.md`, `docs/unified/00-*`, `02-*`. Правки поведения — только в копиях внутри `unified/`. |
| Ветка `feat/unified-multiplatform` | Все изменения — в ней; существующие реализации остаются эталонами до подтверждения паритета. |
| Один владелец импорта | `unified/tools/sync-mobile.ps1` + манифест (`upstream-manifest.json`, режимы `copy`/`adapt`/`skip`, SHA-256 обеих сторон). Check по умолчанию без записи; Apply — только явный список `copy` с неизменённой целью; в `mobile/` скрипт не пишет никогда. |
| Секреты и подпись никогда не в git | Никаких cookies, токенов, ключей подписи, `google_oauth.json`, `local.properties`, `prefs.json`, артефактов `build/` в репозитории. |
| Эталонные baseline-тесты не ломаем | `pytest` (315 passed / 3 skipped) и Android JVM-тесты baseline (37 suites / 186 тестов) — контрольные точки; детали в `02-baseline-metrics.md`. |
| Общие изменения проверяются на Android и Windows | См. `AGENTS.md`; для unified это `compileKotlinDesktop` + `compileAndroidMain` + `desktopTest` + `testAndroidHostTest` с точной сводкой по XML. |

**Снимок дерева `unified/` на 26.12.2026 (в процессе наполнения):** присутствуют `native/xcore` (собранные `xcore.dll`/`xcore_tests.exe` в `build/windows-x64`, см. §5) и каркас Gradle (`settings.gradle.kts` со списком 11 проектов, `gradle/libs.versions.toml`, wrapper). Перенесённые исходники уже лежат в `base/`, `net/`, `connect/`, `audio/`, `personalization/`, `audiomood/`, `offload/`, `player/`, `ui/` (включая `ui/src/commonMain/composeResources`: Onest, OFL, drawable). Модули `:ml`, `:apps:desktop`, `build.gradle.kts` модулей, `capability/*`, `audio/dsp/*`, `desktopMain`-actuals и `tools/sync-mobile.ps1` добавляются параллельно; их наличие и зелёность сборки подтверждаются в `05-session-report.md`.

---

## 3. Модульный граф

Десять KMP-библиотек и исполняемый `:apps:desktop`. Пакеты Kotlin сохраняются (`win.milmanart.xmusic.*`), включая JNI-имена `win.milmanart.xmusic.audio.XCoreNative`; Android namespace у библиотек — отдельный (`win.milmanart.xmusic.unified.<module>`). Направление зависимостей — от потребителя к поставщику. `api` — типы в публичных сигнатурах, остальное — `implementation`.

| Модуль | Ответственность и владение | Source sets | Зависимости (api / impl) | Ключевые контракты | Остаётся нативным/платформенным |
|---|---|---|---|---|---|
| `:base` | `Platform.kt`, `Lang.kt`, `CrashLog.kt`, `diagnostics/StructuredLog.kt` + actuals; новый `capability/*` (`FeatureKey`, `FeatureState`, `CapabilityRegistry`). `AppLanguage` actual. | commonMain, androidMain, desktopMain, iosMain | api: `ktor-client-core`, `kotlinx-coroutines-core`, `kotlinx-serialization-json`. impl: `compose.runtime` (для `mutableStateOf` в `Lang.code`), JSON для диагностики, OkHttp (Android/desktop), Darwin (iOS). | `Platform` (время, язык, регион, единый `HttpClient` без дискового кэша), `xlog`, `platformLocked`, `Lang`/`tr`, `StructuredLog` (allowlist + редактирование), `CapabilityRegistry` (наблюдаемый снимок). | Реализации `Platform`/`xlog`/`platformLocked`/`AppLanguage` по платформам; на iOS — Darwin. |
| `:net` | `innertube/*`: `InnerTube.kt`, `Models.kt`, `AudioQualityPolicy.kt`, `JsonPath.kt`, `JsChallengeSolver.kt`. | commonMain (код платформенно-нейтрален), commonTest | api: `:base`, Ktor core, coroutines core. impl: serialization-json. | `InnerTube` (каталог, `stream`, `trackMedia/Lyrics/Clip/Captions/Artist`, `setTrackLike`, `playbackEvent/Diagnostics`), `AudioTier`/`AudioNetworkSpeed`/`AudioQualityPolicy`, `Prefs`, `JsChallengeSolver`. `internal`-парсеры остаются внутри `:net`. | JS-решатель: Windows — Deno/`yt_dlp_ejs` (в Python-эталоне) или WebView; Android — headless `WebViewJsSolver`; iOS — будущий WKWebView/JSCore. В `:net` — только интерфейс. |
| `:connect` | `connect/*`: `ConnectClient.kt`, `ConnectModels.kt`, `ConnectHttp.kt`, `SecretStore.kt`; androidMain `KeystoreSecretStore.kt`, `ConnectHttp.android.kt`; iosMain `ConnectHttp.ios.kt`. | commonMain, androidMain, desktopMain, iosMain | api: `:net`, Ktor core, coroutines core, serialization-json. impl: `:base`, Ktor WebSockets, OkHttp (Android/desktop), Darwin (iOS). | `ConnectClient` (`PROTO = 2`), `SecretStore` get/put/clear, `ConnectHttp` (отдельный WS-клиент), `remoteTrackIndex`. | WebSocket-движок (OkHttp/Darwin), Keystore/DPAPI/Keychain, Google-auth UI (Credential Manager/WebView2 в приложении). |
| `:audio` | `audio/AudioEngine.kt` (общий контракт), платформенные `AudioEngine.*.kt`, `XCoreNative`, `MdxNative`; планируемый `audio/dsp/*` (профиль/пресеты/FIR-дизайн EQ); планируемый `HeadlessAudioTrack`/обёртка над host-track. | commonMain, androidMain, desktopMain, iosMain | api: собственные контракты (`AudioEngine`, `AudioTrack`, `EngineStatus`, `TrackInfo`, `EngineEvent`, `EqControl`, `HeadlessAudioTrack`); `:base` для `xlog`. impl: нативная `xcore` при исполнении (Android JNI / Windows `xcore.dll` / macOS `libxcore.dylib` / iOS static cinterop). | `AudioEngine`/`AudioTrack` (см. §5), `createAudioEngine()`, `EqControl` (опционально), `close()` (идемпотентный). | Вся DSP/декодинговка в C++ `xcore` (Opus/WebM, ByteStore/PcmStore, микшер, miniaudio, MDX STFT/iSTFT); JNI/`XCoreLoader`; на iOS — cinterop. |
| `:personalization` | `personalization/*`: `ChoiceTracker`, `HomeSessionCoordinator`, `HomeFilterRanker`, `MoodPriorV2`, `ShadowEvaluator`, `Telemetry`, `ModelRegistry`, `PersonalizationStore` (включая `InMemoryPersonalizationStore`). | commonMain, commonTest (векторы `MoodPriorV2` переносятся из `java.io.File` в фикстуру/JVM-тест) | api: serialization-json (открытые DTO `Telemetry`), coroutines (открытые `Flow`), `:base` (`platformLocked`). | `PersonalizationStore`, `ChoiceTracker`, `HomeFilterRanker`, `HomeSessionCoordinator` (retrain/rollback/erase/export), `MoodPriorV2`. | Персистентность: Android `SqlitePersonalizationStore`/`FileModelRegistry` в `androidApp`; на Desktop — `InMemoryPersonalizationStore` в срезе. |
| `:audiomood` | `audiomood/{DspFeatureExtractor,MelFrontend96,StreamingMoodAggregator}.kt`. | commonMain, commonTest | api: `:personalization` (типы признаков), `:base`. impl: без ML-рантаймов. | Извлечение аудиопризнаков настроения 48k→16k, mel96, streaming-агрегация. | Анализатор `AndroidAudioMoodAnalyzer` — в Android-приложении; на Desktop в срезе не подключён. |
| `:offload` | `offload/*` и `offload/host/*`: `OffloadClient`, `LocalFocus`, `RtcLink`, `IceFilter`, `XaFrame`, `HostGrid`, `HostSource`, `HostSeparator`, `FocusHostCore`, платформенные `RtcLink.android.kt`/`RtcLink.ios.kt`, `XcoreHostSource.kt`, `AnswererHostLink.kt`. | commonMain, androidMain, desktopMain, iosMain | api: `:audio`, `:connect`, coroutines core. impl: `:base`, serialization-json, `webrtc-kmp` (только androidMain). **Не зависит от `:ml`** (цикла нет). | `OffloadClient` (2.5-с grace, 15-с gap grace, 1.3-с fade tail, LAN-only `IceFilter`), `LocalFocus`/`LocalFocusState`, `RtcLink`/`RtcAnswerer`, `FocusHostCore`, `HostGrid`. | WebRTC (Android `webrtc-kmp`; Desktop — явный FAILED/unsupported до адаптера; iOS — `UnsupportedRtcLink`); хост-декодер через `HeadlessAudioTrack` из `:audio`; реальный `LocalFocus` — в androidApp. |
| `:player` | `player/*`: `Player.kt`, `StreamLoader.kt`, `Downloads.kt`, `QueueWindow.kt`, `ServerResume.kt`, `LocalVolumeBridge.kt`. | commonMain, commonTest | api: `:net`, `:audio`, `:connect`, `:offload`, `:personalization`, Ktor core, coroutines core. impl: `:base`, serialization-json. | `Player` (`PlayerUi`, `Progress`, `attachConnect`, `attachOffload`, `attachChoiceTracker`, `setLike`, `shutdown()`), `StreamLoader` (internal), `Downloads` (nullable `player.downloads`). | `Downloads`/`OfflineFile` — за платформенным хранилищем (в срезе `downloads = null`). |
| `:ml` | Новые контракты `win.milmanart.xmusic.ml`: `ComputeDevice`, `ModelDescriptor`, `MlModelRegistry`, `ArtifactVerifier`, `MlRuntime`, `MlSession`, `VerificationReports`, `FallbackPolicy`, `SeparatorProvider`, `FutureProviders`; source-level мосты `AndroidFocusBridge`, `WindowsDirectMlBridge`, `AppleCoreMlBridge`. | commonMain, androidMain, desktopMain, iosMain, commonTest | api: `:base` (только). impl: coroutines core, serialization-json. **Без `:offload`, `:player`, `:ui`, `:audio`.** | `CapabilityRegistry`-совместимые отчёты `PlacementReport`/`BenchmarkResult`/`FidelityReport`; `SeparatorProvider.separate(...)`; будущие `AudioFeatureProvider`/`EmbeddingProvider`/`RankerProvider`. | Реальные рантаймы: Android ORT/QNN/LiteRT, Windows ORT+DirectML, Apple CoreML/Metal — в адаптерах/приложении, не в `:ml`. |
| `:ui` | `ui/*`, `qr/Qr.kt`, `update/UpdateUi.kt`, все UI-actual, `commonMain/composeResources` целиком; планируемые `WindowLayout.kt`, `AdaptiveScaffold.kt`, `CapabilityUi.kt`, `DesktopShortcuts.kt`; правки `App.kt`/`Pages.kt`. | commonMain, androidMain, desktopMain, iosMain, commonTest, desktopTest | api: `:player`, `:net`, `:connect`, `:offload`, `:personalization`, `:base`, Compose runtime/foundation/material3/ui/resources, coroutines (для `UpdateControl`). impl: Coil compose + network-ktor3, lifecycle-runtime-compose, Haze, JSON, Ktor core; androidMain: activity-compose, core-ktx, coroutines-play-services, ML Kit translate/language-id; desktopMain: coroutines-swing. | Единый `@Composable App(...)` с nullable-зависимостями (`connect`, `updates`, колбэки входа/QR), `CapabilityRegistry`-снимок, `WindowLayout`/`AdaptiveScaffold`. | `TrackVideo.android.kt` (MediaPlayer/TextureView), `ChunkedClipSource`, `SubtitleTranslator` (ML Kit), `PlatformBackHandler`/`PlatformSystemBars`; на Desktop/iOS — no-op/пустой перевод, видео недоступно. |
| `:apps:desktop` | Новый JVM-launcher: `Main.kt`, `DesktopGraph`, `DesktopOs`, `FilePrefs`, `DesktopSecretStore` (+ `InMemorySecretStore`), `DesktopIntegration`, `UnavailableAudioEngine`, smoke-флаг `--smoke-exit-ms`, планируемые `DesktopShortcuts`. | `src/main/kotlin`, `src/test/kotlin` (JVM-приложение, не KMP) | impl: `:ui`, `:player`, `:base`, `:net`, `:connect`, `:audio`, `:offload`, `:personalization`, `:audiomood`, `:ml` (по фактическим импортам), `compose.desktop.currentOs`, `kotlinx-coroutines-swing`, `ktor-client-okhttp`. | `DesktopGraph` (сборка и shutdown), `DesktopOs` (`WINDOWS`/`MACOS`/`OTHER`), `FilePrefs`, `SecretStore`, `DesktopIntegration` (абстракции Tray/Hotkeys/MediaSession/SleepInhibitor/PowerEvents). | `xcore.dll`/`libxcore.dylib`, DPAPI/Keychain, нативные tray/горячие клавиши/медиаслужбы, TLS-хранилище ОС (`Windows-ROOT` / Keychain). |

### 3.1. Диаграмма зависимостей (ацикличная)

```
  :apps:desktop  (JVM launcher, DesktopGraph, DesktopOs, FilePrefs, DesktopIntegration,
                  платформенные ML-адаптеры/мосты)            [вершина графа, impl всех библиотек]
        │
        ▼
  :ui  ──────────────────────────────────────────────────────┐
   │  api: :player :net :connect :offload :personalization   │
   │       Compose runtime/foundation/material3/ui/resources │
   ▼                                                         ▼
  :player ──► :net ──► :base                         :audiomood
   │  │  │                                                 │ (api)
   │  │  │                                                 ▼
   │  │  └──► :personalization ──► :base           :personalization ──► :base
   │  ├─────► :connect ──► :net, :base
   │  ├─────► :audio ──► :base
   │  └─────► :offload ──► :audio, :connect, :base
   │
   └─ (ребра :ui/:apps:desktop к :ml, :audio, :offload, :personalization, :base — по фактическим импортам)

  :ml ──► :base                (единственная библиотечная зависимость; без :offload/:audio/:player/:ui)
  :offload ──► :audio, :connect (без :ml — цикла нет)
  :net ──► :base
  :audio ──► :base + собственные контракты audio
```

Сводка рёбер (потребитель → поставщик):

```
:apps:desktop → :ui, :player, :base, :net, :connect, :audio, :offload, :personalization, :audiomood, :ml
:ui           → :player, :net, :connect, :offload, :personalization, :base (+ Compose, Coil, Haze)
:player       → :net, :audio, :connect, :offload, :personalization, :base
:audiomood    → :personalization, :base
:offload      → :audio, :connect, :base
:connect      → :net, :base
:net          → :base
:audio        → :base
:personalization → :base
:ml           → :base
```

Инварианты графа (проверяются в отчёте):

- `:ml` зависит только от `:base` (+ coroutines/serialization). Нет ребра `:ml ↔ :offload` ни в одну сторону.
- Связка ML с аудио/Focus — только в платформенных адаптерах (`androidApp`/`:apps:desktop`/будущий `:focus-adapters`), а не в библиотеках.
- `:ui` не зависит от `:apps:*`; `:apps:desktop` — вершина графа.
- Никаких `friend paths` между production-модулями: необходимое открывается точечно (`internal` → `public`) по списку из плана (ревью, §1.1): в `:net` — `AudioTier`, `AudioNetworkSpeed`, `dedupeSongs`, методы `InnerTube` и типы `Models.kt`; в `:connect` — `List<Song>.remoteTrackIndex`; в `:player` — прокси `trackMedia/trackClip/trackArtist/trackCaptions/trackLyrics` и `setLike`; хелперы и `StreamLoader` остаются `internal`.

### 3.2. Source sets и платформы

- **commonMain** — весь платформенно-нейтральный код: каталог, Player, Connect-протокол, персонализация, аудиомод, offload-логика, UI, ML-контракты, `CapabilityRegistry`, EQ-профиль/FIR-дизайн.
- **androidMain** — JNI-обёртки `xcore`, `KeystoreSecretStore`, `ConnectHttp.android.kt` (OkHttp+WS), `RtcLink.android.kt` (webrtc-kmp), `XcoreHostSource`, `AnswererHostLink`, Android UI-actuals (видео, перевод, back/system bars).
- **desktopMain** — Windows и macOS как одна JVM-цель `jvm("desktop")`: `Platform.desktop.kt`, `ConnectHttp` (OkHttp), `AudioEngine.desktop.kt` + `XCoreLoader`/`XCoreNative`/`MdxNative`, `createRtcLink`/`createRtcAnswerer` с явным FAILED/unsupported, UI-actuals (Esc-back, пустые system bars, пустой перевод, `trackVideoAvailable=false`). Различия Windows/macOS — через runtime `DesktopOs` (`WINDOWS`/`MACOS`/`OTHER`), а не отдельный source set.
- **macOS — это JVM Compose Desktop + Skiko (Metal) + JNI к `libxcore.dylib` + runtime-адаптеры `DesktopOs`** (пути профиля `~/Library/Application Support/xMusic-Unified`, Keychain, `⌘`-шорткаты, Now Playing/MPRemoteCommandCenter). `macosMain`/`macosArm64` в этом графе **не существует**; переход на Kotlin/Native macOS — только отдельным решением (потребует `appleMain`, разнесения actual'ов и проверки зависимостей).
- **iOS** — целевые `iosArm64`/`iosSimulatorArm64` объявлены в `mobile/shared/build.gradle.kts` и переносятся в библиотеки `unified/` (на Windows не собираются; на Mac включаются согласованно во всём графе или условным флагом). Существующие `iosMain`-файлы разложены по владельцам; это **заглушки**: `createAudioEngine()` бросает `UnsupportedOperationException`, `RtcLink.ios.kt` — `UnsupportedRtcLink`/`UnsupportedRtcAnswerer`, `trackVideoAvailable=false`, `SubtitleTranslator.languages=emptyList()`, `BackHandler.ios`/`PlatformSystemBars` — no-op, `ConnectHttp.ios.kt` — Darwin-клиент без подключения. Компиляция и поведение iOS на Windows не проверялись (чеклист — `04-mac-ios-checklist.md`).

---

## 4. Границы и правила (что нельзя нарушать)

1. **UI никогда не владеет жизненным циклом** аудио, загрузок или ML. `:ui` только читает `StateFlow`/снимки и вызывает интенты (`player.*`, `connect.*`, `capabilities.*`). Движок, `Player`, `OffloadClient`, `ConnectClient`, HTTP-клиент и `CapabilityRegistry` создаёт и закрывает `DesktopGraph` (в Android — `XMusicApp`/Application-скоуп).
2. **Один владелец процесса и явный shutdown.** `DesktopGraph.shutdown()` идемпотентен и вызывается при закрытии окна и из shutdown-hook: остановить новые команды → `player.shutdown()` (отменить загрузчики/RTC/цикл Player, снять next/current, освободить треки, остановить устройство) → `offload?.close()` → `connect?.close()` → `audioEngine.close()` ровно один раз → `httpClient.close()` (+ закрытие OkHttp dispatcher/pool, иначе JVM висит до 60 с) → сброс `FilePrefs`. Ожидания — не на UI-потоке. Повторный выход и выход во время загрузки — тест.
3. **JNI-lifecycle.** Вызовы в `XCoreNative` не могут пересекаться с освобождением handle: управление сериализуется, `close()` перехватывает write-lock и ждёт завершения активных вызовов; одного `AtomicLong` недостаточно. `stopDevice()` ≠ `destroy()`. `createAudioEngine()` на Desktop создаёт новый экземпляр (не мёртвый `lazy`-синглтон после `close()`).
4. **Нет дублирующих источников состояния.** Воспроизведение — `PlayerUi`/`Progress` из `Player`; при активном Connect источник правды — состояние брокера (`state.put`/`state`), локально без Connect — `Player`. Доступность функций — только `CapabilityRegistry` (не `Platform.name` и не локальные флаги в UI). Второго «контроллера воспроизведения» для ML нет.
5. **Нет дублирующего IPC и лишних копий больших буферов.** Поток от сети до устройства: `StreamLoader → nextFetch/feed → ByteStore → WebM/Opus → PcmStore → Engine::render`. JNI-буферы передаются без промежуточных копий целого трека; окна ограничены, `bytesResident`/`pcmBytes`/`decodedUntil`/`underruns`/`soft_pauses` наблюдаемы.
6. **Только RAM для звука.** Сжатые байты — разреженные страницы `ByteStore`; PCM — страницы `PcmStore` (1 с, готовность блоками 20 мс, lock-free чтение в callback, `Retirer` для освобождения); `track.cpp`: оригинал 30 с назад / 60 с вперёд; длинные потоки — 60 с назад / 300 с вперёд с лимитом 48 MiB сжатых байт; инструментал 1 с назад / 20 с вперёд; на диск ничего не пишется. **Офлайн-загрузки** — отдельный явный контур (`DeviceDownloads`/`downloads.py`), не смешивать с `ByteStore`/`PcmStore`.
7. **Никаких фиктивных возможностей.** Если адаптер не работает, UI показывает причину и действие (повтор/настройка) из `CapabilityRegistry`, а не переключатель-пустышку.

---

## 5. Аудиоархитектура

### 5.1. Контракт `AudioEngine`/`AudioTrack` (`unified/audio/src/commonMain/.../audio/AudioEngine.kt`)

- `AudioEngine`: `createTrack(contentLength, indexEnd)`, `setTrack(track?, startSample)`, `setNext(track?)`, `play(fadeMs=15)`, `pause(fadeMs=120)`, `seek(sample)`, `setVolume`, `setVocalOff`, `status(): EngineStatus`, `pollEvent(): EngineEvent?`, `stopDevice()`, `version`; добавляются `close()` (идемпотентный) и опциональный `EqControl` (профиль, фактическое состояние, задержка, результат применения).
- `AudioTrack`: `id`, `feed(offset, data, off, len)`, `nextFetch(maxLen)`, `setFetchLimitMs`, `info(): TrackInfo`, `release()`, `readBytes`, `clusterAt`, `instWrite/instReset/instReadyUntil` (`host`-вариант), `hostInstSelected()`, `origRead(...)`.
- `EngineStatus`: `state`, `buffering`, `cursor`, `framesPlayed`, `underruns`, `sampleRate`, `vocalMix` (g×1000), `trackId`, `softPauses`, `outputLatencyMs` (AAudio-таймстемпы; на не-Android `-1` — зафиксировано как ограничение).
- `EngineEvent`: `TrackEnded`, `TrackChanged`, `Buffering`, `DeviceError` — сверяются с `trackId`; ровно один `TrackChanged` на gapless-переход.
- Для `:offload` (`XcoreHostSource`) вводится узкая публичная абстракция `HeadlessAudioTrack`/`HostAudioSource` (`feed`, `info`, `decode`, `origRead`, `evict`, `release`) с `expect fun createHeadlessAudioTrack(...)`; `internal XCoreNative` не экспортируется наружу.

### 5.2. `xcore`: C ABI, JNI, Windows-сборка

- `unified/native/xcore` — единственный владелец C++/CMake: `include/xcore.h` (C ABI для Android JNI и будущего iOS cinterop), `src/{engine,track,bytestore,pcmstore,webm,mdx_stft,xcore,miniaudio_impl}`, `third_party/{miniaudio 0.11.26, libopus 1.6.1}`, `android/xcore_jni.cpp`, `desktop/xcore_jni_desktop.cpp`, `tests/xcore_tests.cpp`.
- Движок 48 кГц, miniaudio → WASAPI/AAudio/OpenSL ES/CoreAudio; декодер — собственный WebM/Opus-ридер (AAC/MP4/FFmpeg-min в `xcore` **нет**); `mdx_stft.cpp` — STFT/iSTFT и ресемплинг 48↔44.1 кГц вокруг окна MDX-Net Inst HQ 4 (`CHUNK_48=284214`, `STEP_48=278640`, `TRIM_48=2787`); host-track (`xc_host_track_*`) — headless-трек без устройства для Focus-хоста.
- **Windows x64:** `xcore.dll` собирается MSVC 14.51 + Ninja (`unified/native/xcore/scripts/build_windows.cmd`, CMake-опции `-DXCORE_DESKTOP_JNI=ON -DXCORE_BUILD_TESTS=ON`), экспортирует **36** JNI-символов `Java_win_milmanart_xmusic_audio_XCoreNative_*` с теми же именами, что Android `XCoreNative`. `XCoreNative` в `:audio/desktopMain` — `object` с теми же именами; загрузка `xcore.dll` через `XCoreLoader` (свойство `-Dxmusic.xcore.path`/`-Dxmusic.xcore.dir`, env `XMUSIC_XCORE_DIR`, каталог приложения, fallback `System.loadLibrary`); в тестах/задачах — `-PxcoreDir=...`.
- **Статус тестов xcore (по `unified/native/xcore/README.desktop.md`):** 11 из 12 групп `test_*` проходят; `test_host_handoff` падает на 4 проверках (строки 383, 390, 407, 419) — наследуемое расхождение `mobile`: рампа вокала в коде 1.0 с, а тест ждёт полный инструментал через 80 мс; `test_xf_track_lifetime` флакует на живом WASAPI-устройстве (колбэк успевает завершить 15-мс кроссфейд за 20 мс сна; наблюдалось ~1 из 10 прогонов). Это не MSVC-регрессия; сборка `xcore_tests.exe` возвращает код 1 из-за этих двух тестов. Отдельно обязателен JVM-тест DLL (`:audio:jniSmoke` с `-Xcheck:jni`) — загрузка, lifecycle, гонка `status()`/`close()`, `mdxForward`/`mdxInverse`.
- **Windows Python-эталон** (`xmusic/`): 44.1 кГц, PyAV (FFmpeg в процессе, WebM/Opus + AAC/MP4), `ByteStore`/`PcmStore` (PCM-страницы 4 с, окно до 160 MiB), `sounddevice` WASAPI shared, `_AudioRing`/`_mix_thread`, микшер, EQ, `SeparatorProcess` (DirectML FP16/CPU, `UNLOAD_AFTER_S=300`). Остаётся референсом до подтверждения паритета; `xmusic/` не изменяется. Единицы времени/позиции в unified — сэмплы 48 кГц (`Player.currentCursorMs` делит на 48, `OFFLOAD_SR = 48_000`), не подменять частоту константой из Python.

### 5.3. Эквалайзер (EQ)

- **Доменный слой в `:audio/commonMain/.../audio/dsp` (порт из `xmusic/audio/eq.py`):** 10 полос `31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000` Гц; диапазон ±12 дБ; хранение/округление 0.1 дБ; мусор → `0.0`; `preampDb = -max(0, max(gains))`; 7 пресетов (`flat`, `clarity`, `bass`, `loud`, `vocal`, `acoustic`, `electronic`) + `custom`; flat-bypass при `|g| ≤ 0.05`; `groupDelaySeconds(sr, taps) = (taps-1)/(2·sr)` при включённом EQ (для 4096 taps @ 48 кГц ≈ 42.7 мс, плюс фактическая буферизация; не компенсировать дважды в прогрессе/Connect).
- **Дизайн фильтра:** линейно-фазовый FIR 4096 отсчётов, интерполяция дБ по лог-частоте, Hann-окно, FFT overlap-save; подготовка коэффициентов вне звукового потока; при смене пресета — кроссфейд со старым фильтром/выровненным по задержке bypass; сброс хвоста при seek/разрыве.
- **C++ DSP в `xcore` — следующий этап.** В текущей копии `engine.cpp` рендер вызывается из `data_cb`, поэтому реальный FIR требует отдельного producer-потока и ограниченной очереди (без JNI/аллокаций/mutex в callback) либо доказанного RT-бюджета. **Не утверждать, что EQ активен в плеере:** до проверки слышимого DSP `FeatureKey.EQUALIZER` в реестре = `Unavailable`/`Degraded` с причиной, в UI нет рабочего переключателя; профиль/пресеты/векторы сдаются отдельно и проверяются тестами на 44.1 и 48 кГц.

---

## 6. ML и ускорители

### 6.1. `CapabilityRegistry` (`:base`, пакет `win.milmanart.xmusic.capability`)

- Наблюдаемый `StateFlow` снимка; ключ `FeatureKey`: `AUDIO_ENGINE`, `FOCUS_LOCAL`, `FOCUS_NPU`, `FOCUS_GPU`, `FOCUS_HOST`, `EQUALIZER`, `CONNECT_SYNC`, `YOUTUBE_SIGN_IN`, `OFFLINE_DOWNLOADS`, `TRACK_VIDEO`, `SUBTITLE_TRANSLATION`, `UPDATES`, `SYSTEM_TRAY`, `GLOBAL_HOTKEYS`, `MEDIA_SESSION`, `SLEEP_INHIBIT`, `WIDGETS` (плюс аудиопризнаки/эмбеддинги/ранжирование).
- Состояние `FeatureState`: `Unknown`, `Probing`, `Unavailable(reason)`, `NeedsConsent(offer)`, `Ready(detail)`, `Degraded(reason, fallbackDetail)`. У каждого — стабильный `reasonCode`, локализуемая подсказка и допустимое действие. `NeedsConsent` — нулевой сетевой I/O до согласия.

### 6.2. Контракты `:ml` (пакет `win.milmanart.xmusic.ml`)

| Контракт | Ответственность |
|---|---|
| `Accelerator`, `ComputeDevice` | CPU/GPU/NPU; отдельно backend (ORT/DirectML, ORT/QNN, LiteRT, CoreML) и provider; стабильный id, vendor, arch/ABI, версии ОС/драйвера/рантайма, precision, форматы, лимит памяти; запрошенный и фактический исполнитель раздельно. |
| `ModelDescriptor` | id, version, task, format, precision, sizeBytes, sha256, файлы/зависимости, диапазон runtime/OS, ABI, допустимые устройства, I/O (имя, dtype, shape, layout), версия препроцессинга, частота/каналы/окно/шаг/trim/нормализация/постобработка; модель ≠ плагин ≠ производный кэш. |
| `ArtifactVerifier`, `MlModelRegistry` | `list/resolve/verify/activate/rollback`; проверка доверенного манифеста, размера и SHA-256 распакованных файлов, ограничений путей/объёма, совместимости до загрузки рантайма; временная установка, атомарное переключение, откат; **отдельно** от `personalization.ModelRegistry`. |
| `MlRuntime`, `MlSession` | `probe`, `supports`, `load(verifiedModel, device, options)`, `run(inputs, outputs, deadline)`, `release`; сессия владеет нативными ресурсами, буферы переиспользуются, отмена, serial access при требовании backend, ожидание активных вызовов перед `release`, запрет `run` после закрытия. |
| `PlacementReport`, `BenchmarkResult`, `FidelityReport` | запрошенное устройство, реальное распределение узлов/подграфов по провайдерам и источник доказательства; `PlacementStatus`: `Verified`, `Mixed`, `Unknown`, `Failed`. Холодная компиляция, warmup, p50/p95 на окно, память, ошибки; эталонный тензор/PCM, конечность, размер, смещение, max abs/RMS, корреляция; допуски на модель/precision. |
| `FallbackPolicy`, `SeparatorProvider` | выбор с учётом согласия, качества, скорости, питания, тепла и памяти; `separate(window, out, ahead)`; после сбоя — ограниченные повторы, другой подтверждённый исполнитель, CPU только при допустимой политике, иначе оригинал с причиной. Будущие `AudioFeatureProvider`/`EmbeddingProvider`/`RankerProvider` — над тем же runtime, без принудительного PCM/MDX-формата. |

### 6.3. Правило проверки размещения (без ложных NPU-заявлений)

- Наличие EP в списке, распознанный SoC и успешный `load` — только предварительные признаки. `Verified` для NPU ставится лишь при строгом запуске без CPU-fallback **и** отчёте профилировщика; скрытый переход части графа на CPU → `Mixed`; нет доказательств → `Unknown` (не показывать «работает на NPU»).
- Кэш выбора (`focus.pinned`-аналог) привязан к хешу модели, устройству, ОС/драйверу, версии рантайма, точности и препроцессингу; при их изменении инвалидируется; ручная перепроверка доступна.
- Порядок выбора сохраняет платформенные кандидаты: исключить несовместимые/повреждённые → fidelity-контроль → скорость на одинаковых окнах (ориентир RTF 1,15×; для `HostGrid.STEP_48=278640` ≈ 5805 мс звука и ≤ ~5048 мс медианы на шаг) → p95/энергия. Android: QNN HTP strict (u16u8/FP16) → QNN GPU → QNN hybrid → MediaTek LiteRT NPU → LiteRT GPU → CPU; для QNN-тиров тихий CPU-фолбэк запрещён; учитываются thermal/saver. Windows-эталон: ORT+DirectML FP16 (sequential, отключение memory pattern как в `separation/mdx.py`), CPU fallback, `device: auto/gpu/cpu`; обычная JVM-зависимость ORT не гарантирует DML — нужна проверенная сборка/мост.

### 6.4. Границы адаптеров

- **Android:** тонкая обёртка над существующим `LocalFocusEngine : LocalFocus` (и `FocusDevice`/`FocusPack`/`LiteRtFocus`/`LocalFocusSeparator`) в `androidApp`; не дублировать QNN/LiteRT/ORT, планировщик, загрузку FocusPack и QNN context cache (`filesDir/models/...`, инвалидация по fingerprint, `prewarmCachedFocus`), `trimAfterNpuReady`. Существующие оптимизации (QNN-кэш, Focus pack вне APK, benchmark/pin, запрет тихого CPU-фолбэка) сохраняются.
- **Windows:** адаптер ORT+DirectML через отдельный C/JNI-мост (в срезе — честный `Unavailable` в `WindowsDirectMlBridge`); STFT/iSTFT — из `xcore` (`MdxNative`).
- **Apple:** source-level декларация CoreML/Metal моста (`AppleCoreMlBridge`, iOS — Native interop, macOS — нативная библиотека); до компиляции/замеров на Mac — `Unknown`/`Не проверено`.

Тесты `:ml` на fake-рантаймах: повреждение SHA-256/размер, неверная ABI/форма, отмена установки и откат, `consent=false` → 0 I/O, смена драйвера, `strict → mixed → CPU`, ложноположительный NPU, NaN/Inf, плохая точность, превышение RTF/таймаута, гонка `run/release`, отмена после seek (epoch), запрет второй сессии на тот же ресурс.

---

## 7. Платформенные сервисы и фон

- **Android (эталон в `mobile/androidApp`, подключение unified — следующий этап):** `PlaybackService` (foreground `mediaPlayback`, `MediaSessionCompat`, audio focus, `ACTION_AUDIO_BECOMING_NOISY`, медиа-уведомление), `FocusHostService` (foreground `connectedDevice`, wake/WiFi locks только при активных job), `PlayerWidget`, `AndroidVolumeBridge`, `DeviceDownloads` (`noBackupFilesDir/downloads`, `AtomicFile`, только Opus/WebM, лимит 128 МиБ/трек). Долгие офлайн-загрузки в unified Android-приложении — через системные механизмы (foreground-сервис/dataSync или WorkManager с ограничениями ОС), не через «вечный» корутин-скоуп.
- **iOS (только проектирование; на Windows не проверялось):** `AVAudioSession` (category playback, background audio mode), `MPNowPlayingInfoCenter`/`MPRemoteCommandCenter`, `URLSession` background transfers, Keychain, background modes. **Честные пределы:** в приостановленном приложении нет постоянного Focus Host и постоянного WebSocket; фоновая загрузка контролируется ОС; локальный Focus на iOS потребует CoreML/Metal и отдельного жизненного цикла; WebRTC/offload в текущем `iosMain` — `UnsupportedRtcLink`.
- **macOS (JVM) и Windows:** медиа-сервисы/трей/меню-бар/глобальные хоткеи/управление питанием — через `DesktopIntegration` (`TrayController`, `GlobalHotkeyManager`, `MediaSessionBridge`, `SleepInhibitor`, `PowerEventMonitor`). В текущем коде обеих платформ **tray, автозапуск и sleep inhibit отсутствуют** — это новая функциональность, а не перенос. В срезе — no-op реализации с честным `Unavailable` в `CapabilityRegistry`; закрытие окна завершает процесс, пока tray не работает. Sleep inhibit (Windows `SetThreadExecutionState`/macOS `caffeinate`/IOKit) — только при активном локальном звуке, снимать на паузе/ошибке/выходе; после wake — перепроверка аудиоустройства, `player.onNetworkChanged()`, `connect.onForeground()`.
- **Connect (`proto: 2`):** протокол не меняется; сервер не требуется для локального воспроизведения (`connect = null` по умолчанию, никаких обращений к боевому `wss://xmusic.milmanart.win/v1/ws` из dev/smoke). WebRTC offload — только LAN (`IceFilter`: RFC1918/link-local/ULA/`*.local`, без loopback/CGNAT/multicast/публичных), E2EE QR (`AES-256-GCM`, AAD `sid:sender:receiver:challenge`), подписанный Ed25519 конфиг (`xmusic-config-v1\n` + body, `expires_ts`, allowlist). Android↔iOS: iOS-клиент Connect (Darwin WS) не подключён к приложению, `RtcLink.ios` — заглушка; Focus Host на iOS не заявляется.

---

## 8. Адаптивный Compose UI

- **Один `App`, один набор маршрутов и каталога.** Размещение областей выносится в `unified/ui/src/commonMain/.../ui/AdaptiveScaffold.kt` + `WindowLayout.kt` (по `BoxWithConstraints`, доступная ширина в dp). Пороги — стартовое дизайнерское решение для проверки на сборке:

| Класс ширины | Размещение |
|---|---|
| **compact** (<600 dp) | Текущий мобильный: нижний плавающий rail + `CompactPlayerBar`, разворачиваемый `PlayerOverlay`, `QueueSheet`, жесты телефона. Идентичность телефона сохраняется. |
| **medium** (600–839 dp) | Вертикальный `NavigationRail` слева, одна страница, закреплённый мини-плеер снизу, очередь поверх страницы. |
| **expanded** (≥840 dp) | `NavigationRail` + центральный каталог + правая панель текущего трека/очереди ~300–380 dp (без `ModalBottomSheet`), один набор транспортных кнопок, независимая прокрутка панелей. При нехватке места для контента — возврат к medium; при малой высоте сворачивать обложку, оставлять seek и кнопки. |

- **Состояние переживает resize:** `route`, `catalogHistory`, `PageCache`, `showQueue`, поисковый запрос, вкладка настроек, `expanded` плеера, позиция очереди поднимаются выше `BoxWithConstraints`; страницы — стабильное место вызова либо `movableContentOf`/`SaveableStateHolder`; повторная загрузка при resize не запускается. `ChromeState`/`railOffset`/`scrimHeight`/`contentInset` не учитывают скрытую нижнюю навигацию при боковом rail; `RailScrollConnection` отключается. `QueueContent` извлекается из `QueueSheet` и переиспользуется в правой панели; на экране одна очередь. `Boolean expanded` плеера не путать с классом ширины окна.
- **CapabilityUi (`CapabilityUi.kt`, `Pages.kt`, `PlayerBar.kt`):** настройки и кнопки `VocalBtn` получают снимок `CapabilityRegistry` и доступные callbacks. NPU/GPU показываются с реальным `PlacementStatus`, Focus Host — только при готовых RTC, модели, устройстве и согласии; учитывается `FocusHostUi.otherHostName`. Без Downloads сохранённая вкладка `DOWNLOADS` ведёт на доступную. Виджеты, SMTC/tray, EQ, вход, обновления, перевод, видео, офлайн-загрузки включаются только с работающим адаптером; для недоступного — короткая причина и действие, если оно возможно. Возможности не определяются по строке `Platform.name`.
- **DesktopShortcuts.kt и обработчик клавиш окна:** `Space` — play/pause, `Ctrl/⌘+←/→` — prev/next, `Ctrl/⌘+F` — поиск, `Esc` — верхнее модальное → плеер → назад. Команды маршрутов передаются в `App` через маленький интерфейс событий. **Не перехватывать ввод в текстовых полях, IME и системные сочетания** (флаг фокуса текстового поля); исключить двойное событие от media keys и SMTC. Добавить клавиатурный фокус, Tab, hover, контекстное меню для long-press, подписи доступности.
- **Визуальный язык сохраняется:** `XTheme` (LightX/DarkX), шрифт Onest (OFL, ресурсы в `:ui`), монохром (красный — только ошибки), glass, `XIcons`, `TrackRow`, `TileCard`, анимации. Тяжёлый live-blur Haze (`glassLive`) — только для компактного мобильного overlay; на десктопном rail и правой панели — плоский `.glass()` без live blur (проверять resize/потерю фокуса/слабый GPU). Убрать строку «для Android» из `Pages.kt` (текст о версии — нейтральный, с учётом платформы).

---

## 9. Безопасность и совместимость

- **Секреты:** Android — AndroidKeyStore (AES-256-GCM, `KeystoreSecretStore`); Windows — DPAPI текущего пользователя (`CryptProtectData`, эталон `xmusic/secure_store.py`); macOS — Keychain. В первом desktop-срезе — сеансовый `InMemorySecretStore` (постоянный вход выключен; `connect = null`), ADR на DPAPI/Keychain — в `03-adr.md`. Cookie YouTube и токен Connect — разные хранилища. Закрытые данные исключаются из логов, prefs и отчётов; `StructuredLog` — allowlist полей + редактирование URL-query/секретов/email/путей.
- **Изоляция профиля:** только `xMusic-Unified` (`%LOCALAPPDATA%\xMusic-Unified` на Windows, `~/Library/Application Support/xMusic-Unified` на macOS); **никогда** не писать в профиль Python `xMusic` и не читать его. `FilePrefs` — атомарная замена (tmp → flush → atomic move), сериализация записей, восстановление при битом JSON; разрешённые служебные ключи: тема, язык, громкость, качество, размеры окна.
- **Целостность и обновления:** Ed25519 над точными байтами `latest.json` (`latest.json.sig`) до разбора; проверка размера/SHA-256; Android — `versionCode`/`minSdk`/package/release-сертификат; config брокера — Ed25519 (`xmusic-config-v1\n` + body, `expires_ts`); модель/плагин — SHA-256 и доверенный манифест до загрузки рантайма; `NeedsConsent` — без I/O.
- **E2EE и сеть:** только TLS; QR-перенос YouTube-сессии — `AES-256-GCM` с AAD и одноразовым ключом из QR; WebRTC — LAN-only и проверка отпечатков DTLS из SDP; брокер видит только шифротекст; никаких входящих портов на устройствах.
- **Лицензии и магазины:** Opus (BSD), miniaudio (MIT-0/Public Domain), Onest (OFL), `yt_dlp_ejs` (Unlicense), Haze/Coil/Compose — по лицензиям зависимостей; лицензия и условия распространения весов MDX-Net Inst HQ 4 и QNN/LiteRT/ORT-рантаймов требуют отдельной проверки перед публикацией; клиент YouTube Music несёт риски блокировки Google и правил App Store/Google Play — юридическая оценка до релиза. Секреты/ключи подписи и notarization — только на машине владельца, не в git.
- **Честные ограничения:** нет физического Android-устройства; нет macOS/Xcode; энергия/soak/underruns/RTF не измерены; Apple-адаптеры (CoreML/Metal, Keychain, AVAudioSession) — только декларации; tray/автозапуск/sleep inhibit и FIR EQ не реализованы; AAC/MP4 в unified-декодере нет (Opus/WebM); JS-решатель для Premium 774 на Desktop в срезе не подключён (гостевой путь B: VISIONOS → ANDROID_VR + visitorData).

---

## 10. Этапы миграции, синхронизация и приёмка

### 10.1. Этапы A–E (по плану)

| Этап | Результат | Приёмка / риск |
|---|---|---|
| **A. Каркас и импорт** | Standalone Gradle `unified/` (11 проектов), `upstream-manifest.json`, `sync-mobile.ps1`; копии `mobile/shared` по модулям; `xcore` независимо. | `settings` видит только новые проекты; Check объясняет все отклонения; нет внешних `srcDirs`; base компилируется на Desktop и Android. |
| **B. Контракты и код** | `base/net/connect`, `audio/offload`, `personalization/audiomood`, `ml`; затем `player`, `ui`, `apps:desktop`. | Каждая библиотека компилируется под Desktop и Android; сверка `internal`/smart cast/api/namespace/JVM target/ресурсного пакета. |
| **C. Исполнение** | `xcore.dll` через `XCoreLoader`, `DesktopGraph`, одно окно, гостевой каталог; fake вместо JNI до готовности. | `xcore_tests`, JVM–JNI (`-Xcheck:jni`), запуск с DLL и контролируемая ошибка без неё; воспроизведение/переход/seek/чистый выход. Без подтверждённого звука — статус частичного результата. |
| **D. Интерфейс и возможности** | `AdaptiveScaffold` (compact/medium/expanded), `CapabilityUi`, `DesktopShortcuts`, `CapabilityRegistry`, профиль/пресеты/FIR-дизайн EQ, контракты `:ml` + fake-тесты. | Нет фиктивных кнопок; состояние переживает resize; полный DSP, DML, RTC, вход и интеграции ОС принимаются отдельно при реальных тестах. |
| **E. Сверка** | Повтор проверок на окончательной копии, сравнение наборов тестов, метрики, список недостающих функций. | Нет потерянных сценариев без объяснения; обе платформенные компиляции зелёные; отдельно зафиксированы пройденные тесты, неподдержанные адаптеры и блокеры; цифры — в `05-session-report.md`. |

### 10.2. Инструмент синхронизации

`unified/tools/sync-mobile.ps1` + `unified/tools/upstream-manifest.json` (по плану §1 манифест упомянут в корне `unified/` — сверить фактическое расположение в отчёте):

- Белый список `shared/src/{commonMain,commonTest,androidMain,iosMain}` (включая ресурсы) и отдельных файлов сборки; для `xcore` — отдельная группа с ручным слиянием.
- Запись: `upstream`, `target`, `upstreamSha256`, `targetSha256`, `mode` (`copy`/`adapt`/`skip`), причина/заметка. Бинарные ресурсы — побайтный SHA-256; учитываются смена пути, регистр, CRLF.
- `-Mode Check` (по умолчанию, ничего не пишет): сравнивает обе стороны с базой, показывает новые/исчезнувшие/локально изменённые/отставшие/конфликтующие файлы; принятые `adapt` не считаются дрейфом; отсутствие источника при явной проверке — ошибка; exit code ≠ 0 при дрейфе.
- `-Mode Apply`: только явный список и только `copy` с неизменённой целью; `adapt`, двусторонние правки и удаления — ручной перенос владельцем модуля, затем тесты и обновление базы. В `mobile/` не пишет никогда; база при Check не обновляется.
- Самопроверка — `unified/tools/test-sync-mobile.ps1` на временных фикстурах (clean pass, upstream drift fail, modified copy fail, modified adapt pass, apply сохраняет adapt и не трогает upstream). Результаты — в отчёте.

### 10.3. Приёмка (сводно; детали и пороги — `02-baseline-metrics.md` §6)

- Эталоны не тронуты: root `pytest` ≥ 315 passed / 3 skipped, `mobile/` чист, `xmusic/`/`connect_server/` без изменений.
- `unified`: `compileKotlinDesktop compileAndroidMain :apps:desktop:classes` зелёные; свежий `desktopTest testAndroidHostTest :apps:desktop:test --rerun-tasks` — 0 failures, сводка по XML по каждому модулю (не верить `UP-TO-DATE`).
- `xcore`: DLL собирается, 36 экспортов подтверждены, `xcore_tests.exe` — с оговоркой по наследуемым `test_host_handoff` (4 проверки) и флаку `test_xf_track_lifetime`; `:audio:jniSmoke` зелёный.
- Desktop-срез: окно открывается, гостевой каталог, адаптивный UI без потери состояния, шорткаты не перехватывают ввод, capability gating без фиктивных тумблеров, чистый выход без висящих потоков; холодный старт/RSS — на `installDist`, не через Gradle daemon.
- Энергия ≤ +5 % (цель) / ≤ +10 % (жёсткий порог) к baseline на том же устройстве; 0 новых underruns/вылетов/ANR за 60-мин soak; RTF/латентность не хуже baseline; сохранены 2.5-с grace, 15-с gap grace, 1.3-с fade tail, 1-с рампа, пороги буфера 1.5/0.5/3 с.
- В git нет секретов, `prefs.json`, `build/`; отчёт `05-session-report.md` заполнен фактическими цифрами.

---

## 11. Что проверено на этом ПК и что заблокировано

| Область | Статус на 26.12.2026 | Основание / блокер |
|---|---|---|
| Baseline Python и Android JVM | **Зафиксировано:** 315 passed / 3 skipped (Python); 37 suites / 186 JVM-тестов (Android, из них 24/123 shared + 13/63 app) | `02-baseline-metrics.md`; Android-задачи были `up-to-date` (без перезапуска). |
| `xcore` Windows x64 | **Собрано и проверено частично:** `xcore.dll` (36 экспортов) и `xcore_tests.exe`; 11/12 групп тестов | `unified/native/xcore/README.desktop.md`; `test_host_handoff` — 4 наследуемых падения (1.0-с рампа), `test_xf_track_lifetime` флакует на WASAPI. |
| `unified` Gradle scaffold, компиляция и тесты | **В работе / не подтверждено этим документом** | Дерево наполняется параллельно; итог — в `05-session-report.md`. |
| `:audio:jniSmoke`, живой звук WASAPI, гостевой каталог | **Не подтверждено** (кроме наличия DLL) | Требуются прогон и аудиоустройство; без звука — честный статус частичного результата. |
| ML/Focus (QNN HTP, LiteRT NPU, DirectML, CoreML) | **Только контракты и fake-тесты; реальные RTF/размещение не проверены** | Нет физического Android-устройства (Snapdragon/MediaTek), нет ORT+DirectML адаптера, нет Mac. |
| macOS JVM | **Заблокировано:** нужен Mac | Нет `libxcore.dylib`, Skiko Metal, Keychain, подписи/нотаризации. |
| iOS (`iosArm64`/`iosSimulatorArm64`, cinterop) | **Заблокировано:** нужен Mac/Xcode | `iosMain` — заглушки; компиляция не проверялась; чеклист `04-mac-ios-checklist.md`. |
| Android-устройство и энергия/soak/underruns | **Заблокировано:** `adb devices` пуст | Нет mAh/Wh, RSS/PSS, underruns за час, задержек Focus, 60-мин soak; протокол — `02-baseline-metrics.md` §5 и `04-mac-ios-checklist.md`. |
| OTA, подпись, магазины, сервер | **Вне среза / не начато** | Требует релизного пайплайна и юридической проверки лицензий/магазинов. |
