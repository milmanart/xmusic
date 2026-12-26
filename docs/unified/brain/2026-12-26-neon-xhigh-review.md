<!-- gemini-flow plan | model: gemini-4-neon-xhigh | utc: 20261226T163103Z | complete: True | workdir: C:\Users\milma\RiderProjects\xMusic -->

# Консультация №2 — Архитектурное ревью плана Astra, риски, метрики и план воркеров (`unified/`)

> Режим: read-only анализ по фактическому коду репозиториев `C:\Users\milma\RiderProjects\xMusic` (`xmusic/`, `docs/`, `mobile/`, `unified/native/xcore/`). Существующие реализации не затрагиваются.

---

## 1. Анализ проблемы и ревью плана Astra (Problem & Architecture Analysis)

План Astra в целом архитектурно зрелый и реалистичный для одного рабочего цикла. Ниже — точечное подтверждение решений и необходимые поправки, основанные на чтении исходного кода `mobile/shared/` и `unified/native/xcore/`.

### 1.1. Подтверждение и поправки ключевых решений

1. **Модульный граф (`:base`, `:net`, `:connect`, `:audio`, `:personalization`, `:audiomood`, `:offload`, `:player`, `:ui`, `:ml`, `:apps:desktop`) — ПОДТВЕРЖДАЮ с тремя обязательными уточнениями:**
   - **`:base` не может быть «чистым Kotlin без зависимостей»:**
     - [Lang.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/Lang.kt#L3-L23) хранит `Lang.code` в `androidx.compose.runtime.mutableStateOf("ru")`. Это намеренно: все `tr(...)` внутри `@Composable` автоматически подписываются на рекомпозицию при смене языка без перезапуска. Если убрать `mutableStateOf` из `:base`, смена языка в Settings перестанет перерисовывать UI. **Решение:** подключить в `:base` только легковесный `compose.runtime` (`org.jetbrains.compose.runtime:runtime`), без `compose.ui`/`material3`/`foundation`.
     - [Platform.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/Platform.kt#L3-L18) возвращает `io.ktor.client.HttpClient`, а [CrashLog.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/CrashLog.kt#L12) — `CoroutineExceptionHandler`, а [StructuredLog.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/diagnostics/StructuredLog.kt#L6) — `@Serializable`. Значит, `:base` обязан объявлять `api(libs.ktor.client.core)`, `api(libs.kotlinx.coroutines.core)`, `api(libs.kotlinx.serialization.json)` (плюс `ktor-client-okhttp` в `androidMain`/`desktopMain` и `ktor-client-darwin` в `iosMain`).
   - **`:ml` без цикла с `:offload` — ПОДТВЕРЖДАЮ, и лучше вообще не зависеть от `:audio`:**
     - `:ml` зависит **только от `:base`** (для `CapabilityRegistry`, `FeatureKey`, `FeatureState`, `Platform`, `StructuredLog`) + `coroutines` + `serialization`.
     - `:offload` зависит от `:base`, `:audio`, `:connect` и при необходимости от `:ml` (мост `LocalFocus` ↔ `SeparatorProvider`).
     - Платформенные ML-адаптеры (`Android` → обёртка над `LocalFocusEngine`, `Windows` → ORT+DirectML, `Apple` → CoreML/Metal) живут в платформенных app/adapter-модулях и соединяют `:ml` + `MdxNative` из `:audio`. Цикла нет ни в одном направлении.
   - **Граница `:audio` ↔ `:offload` для `XcoreHostSource`:**
     - [XCoreNative.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/androidMain/kotlin/win/milmanart/xmusic/audio/XCoreNative.kt#L4) помечен `internal`. После выделения `:audio` и `:offload` в разные модули `:offload` не сможет вызывать `XCoreNative.hostTrack*`.
     - **Решение:** в `:audio` (`commonMain`) ввести узкий публичный интерфейс `HeadlessAudioTrack` (или `HostAudioSource`: `feed`, `info`, `decode(from, to)`, `origRead`, `evict`, `release`) + `expect fun createHeadlessAudioTrack(contentLength: Long, indexEnd: Long): HeadlessAudioTrack`, реализовав его поверх `internal XCoreNative` в `androidMain` и `desktopMain` (в `iosMain` — `UnsupportedOperationException`). Аналогично вынести `MdxNative` в `desktopMain` модуля `:audio` (символы `mdxForward`/`mdxInverse` уже экспортируются в [xcore_jni_desktop.cpp](file:///C:/Users/milma/RiderProjects/xMusic/unified/native/xcore/desktop/xcore_jni_desktop.cpp#L245-L271)).

2. **`internal` → `public` при распиле модулей — ПОДТВЕРЖДАЮ (точечный список по фактическому коду):**
   - В **`:net`**:
     - [AudioQualityPolicy.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/innertube/AudioQualityPolicy.kt#L7-L14): `AudioTier`, `AudioNetworkSpeed`.
     - [Models.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/innertube/Models.kt#L39-L137): `List<Song>.dedupeSongs`, `TrackMedia`, `TrackLyrics`, `TrackClip`, `CaptionLanguage`, `TrackCaptions`, `CaptionCue`, `TrackArtist`, `HomeFilter`, `HomeFeed`, `ExploreView`, `TopicGroup`, `HomeDiscovery`, `LibraryCategory`, `LibraryOrder`, `LibraryPageData`.
     - [InnerTube.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/innertube/InnerTube.kt#L67-L526): `playbackDiagnostics`, `playbackEvent`, `home`, `homeMore`, `discovery`, `libraryPage`, `topicPlaylists`, `parseBrowseShelf`, `trackMedia`, `trackLyrics`, `setTrackLike`, `findTrackArtist`, `trackArtist`, `trackClip`, `trackCaptions`, `stream`.
     - *Оставить `internal`*: `parsePanelSongs`, `parseCipherParams`, `queryParam`, `replaceQueryParams`, `urlDecode/Encode`, `sha1Hex`, `parseTrackLyrics`, `parseCaptionCues`, `originalCaptionTracks` — их unit-тесты переезжают в `:net/src/commonTest`.
   - В **`:connect`**:
     - [ConnectModels.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/connect/ConnectModels.kt#L73): `List<Song>.remoteTrackIndex(state: RemoteState)` (вызывается из `Player.kt`).
     - Остальные хелперы (`decodeQueueSong`, `DEFAULT_DEVICE_CAPS`, `rtcTargets`, `TakeoverPending`, `capsUpdateAllowed`) остаются `internal` (их тесты живут в `:connect/src/commonTest`).
   - В **`:player`**:
     - [Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L160-L165): `trackMedia`, `trackClip`, `trackArtist`, `setTrackLike`, `trackCaptions`, `trackLyrics` (вызываются из `:ui`).
     - `StreamLoader` и `ListenMeter` остаются `internal` (их тесты в `:player/src/commonTest`).
   - В **`:ui`**:
     - `TrackVideo`, `trackVideoAvailable`, `SubtitleTranslator` и `PageCache` поля остаются `internal` внутри `:ui` (все их потребители — `App.kt`, `Pages.kt`, `PlayerBar.kt` — в одном модуле `:ui`).

3. **`Mac = JVM desktop` — ПОДТВЕРЖДАЮ:**
   - Compose Multiplatform на macOS официально работает через **JVM + Skiko (Metal)**, а не через Kotlin/Native `macosArm64`.
   - Тот же JNI-мост `xcore` компилируется под macOS в `libxcore.dylib` (CoreAudio уже включён в [miniaudio_impl.c](file:///C:/Users/milma/RiderProjects/xMusic/unified/native/xcore/src/miniaudio_impl.c#L16)).
   - Внутри `desktopMain` / `:apps:desktop` разделение Windows vs macOS делается через runtime-детектор `DesktopOs` (`WINDOWS`, `MACOS`, `OTHER`) для: (а) пути профиля (`%LOCALAPPDATA%\xMusic-Unified` vs `~/Library/Application Support/xMusic-Unified`), (б) шорткатов (`Ctrl` vs `Meta`/`⌘`), (в) `SecretStore` (DPAPI vs Keychain), (г) `DesktopIntegration` (SMTC/RegisterHotKey vs MPRemoteCommandCenter).

4. **`Desktop bootstrap` с гостевым `InnerTube` — ПОДТВЕРЖДАЮ:**
   - [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt#L214-L217) уже безопасно принимает `connect = null`, `updates = null`, `onGoogleSignIn = null`, `onYouTubeSignIn = null`, `onQrYouTubeSync = null`.
   - `InnerTube(http, prefs, jsSolver = null)` на гостевом пути B использует `VISIONOS` → `ANDROID_VR` + `visitorData` → прямые Opus/WebM URL без JS-решателя.
   - **Обязательное условие:** `connect = null` по умолчанию, **запрещено** обращаться к боевому брокеру `wss://xmusic.milmanart.win/v1/ws` и к боевым update-фидам из dev/smoke запусков. Профиль строго изолирован: `xMusic-Unified` (никогда не `%LOCALAPPDATA%\xMusic`).

5. **Точный граф зависимостей `api` vs `implementation`:**
   ```
   :base         -> api(ktor-core, coroutines-core, serialization-json), impl(compose.runtime)
   :net          -> api(:base)
   :connect      -> api(:base, :net), impl(ktor-websockets)
   :audio        -> api(:base)
   :personalization -> api(:base)
   :audiomood    -> api(:base, :audio, :personalization)   # проверить фактические импорты при копировании
   :ml           -> api(:base)
   :offload      -> api(:base, :audio, :connect), impl(:ml) [+ androidMain: webrtc-kmp]
   :player       -> api(:base, :net, :connect, :audio, :personalization, :offload)
   :ui           -> api(:base, :net, :connect, :player, :personalization, :offload, :audio, :ml),
                    api(compose.runtime/foundation/material3/ui/resources),
                    impl(coil-compose, coil-network-ktor, lifecycle-runtime-compose, haze)
                    [+ desktopMain: kotlinx-coroutines-swing]
   :apps:desktop -> impl(:base..:ml), impl(compose.desktop.currentOs, kotlinx-coroutines-swing, ktor-client-okhttp)
   ```

---

## 2. Найденные баги, риски и ловушки (Bugs, Risks & Edge Cases Found)

### 2.1. Критические баги в коде (обнаружены чтением исходников)

1. **[CRITICAL — DEADLOCK] Двойной `visitorMutex.withLock` в [InnerTube.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/innertube/InnerTube.kt#L826-L837):**
   ```kotlin
   visitorMutex.withLock {
   visitorMutex.withLock {
       ...
   }
   }
   ```
   `kotlinx.coroutines.sync.Mutex` **не реентерабельный**. На свежем гостевом профиле (где `prefs.get("yt.visitorData") == null`), если пользователь сразу откроет поиск/трек до завершения `home()`, или спустя 6 часов после протухания `visitorData`, `ensureVisitor()` **зависнет навсегда**.
   - **Действие:** обязательно убрать дублирующую обёртку в `unified/net/.../InnerTube.kt` (не трогая `mobile/`) и добавить регрессионный unit-тест `ensureVisitorDoesNotDeadlockOnColdPrefs`.

2. **[CRITICAL — USE-AFTER-FREE] Гонки lifecycle и отсутствие `shutdown()` в [AudioEngine.android.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/androidMain/kotlin/win/milmanart/xmusic/audio/AudioEngine.android.kt#L6-L114), [Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L138-L139) и [OffloadClient.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/offload/OffloadClient.kt#L135-L209):**
   - В `XCoreEngine` только `status()`, `pollEvent()`, `close()` имеют `@Synchronized`; вызовы `createTrack`, `setTrack`, `setNext`, `play`, `pause`, `seek`, `setVolume`, `setVocalOff`, `stopDevice` читают `ptr.get()` **без блокировки**. При вызове `close()` (`engineDestroy(h)`) параллельный вызов из `Player.tick()` или UI приведёт к **use-after-free / SIGSEGV** в C++.
   - В `setTrack` / `setNext` поле `(track as XCoreTrack?)?.handle` читается **без захвата монитора `XCoreTrack`** — гонка с `track.release()` может передать уже освобождённый `xc_track*`.
   - `EngineTap.handle` (`@Volatile`) не синхронизирован с `engineDestroy(h)`.
   - `createAudioEngine()` в Android возвращает процессный `lazy`-синглтон; на Desktop закрытие синглтона сделает его навсегда мёртвым для тестов/рестарта.
   - У `Player` и `OffloadClient` вообще нет метода `shutdown()`/`close()`, их бесконечные `while (isActive)` циклы на `Dispatchers.Default` продолжают опрашивать `engine.status()`/`pollEvent()` после закрытия окна. У `ConnectClient.stop()` отменяется `loopJob`, но `scope`/`handlers` не закрываются.

3. **[HIGH — JNI SAFETY] Отсутствие проверки длины выходных массивов и мёртвый код в [xcore_jni_desktop.cpp](file:///C:/Users/milma/RiderProjects/xMusic/unified/native/xcore/desktop/xcore_jni_desktop.cpp#L102-L191):**
   - `engineStatus` (пишет 10 `jlong`, хотя комментарий говорит 9), `enginePollEvent` (3), `trackNextFetch` (2), `trackInfo` (11), `trackClusterAt` (3) не проверяют `out != nullptr && env->GetArrayLength(out) >= N` до `SetLongArrayRegion`.
   - `struct Critical` (строки 17–26) — мёртвый код, нигде не используется.
   - В [engine.cpp](file:///C:/Users/milma/RiderProjects/xMusic/unified/native/xcore/src/engine.cpp#L708-L736) `output_latency_ms()` на не-Android возвращает `-1` (безопасно для `Player.kt:2143` через `coerceAtLeast(0)`, но нужно зафиксировать в ограничениях для будущей синхронизации видео/EQ).
   - В [miniaudio_impl.c](file:///C:/Users/milma/RiderProjects/xMusic/unified/native/xcore/src/miniaudio_impl.c#L9-L17) на `_WIN32` включены WASAPI/DSOUND/WINMM (нет `MA_ENABLE_NULL`): на машине без аудиоустройства `enginePlay` вернёт `XC_ERR_DEVICE` (-3) — desktop-код и тесты не должны падать от этого.

4. **[HIGH — THREAD SAFETY] Непотокобезопасные общие структуры:**
   - [InMemoryPersonalizationStore](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/personalization/PersonalizationStore.kt#L63-L83) в комментарии заявлен как *"Thread-safe in-memory store"*, но использует обычные `LinkedHashMap` без `platformLocked` — при использовании в `DesktopGraph` из `Player` + UI будет `ConcurrentModificationException`.
   - [StructuredLog](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/diagnostics/StructuredLog.kt#L55-L93) использует несинхронизированный `ArrayDeque` из `crashLogger` разных корутин-диспетчеров.

5. **[MEDIUM — UX/PARITY] Хардкод Android и мобильные контролы в общем UI:**
   - [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1356-L1357): строка `"xMusic $version — открытый клиент YouTube Music для Android"` — на Desktop введет пользователя в заблуждение.
   - [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1234): `QueueSheet` использует `ModalBottomSheet` (на широком десктопе очередь должна жить в правой панели, а не в bottom sheet).

### 2.2. Конкретные ловушки Kotlin / KMP / Compose Desktop для этого репозитория и способы обхода

| Ловушка | Где проявится в репозитории | Как обойти |
|---|---|---|
| **JDK 25 в `PATH` + Norton TLS intercept** | В `PATH` стоит JDK 25.0.2 ([02-baseline-metrics.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/02-baseline-metrics.md#L49)); Norton перехватывает HTTPS ([mobile/gradle.properties](file:///C:/Users/milma/RiderProjects/xMusic/mobile/gradle.properties#L1-L3)). **Ловушка:** на Desktop JVM не только Gradle, но и **сам запущенный `:apps:desktop` (OkHttp → YouTube Music)** упадёт с `SSLHandshakeException`, если не передать truststore! | 1) Все Gradle-команды запускать с `JAVA_HOME=C:\Program Files\Java\jdk-21.0.10`.<br>2) В `unified/gradle.properties` перенести `systemProp.javax.net.ssl.trustStoreType=Windows-ROOT` и `org.gradle.jvmargs=-Xmx4g ... -Djavax.net.ssl.trustStoreType=Windows-ROOT`.<br>3) В `:apps:desktop` добавить `-Djavax.net.ssl.trustStoreType=Windows-ROOT` в `jvmArgs` / `compose.desktop.application.jvmArgs` (и условно выставлять `System.setProperty("javax.net.ssl.trustStoreType", "Windows-ROOT")` на Windows в самом начале `main()` **до** первого обращения к SSL/OkHttp). |
| **AGP 9.5.3 + `android.kotlin.multiplatform.library` + `jvm("desktop")`** | В [mobile/shared/build.gradle.kts](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/build.gradle.kts#L10-L20) используется новый блок `kotlin { android { ... } }`, а не `androidTarget()`. | 1) У **каждого** из 10 KMP-модулей свой уникальный `namespace = "win.milmanart.xmusic.<mod>"`.<br>2) Имена задач: `compileKotlinDesktop`, `compileAndroidMain`, `desktopTest`, `testAndroidHostTest`. Для `:apps:desktop` (если `kotlin("jvm")`, а не KMP) задача компиляции — `:apps:desktop:classes`, тестов — `:apps:desktop:test`.<br>3) Не забыть `androidResources { enable = true }` в `:ui`.<br>4) Не включать `org.gradle.configuration-cache=true` слепо до проверки кастомных задач (`jniSmoke`), либо писать все задачи строго config-cache-совместимыми (без ссылок на `project` внутри `doLast`). |
| **Отсутствует `kotlinx-coroutines-swing` → падение `Dispatchers.Main`** | В [mobile/gradle/libs.versions.toml](file:///C:/Users/milma/RiderProjects/xMusic/mobile/gradle/libs.versions.toml#L25-L27) его нет! [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt#L56) и [PlayerBar.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L104) используют `collectAsStateWithLifecycle()` (`lifecycle-runtime-compose:2.10.0`). Без `kotlinx-coroutines-swing` при старте Compose Desktop / `desktopTest` будет `Module with the Main dispatcher is missing`. | Добавить `kotlinx-coroutines-swing = { module = "org.jetbrains.kotlinx:kotlinx-coroutines-swing", version.ref = "coroutines" }` в `unified/gradle/libs.versions.toml`, подключить в `:ui` (`desktopMain` + `desktopTest`) и `:apps:desktop`. |
| **Окно закрылось — JVM висит 60 с (OkHttp non-daemon threads)** | `HttpClient(OkHttp)` держит не-демонные потоки `OkHttp Dispatcher` и connection pool keep-alive 60 с. | В `DesktopGraph.shutdown()`: `player.shutdown()` → `offload?.close()` → `connect?.close()` → `audioEngine.close()` → `httpClient.close()` + явное закрытие OkHttp `dispatcher.executorService.shutdown()` и `connectionPool.evictAll()` (через ссылку на `OkHttpClient` или `Platform.closeHttpClient()`). |
| **Compose Resources package и видимость** | [Theme.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/Theme.kt#L19) и [PlayerBar.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L115) импортируют `win.milmanart.xmusic.res.Res`. | В `:ui/build.gradle.kts` задать `compose.resources { packageOfResClass = "win.milmanart.xmusic.res"; publicResClass = true }`. Все шрифты `onest_*.ttf` и drawable положить в `unified/ui/src/commonMain/composeResources/`. |
| **Coil 3 singleton в UI-тестах** | [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt#L190-L196) вызывает `setSingletonImageLoaderFactory` прямо внутри `App`. В одном JVM-процессе тестов повторный вызов игнорируется Coil. | В UI-тестах передавать `Song`/`Tile` с `thumb = null`, чтобы Coil не лез в сеть; на Desktop проверять `diskCache(null)` (сохраняет правило RAM-only). |
| **Haze 1.7.3 на Desktop / Software Skia** | [Design.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonMain/kotlin/win/milmanart/xmusic/ui/Design.kt#L87-L100) использует `hazeEffect` с `fallbackTint`. На Windows под software rendering / RDP blur тормозит. | Оставить `glassLive` только для компактного мобильного overlay; для десктопного левого `NavigationRail` и правой панели очереди/текущего трека использовать плоский `.glass()` без live blur. |
| **`commonTest` с `java.io.File` и хардкодом пути** | [MoodPriorV2Test.kt](file:///C:/Users/milma/RiderProjects/xMusic/mobile/shared/src/commonTest/kotlin/win/milmanart/xmusic/personalization/MoodPriorV2Test.kt#L3-L25) импортирует `java.io.File` и путь `C:/Users/milma/RiderProjects/xMusic/docs/mood_prior_v2_vectors.json`. На iOS/Mac это ошибка компиляции, а в `unified/personalization` относительный путь `../../docs/...` сломан! | Вынести JSON-вектора в Kotlin-константу `internal const val MOOD_PRIOR_V2_VECTORS_JSON` в `unified/personalization/src/commonTest/.../MoodPriorV2Vectors.kt` (без `java.io.File`), а синхронность с `docs/mood_prior_v2_vectors.json` проверять скриптом или JVM-тестом. Провести аудит **всех** файлов в `commonTest` на запрет `java.*`. |
| **Разница `Platform.monoMs()` между `testAndroidHostTest` и `desktopTest`** | В Android host tests (`isReturnDefaultValues = true`) `SystemClock.elapsedRealtime()` возвращает константу `0L`! В `desktopTest` `System.nanoTime() / 1_000_000L` реально тикает. | Тесты таймеров/backoff/debounce обязаны принимать инъектируемый `clock: () -> Long` (как `RetrySchedule`), а **оба** таргета (`desktopTest` и `testAndroidHostTest`) должны гоняться вместе. |
| **`Main` dispatcher в `desktopTest` и `runBlocking` vs `runTest`** | Compose UI тесты (`runComposeUiTest`) на JVM требуют `kotlinx-coroutines-swing` или `Dispatchers.Main` через AWT EDT; `runBlocking` на EDT блокирует UI-поток; `kotlinx-coroutines-test` (`runTest`) в `libs.versions.toml` не подключён. | Добавить `kotlinx-coroutines-test` в `libs.versions.toml` для новых async-тестов (`:ml`, `:audio`, `:apps:desktop`); в `desktopTest` для UI использовать `compose.desktop.uiTestJUnit4` (`createComposeRule()` / `runDesktopComposeUiTest`), никогда не вызывать `runBlocking` на AWT EDT. |
| **`kotlinx.serialization` плагин в каждом модуле** | Забытый `alias(libs.plugins.kotlin.serialization)` при наличии `@Serializable` в модуле даёт ошибку компиляции или runtime `Serializer for class ... is not found`. | Подключить `kotlin.serialization` явно в каждом модуле с `@Serializable`: `:base`, `:net`, `:connect`, `:personalization`, `:audiomood`, `:offload`, `:player`, `:ml`, `:audio` (для `EqProfile`). |
| **`System.loadLibrary("xcore")` vs Windows DLL search path** | На Windows `System.loadLibrary("xcore")` ищет `xcore.dll` только в `java.library.path`/`PATH` и падает с `UnsatisfiedLinkError`, если DLL лежит в `unified/native/xcore/build`. | Реализовать `XCoreLoader.kt` в `:audio/src/desktopMain`: 1) системное свойство `-Dxmusic.xcore.path=<full path>` / `-Dxmusic.xcore.dir=<dir>`; 2) env `XMUSIC_XCORE_DIR`; 3) рядом с JAR/app dir; 4) fallback `System.loadLibrary("xcore")`. В Gradle пробросить `-PxcoreDir=...` (дефолт `../native/xcore/build`) как `-Dxmusic.xcore.dir=...` в задачи `desktopTest`, `jniSmoke`, `:apps:desktop:run`. |

---

## 3. Детальный план работ: задания воркерам на остаток сессии (Detailed Actionable Plan)

Текущее состояние: **Воркер 1** заканчивает `unified/native/xcore` (DLL + `xcore_tests.exe`), **Воркер 2** заканчивает scaffold `unified/` (11 Gradle-модулей + копии `mobile/shared` + базовые `desktopMain` actuals).

Ниже — **8 непересекающихся воркеров** (строгое владение файлами). Задачи W3, W4, W5 можно запускать **сразу после создания скелета `build.gradle.kts`**, не дожидаясь полного полирования UI/player; W6–W8 — после зелёной компиляции каркаса W1+W2; W9–W10 — финальная сборка, документация и QA.

```
W1 (xcore MSVC/DLL) ──┐
                      ├──► W6 (JNI hardening + shutdown) ──► W7 (Desktop bootstrap + smoke) ──┐
W2 (Gradle scaffold) ─┼──► W3 (ML contracts + CapabilityRegistry) ────────────────────────────┼──► W8 (Adaptive UI + CapabilityUi + shortcuts) ──┐
                      ├──► W4 (EQ profile/FIR + tests) ──────────────────────────────────────┘                                                    ├──► W10 (Final QA & metrics)
                      └──► W5 (sync-mobile.ps1 + manifest + self-tests) ──────────────────────────────────────────────────────────────────────────┼──► W9 (Docs / ADR / Report)
```

### W3 — `CapabilityRegistry` (`:base`) + Контракты ML (`:ml`) + Fake-тесты
- **Владение файлами (strict):**
  - `unified/base/src/commonMain/kotlin/win/milmanart/xmusic/capability/*` (`FeatureKey.kt`, `FeatureState.kt`, `CapabilityRegistry.kt`)
  - `unified/base/src/commonTest/kotlin/win/milmanart/xmusic/capability/*`
  - `unified/ml/src/commonMain/kotlin/win/milmanart/xmusic/ml/*` (`ComputeDevice.kt`, `ModelDescriptor.kt`, `MlModelRegistry.kt`, `ArtifactVerifier.kt`, `MlRuntime.kt`, `VerificationReports.kt`, `FallbackPolicy.kt`, `SeparatorProvider.kt`, `FutureProviders.kt`)
  - `unified/ml/src/androidMain/kotlin/win/milmanart/xmusic/ml/AndroidFocusBridge.kt` (тонкий интерфейс-адаптер к существующему `LocalFocusEngine` без дублирования QNN/LiteRT/ORT)
  - `unified/ml/src/desktopMain/kotlin/win/milmanart/xmusic/ml/WindowsDirectMlBridge.kt` (контракт/заглушка ORT+DirectML bridge + честный `Unavailable` до подключения нативного ORT)
  - `unified/ml/src/iosMain/kotlin/win/milmanart/xmusic/ml/AppleCoreMlBridge.kt` (source-level декларация CoreML/Metal bridge, помечено как непроверенное)
  - `unified/ml/src/commonTest/kotlin/win/milmanart/xmusic/ml/*`
- **Зависимости:** минимальный `build.gradle.kts` в `:base` и `:ml` от W2. Не трогает `Platform.kt`, `Lang.kt`, `:offload`.
- **Ключевые требования:**
  - `FeatureKey`: `AUDIO_ENGINE`, `FOCUS_LOCAL`, `FOCUS_NPU`, `FOCUS_GPU`, `FOCUS_HOST`, `EQUALIZER`, `CONNECT_SYNC`, `YOUTUBE_SIGN_IN`, `OFFLINE_DOWNLOADS`, `TRACK_VIDEO`, `SUBTITLE_TRANSLATION`, `UPDATES`, `SYSTEM_TRAY`, `GLOBAL_HOTKEYS`, `MEDIA_SESSION`, `SLEEP_INHIBIT`, `WIDGETS`.
  - `FeatureState`: `Unknown`, `Probing`, `Unavailable(reason)`, `NeedsConsent(offerSummary)`, `Ready(detail)`, `Degraded(reason, fallbackDetail)`.
  - `PlacementStatus`: `Verified`, `Mixed`, `Unknown`, `Failed` — жёсткий инвариант: **нельзя считать NPU доказанным без явного профилировщика или strict-режима без тихого CPU-фолбэка**.
  - `ArtifactVerifier`: проверка размера + SHA-256 (чистый Kotlin SHA-256 в `commonMain`!), атомарная установка, откат при сбое, **нулевой I/O до consent**.
  - Обязательные unit-тесты на fake-рантаймах: повреждение SHA-256 / неверный размер; несовместимый ABI/формат/I-O; consent=false → 0 байт I/O; смена драйвера/fingerprint инвалидирует кэш/pin; каскад `strict → mixed → CPU`; детекция ложного NPU (`Unknown` вместо `Verified`); NaN/Inf в выходе; провал fidelity; превышение RTF/таймаута; гонка `run()` vs `release()`; отмена после seek (epoch).
- **Критерии приёмки:** `:base:desktopTest :base:testAndroidHostTest :ml:desktopTest :ml:testAndroidHostTest` зелёные, 0 циклов в графе (`:ml` зависит только от `:base`).

### W4 — Эквалайзер 10 полос (доменная модель, пресеты, FIR-дизайн и тесты в `:audio`)
- **Владение файлами (strict):**
  - `unified/audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/dsp/*` (`EqSpec.kt`, `EqProfile.kt`, `EqPresets.kt`, `EqFirDesigner.kt`)
  - `unified/audio/src/commonTest/kotlin/win/milmanart/xmusic/audio/dsp/*`
- **Зависимости:** `build.gradle.kts` в `:audio` от W2. Не трогает `AudioEngine.kt` и JNI.
- **Ключевые требования:**
  - 1:1 перенос правил из [xmusic/audio/eq.py](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/audio/eq.py#L13-L51): 10 полос `(31, 62, 125, 250, 500, 1000, 2000, 4000, 8000, 16000)`, `MAX_DB = 12.0`, 7 пресетов (`flat`, `clarity`, `bass`, `loud`, `vocal`, `acoustic`, `electronic`) + `custom`, `parseGains` (clamp `±12.0`, округление до 0.1, мусор → `0.0`), `preampDb = -max(0.0, gains.max())`, `isFlat = all { abs(it) <= 0.05 }`, `groupDelaySeconds(sr, taps) = if (flat) 0.0 else (taps - 1) / (2.0 * sr)`.
  - `EqFirDesigner.design(gainsDb, sampleRate, taps = 4096)` на чистом Kotlin (radix-2 IFFT + roll `taps/2` + Hann window) — работает и для 48 000 Гц (xcore), и для 44 100 Гц (сверка с Python).
  - Реальный FIR-движок в C++ `xcore` **НЕ добавлять в этой сессии** (в `CapabilityRegistry` регистрируется `FeatureKey.EQUALIZER` как `Unavailable("FIR DSP в xcore — следующий этап")` или `Degraded("Профиль/пресеты сохраняются, DSP-фильтр xcore в разработке")`).
- **Критерии приёмки:** `:audio:desktopTest :audio:testAndroidHostTest` зелёные; тесты проверяют все 7 пресетов, парсинг битых строк, симметрию линейно-фазового FIR (`h[i] ≈ h[taps-1-i]` / centred impulse), отсутствие клиппинга (максимум АЧХ ≤ 0 дБ за счёт preamp), корректную работу на 48 кГц и 44.1 кГц, bypass на flat.

### W5 — Инструмент синхронизации `sync-mobile.ps1` + манифест + автотесты
- **Владение файлами (strict):**
  - `unified/tools/sync-mobile.ps1`
  - `unified/tools/upstream-manifest.json`
  - `unified/tools/test-sync-mobile.ps1`
- **Зависимости:** завершённый список скопированных файлов от W2 (можно написать движок и тесты сразу, затем сгенерировать финальный `upstream-manifest.json` после W2/W6/W8).
- **Ключевые требования:**
  - Односторонняя синхронизация `mobile/` → `unified/`; скрипт **никогда не пишет в `mobile/`**.
  - Белый список записей `{ upstream, target, mode: "copy"|"adapt", upstreamSha256, note }`.
  - `-Mode Check`:
    - для `copy`: `sha256(mobile/upstream) == upstreamSha256` **и** `sha256(unified/target) == upstreamSha256`;
    - для `adapt`: `sha256(mobile/upstream) == upstreamSha256` (ловит upstream drift!) и существование `unified/target`;
    - завершается с exit code != 0 и понятным списком расхождений при любом дрейфе.
  - `-Mode Apply`: копирует только `mode == "copy"`, не затирает `adapt`, не трогает `mobile/`.
  - `test-sync-mobile.ps1`: изолированный прогон во временной папке (`$env:TEMP`) с проверкой 5 сценариев (clean pass, upstream drift fail, modified copy fail, modified adapt pass, apply preserves adapt & read-only upstream).
- **Критерии приёмки:** `powershell -ExecutionPolicy Bypass -File unified\tools\test-sync-mobile.ps1` PASS; `sync-mobile.ps1 -Mode Check` PASS на финальном дереве `unified/`.

### W6 — Desktop Actuals, JNI Hardening, Багфиксы ядра и Clean Shutdown
- **Владение файлами (strict):**
  - `unified/native/xcore/desktop/xcore_jni_desktop.cpp` (удалить мёртвый `Critical`, добавить проверки `out != nullptr && GetArrayLength(out) >= N` во все методы с выходными массивами)
  - `unified/audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/AudioEngine.kt` (добавить `fun close() {}` по умолчанию + `HeadlessAudioTrack`)
  - `unified/audio/src/desktopMain/kotlin/win/milmanart/xmusic/audio/*` (`XCoreLoader.kt`, `XCoreNative.kt`, `AudioEngine.desktop.kt`, `MdxNative.kt`, `XcoreHostTrack.desktop.kt`)
  - `unified/audio/src/desktopTest/kotlin/win/milmanart/xmusic/audio/XCoreJniSmokeTest.kt` + задача Gradle `:audio:jniSmoke`
  - `unified/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/InnerTube.kt` (фикс deadlock в `ensureVisitor()` + тест в `unified/net/src/commonTest/...`)
  - `unified/base/src/commonMain/kotlin/win/milmanart/xmusic/diagnostics/StructuredLog.kt` (потокобезопасность через `platformLocked`)
  - `unified/base/src/desktopMain/kotlin/win/milmanart/xmusic/Platform.desktop.kt` (`closeHttpClient()` с закрытием OkHttp dispatcher/pool!)
  - `unified/personalization/src/commonMain/kotlin/win/milmanart/xmusic/personalization/PersonalizationStore.kt` (синхронизация `InMemoryPersonalizationStore` через `platformLocked`) + фикс `MoodPriorV2Test.kt` (убрать `java.io.File`)
  - `unified/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt` (добавить `suspend fun shutdown()`)
  - `unified/offload/src/commonMain/kotlin/win/milmanart/xmusic/offload/OffloadClient.kt` (добавить `fun close()`)
  - `unified/connect/src/commonMain/kotlin/win/milmanart/xmusic/connect/ConnectClient.kt` (добавить `fun close()` с отменой `scope`/`handlers`)
- **Зависимости:** завершение W1 и W2.
- **Ключевые требования:**
  - `XCoreEngine` (desktop): `ReentrantReadWriteLock`; все JNI-вызовы под `readLock`, `close()` под `writeLock` (ждёт завершения активных вызовов, обнуляет `ptr`, вызывает `engineStop` + `engineDestroy` ровно 1 раз). `setTrack`/`setNext` берут `engine.readLock` → `track.lock` (строгий порядок локов, без дедлока). `createAudioEngine()` создаёт новый экземпляр на Desktop (не мёртвый lazy-синглтон).
  - `jniSmoke` тест: загрузка `xcore.dll` из `-Dxmusic.xcore.dir`, проверка `version()`, `engineCreate` → `trackCreate` → `trackInfo` → `setVolume` → `setVocalOff` → `status()` → `pollEvent()` → `trackRelease` → стресс-тест параллельных `status()`/`setVolume()` с одновременным `close()` (0 крашей JVM!) → `mdxForward`/`mdxInverse` на валидных массивах.
- **Критерии приёмки:** `.\gradlew.bat :audio:jniSmoke -PxcoreDir=native\xcore\build`, `.\gradlew.bat :net:desktopTest :base:desktopTest :personalization:desktopTest :player:desktopTest :audio:desktopTest` — все зелёные.

### W7 — Desktop Bootstrap, `DesktopGraph`, `FilePrefs`, `DesktopIntegration`, Startup Smoke
- **Владение файлами (strict):**
  - `unified/apps/desktop/build.gradle.kts`
  - `unified/apps/desktop/src/main/kotlin/win/milmanart/xmusic/desktop/*` (`Main.kt`, `DesktopGraph.kt`, `DesktopOs.kt`, `FilePrefs.kt`, `DesktopSecretStore.kt`, `DesktopIntegration.kt`, `UnavailableAudioEngine.kt`)
  - `unified/apps/desktop/src/test/kotlin/win/milmanart/xmusic/desktop/*` (`FilePrefsTest.kt`, `DesktopGraphLifecycleTest.kt`)
- **Зависимости:** W3 (`CapabilityRegistry`), W6 (`Player.shutdown()`, `XCoreLoader`, `Platform.closeHttpClient()`).
- **Ключевые требования:**
  - В `Main.kt` **первой строкой** (на Windows, если свойство не задано) выставить `System.setProperty("javax.net.ssl.trustStoreType", "Windows-ROOT")`, а также продублировать в `build.gradle.kts` `jvmArgs`.
  - `FilePrefs`: профиль в `%LOCALAPPDATA%\xMusic-Unified\prefs.json` (Windows) / `~/Library/Application Support/xMusic-Unified/prefs.json` (macOS), **атомарная запись** (`tmp` → `fsync`/flush → `Files.move(..., ATOMIC_MOVE, REPLACE_EXISTING)` с fallback на `REPLACE_EXISTING`), потокобезопасность, сохранение/восстановление размера окна (`ui.window.w/h`), громкости (`audio.volume`), качества (`audio.quality`), темы, языка.
  - `DesktopSecretStore`: сеансовое `InMemorySecretStore` по умолчанию + интерфейс/заготовка для DPAPI/Keychain.
  - `DesktopGraph`: `FilePrefs` → `Platform.httpClient()` → `InnerTube(http, prefs, jsSolver = null)` → `createAudioEngine()` (при отсутствии DLL — fallback на `UnavailableAudioEngine` + статус в `CapabilityRegistry`, не молчаливое падение) → `Player(yt, http, engine)` + восстановление quality/volume + `InMemoryPersonalizationStore` + `ChoiceTracker` → `connect = null` (не ходить на боевой брокер!) → заполнение `CapabilityRegistry` честными статусами для Windows/macOS.
  - `DesktopIntegration`: абстракции `TrayController`, `GlobalHotkeyManager`, `MediaSessionBridge`, `SleepInhibitor`, `PowerEventMonitor` + no-op реализации, честно помеченные `Unavailable` в `CapabilityRegistry`.
  - **Явный детерминированный shutdown** при закрытии окна и `ShutdownHook`: остановить `Player` (`shutdown()` с таймаутом 3 с), освободить треки, вызвать `audioEngine.close()` ровно 1 раз, закрыть `Connect`/`HttpClient`, сбросить `FilePrefs`.
  - **Режим автоматического замера старта/RSS:** флаг `--smoke-exit-ms=<N>` (или `-Dxmusic.smokeExitMs=<N>`): открывает реальное окно, фиксирует `t_main` → `t_first_frame_ms`, `WorkingSet/RSS`, JVM heap, закрывает граф, пишет JSON/stdout-строку и выходит с кодом 0 (без залипания процесса!).
- **Критерии приёмки:** `:apps:desktop:test` зелёный; `.\gradlew.bat :apps:desktop:run -PxcoreDir=native\xcore\build --args="--smoke-exit-ms=3000"` открывает окно, рендерит первый кадр, печатает метрики и завершается с кодом 0 за ≤10 с (процесс `java.exe` завершается сам, без висящих потоков OkHttp).

### W8 — Адаптивный UI (`AdaptiveScaffold`, `WindowLayout`, `CapabilityUi`, Desktop Shortcuts)
- **Владение файлами (strict):**
  - `unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/WindowLayout.kt`
  - `unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/AdaptiveScaffold.kt`
  - `unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/CapabilityUi.kt`
  - `unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/DesktopShortcuts.kt`
  - Точечные правки в `unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt` и `Pages.kt` (убрать `"для Android"`, подключить `AdaptiveScaffold`, `CapabilityRegistry`, `DesktopShortcuts`, скрыть фиктивные переключатели)
  - `unified/ui/src/desktopTest/kotlin/win/milmanart/xmusic/ui/AdaptiveUiTest.kt`
- **Зависимости:** W2 (`:ui` компилируется), W3 (`CapabilityRegistry`).
- **Ключевые требования:**
  - Брейкпоинты `WindowLayout`: `COMPACT (<600dp)` — текущий мобильный bottom rail + floating player; `MEDIUM (600..839dp)` — левый `NavigationRail` + одна страница + нижний мини-плеер; `EXPANDED (≥840dp)` — левый `NavigationRail` + основная страница + правая панель текущего трека и очереди (`300..380dp`, без `ModalBottomSheet`).
  - **Один `Player` и сохранение состояния при resize:** `route`, `cache`, `expanded`, `settingsTab`, `search query` поднимаются выше `BoxWithConstraints` и НЕ пересоздаются при пересечении 600dp / 840dp!
  - `CapabilityUi.kt` + gating в `SettingsPage`: для недоступных возможностей (NPU/GPU Focus, Focus Host, EQ DSP, Connect/Sign-in, Updates, Downloads, Video Clip, Subtitle Translation, Tray/Hotkeys/Widgets) **не показывать фиктивные кликабельные тумблеры** — выводить явную строку статуса и причину из `CapabilityRegistry`.
  - Шорткаты: `Space` (play/pause), `Ctrl/⌘ + ←/→` (prev/next), `Ctrl/⌘ + F` (перейти в поиск и сфокусировать поле), `Esc` (закрыть диалог/лист/expanded player). **Критично:** при фокусе в `BasicTextField`/`TextField` (`isTextInputFocused` флаг через `onFocusChanged` на поле поиска и полях настроек) `Space` и навигационные стрелки НЕ перехватываются!
  - Offline Compose UI тесты (`AdaptiveUiTest.kt`) с `FakeAudioEngine` и `MockEngine` Ktor (без сети и `thumb = null`): ресайз 400dp → 720dp → 1100dp сохраняет `route` и текст поиска; в 1100dp видна правая панель очереди; `CapabilityUi` скрывает фиктивные тумблеры и показывает причины; `Space` вызывает toggle когда нет фокуса в текстовом поле и НЕ вызывает, когда фокус в поиске.
- **Критерии приёмки:** `.\gradlew.bat :ui:desktopTest :ui:compileAndroidMain :ui:testAndroidHostTest` зелёные.

### W9 — Документация, ADR и отчёт архитектуры (`docs/unified/`)
- **Владение файлами (strict):**
  - `docs/unified/01-architecture-unified.md` (модульный граф, границы `commonMain`/actuals, жизненный цикл/shutdown, ML-контракты, EQ-дорожная карта)
  - `docs/unified/03-adr.md` (ADR-001: standalone `unified/` + `sync-mobile.ps1`; ADR-002: Mac = JVM Desktop; ADR-003: 48 kHz `xcore` + JNI hardening; ADR-004: ML capability/verification contracts без ложного NPU; ADR-005: AdaptiveScaffold)
  - `docs/unified/04-mac-ios-checklist.md` (точный чеклист сборки/тестов/Instruments для macOS и iOS, которые невозможно выполнить на Windows)
  - `docs/unified/05-session-report.md` (заполняется по фактическим результатам W10 — ни одной выдуманной цифры!)
- **Зависимости:** черновики 01/03/04 можно писать параллельно с W6–W8; `05-session-report.md` финализируется строго после W10.

### W10 — Финальная сверка, метрики и QA (Gate)
- **Владение файлами:** read-only проверки + запись только фактических замеров в `docs/unified/05-session-report.md` и обновление `docs/unified/02-baseline-metrics.md` (секция сравнения unified vs baseline, не стирая baseline!).
- **Зависимости:** завершение W1–W9.
- **Обязательные прогоны** (см. раздел 4).

---

## 4. План верификации, метрики приёмки (п.8 Astra) и матрица статусов (Verification & Test Plan)

### 4.1. Что реально измерить на этом ПК (Windows 11, JDK 21, MSVC, без физического Android/Mac)

Все Gradle-команды выполнять строго с:
```powershell
$env:JAVA_HOME = "C:\Program Files\Java\jdk-21.0.10"
$env:GRADLE_OPTS = "-Djavax.net.ssl.trustStoreType=Windows-ROOT"
```

| № | Контур проверки | Точная команда / инструмент | Что фиксируем в отчёт |
|---|---|---|---|
| 1 | **Неприкосновенность baseline** | Root: `.venv\Scripts\python.exe -m pytest -q`; `git status` в root и в `mobile/` | `mobile/` абсолютно чист (`0` изменений); root pytest ≥ 315 passed / 3 skipped; файлы `xmusic/` не тронуты |
| 2 | **xcore C++ сборка + unit + экспорты** | `cmake -S unified\native\xcore -B unified\native\xcore\build -G Ninja -DCMAKE_BUILD_TYPE=Release -DXCORE_DESKTOP_JNI=ON -DXCORE_BUILD_TESTS=ON -DJAVA_HOME="C:\Program Files\Java\jdk-21.0.10"`; `cmake --build ...`; `unified\native\xcore\build\xcore_tests.exe`; `dumpbin /EXPORTS unified\native\xcore\build\xcore.dll` | 0 failures в `xcore_tests.exe`, размер `xcore.dll` (байты), проверка всех экспортов `Java_win_milmanart_xmusic_audio_XCoreNative_*` |
| 3 | **Компиляция всех таргетов `unified/`** | `cd unified; .\gradlew.bat compileKotlinDesktop compileAndroidMain :apps:desktop:classes --continue` | BUILD SUCCESSFUL по всем модулям (JVM desktop + Android KMP library + desktop app) |
| 4 | **Полный свежий прогон JVM/Android host-тестов (без кэша!)** | `cd unified; .\gradlew.bat desktopTest testAndroidHostTest :apps:desktop:test --rerun-tasks --continue` + парсинг всех `**/build/test-results/**/TEST-*.xml` | Количество suites/tests/failures/skipped **по каждому модулю** из XML (не верить `UP-TO-DATE`!) |
| 5 | **JNI Smoke (JVM ↔ `xcore.dll`)** | `cd unified; .\gradlew.bat :audio:jniSmoke -PxcoreDir=native\xcore\build --rerun-tasks` | Успешная загрузка DLL, `xc_version()`, lifecycle + стресс гонки `status()`/`close()`, `mdxForward/Inverse` |
| 6 | **Холодный старт JVM-окна + RSS idle + чистый выход** | 3 прогона `.\gradlew.bat :apps:desktop:run -PxcoreDir=native\xcore\build --args="--smoke-exit-ms=5000"` (или прямой запуск `java` из `installDist` для чистого холодного старта без оверхеда Gradle!) + PowerShell `Get-Process` (`WorkingSet64`, `PrivateMemorySize64`) | Медиана из 3 прогонов: `time-to-first-frame` (мс), RSS/WorkingSet idle (MiB), JVM heap used (MiB), exit code = 0, отсутствие висящих процессов `java` через 2 с после закрытия |
| 7 | **Живой функциональный smoke гостевого ПК-клиента (опц. с сетью)** | Интерактивный/полуавтоматический запуск `:apps:desktop:run`: открытие Home, поиск, открытие альбома/артиста, ресайз Compact/Medium/Expanded, переключение темы/языка, запуск трека (Opus 48 кГц через WASAPI), проверка звука, пауза, перемотка, закрытие окна | Подтверждённый TLS через `Windows-ROOT`, гостевой каталог YouTube Music, реальное воспроизведение без крашей, 0 ошибок в stderr |
| 8 | **Синхронизация `sync-mobile`** | `powershell -ExecutionPolicy Bypass -File unified\tools\test-sync-mobile.ps1` и `unified\tools\sync-mobile.ps1 -Mode Check` | Self-tests PASS, Check PASS (0 неучтённого drift) |
| 9 | **Размеры артефактов** | `(Get-Item unified\native\xcore\build\xcore.dll).Length`; размер `installDist` (`:apps:desktop:installDist`) | Зафиксировать рядом с baseline Windows zip (1 096 815 B) и Android APK (52 560 233 B) с честным пояснением (JVM dist без jlink vs bundled runtime) |

> **Важный совет по замеру холодного старта (№6):** измерять `time-to-first-frame` и `RSS` именно на собранном `:apps:desktop:installDist` (`unified\apps\desktop\build\install\desktop\bin\desktop.bat`), а НЕ через `gradlew :apps:desktop:run` — иначе в время старта попадёт Gradle daemon/configuration (3–8 с) и исказит baseline!

### 4.2. Матрица статусов «Подтверждено / Не подтверждено / Блокер» (шаблон для `05-session-report.md`)

| Область / метрика | Windows Desktop (`unified`) | Android (`unified` libs) | iOS | macOS |
|---|---|---|---|---|
| Компиляция Kotlin/KMP | **Подтверждено** (`compileKotlinDesktop`, `:apps:desktop:classes`) | **Подтверждено** (`compileAndroidMain`) | **Блокер** (нужен macOS/Xcode) | **Частично** (JVM-код скомпилирован на Win, сборка `macos-arm64` Skiko/`dylib` — **Блокер: нужен Mac**) |
| Unit-тесты (общая логика, ML, EQ, адаптивный UI) | **Подтверждено** (`desktopTest`, `:apps:desktop:test`, XML) | **Подтверждено** (`testAndroidHostTest`, XML) | **Блокер** (нужен Mac) | **Не подтверждено** (логика покрыта JVM-тестами, нативный прогон на Mac не выполнен) |
| Нативный `xcore` + JNI | **Подтверждено** (MSVC `xcore_tests.exe`, `dumpbin`, `:audio:jniSmoke`) | **Не подтверждено** (бинарная сборка APK/NDK/JNI в `unified` не переносилась, `mobile/` эталон) | **Блокер** (cinterop + статическая lib на Mac) | **Блокер** (`libxcore.dylib` + CoreAudio на Mac) |
| Холодный старт + idle RSS + clean shutdown | **Подтверждено** (3 прогона `installDist` `--smoke-exit-ms`) | **Блокер** (нет Android-устройства) | **Блокер** | **Блокер** |
| Воспроизведение Opus/WASAPI, гостевой каталог | **Подтверждено** (если выполнен живой прогон на ПК) / иначе **Не подтверждено** | **Блокер** (`adb devices` пуст) | **Блокер** | **Блокер** |
| Энергопотребление (Wh, mAh, %/ч, wakeups) | **Не подтверждено** (нужен 60-мин soak + `powercfg`/ETW/ваттметр) | **Блокер** (нет физического устройства) | **Блокер** | **Блокер** |
| Audio underruns / soft pauses (60-мин soak) | **Не подтверждено** (нужен 60-мин soak) | **Блокер** (нет устройства) | **Блокер** | **Блокер** |
| ML/Focus latency / RTF (DirectML, QNN HTP, LiteRT NPU, CoreML) | **Не подтверждено** (ORT+DirectML адаптер — след. этап; сейчас только контракты + fake tests) | **Блокер** (нет Snapdragon/MediaTek устройства) | **Блокер** | **Блокер** |
| Connect `proto: 2`, WebRTC offload, Sign-in, OTA | **Вне среза сессии** (осознанно `connect = null`, честный capability gating) | **Вне среза** (эталон в `mobile/`) | **Блокер** | **Блокер** |

---

## 5. Definition of Done, честные границы и рекомендации по ускорению (Recommendations & Open Questions)

### 5.1. Definition of Done (DoD) для этой сессии

Сессия считается успешно завершённой **только при выполнении всех 9 пунктов**:
1. **Нет регрессий эталонов:** `mobile/` имеет полностью чистое git-дерево (`0` изменённых файлов), `xmusic/` и `connect_server/` не изменены, root `pytest` зелёный (315 passed / 3 skipped).
2. **Нативный `xcore` на Windows готов:** `unified/native/xcore` собирается MSVC + Ninja в `xcore.dll` и `xcore_tests.exe`; `xcore_tests.exe` — 0 failures; `dumpbin /EXPORTS` подтверждает все JNI-символы; `xcore_jni_desktop.cpp` проверяет длины массивов.
3. **Standalone Gradle build зелёный:** `compileKotlinDesktop compileAndroidMain :apps:desktop:classes` проходит без ошибок; `desktopTest testAndroidHostTest :apps:desktop:test --rerun-tasks` — 0 failures с точной сводкой по XML.
4. **JNI-мост и shutdown доказаны:** `:audio:jniSmoke` зелёный (включая конкурентный стресс-тест против use-after-free); закрытие окна `:apps:desktop` завершает JVM-процесс чисто без висящих потоков OkHttp/корутин.
5. **Тестируемое приложение на ПК:** `:apps:desktop:run` (и `installDist`) открывает окно xMusic с единым Compose UI, `AdaptiveScaffold` (Compact/Medium/Expanded без потери состояния при resize), темой/языком, шорткатами (без перехвата ввода текста), честным capability gating без фиктивных тумблеров и гостевым YouTube Music (с `Windows-ROOT` TLS и исправленным deadlock в `InnerTube.ensureVisitor()`).
6. **ML-контракты и `CapabilityRegistry` покрыты тестами:** `:ml` не имеет цикла с `:offload`, все 11+ сценариев fake-тестов (SHA-256/размер, ABI, consent=0 I/O, смена драйвера, strict→mixed→CPU, ложный NPU, NaN, fidelity, RTF/timeout, гонка run/release, отмена после seek) зелёные.
7. **EQ-контур и `sync-mobile` готовы:** 10-полосный EQ профиль/пресеты/FIR-дизайн в `:audio/dsp` покрыты тестами (44.1k и 48k); `sync-mobile.ps1 -Mode Check` и его self-tests зелёные.
8. **Метрики честно зафиксированы:** измерены и записаны в `docs/unified/05-session-report.md` размеры (`xcore.dll`, `installDist`), число тестов по XML, холодный старт `installDist` и idle RSS; таблица «подтверждено / не подтверждено / блокер» заполнена без приукрашивания.
9. **Чистый git-коммит/дифф на ветке `feat/unified-multiplatform`:** в репозитории нет секретов, токенов, временных `prefs.json` или `build/`-артефактов.

### 5.2. Что честно вынести в «Не завершено / требует устройств или Mac / следующий этап»
- **Требует Mac/Apple-устройств:** сборка `iosArm64`/`iosSimulatorArm64`, `libxcore.a` cinterop, `libxcore.dylib` (arm64/CoreAudio), Swift/CoreML/Metal адаптер, `KeychainSecretStore`, подпись/notarization, замеры Xcode Instruments/MetricKit.
- **Требует физического Android-устройства:** сборка и установка unified Android APK (`androidApp` в этой сессии не переносится — эталон в `mobile/`), проверка QNN HTP/Hexagon, MediaTek LiteRT NPU, thermal/saver, `dumpsys batterystats`/`meminfo`, `PlaybackService`/виджет/WebRTC в реальной LAN.
- **Следующий этап на ПК (осознанно вне первого среза):** реальный FIR EQ в C++ `xcore` (в отдельном DSP-потоке / SPSC-кольце, не блокируя `data_cb`), Windows ORT+DirectML адаптер (`:ml` ↔ `MdxNative`), Windows WebRTC Focus Host (или мост к Python/JVM WebRTC), Connect-авторизация + DPAPI `SecretStore`, YouTube Sign-in + Warm Deno/JS-решатель (Premium itag 774), AAC/MP4 декодер в `xcore`, офлайн-загрузки, видеоклип, системный трей/глобальные хоткеи/SMTC/sleep inhibit, 60-минутный soak + замер энергопотребления.

### 5.3. Как ускориться и снизить риски без потери качества (практические советы)

1. **Не блокировать W3, W4, W5 на полном завершении W2:** как только W2 положит корневой `settings.gradle.kts`, `libs.versions.toml` и пустые `build.gradle.kts` модулей `:base`, `:ml`, `:audio`, сразу запускай параллельно W3 (`:ml` + `capability`), W4 (`:audio/dsp` EQ) и W5 (`unified/tools/sync-mobile.ps1`). Они имеют нулевое пересечение файлов с копированием `mobile/shared`.
2. **Не тратить время на DPAPI/JNA в этой сессии:** пока Connect выключен (`connect = null`) и входа нет, честное `InMemorySecretStore` (с интерфейсом и ADR под DPAPI/Keychain) экономит 30–60 минут на нативных зависимостях без потери качества первого среза.
3. **Сразу встроить `--smoke-exit-ms` в `Main.kt` и измерять через `:apps:desktop:installDist`:** это одновременно даёт воспроизводимый тест холодного старта, замер RSS, проверку `Windows-ROOT` и автоматический детектор висящих потоков на shutdown (если процесс не вышел за 5 с после закрытия окна — сразу ловим баг OkHttp/Player!).
4. **Не пытаться тащить `androidApp` в `unified/` в этой сессии:** проверка Android через `compileAndroidMain` + `testAndroidHostTest` на всех 10 KMP-модулях полностью валидирует совместимость общего кода с AGP 9.5.3 и `compileSdk 37.2`, не дублируя `FocusPackTask`/подпись/QNN раньше времени.
5. **Обязательно сделать один промежуточный «зеленый чекпоинт»** после W1+W2+W6 (`compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest :audio:jniSmoke`) до того, как W7 и W8 начнут интегрировать `DesktopGraph` и `AdaptiveScaffold` — это отсечёт каскад ошибок компиляции.

### 5.4. Открытые вопросы (для последующих этапов, не блокируют текущую сессию)
1. **Единая политика расхождений документации и кода** (из [00-audit-matrix.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/00-audit-matrix.md#L96-L103)): в коде рампа вокала 1.0 с (в ARCHITECTURE 25 мс), Android preload 30 с (в ARCHITECTURE 20 с), окно PCM 60 с (в README 15 с). По умолчанию в `unified/` фиксируем **фактическое поведение локального кода** как эталон, а расхождения отражаем в ADR для утверждения владельцем.
2. **AAC/MP4 и JS-решатель на Desktop/Mobile:** когда дойдём до Premium 774 и fallback AAC, нужно выбрать — добавлять ли минимальный FFmpeg/AAC в `xcore` или держать платформенный декодер, и единый ли JS-решатель (Deno на ПК / WebView на Android / WKWebView или JSCore на Apple). Для первого среза (гостевой Opus/WebM) не блокирует.
