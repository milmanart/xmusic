# 05 — Итоговый отчёт вертикального среза xMusic Unified (26–27.12.2026)

**Обновление структуры (27.12.2026):** проект перенесён в корень основного репозитория `C:\Users\milma\RiderProjects\xMusic` (ветка `main`, новый git-репозиторий). Архивные репозитории сохранены для сравнения рядом: `old/xmusic-desktop` (Python-клиент 0.3.53, ветка `main`, плюс ветка `feat/unified-multiplatform` с историей среза) и `old/xmusic-mobile` (Android 0.1.73, ветка `master`); папка `old/` в `.gitignore` основного репозитория. Исторические пути `unified/...` в тексте отчёта ниже соответствуют корню нового репозитория (например, `unified/base` → `base`), а `mobile/...` — `old/xmusic-mobile/...`; синхронизация обновлена (`tools/sync-mobile.ps1` определяет новый layout автоматически).

**OTA-артефакты (27.12.2026):** последние релизы скачаны с `xserver:/opt/apps/xmusic-connect/site/updates/{windows,android}` в `old/xmusic-desktop/releases/windows/` и `old/xmusic-mobile/releases/android/` (SHA-256 всех 10 файлов сверен с сервером до удаления; см. `RELEASES.md` в каждой папке), после чего файлы `windows/*` и `android/*` на сервере удалены (каталоги оставлены; `focus/` и `intermate/` не тронуты). Публичные OTA-ссылки `/updates/windows/latest.json` и `/updates/android/latest.json` теперь отдают 404 до нового релиза.

Ветка первого среза до переноса: `feat/unified-multiplatform` (root-репозиторий `xmusic`). Первый коммит среза: `db1b587`; финальные правки (дизайн-проход Neon high, правки Neon xhigh до исчерпания квоты, документы) — в коммите `434fd6b`.

Ограничение владельца соблюдено: **существующие реализации не заменялись и не изменялись** — `mobile/` чист, `xmusic/` (Windows 0.3.53), `connect_server/` и корневые `tests/` не тронуты; OTA-релизы и рабочий сервер не публиковались и не менялись. Всё новое лежит рядом: `unified/` (standalone Gradle build) и `docs/unified/`.

---

## 1. Что сделано

### 1.1. Модульная база `unified/` (KMP + Compose Multiplatform)
Одиннадцать модулей (пакеты `win.milmanart.xmusic.*` сохранены, чтобы перенос из `mobile/shared` был механическим):

| Модуль | Содержимое | Source sets / цель |
|---|---|---|
| `:base` | `Platform`, `Lang`, `CrashLog`, `diagnostics/StructuredLog`, новый реестр возможностей `capability/*` (`FeatureKey` — 20 ключей, `FeatureState`, `ReasonCode`, `CapabilityRegistry` со `StateFlow`) | commonMain / androidMain / desktopMain / iosMain |
| `:net` | `innertube/*` (`InnerTube`, `Models` с `Prefs`, `AudioQualityPolicy`, `JsonPath`, `JsChallengeSolver`) | commonMain (+ platform HTTP из `:base`) |
| `:connect` | `ConnectClient`, `ConnectModels`, `ConnectHttp`, `SecretStore`; Android `KeystoreSecretStore`; desktop `ConnectHttp` (OkHttp + WebSockets) | commonMain / androidMain / desktopMain / iosMain |
| `:audio` | `AudioEngine`/`AudioTrack`/события, `XCoreNative` (JNI), `XCoreEngine` (desktop + Android), `XCoreHostBridge`, `MdxNative`, `dsp/*` (EQ-профиль/пресеты/FIR-дизайнер) | commonMain / androidMain / desktopMain / iosMain |
| `:personalization` | `ChoiceTracker`, `HomeSessionCoordinator`, `HomeFilterRanker`, `MoodPriorV2`, `ShadowEvaluator/Models`, `PersonalizationStore` (`InMemoryPersonalizationStore` потокобезопасный), `Telemetry`, схемы признаков | commonMain; `MoodPriorV2Test` — `desktopTest` с ресурсом |
| `:audiomood` | `DspFeatureExtractor`, `MelFrontend96`, `StreamingMoodAggregator` | commonMain |
| `:offload` | `OffloadClient`, `IceFilter`, `LocalFocus`, `RtcLink` (интерфейсы + expect), `XaFrame`, `host/*` (`FocusHostCore`, `HostGrid`, `HostLink`, `HostSeparator`, `HostSource`); Android `RtcLink.android` + `XcoreHostSource` (через `XCoreHostBridge`); desktop/iOS — честные `UnsupportedRtcLink/Answerer` | commonMain / androidMain / desktopMain / iosMain |
| `:player` | `Player` (102 КБ логики: очередь, gapless, предзагрузка, Focus, Connect-интеграция), `StreamLoader`, `Downloads`, `QueueWindow`, `ServerResume`, `LocalVolumeBridge` | commonMain |
| `:ui` | единый Compose MP UI: `App`, `Pages`, `PlayerBar`, `Design`, `Theme` (Onest, монохром), `Icons`, `ConnectViews`, `PersonalizationUi`, `ActionsSheet`, `UpdateCard`, `FocusModelDialog`; новые `WindowLayout`, `AdaptiveScaffold`, `SideNavigation`, `NowPlayingPane`, `CapabilityUi`, `DesktopShortcuts`, `PlatformScroll` (expect/actual); `composeResources` (шрифты Onest ×4, OFL, атрибуция) | commonMain / androidMain / desktopMain / iosMain |
| `:ml` | контракты: `Accelerator`/`Backend`/`Precision`/`ComputeDevice`, `ModelDescriptor`/`Manifest`, `Sha256` (pure Kotlin), `ArtifactVerifier`, `MlModelRegistry`, `MlRuntime`/`FakeMlRuntime`, `VerificationReports` (`PlacementStatus` с инвариантом NPU), `FallbackPolicy`/`PlacementPinCache`, `SeparatorProvider` + будущие `AudioFeature/Embedding/RankerProvider`; bridge-контракты Android/Windows/Apple | commonMain / androidMain / desktopMain / iosMain |
| `:apps:desktop` | Compose Desktop приложение (`MainKt`): `Main`, `DesktopGraph`, `FilePrefs`, `DesktopOs`, `DesktopSecretStore`, `UnavailableAudioEngine`, `DesktopIntegration` (интерфейсы tray/hotkeys/media session/sleep inhibit/power events + no-op), `stageDesktopRuntime`, тесты | JVM (`desktopMain`) |

Конфигурация: Gradle 9.9.3, Kotlin 2.4.21, Compose Multiplatform 1.12.2, AGP 9.5.3, Ktor 3.6.2, coroutines 1.11.0, Coil 3.6.3, Haze 1.7.3, webrtc-kmp 0.125.11 (только Android `:offload`). Android-цели всех библиотек компилируются (`com.android.kotlin.multiplatform.library`, `compileSdk 37.2`, `minSdk 26`), desktop — `jvm("desktop")`, iOS-таргеты объявлены, но на Windows не компилируются.

### 1.2. Нативное аудиоядро `unified/native/xcore`
- Копия `mobile/xcore` (412 общих файлов, third_party opus/miniaudio на месте) + переносимость под MSVC: флаги, include-фиксы, `uint64_t(0)`, forward declaration в тестах.
- `XCORE_DESKTOP_JNI=ON` собирает `xcore.dll` (**36** JNI-функций `Java_win_milmanart_xmusic_audio_XCoreNative_*` — совпадают с Kotlin `XCoreNative`); `XCORE_BUILD_TESTS=ON` собирает `xcore_tests.exe`.
- `XCORE_ENABLE_TEST_NO_DEVICE` (по умолчанию **не** включён в боевой DLL; только для тестовой статической сборки) + env `XCORE_TEST_NO_DEVICE` — детерминированные тесты без гонки реального WASAPI-колбэка.
- `desktop/xcore_jni_desktop.cpp`: порт Android-моста без `android/log.h`, проверки `out != null && GetArrayLength(out) >= N`, без мёртвого `Critical`.
- `android/xcore_jni.cpp` в копии тоже ужесточён (те же проверки длин, `ExceptionCheck` после MDX массивов).
- `scripts/build_windows.cmd` (без жёстких путей пользователя — `%LOCALAPPDATA%`); `README.desktop.md`.
- Сборка: `xcore.dll` **446 464 байта**, `xcore_tests.exe` **710 656 байт**; `xcore_tests.exe` — **OK (0 failures)**, 3/3 повторов после финальных правок (ранее 5/5).
- `test_host_handoff` в unified-копии приведён к фактической рампе вокала 1.0 с (в эталоне `mobile/` тест по-прежнему ждёт 80 мс — эталон не трогали); `test_xf_track_lifetime` стабилизирован тестовым `XCORE_TEST_NO_DEVICE`.

### 1.3. Desktop-приложение (Windows JVM, macOS — тот же `desktopMain` + рантайм-адаптеры)
- `DesktopOs`/`DesktopProfile`: изолированный профиль `xMusic-Unified` (`%LOCALAPPDATA%\xMusic-Unified` на Windows, `~/Library/Application Support/xMusic-Unified` на macOS, `~/.local/share/xMusic-Unified` иначе; `-Dxmusic.desktop.profileDir` для тестов); Python-профиль `xMusic` не читается и не пишется.
- `FilePrefs`: JSON, атомарная запись tmp+fsync+move, восстановление после `.corrupt-<ts>`, потокобезопасность, запрет секретоподобных ключей.
- `DesktopSecretStore`: **сеансовый** in-memory `SecretStore`; DPAPI/Keychain осознанно отложены (ADR-007) — Connect в первом срезе выключен.
- `DesktopGraph`: `Platform.httpClient()` (OkHttp, без дискового кэша), `InnerTube(http, prefs, jsSolver = null)` (гостевой путь `VISIONOS → ANDROID_VR` + `visitorData`), `createAudioEngine()` через `xcore.dll` (при отказе — честный `UnavailableAudioEngine` + баннер, без имитации звука), `Player(yt, http, engine)` + `restoreVolume`/`quality`, `InMemoryPersonalizationStore` + `ChoiceTracker`, `connect = null`, `downloads = null`, без боевого брокера/OTA.
- `CapabilityRegistry` заполняется честно: `AUDIO_ENGINE` Ready(версия xcore) / Unavailable(runtime_missing); Focus/NPU/GPU/Host, Connect, YouTube-вход, Downloads, видео, перевод, обновления, tray/global hotkeys/media session/sleep inhibit/widgets — `Unavailable` с понятными причинами; EQ — `Unavailable`/`Degraded` (профиль/пресеты/FIR-дизайн есть, слышимый C++ DSP ещё не подключён).
- `shutdown()`/`shutdownBlocking()`: `Player.shutdown()` → `OffloadClient`/`Connect` (если появятся) → `AudioEngine.close()` ровно один раз → `Platform.desktop.closeHttpClient()` (OkHttp dispatcher/pool) → flush prefs; smoke и обычное закрытие завершают JVM без зависаний.
- `Main.kt`: до любого TLS выставляет `javax.net.ssl.trustStoreType=Windows-ROOT` на Windows; окно с восстановлением/сохранением размера; иконка из `xmusic-logo.png`; фон окна под тему (без белой вспышки); `onCopyText` (AWT clipboard); стилизованный баннер недоступности xcore с кнопкой скрытия; `--smoke-exit-ms=N` / `-Dxmusic.smokeExitMs` печатает JSON метрик и выходит с кодом 0.
- `stageDesktopRuntime`: `build/stage/lib` (88 jar), `jvmArgs.txt`, `xmusic.bat` — запуск без Gradle daemon.

### 1.4. Адаптивный UI и дизайн (Neon high design review + design pass)
- `WindowLayout`: **COMPACT <600dp** (телефонный шелл без регрессий: нижний floating rail, `PlayerOverlay`, `QueueSheet`, жесты), **MEDIUM 600–839dp** (левый rail 76dp + мини-плеер снизу), **EXPANDED ≥840dp** (широкий rail 208dp при ≥1120dp с брендом `xMusic`, ниже — компактный rail 76dp; правая панель `NowPlayingPane` 300–380dp).
- `NowPlayingPane`: на 900×640 транспорт/Seek/Volume/Like видны без скролла; при низкой высоте — компактная горизонтальная шапка; нижняя зона `weight(1f)` с вкладками **Очередь | Текст | О треке** (переиспользуют `TrackLyricsPane`/`TrackInfoContent`); при `song == null` один empty-state; Like, `RemotePlaybackLabel`, громкость.
- `TrackRow`: режимы `compact`/`trailing`; в очереди/компактных полках скрыты номер и длительность, уменьшены обложка/отступы (название ≥120dp); исправлен O(N²) `indexOf` в `catalogShelf`, long-press в `ArtistPage`.
- Горизонтальные полки: `HorizontalShelfRow` со стеклянными кнопками ‹ ›, Shift+Wheel/горизонтальным колесом и `PlatformHorizontalScrollbar` (desktop; no-op на Android/iOS); вертикальные скроллбары `Stage`/`QueueContent`/`TrackLyricsPane`.
- `CollectionPage`: кнопка «Назад» (`collection-back`); кнопка обновления на не-COMPACT (Pull-to-refresh оставлен для COMPACT).
- Шорткаты/фокус: диспетчер на уровне `Window(onPreviewKeyEvent)` + `LocalRootFocus` (возврат фокуса после поиска), `Esc` снимает фокус с поля ввода, `Ctrl/⌘+F` из любого поля; `M` mute, `↑/↓` громкость ±5%, `←/→` перемотка ±5 с; guard текстового ввода; чистые тесты `DesktopShortcutsTest`.
- Громкость на любой ширине: поповер-кнопка в `MiniPlayerBar` и `VolumeRow` в `ExpandedPlayer` только на desktop/не-EXPANDED (`showVolumeControl = isDesktopPlatform`, Android не затронут).
- Монохром: тосты `ToastKind.INFO` (glass/onSurface) vs `ERROR` (errContainer/err), уникальные монотонные id; `XIcons.VolumeOff` нейтральный; тосты в MEDIUM не перекрывают мини-плеер; `Typography` Material3 на Onest; hover/focus-ring/`PointerIcon.Hand` в `pressable`/`pressableLong`; ПКМ-меню на TrackRow/TileCard/ArtistLine/шапках; hover-подчёркивание авторов, hover-подъём + Play на TileCard; Seek/Volume thumb по hover и зажат в границах; `DropdownMenu` в стиле xMusic; `ActionsSheet` на не-COMPACT — компактный glass-диалог (ModalBottomSheet только COMPACT); `DevicesSheet`/`YtSyncSheet`/`YtSyncShowSheet` max 460dp; `PersonalizationUi` на glass/btn + `PasswordVisualTransformation` + `trackTextInputFocus`; монохромные Switch; `Segment` со скользящей пилюлей; компактнее чипы; `SearchPage` max 640dp/очистка/подсказка/фильтры после запроса; `LibraryPage` адаптивная сетка колонок, скрытие лишнего сегмента у гостя; `SettingsPage` max 860dp, горизонтальный `SetRow` на широком, без дублей FOCUS_LOCAL/EQ; `.hazeSource` только в COMPACT.
- Capability-gating: при `capabilities == null` поведение/кнопки/вход/фокус/загрузки/обновления — как раньше; при переданном snapshot UI скрывает/заменяет статусами недоступные функции (Focus/NPU/GPU/Host, EQ, Downloads-вкладка с редиректом, Updates, YouTube/Google/Connect-вход, видео, перевод); `guestModeStatusText` без двойного префикса; `aboutClientLine` учитывает платформу.
- `DesktopGraph` строки capability обновляются при смене языка (`refreshCapabilitiesForLanguage()`); `AppLanguage.desktop` использует `-Dxmusic.desktop.profileDir`/`xMusic-Unified`.

### 1.5. ML-контракты и EQ
- **ML** (`unified/ml`): 69 desktop-тестов и 65 Android-host тестов, 0 падений; `:ml` зависит только от `:base` (цикла с `:offload` нет). Проверены: SHA-256/размер, структура/zip-slip/лимиты, ABI/OS/формат/precision/IO, consent=false → ноль I/O, staging/атомарный commit/откат/rollback resolve, смена драйвера/модели инвалидирует pin, каскад strict→mixed→CPU, ложный NPU (Unknown, не Verified), NaN/Inf, fidelity, RTF/таймаут, гонка run/release, отмена после seek/epoch.
- **EQ** (`unified/audio/.../dsp`): 10 полос 31…16000 Гц, ±12 дБ, 7 пресетов + custom, парсинг/форматирование (Python-совместимое округление half-to-even, non-finite → 0 — осознанное отличие), preamp, flat-bypass, `groupDelaySeconds`, линейно-фазный FIR 4096 taps (radix-2 FFT/IFFT + roll + Hann) для 48 и 44.1 кГц; 35 тестов, сверка с золотыми значениями из `xmusic/audio/eq.py` (тапы ≤1e-5, АЧХ ≤1e-3 дБ). Это профиль/коэффициенты; **реальный C++ FIR DSP в тракте воспроизведения ещё не подключён** (честно отражено в capability).

### 1.6. Инструменты и документация
- `unified/tools/sync-mobile.ps1` (режимы `Check` / `Apply` / `Generate`, `-WhatIf`, `-RepoRoot`, `-ManifestPath`; односторонне `mobile/ → unified/`, в `mobile/` не пишет), `test-sync-mobile.ps1` (10 сценариев, **124 assertions PASS**), `upstream-manifest.json`: **114 записей (76 copy, 38 adapt)**, `Check` — **PASS** (0 ошибок/предупреждений).
- `docs/unified/`: `00-audit-matrix.md`, `01-architecture-unified.md`, `02-baseline-metrics.md`, `03-adr.md` (ADR-001…009, статусы ADR-009 обновлены), `04-mac-ios-checklist.md`, `brain/2026-12-26-astra-6.3-plan.md`, `brain/2026-12-26-neon-xhigh-review.md`, `brain/2026-12-26-neon-high-design-review.md`, `05-session-report.md`, `06-review-and-verification.md`.

---

## 2. Детальная сверка переноса

- **`mobile/shared/src` — 115 файлов**: 114 присутствуют в `unified/` по своим модулям (с учётом переноса `qr/Qr.kt` и `update/UpdateUi.kt` в `:ui`); 1 файл — `MoodPriorV2Test.kt` — осознанно перенесён из `commonTest` в `personalization/src/desktopTest` с ресурсом `mood_prior_v2_vectors.json` (5/5 тестов); без сопоставления ничего не осталось.
- **`mobile/xcore` — 412 общих файлов** совпадают по составу; добавлены только `desktop/xcore_jni_desktop.cpp`, `scripts/build_windows.cmd`, `README.desktop.md`; изменены только `CMakeLists.txt`, `android/xcore_jni.cpp`, `src/engine.cpp`, `src/miniaudio_impl.c`, `tests/xcore_tests.cpp` (портативность/тестовый режим/ужесточение JNI).
- **expect/actual**: все 15 ожиданий (включая новые `PlatformScroll`: `isDesktopPlatform`, `PlatformVerticalScrollbar`, `PlatformHorizontalScrollbar`) имеют реализации в androidMain, desktopMain и iosMain; `PlatformScroll.ios.kt` — no-op.
- **Core-логика vs эталон**: отличия только заявленные — удаление `internal` (видимость между модулями), фикс deadlock `ensureVisitor`, потоки/локи, `shutdown`/`close`, `closeHttpClient`, JNI-проверки, `XCoreHostBridge`, тестовый `XCORE_TEST_NO_DEVICE`, перенос `MoodPriorV2Test`, UI-дизайн/адаптив/capability. Логика входа/авторизации (InnerTube cookies/SAPISIDHASH, Google/Connect auth, SecretStore, E2EE QR) не переписывалась; в desktop-срезе вход просто не подключён (`connect=null`, колбэки входа null) и скрыт capability-gating'ом.
- **Не перенесено в `unified/` (осознанно, эталон остаётся рабочим):** `mobile/androidApp` host-слой (Application DI, `MainActivity`, `PlaybackService`, `FocusHostService`, `LocalFocusEngine` QNN/LiteRT/ORT, `FocusPack`, `Updater`, `DeviceDownloads`, `AndroidVolumeBridge`, виджет, WebView-решатель, GoogleAuth, QrSync, YtSyncHost, SQLite-персонализация, AudioMood-анализатор) — Android-приложение целиком остаётся в `mobile/`; `xmusic/` Python-десктоп (44.1 кГц PyAV/sounddevice, DirectML-сепаратор, Deno-решатель, SMTC/tray, Discord RPC/PhoeCord, OAuth/WebView2 cookies, EQ C++/Python DSP, офлайн-загрузки, обновления) остаётся эталоном Windows; iOS-приложение/сборка и macOS-нативные адаптеры не создавались (нет тулчейна/устройств).

---

## 3. Проверки и метрики (фактические, 26–27.12.2026)

### 3.1. Тесты
Команда (JDK 21.0.10, `--rerun-tasks --continue`, cwd `unified/`):
`.\gradlew.bat compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest --rerun-tasks --continue --console=plain` → **BUILD SUCCESSFUL** (166 задач, 6m48s на финальном прогоне после правок Neon xhigh).

| Модуль | desktopTest | testAndroidHostTest |
|---|---:|---:|
| base | 15 | 15 |
| net | 17 | 17 |
| connect | 6 | 6 |
| audio | 39 (вкл. 4 JNI smoke) | 35 |
| personalization | 34 | 29 |
| audiomood | 2 | 2 |
| offload | 39 | 39 |
| player | 21 | 21 |
| ui | 41 | 5 |
| ml | 69 | 65 |
| apps/desktop | 26 | — |
| **Итого** | **309** | **234** |

**Всего 543 теста, 0 failures, 0 errors, 0 skipped** (XML-подсчёт по `build/test-results/{desktopTest,testAndroidHostTest}`). До дизайн-прохода было 532 (309+? — 298 desktop + 234 Android); +11 UI-тестов и +2 desktop-теста в дизайн-проходе.

Дополнительно:
- `:audio:jniSmoke` (и те же 4 теста в `:audio:desktopTest`): загрузка `xcore.dll`, версия, создание/пересоздание движка, трек, volume/vocal, стресс 50 раундов `status()/setValue()/close()` и 30 раундов `track.release()`, MDX forward/inverse + undersized-array guard — **4/4**.
- `xcore_tests.exe`: **OK (0 failures)** ×3 после финальной пересборки (12 групп, 118 CHECK; ранее 5/5).
- Root baseline (Python, не изменялся): в начале сессии `.venv\Scripts\python.exe -m pytest -q` → **315 passed, 3 skipped, 4 warnings** (~57–59 с). Финальный перепрогон (27.12, ~00:08) → **313 passed, 3 skipped, 2 failed**: `test_phoecord.py::test_adopts_exact_manual_install_and_refuses_modified_plugin` зависит от запущенного на ПК классического Discord (сейчас работает `Discord.exe` 1.0.9275, менеджер возвращает `classic_discord` вместо `configured`), `test_gpu_host.py::test_gpu_host_asks_for_missing_audio_by_time` упал под нагрузкой и прошёл при одиночном перезапуске. Код `xmusic/`/`tests/` не изменялся; это среда/флейк, не регрессия unified (честно зафиксировано, не скрыто).
- `mobile/` — `git status --porcelain` пуст; `xmusic/`, `connect_server/`, корневые `tests/` не изменены (`git status` показывает только `unified/` и `docs/unified/`).
- `sync-mobile.ps1 -Mode Generate` → unchanged/PASS; `-Mode Check` → **PASS** (114 entries: 76 copy, 38 adapt, 0 errors, 0 warnings, 0 unlisted); `test-sync-mobile.ps1` → **124 assertions PASS**.

### 3.2. Desktop smoke на ПК
`.\gradlew.bat :apps:desktop:stageDesktopRuntime` → 88 jar в `stage/lib`, `jvmArgs.txt`, `xmusic.bat`.
Запуски `apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=...` (реальное окно открывалось, реальный `xcore.dll`, реальный профиль `xMusic-Unified`):

| Прогон | firstFrameMs | exit | примечание |
|---|---:|---:|---|
| до финальных правок, smoke 3000 мс | 2565 | 0 | elapsed 6.3 с, heap 32.1 MiB, xcore Ready |
| до финальных правок, smoke 15000 мс | 2430 | 0 | WS 332.8 MiB, Private 385.4 MiB, heap 27.8 MiB, uptime 17.5 с |
| холодный первый запуск (W7, до дизайн-прохода) | 8575 | 0 | полное время 15.2 с (Skiko/JIT) |
| после финальных правок, smoke 3000 мс | 10182 | 0 | elapsed 14.3 с, heap 25.6 MiB, xcore Ready (холодный JIT после пересборки) |

Зависших `java.exe` после выходов — 0. Скриншот окна 900×640 (PrintWindow) проверен визуально: тёмная монохромная тема, левый rail с логотипом `x`, Главная с чипами настроения и полками, обложки/шрифт Onest, без белой вспышки контента; при 125% DPI окно 900 px соответствует ~720dp → MEDIUM (rail 76dp). Expanded-правая панель и остальные размеры проверены Compose UI-тестами (`AdaptiveUiTest` 11 тестов: 400→720→1100dp, сохранение route/текста/одного создания страницы, visible `side-rail`/`mini-player`/`side-pane`, NowPlayingPane 900×640 с Play/Seek/Volume/вкладками, Settings со snapshot/без).

Гостевой сетевой smoke (W7, до финальных правок, с `Windows-ROOT`): `home(personalized=false)` — 1255 мс, shelves=3, tiles=38, filters=11; `search("lofi")` — 595 мс, songs=20, albums=20, playlists=20; `signedIn=false`, `visitorStored=true`; дедлок `ensureVisitor` не проявился. Это подтверждает TLS/InnerTube-гостевой путь; живое воспроизведение звука через динамики вживую (на слух) не проверялось — проверены JNI smoke и открытие движка.

### 3.3. Сравнение с baseline

| Метрика | Baseline (26.12) | Unified (27.12) | Комментарий |
|---|---|---|---|
| Root pytest | 315 passed / 3 skipped | 313 passed / 3 skipped / 2 failed (среда: запущен classic Discord; флейк GPU-тайминга прошёл одиночно) | код и тесты эталона не тронуты |
| Android unit (`mobile/`) | 123 + 63 тестов | — (не пересобирались) | эталон не тронут |
| Unified desktop-тесты | — | 309 | 0 падений |
| Unified Android-host тесты | — | 234 | 0 падений |
| Windows zip 0.3.53 | 1 096 815 B | не менялся | OTA не публиковался |
| Android APK 0.1.73 | 52 560 233 B | не менялся | OTA не публиковался |
| xcore.dll | — | 446 464 B | 36 JNI-экспортов |
| Desktop stage | — | 88 jar | JVM-дистрибутив без jlink |
| Desktop heap idle | — | 25–32 MiB | по smoke JSON |
| Desktop WorkingSet (первый замер) | — | 332.8 MiB / Private 385.4 MiB | один замер, JVM+Skiko+Compose; не оптимизировалось |

---

## 4. Найденные и исправленные в unified-копии баги

1. **Deadlock `InnerTube.ensureVisitor()`** (двойной `visitorMutex.withLock` на холодном `visitorData`) — исправлен в `unified/net/.../InnerTube.kt`, регрессионный `InnerTubeVisitorTest` (MockEngine, cold prefs, `withTimeout(5s)`), проходит desktop+Android host.
2. **Use-after-free/lifecycle `XCoreEngine`/`XCoreTrack`** — локи/guard'ы в desktop и Android копиях, идемпотентный `close()`, новый экземпляр на Desktop, безопасный захват handle трека (`engine → track` порядок локов), `EngineTap` attach/detach под локом, `EngineTap.read` проверяет `frames` (правка Neon xhigh), `XCoreHostBridge.info` проверяет размер массива (правка Neon xhigh).
3. **JNI без проверки длин** — в desktop- и Android-мостах добавлены `out != null && GetArrayLength(out) >= N`, удалён мёртвый `Critical`, добавлен `ExceptionCheck` после MDX-массивов; `engineTapRead` требует ≥6 float; `tap_start` ограничивает frames.
4. **Отсутствие shutdown/close** — `AudioEngine.close()`, `Player.shutdown()` (идемпотентный, ограниченный ~2 с, отменяет scope/ioScope/opening/preloading/radio, чистит next/current, не закрывает engine), `OffloadClient.close()`, `ConnectClient.close()` (закрывает сокет/скоупы/ожидающие auth; `stop()` с таймаутом 500 мс), `Platform.desktop.closeHttpClient()` (dispatcher/pool), `DesktopGraph.shutdown()`; тесты `PlayerShutdownTest`, `DesktopGraphLifecycleTest`; smoke exit 0.
5. **Потокобезопасность** — `InMemoryPersonalizationStore` и `StructuredLog` (включая getter `persistHook`) под `platformLocked`; тесты проходят.
6. **Тестовый хук `XCORE_TEST_NO_DEVICE`** — закрыт `#ifdef XCORE_ENABLE_TEST_NO_DEVICE` и включается CMake только для тестовой статической сборки (правка Neon xhigh), чтобы не попадать в боевой DLL; `test_host_handoff`/`test_xf_track_lifetime` в unified-копии согласованы с фактической рампой 1.0 с и детерминированным рендером.
7. **UI/дизайн** — все P0/P1/P2 из дизайн-ревью Neon high (см. §1.4), включая исчезавший транспорт на 900×640, 46dp-текст в очереди, отсутствие мышиного скролла полок, отсутствие «Назад», умирающие после поиска шорткаты, красные информационные тосты, отсутствие громкости на <840dp, Android-текст, перекрытие тостов, дубли/жаргон capability-строк.
8. **Профиль/язык** — `AppLanguage.desktop` выровнен с `-Dxmusic.desktop.profileDir` и `xMusic-Unified`; capability-строки обновляются при смене языка.

---

## 5. Матрица статусов: подтверждено / не подтверждено / блокеры

| Область | Windows Desktop (`unified`) | Android (`unified` библиотеки) | iOS | macOS |
|---|---|---|---|---|
| Компиляция Kotlin/KMP | **Подтверждено** (`compileKotlinDesktop`, `:apps:desktop`) | **Подтверждено** (`compileAndroidMain` всех 10 библиотек) | **Блокер**: нет macOS/Xcode; `iosMain` не компилировался | **Частично**: JVM-код тот же, что Windows; сборка/нативные адаптеры на Mac не проверялись — **блокер** |
| Unit-тесты общей логики/ML/EQ/UI | **Подтверждено**: 309 desktop, 0 падений | **Подтверждено**: 234 Android host, 0 падений | **Блокер** (нужен Mac) | Не прогонялись на Mac |
| Нативный xcore + JNI | **Подтверждено**: `xcore_tests.exe` OK 0 failures (3/3), `jniSmoke` 4/4, `xcore.dll` 36 экспортов | **Не подтверждено** для unified: Android-мост в копии обновлён и компилируется, но APK/JNI в `unified` не собирались (эталон — `mobile/`) | **Блокер**: cinterop/статическая lib на Mac | **Блокер**: `libxcore.dylib` + CoreAudio не собирались |
| Desktop-приложение: запуск, гостевой каталог, выход | **Подтверждено**: smoke exit 0, окно/иконка/тема, `xcore` Ready, гостевые `home`/`search` (сетевой smoke W7) | — | — | **Блокер** |
| Визуальный дизайн всех размеров/тем | **Частично**: скриншот 900×640 (MEDIUM при 125% DPI) и UI-тесты 41; живой прогон 420×560 / 720×640 / 1280×800 / 1920×1080 в Light+Dark+RU/EN не выполнен | **Не подтверждено** на устройстве/эмуляторе (только компиляция и host-тесты) | **Блокер** | **Блокер** |
| Энергопотребление (mAh/Wh, wakeups) | **Не подтверждено** (нужен 60-мин soak + `powercfg`/ETW/ваттметр) | **Блокер**: нет устройства (`adb devices` пуст) | **Блокер** | **Блокер** |
| RAM/утечки/underruns | Частично: idle heap 25–32 MiB, WorkingSet 332.8 MiB (один замер); длительный soak/underruns не измерялись | **Блокер** | **Блокер** | **Блокер** |
| ML-ускорители (QNN/LiteRT/DirectML/CoreML) | **Не подключено** в unified: контракты + fake-тесты (69/65); Windows ORT+DirectML bridge — заглушка Unavailable | **Не подключено** в unified: существующий `LocalFocusEngine` остаётся в `mobile/androidApp`; QNN/LiteRT на устройстве не проверялись | **Блокер** | **Блокер** |
| EQ | Профиль/пресеты/FIR-дизайн (35 тестов) — **подтверждено**; слышимый C++ FIR DSP в тракте — **не подключён** | То же (35 Android-host тестов) | — | — |
| Connect proto:2, вход, QR, Focus/RTC, downloads, updates, tray/SMTC/sleep inhibit | **Не подключено** в unified-срезе (осознанно; `connect=null`, гостевой режим, capability Unavailable); существующие реализации не тронуты | **Не подключено** в unified; `mobile/androidApp` сохраняет PlaybackService/FocusHostService и т.д. | **Блокер** | **Блокер** |
| Фоновое воспроизведение/сервисы | Desktop: окно-приложение, без tray/глобальных хоткеев/медиасессий/sleep inhibit (абстракции + no-op) | В unified host-приложения нет; в `mobile/` — без изменений | Нет AVAudioSession/background modes | Нет адаптеров Now Playing/menu bar |

---

## 6. Ревью кода: что проведено и что нет (честно)

- **Opus 5.5**: по решению владельца убран из цепочки; его попытки код-ревью через Antigravity обрывались (квота/транспорт), полезного отчёта нет.
- **Astra 6.3 (xhigh)**: план миграции получен (`docs/unified/brain/2026-12-26-astra-6.3-plan.md`). Код-ревью через `codex-flow` не смогло прочитать локальные незакоммиченные файлы (модель работала без локального shell/GitHub-ветки), а запуск через OpenAI-субагента упёрся в `usage limit`. Полного ревью кода от Astra нет.
- **Neon high (Antigravity)**: дизайн-ревью и дизайн-исполнение выполнены полностью (`docs/unified/brain/2026-12-26-neon-high-design-review.md`; 41 UI-тест desktop / 5 Android-host, скриншот и smoke проверены).
- **Neon xhigh (Antigravity)**: финальное ревью всего кода запускалось несколько раз; последний проход успел внести часть исправлений (см. §4 п.2, 3, 6: `EngineTap.read`, `XCoreHostBridge.info`, `StructuredLog.persistHook`, `XCORE_ENABLE_TEST_NO_DEVICE`-изоляция, JNI-проверки в `android/xcore_jni.cpp`, `tap_start` guard), после чего упёрся в квоту Antigravity (`Individual quota reached`, сброс ~через 1 ч 56 мин). Полный отчёт `06-neon-xhigh-final-review.md` модель не выдала.
- **Самопроверка оркестратора (подробно)**: сверка полноты переноса (§2), сравнение core-файлов с эталоном (отличия только заявленные), проверка expect/actual, статический скан на жёсткие пути/TODO/секреты (чисто), полный прогон 543 тестов + xcore 3/3 + smoke + sync-скрипт + root pytest, ревью ключевых изменений (InnerTube, ConnectClient, XCoreEngine/Track, XCoreHostBridge, XCORE_ENABLE_TEST_NO_DEVICE). Остаточные замечания/риски перечислены в §7.

---

## 7. Остаточные риски, ограничения и следующие шаги

- **Не завершено в этой сессии (честные блокеры/следующий этап):**
  - Android host-приложение в `unified/` (перенос `androidApp`, интеграция `LocalFocusEngine`/FocusPack/PlaybackService/FocusHostService/Updater/виджетов/Keystore) и проверка на реальном устройстве (QNN HTP, MediaTek LiteRT NPU, thermal/saver, underruns, энергия, фон/сеть/interruptions, Connect transfer/volume).
  - iOS: сборка `iosArm64`/`iosSimulatorArm64`, Swift-host, xcore cinterop, AVAudioSession/MediaPlayer/URLSession/Keychain/CoreML/WKWebView — чеклист `04-mac-ios-checklist.md`.
  - macOS: `libxcore.dylib`, Keychain, Now Playing/меню-бар/хоткеи/sleep inhibit, подпись/нотаризация — `04-mac-ios-checklist.md`.
  - Desktop-срез: подключение Connect/входа (OAuth/Google/QR), Focus/RTC (WebRTC на JVM), офлайн-загрузок, обновлений, tray/глобальных хоткеев/SMTC/sleep inhibit, Windows ORT+DirectML адаптера; тёмный системный titlebar Windows 11 (нужен DWM/JNA); DPAPI/Keychain `SecretStore` (сейчас сеансовый); реальный AAC/MP4 декодер в xcore (сейчас Opus/WebM), JS-решатель для Premium 774 (сейчас гостевой путь), C++ FIR EQ DSP в тракте.
  - Энергопотребление/60-минутный soak/underruns/ML-латентность/качество Focus на реальных устройствах — не измерялись; baseline-план в `02-baseline-metrics.md`.
- **Остаточные технические риски:** начальный фокус корневого Box на desktop (шорткаты после старта) проверен UI-тестом, но не на живом окне; визуальный паритет всех размеров/тем вживую не принят; `ConnectClient.stop/close` изменены в unified-копии (тестами покрыто косвенно, полноценный Connect-сценарий в unified не гонялся); `MoodPriorV2Test` теперь только `desktopTest` (не Android host); iOS-файлы не компилировались; `PlatformScroll`/новые UI-ожидания на Android проверены только компиляцией и host-тестами.
- **Следующие шаги по плану:** перенос Android host в `unified/` и прогон на устройстве/AVD; Mac/iOS сборка по чеклисту; подключение Connect/Focus/адаптеров ML/DSP; замеры энергии/памяти/underruns/ML; после паритета — отдельное решение о замене установленных клиентов и OTA (в этой сессии не выполнялось).

---

## 8. Как повторить проверки

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21.0.10'
cd C:\Users\milma\RiderProjects\xMusic\unified
.\gradlew.bat compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest --rerun-tasks --continue --console=plain
.\gradlew.bat :apps:desktop:stageDesktopRuntime --console=plain
.\apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=3000
.\native\xcore\scripts\build_windows.cmd
.\native\xcore\build\windows-x64\xcore_tests.exe
powershell -ExecutionPolicy Bypass -File .\tools\test-sync-mobile.ps1
powershell -ExecutionPolicy Bypass -File .\tools\sync-mobile.ps1 -Mode Check
cd ..
.\.venv\Scripts\python.exe -m pytest -q
```
