# 04 — Чеклист проверок на Mac / iOS / Android (то, что нельзя проверить на Windows)

Дата: 26.12.2026. Документ дополняет `01-architecture-unified.md`, `02-baseline-metrics.md` и `03-adr.md`.
На этом ПК (Windows 11, JDK 21, MSVC, без macOS/Xcode и без физического Android-устройства) **нельзя** проверить перечисленное ниже. Пункты отмечать только после фактического выполнения; результаты и цифры — в `docs/unified/05-session-report.md` (без выдуманных значений).

**Что заблокировано сегодня:**

- macOS: нет Mac, нет `libxcore.dylib`, не проверены Skiko Metal, Keychain, tray/Now Playing, подпись/нотаризация.
- iOS: нет Xcode/Apple SDK; `iosMain` в `old/xmusic-mobile/shared` и модулях основного репозитория — заглушки (`createAudioEngine()` бросает `UnsupportedOperationException`, `RtcLink.ios` — `UnsupportedRtcLink`/`UnsupportedRtcAnswerer`, `trackVideoAvailable=false`, пустой `SubtitleTranslator`); компиляция `iosArm64`/`iosSimulatorArm64` не выполнялась.
- Android: `apps/android` (Android host unified) ещё не создан; `adb devices` пуст; QNN HTP/Hexagon, MediaTek LiteRT NPU, thermal/saver, энергопотребление, underruns за час, 60-мин soak и задержки Focus не измерены.
- Общее: энергия/RAM/underruns/ML-латентность не измерялись ни на одной платформе (см. `02-baseline-metrics.md` §4).

---

## 1. macOS desktop (JVM Compose Desktop)

Окружение: Mac (Apple Silicon предпочтительно, проверить и Intel, если поддерживается), Xcode Command Line Tools, JDK 21 (например, Temurin/Oracle), CMake/Ninja, Android SDK не обязателен для `:apps:desktop`, но нужен для Android-модулей.

### 1.1. Сборка и запуск `:apps:desktop`

- [ ] `chmod +x gradlew` (из корня репозитория) (если нужно), проверить `./gradlew --version` и `./gradlew projects` (11 проектов).
- [ ] Сборка компиляцией: `JAVA_HOME=$(/usr/libexec/java_home -v 21) ./gradlew compileKotlinDesktop :apps:desktop:classes --stacktrace` (имена задач сверить с `./gradlew :apps:desktop:tasks --all`).
- [ ] Запуск окна: `JAVA_HOME=$(/usr/libexec/java_home -v 21) ./gradlew :apps:desktop:run -PxcoreDir=native/xcore/build/xcore-macos` после сборки dylib (п. 1.2); при отсутствии/ошибке dylib — проверить экран диагностики/`UnavailableAudioEngine`, а не падение.
- [ ] Проверить, что приложение не открывает профиль Python (`~/Library/Application Support/xMusic`) и не пишет в него; `FilePrefs` создаёт только `~/Library/Application Support/xMusic-Unified/prefs.json` (атомарная запись, битый JSON восстанавливается).
- [ ] Проверить runtime-ветку `DesktopOs.MACOS` (пути, `⌘`-шорткаты); `DesktopOs.WINDOWS` не активна.
- [ ] Чистый выход: закрыть окно → процесс `java` завершается (нет висящих потоков OkHttp/корутин); повторить с `--smoke-exit-ms=<N>`; проверить `pgrep -fl java` через 2 с.
- [ ] Холодный старт и idle RSS измерять на `installDist` (`apps/desktop/build/install/desktop/bin/desktop`), **не** через `gradlew run` (Gradle daemon искажает время старта). Зафиксировать 3 прогона: time-to-first-frame, RSS/WorkingSet, JVM heap, exit code 0.

### 1.2. Нативный `xcore` на macOS: `libxcore.dylib` вместо `xcore.dll`

- [ ] Собрать CMake с desktop JNI (CMake уже выбирает `include/darwin` JNI-заголовки):
  ```bash
  cmake -S native/xcore -B native/xcore/build/xcore-macos -G Ninja \
    -DCMAKE_BUILD_TYPE=Release -DXCORE_DESKTOP_JNI=ON -DXCORE_ANDROID_JNI=OFF \
    -DXCORE_BUILD_TESTS=ON -DJAVA_HOME="$(/usr/libexec/java_home -v 21)"
  cmake --build native/xcore/build/xcore-macos --target xcore xcore_tests --parallel
  ```
- [ ] **Проверить линковку Apple-framework'ов:** в текущем `CMakeLists.txt` нет явной линковки CoreAudio/AudioToolbox/CoreFoundation (для Windows `miniaudio_impl.c` включает WASAPI/DSound/WinMM; для Apple путь CoreAudio в `miniaudio_impl.c` уже есть, но miniaudio на Apple обычно требует `-framework CoreAudio -framework AudioToolbox -framework CoreFoundation`, если не dlopen). Если линковка падает — добавить Apple-фреймворки в CMake-ветку (`if(APPLE)`) и повторить; зафиксировать правку.
- [ ] Проверить символы: `nm -gU native/xcore/build/xcore-macos/libxcore.dylib | grep XCoreNative | wc -l` → ожидается **36** имён `Java_win_milmanart_xmusic_audio_XCoreNative_*`; `otool -L native/xcore/build/xcore-macos/libxcore.dylib` — системные фреймворки и libc++/libSystem, без неожиданных зависимостей.
- [ ] Запустить `./native/xcore/build/xcore-macos/xcore_tests` — ожидается `OK (0 failures)`: тестовое ядро собирается с `XCORE_ENABLE_TEST_NO_DEVICE`, `test_host_handoff` уже учитывает 1.0-с ramp, `test_tap_capture` и остальные группы должны пройти; дополнительно прогнать 3 раза на CoreAudio-устройстве Mac (флак `test_xf_track_lifetime`).
- [ ] `XCoreLoader` на macOS: проверить приоритеты загрузки — `-Dxmusic.xcore.path=<...>/libxcore.dylib`, `-Dxmusic.xcore.dir=<dir>`, env `XMUSIC_XCORE_DIR`, каталог приложения, fallback `System.loadLibrary("xcore")`; убедиться, что ищется именно `libxcore.dylib` и что ошибка без dylib контролируемая (не `UnsatisfiedLinkError` в UI-потоке).
- [ ] `./gradlew :audio:jniSmoke -PxcoreDir=native/xcore/build/xcore-macos` (из корня репозитория) с `-Xcheck:jni`: загрузка `libxcore.dylib`, `version()`, lifecycle, стресс `status()`/`close()`, `mdxForward`/`mdxInverse`; сейчас `XCoreJniSmokeTest` жёстко ищет `xcore.dll` — на macOS поправить выбор имени библиотеки на `libxcore.dylib`/`libxcore.jnilib`.
- [ ] Живой звук: CoreAudio-вывод (miniaudio), 48 кГц Opus/WebM; проверить паузу/seek/gapless/переключение устройства вывода (наушники ↔ динамики), поведение при отсутствии устройства (не падать).

### 1.3. Skiko Metal и рендеринг

- [ ] Убедиться, что Compose Desktop рендерит через Skiko Metal (не software): проверить лог Skiko / принудительно `SKIKO_RENDER_API=METAL` или `-Dskiko.renderApi=METAL`, отсутствие сообщений о software fallback; при возможности — Metal System Trace в Instruments.
- [ ] Проверить окно: один `Window`, сохранение размера (`ui.window.w/h` в `prefs.json`), проверка попадания окна на доступный монитор (подключение/отключение внешнего дисплея), высокий DPI (Retina), масштаб шрифта, resize 599/600 и 839/840 dp туда и обратно во время воспроизведения (состояние маршрута/поиска/очереди сохраняется), короткое окно (обложка сворачивается, seek/кнопки остаются).
- [ ] Проверить `glassLive` (Haze) на слабом GPU/Mac с программным рендером: на десктопном rail/панели — плоский `.glass()` без live blur; убедиться в отсутствии фризов при resize/потере фокуса.
- [ ] Шорткаты macOS: `Space`, `⌘+←/→`, `⌘+F`, `Esc`; **не** перехватываются в текстовых полях/IME; нет двойного события от media keys/Now Playing.

### 1.4. Keychain и секреты

- [ ] Сейчас в срезе — сеансовый `InMemorySecretStore` (постоянный вход выключен). После реализации DPAPI/Keychain-этапа: `KeychainSecretStore` через `kSecClassGenericPassword` (`kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`), сервис/аккаунт с префиксом `win.milmanart.xmusic.unified`.
- [ ] Проверить: `security find-generic-password -s <service>` после записи; перезапуск приложения сохраняет секрет; cookie YouTube и токен Connect — разные записи; секреты не попадают в `prefs.json`, логи, `StructuredLog`, crash-логи, git; отзыв/очистка (`clear()`) удаляет запись.
- [ ] Проверить поведение при заблокированной связке ключей (Keychain locked) — ошибка обрабатывается, приложение не падает и не показывает секрет в UI.

### 1.5. Меню-бар/tray, медиаслужбы, глобальные хоткеи, сон

- [ ] В текущем коде tray, автозапуск, глобальные хоткеи, медиаслужбы и sleep inhibit **отсутствуют**; в срезе — no-op и `Unavailable` в `CapabilityRegistry`. Проверить, что UI не показывает фиктивные переключатели и закрытие окна завершает процесс, пока tray не реализован.
- [ ] После реализации `DesktopIntegration` (macOS-адаптеры):
  - [ ] Меню-бар статус-итем (tray): показать/скрыть окно, play/pause/next/prev, выход; закрытие окна при активном tray сворачивает в меню-бар, а не убивает процесс.
  - [ ] `MPNowPlayingInfoCenter` + `MPRemoteCommandCenter`: метаданные (название/исполнитель/обложка/позиция/длительность), команды play/pause/next/prev/seek; проверить в Пункте управления (Control Center), на экране блокировки, с наушниками/AirPods (медиаклавиши), без двойного срабатывания с локальными шорткатами.
  - [ ] Глобальные хоткеи (например, `⌘⌥`-сочетания) — без перехвата ввода в других приложениях и без Accessibility-хука, если возможно; проверить регистрацию/освобождение.
  - [ ] Sleep inhibit: `IOPMAssertionCreateWithName` или `caffeinate`-эквивалент только при активном локальном звуке; `pmset -g assertions` показывает PreventUserIdleSystemSleep во время игры и **не** показывает на паузе/ошибке/выходе; после wake — перепроверка аудиоустройства, `player.onNetworkChanged()`, `connect.onForeground()` (если подключён).
  - [ ] Опционально: автозапуск (Login Items / `SMAppService`) — только если решено владельцем; по умолчанию выключен.

### 1.6. TLS/сертификаты

- [ ] На Windows TLS идёт через `javax.net.ssl.trustStoreType=Windows-ROOT` (и Norton/корпоративный перехват). На macOS проверить, что HTTPS к InnerTube/`googlevideo`/обложкам работает через системное доверие (Keychain) или `cacerts` JDK 21; при необходимости — `-Djavax.net.ssl.trustStoreType=KeyChain` (Apple provider) или документированная настройка, **не** отключать проверку сертификатов.
- [ ] Проверить ошибки TLS/прокси: понятное сообщение в UI, повтор, отсутствие утечки URL с токенами в логи.

### 1.7. Производительность и метрики (Mac)

- [ ] Instruments: Time Profiler, Allocations, Leaks, Energy Log, Metal System Trace, File Activity; `powermetrics`/Activity Monitor для энергии/памяти; `ps -o rss`/`/usr/bin/time -l` для RSS.
- [ ] Зафиксировать: time-to-first-frame (мс), idle RSS (MiB), JVM heap, время до первого звука, задержку seek, `underruns`/`soft_pauses` за 60-мин прогон (счётчики xcore), энергию за час сценария (Wh или средняя мощность; для ноутбука — `pmset -g log`/`powermetrics`), отсутствие монотонного роста RSS после 10 перемоток/next.
- [ ] macOS baseline до unified отсутствовал — зафиксировать **первый** baseline unified и сравнивать последующие сборки на том же Mac; пороги энергии/памяти/underruns из `02-baseline-metrics.md` §6 применять как ориентир.

### 1.8. Подпись, нотаризация, обновления

- [ ] Подпись: `codesign --deep --force --options runtime --sign "Developer ID Application: …" <app>`; проверка `codesign --verify --deep --strict --verbose=2`.
- [ ] Нотаризация: `xcrun notarytool submit <zip/dmg> --keychain-profile <profile> --wait`, `xcrun stapler staple <app>`; `spctl -a -vvv <app>` — accepted; Gatekeeper на «чистом» Mac.
- [ ] Обновления: отдельный macOS-фид (`latest.json` + `latest.json.sig`, Ed25519 над точными байтами, размер/SHA-256, без path traversal), атомарная распаковка/замена, проверка подписи до разбора; ключи подписи — только на машине владельца, не в git. Если обновления вне этапа — явно `Unavailable` в capability и в отчёте.

---

## 2. iOS (Kotlin/Native) — только на Mac с Xcode

### 2.1. Xcode/Swift host app и компиляция KMP

- [ ] Создать Xcode-проект/workspace host-приложения (SwiftUI/UIKit), подключить KMP-фреймворк/статическую библиотеку из корня репозитория; точка входа, жизненный цикл, `Info.plist` (`UIBackgroundModes: audio`, privacy-строки).
- [ ] Включить `iosArm64` и `iosSimulatorArm64` согласованно во всех 10 KMP-модулях (флаг/условие по хосту); проверить, что на Windows эти цели не ломают сборку.
- [ ] Команды (имена задач сверить с `./gradlew tasks` после настройки; ожидаемые — `compileKotlinIosArm64`, `compileKotlinIosSimulatorArm64`, `linkDebugFrameworkIosArm64`/`linkDebugFrameworkIosSimulatorArm64`):
  ```bash
  ./gradlew compileKotlinIosArm64 compileKotlinIosSimulatorArm64 --stacktrace
  ./gradlew iosSimulatorArm64Test --stacktrace   # если настроен test task
  ```
- [ ] Ожидаемые проблемы, которые нужно разобрать и исправить в основном репозитории (не в `old/xmusic-mobile/`):
  - [ ] `commonTest` с `java.*`/`java.io.File`/абсолютными путями (эталон — `MoodPriorV2Test.kt`; в основном проекте уже перенесён в `desktopTest` с ресурсом — проверить остальные `commonTest`).
  - [ ] `runBlocking`/`Dispatchers.Main`/JVM-only API в common-коде; `expect/actual` без iOS-реализации; `OkHttp` в common-зависимостях (на iOS — Darwin).
  - [ ] `XCoreNative` (JNI) не компилируется в `iosMain` — там должен быть cinterop/заглушка; `createAudioEngine()` пока бросает `UnsupportedOperationException` — заменить на реальную реализацию после п. 2.2.
  - [ ] `RtcLink.ios.kt` (`UnsupportedRtcLink`), `TrackVideo.ios.kt` (no-op), `SubtitleTranslator.ios.kt` (пустой), `BackHandler.ios.kt`/`PlatformSystemBars` (no-op), `ConnectHttp.ios.kt` (Darwin без подключения) — явные заглушки; UI должен показывать причину/недоступность, не падать.
  - [ ] Compose Resources (`win.milmanart.xmusic.res`) и шрифты Onest в iOS-фреймворке; проверить сборку ресурсов.

### 2.2. `xcore` cinterop для iOS

- [ ] Собрать статическую библиотеку `libxcore.a` + `libopus.a` под `ios-arm64` и `ios-simulator-arm64` (CMake без JNI: `-DXCORE_DESKTOP_JNI=OFF -DXCORE_ANDROID_JNI=OFF -DXCORE_BUILD_TESTS=OFF`, toolchain-файл iOS / `xcodebuild`/CMake `CMAKE_SYSTEM_NAME=iOS`, `CMAKE_OSX_SYSROOT=iphoneos|iphonesimulator`, `CMAKE_OSX_ARCHITECTURES=arm64`, deployment target; проверить Apple-фреймворки CoreAudio/AudioToolbox/CoreFoundation/Foundation).
- [ ] cinterop-дефайл для `include/xcore.h` (C ABI уже спроектирован под JNI и iOS cinterop): `xc_engine_*`, `xc_track_*`, `xc_host_track_*`, `xc_mdx_*`, `xc_version`; `linkerOpts` с `-framework CoreAudio -framework AudioToolbox -framework CoreFoundation` и путями к `libxcore.a`/`libopus.a`; статическая линковка в фреймворк.
- [ ] Kotlin-обёртка `AudioEngine.ios.kt`: `AVAudioSession` (category `.playback`, mode `.default`, `setActive(true)`), вывод через miniaudio CoreAudio; обработка interruption (звонок/Siri), изменения маршрута (наушники/AirPods/Bluetooth), `AVAudioSessionRouteChangeNotification`; 48 кГц Opus/WebM, seek, gapless, пауза, `underruns`/`soft_pauses`.
- [ ] Проверить `output_latency_ms` на iOS (сейчас `-1` на не-Android — задокументировать или реализовать через AVAudioSession `outputLatency`/`ioBufferDuration`).
- [ ] Проверить `xc_mdx_forward`/`xc_mdx_inverse` (STFT/iSTFT 48↔44.1) на устройстве/симуляторе (симулятор — только функционально, не для метрик).

### 2.3. Фон, медиаслужбы, загрузки, Keychain

- [ ] `AVAudioSession` + `UIBackgroundModes: audio`: воспроизведение при заблокированном экране и в фоне; пауза при interruption; корректное завершение аудиосессии; проверка шторки/Control Center/экран блокировки.
- [ ] `MediaPlayer`/`MPNowPlayingInfoCenter`/`MPRemoteCommandCenter`: метаданные, обложка, позиция/длительность, команды play/pause/next/prev/seek; AirPods/Bluetooth-кнопки; отсутствие двойных событий.
- [ ] `URLSession` (Ktor Darwin) для стриминга: только RAM, без записи потока/PCM на диск; поведение при смене сети (Wi-Fi ↔ LTE), звонке, фоне; `URLSession` background transfers — только для отдельного контура офлайн-загрузок (если/когда реализован), с проверкой лимитов ОС и файловой защиты.
- [ ] **Честные пределы фона:** в приостановленном (suspended) приложении нет постоянного Focus Host, постоянного WebSocket Connect и фоновых вычислений; Focus Host на iOS не заявлять; Connect-соединение рвётся/замирает при suspend — переподключение при возврате в foreground; фоновое аудио удерживает приложение активным только пока играет звук. Проверить, что UI/статус это отражают (нет «хоста»/«NPU» без доказательств).
- [ ] Keychain: `SecItemAdd/CopyMatching/Update/Delete`, `kSecClassGenericPassword`, `kSecAttrAccessibleAfterFirstUnlockThisDeviceOnly`; cookie YouTube и токен Connect — разные записи; проверить переустановку/бэкап (секреты не утекают), отсутствие секретов в логах/`prefs`.
- [ ] Интеграции ОС: `UNUserNotificationCenter` (медиа-уведомление), виджеты (WidgetKit) — вне среза, честно `Unavailable`; shared App Group (если понадобится) — проверить entitlements.

### 2.4. WebRTC/offload и JS-решатель

- [ ] WebRTC/offload: в текущем коде — `UnsupportedRtcLink`/`UnsupportedRtcAnswerer`; `CapabilityRegistry` для `FOCUS_HOST`/`FOCUS_LOCAL` на iOS = `Unavailable` (без обмана). Если добавляется WebRTC.xcframework: LAN-only ICE-фильтр (`IceFilter`), DataChannel `xa`/`xc`, 2.5-с grace/15-с gap grace/1.3-с fade tail, отмена по epoch, поведение при suspend (соединение не живёт вечно в фоне), отказ от host-роли на iOS или явная политика.
- [ ] JS-решатель: `WKWebView` (headless, сеть заблокирована, локальные `yt_solver` ассеты) или `JSCore` — единый контракт `JsChallengeSolver` + health-политика (3 ошибки → 30 мин). Проверить гостевой путь B (`VISIONOS` → `ANDROID_VR` + `visitorData`) без решателя; путь A (Premium 774, cookies + решатель) — только с реальным входом и на устройстве; учесть `ITP`/лимиты cookies в WKWebView; убедиться, что кэш плеера не пишет чувствительное на диск вне допустимого.

### 2.5. CoreML / Neural Engine / Metal

- [ ] Описать/реализовать мост `AppleCoreMlBridge` (source-level декларация уже есть): конвертация модели MDX-Net Inst HQ 4 в Core ML (если лицензия/формат позволяют), варианты compute units CPU/GPU/Neural Engine; STFT/iSTFT остаются в `xcore` (`MdxNative`).
- [ ] Проверить **фактическое размещение:** строгий запуск без CPU-fallback + отчёт профилировщика (Xcode Core ML performance report / `MLComputePlan` на iOS 17+ / Instruments); без доказательств — `PlacementStatus.Unknown`/`Mixed`, не показывать «Neural Engine». Проверить `MLModelConfiguration.computeUnits = .cpuAndNeuralEngine` и отсутствие тихого GPU/CPU-перехода.
- [ ] Fidelity: эталонный тензор/PCM, max abs/RMS/корреляция против ONNX-эталона; допуски на модель/precision; NaN/Inf; отмена после seek (epoch); время холодной компиляции, warmup, p50/p95 на окно, RTF ≥ 1.15× (≤ ~5048 мс медианы на шаг 278640 кадров @ 48 кГц ≈ 5805 мс звука, если окно то же), память, thermal throttling на устройстве.
- [ ] Обновить `CapabilityRegistry`: `FOCUS_NPU`/`FOCUS_GPU`/`FOCUS_LOCAL` только по результатам проверки; иначе `Unavailable`/`Unknown` с причиной.

### 2.6. UI, стор, приватность, лицензии

- [ ] Адаптивность: iPhone (compact <600 dp) — нижний rail, `CompactPlayerBar`, `PlayerOverlay`, `QueueSheet`, свайп-назад (реализовать `PlatformBackHandler`/жест), safe area/Dynamic Island; iPad (medium/expanded) — `NavigationRail`, правая панель очереди/трека; вращение/размер окна Stage Manager, сохранение состояния, ru/en, обе темы, крупный шрифт.
- [ ] Проверить `XTheme`/Onest/монохром/glass/иконки/анимации на iOS; Haze blur на слабом устройстве.
- [ ] Подпись/стор: Apple Developer team, provisioning profiles, `PrivacyInfo.xcprivacy` (причины API, сбор данных), App Privacy labels (Connect-аналитика — только при включённой истории/Connect; локальная персонализация), экспортное соответствие шифрования (AES/E2EE), `ITSAppUsesNonExemptEncryption` при необходимости; TestFlight; проверка лицензий (Onest OFL, Opus BSD, miniaudio, `yt_dlp_ejs` Unlicense, веса MDX — отдельно) и рисков правил App Store для YouTube-клиента; никаких секретов/ключей в git.

---

## 3. Android — следующий этап (unified Android host)

В этом срезе `androidApp` не переносится; проверяется только компиляция библиотек (`compileAndroidMain`) и host-JVM тесты. Для следующего этапа:

### 3.1. Сборка unified Android-приложения

- [ ] Создать Android host-модуль в основном репозитории (например, `:apps:android`; имя и задачи зафиксировать после создания), подключить `:ui`, `:player`, `:base`, `:net`, `:connect`, `:audio`, `:offload`, `:personalization`, `:audiomood`, `:ml` и перенести из `old/xmusic-mobile/androidApp` интеграцию: `MainActivity`, `XMusicApp`, `PlaybackService`, `FocusHostService`, `PlayerWidget`, `AndroidVolumeBridge`, `DeviceDownloads`, `LocalFocusEngine`, `LiteRtFocus`, `FocusDevice`, `FocusPack`, `FocusDiagnostics`, `OnnxStaticPatcher`, `KeystoreSecretStore`, `WebViewJsSolver`, `QrSync`, `YouTubeLoginActivity`, `Updater`/`UpdateManifest`/`Ed25519`/`ApkCheck`, `AndroidAudioMoodAnalyzer`, `SqlitePersonalizationStore`, `FileModelRegistry`, `AnalyticsBackupCrypto`.
- [ ] Нативный `xcore`: собрать `libxcore.so` из `native/xcore` с `-DXCORE_ANDROID_JNI=ON` (NDK 27.0.12077973, CMake 3.22.1, `-DANDROID_STL=c++_static`, `max-page-size=16384`, release `arm64-v8a`, x86_64 — debug/qa для эмулятора); проверить, что `XCoreNative`/JNI-имена и 36 методов совпадают.
- [ ] Сборка debug: `.\gradlew.bat :apps:android:assembleDebug` (имя задачи — по факту); release: `assembleRelease` с ключом владельца **вне репозитория**; `JAVA_HOME=C:\Program Files\Java\jdk-21.0.10`, truststore `Windows-ROOT`.
- [ ] Проверить APK: `aapt2 dump badging` (package `win.milmanart.xmusic`, `minSdk 26`, `targetSdk 36`, `compileSdk 37.2`, `versionCode`, non-debuggable для release), `apksigner verify --print-certs` (pin release-сертификата), отсутствие QNN-скелетов/prepare/GPU в APK (FocusPack вне APK), `usesCleartextTraffic=false`, `allowBackup=false`, `dataExtractionRules`.
- [ ] Обновления: `Updater` проверяет `latest.json` + Ed25519, `versionCode`/`minSdk`, размер/SHA-256, package/сертификат; установка через `PackageInstaller`, resume очереди/позиции; debug-сборки не обновляются. Проверить на тестовом фиде (не на боевом без нужды).

### 3.2. Проверки на физическом устройстве (обязательно)

- [ ] `adb devices` непустой; установить release/qa APK; проверить холодный старт, вход в каталог, гостевой поток, вход YouTube (WebView), Connect (тестовый/боевой по согласованию).
- [ ] **Snapdragon (QNN HTP):** `benchmarkCandidates`/`focus.pinned` (QNN HTP U16/U8 → FP16 → hybrid → …), `prewarmCachedFocus`, QNN context cache в `filesDir/models/...` (не в `cache/`), инвалидация по fingerprint, `trimAfterNpuReady`, строгий запрет тихого CPU-фолбэка для QNN-тиров; зафиксировать backend, RTF, время компиляции контекста, долю fallback, thermal/saver-реакции.
- [ ] **MediaTek (LiteRT NPU):** Dimensity из списка, API 31+, компиляция на устройстве, таймауты open 180 с/first-run 90 с/run 30 с, кэш GPU-ядер `filesDir/litert-cache`, один выделенный поток; проверить отсутствие зависаний драйвера и деградацию GPU/CPU.
- [ ] **Аудио/underruns:** 60-мин воспроизведение (S1–S4 из `02-baseline-metrics.md` §5.1), счётчики `xc_engine_status` (`underruns`, `soft_pauses`, `output_latency_ms`), `StreamLoader.firstAudioMs`, `dumpsys audio`/`media_session`; 10 перемоток, 10 next/prev, 3 паузы; переключение устройств (Bluetooth/наушники/динамик), `ACTION_AUDIO_BECOMING_NOISY`.
- [ ] **Фон/сеть:** экран выключен; Wi-Fi ↔ LTE; входящий звонок/фокус-луз; `PlaybackService` foreground, media notification, `MediaSessionCompat`, виджет; `FocusHostService` wake/WiFi locks только при активных job; автозапуска нет.
- [ ] **Focus exit smoothness:** выключение Focus на ходу — 1.3-с fade tail, 1.0-с рампа вокала без щелчка; переключение хост → NPU → оригинал (2.5-с grace, 15-с gap grace, буфер ≥3 с); отсутствие «дребезга» и тишины.
- [ ] **Connect:** `proto: 2` рукопожатие, `state.put`/`take.ack`, `transfer` (yield 150 мс/freeze/take), `set_volume` с `expected_device_id` (гонка с transfer → `wrong_active_device`), команды пульта, история, `prefs.*`, E2EE QR-перенос YouTube-сессии (AES-256-GCM+AAD), подписанный конфиг; WebRTC offload в одной LAN (LAN-only кандидаты, отмена по epoch <100 мс), Focus Host на Android (QNN HTP), `host.release`.
- [ ] **Энергия и память:** S0–S4, `dumpsys batterystats`, Perfetto, `dumpsys meminfo` (PSS/Java/Native/Graphics в начале/после прогрева/в конце), `dumpsys procstats --hours 1`, отсутствие монотонного роста после перемоток, 0 утечек.
- [ ] **Стабильность:** 60-мин soak без вылетов/ANR; `adb logcat -b crash`, `dumpsys activity exits`, `CrashLog`/`StructuredLog` (секреты не логируются); проверить resume после обновления APK.

### 3.3. AVD smoke (`xmusic_api36`)

- [ ] Эмулятор Pixel 7 API 36 x86_64 (уже упомянут в `old/xmusic-mobile/README`): запустить `emulator -avd xmusic_api36`, установить debug/qa APK с x86_64 `libxcore.so` (`adb install -r ...`), открыть приложение, пройти каталог/поиск/плеер (без Focus/QNN — на эмуляторе их нет), проверить отсутствие крашей в `adb logcat`.
- [ ] AVD **не** заменяет физическое устройство: QNN HTP/Hexagon, MediaTek NPU, thermal/saver, реальные underruns/энергия/латентности на эмуляторе не проверяются и не заявляются.

---

## 4. Протокол измерений (энергия / RAM / underruns / ML-латентность)

Полная методика и команды — `02-baseline-metrics.md` §5–§6. Кратко:

| Метрика | Android (реальное устройство) | Windows / macOS | Порог приёмки |
|---|---|---|---|
| Энергия | `dumpsys batterystats --reset` → сценарий S0–S4 → `dumpsys batterystats --charged win.milmanart.xmusic`, `adb bugreport`, Perfetto (Power/CPU/audio); mAh/Wh, %/ч, wakeups/wakelocks | Windows: `powercfg /energy /duration 300`, `powercfg /batteryreport` (ноутбук), ETW Kernel-Power, ваттметр; macOS: `powermetrics`, Instruments Energy Log, `pmset -g log` | Рост ≤ **5 %** (цель), ≤ **10 %** (жёсткий порог) к baseline на том же устройстве/сценарии; простой — без роста. macOS — первый baseline unified. |
| RAM/утечки | `dumpsys meminfo win.milmanart.xmusic` (PSS/Java/Native/Graphics) в начале/5 мин/конец; `procstats --hours 1`; heap dump/Perfetto heap; контроль `PcmStore`/`ByteStore` eviction после перемоток | Windows: `Get-Process` (`WorkingSet64`, `PrivateMemorySize64`, `CPU`), `Get-Counter`, GPU-Z/`nvidia-smi dmon`; проверка освобождения RAM/VRAM после выгрузки Focus (300 с); macOS: `ps`/`vmmap`/Instruments Allocations & Leaks | Нет монотонного тренда; ориентир ≤ 5 % в steady-state; пик Focus не выше baseline + согласованный запас; 0 подтверждённых утечек. |
| Аудио/underruns | `xc_engine_status` (`underruns`, `soft_pauses`, `output_latency_ms`), `StreamLoader.firstAudioMs`, `dumpsys audio`, `logcat -v monotonic`; 60-мин S1–S4 | Windows: `xmusic.log` (`underflows`, `buffer_stall`, `output_latency()`); unified — счётчики xcore + время до первого звука; macOS — счётчики xcore/CoreAudio, Instruments Time Profiler | **0 новых underruns**, `soft_pauses` не выше baseline (цель 0 на Wi-Fi), 0 вылетов/ANR за 60 мин soak. |
| ML/Focus/латентность | `FocusDiagnostics.report` (backend, pin, stft/inference/istft/total мс, RTF), время холодной компиляции QNN и `prewarmCachedFocus`, число откатов на CPU/оригинал и переключений источник→NPU; S2 (локально), S3 (ПК-хост), S4 (Connect) | Windows DirectML: время окна `ms/window`, статус `RenderScheduler`, GPU/VRAM; macOS: Instruments + замеры CoreML (когда появится) | RTF/время окна и time-to-first-audio/задержка переключения Focus не хуже baseline (≤ 5 %/шум); fallback не растёт; сохранены 2.5-с grace, 15-с gap grace, 1.3-с fade tail, 1.0-с рампа, пороги 1.5/0.5/3 с. |

Общие правила: сравнивать baseline (`0.3.53`/`0.1.73`) и unified на одном устройстве, сети, громкости/яркости, плейлисте и сценарии; минимум 2 прогона (медиана/худший); для iOS — только реальные iPhone/iPad (Xcode Instruments Energy Log/Allocations/Leaks/Time Profiler/Signposts, MetricKit; симулятор для аудио/энергии/NPU не годится); для macOS — Instruments (`powermetrics`/Activity Monitor); на Windows холодный старт/RSS — на `installDist`, не через Gradle daemon.

**Что заблокировано сегодня:** все строки таблицы для Android-устройства (нет `adb devices`), iOS (нет Mac/устройства), macOS (нет Mac), Windows-энергия/60-мин soak (не выполнялись), ML-адаптеры Windows/Apple (не реализованы; только контракты и fake-тесты).

---

## 5. Definition of Done для этапа Mac / iOS / Android

**macOS:**
1. `:apps:desktop` собирается и запускается на Mac (JDK 21, Skiko Metal), `installDist` стартует и чисто завершается (0 висящих `java`), состояние/тема/язык/размер окна сохраняются в `~/Library/Application Support/xMusic-Unified`.
2. `libxcore.dylib` собран CMake/CoreAudio, 36 JNI-экспортов подтверждены, `xcore_tests` — `OK (0 failures)` (`test_tap_capture`, `test_tap_concurrent_restart`, `test_device_notification_suppresses_deliberate_stop`, `test_host_handoff`); `jniSmoke` зелёный после исправления имени `libxcore.dylib` в smoke-тесте; живой звук 48 кГц Opus/WebM, seek/gapless/переключение устройств.
3. Работают (или честно `Unavailable` в реестре и отчёте): Keychain-хранилище (после ADR по DPAPI/Keychain), tray/меню-бар, Now Playing/MPRemoteCommandCenter, глобальные хоткеи, sleep inhibit только при активном звуке; TLS к InnerTube/`googlevideo`; шорткаты не перехватывают ввод.
4. Метрики первого macOS-baseline зафиксированы (time-to-first-frame, idle RSS, время до первого звука, underruns/soft_pauses, энергия); 60-мин soak без вылетов.
5. Подпись/нотаризация/обновления либо выполнены, либо явно вынесены за этап с записью в отчёте; секретов в git нет.

**iOS:**
1. Xcode-хост собирается; все 10 KMP-модулей компилируются под `iosArm64` и `iosSimulatorArm64`; `commonTest` чист от `java.*`; iOS-заглушки явно помечены, UI не показывает фиктивных возможностей.
2. `libxcore.a` + cinterop линкуются в приложение; на реальном устройстве работает воспроизведение 48 кГц Opus/WebM, seek/gapless, пауза; `AVAudioSession` (playback, background audio), interrupt/route-change, `MPNowPlayingInfoCenter`/`MPRemoteCommandCenter`, экран блокировки.
3. Keychain-хранилище; `URLSession` background-загрузки — только для отдельного контура (если реализован); подтверждено, что в suspend нет постоянного Focus Host/WebSocket, и это отражено в UI/статусе.
4. JS-решатель (WKWebView/JSCore) проверен для гостевого пути B и (при наличии входа) пути A; WebRTC/offload либо реализован с LAN-only и проверкой в фоне, либо `Unavailable` (не заявляется).
5. CoreML/Metal: модель сконвертирована, fidelity/латентность/память проверены на устройстве; размещение подтверждено профилировщиком или помечено `Unknown`/`Mixed` (без ложного «Neural Engine»).
6. UI compact/medium/expanded проверен на iPhone/iPad (поворот, safe area, жест назад, ru/en, темы); TestFlight/приватность/лицензии/экспортное соответствие пройдены или явно вынесены владельцем.

**Android (следующий этап):**
1. Unified Android host-приложение собирается (debug/release), `libxcore.so` (NDK, 16 КБ страницы, JNI) в APK; release-подпись/`PackageInstaller`/Ed25519-обновления проверены; package/minSdk/targetSdk/сертификат соответствуют эталону.
2. Перенесены и работают: `PlaybackService` (foreground, MediaSessionCompat, focus, becoming noisy, уведомление, виджет), `FocusHostService` (connectedDevice, locks только при job), `DeviceDownloads`, `LocalFocusEngine`/LiteRT/QNN/FocusPack/кэш, Keychain-аналог `KeystoreSecretStore`, `WebViewJsSolver`, QR/E2EE, Connect, персонализация/аналитика/AudioMood, Updater.
3. На физическом устройстве пройдены: QNN HTP (Snapdragon) и MediaTek LiteRT NPU с проверкой закреплённого backend и отсутствия тихого CPU-фолбэка; S0–S4; 0 новых underruns/вылетов/ANR за 60 мин; энергия ≤ +5 %/≤ +10 %; RAM без монотонного роста; плавный выход из Focus (1.3 с tail, 1.0 с рампа); Connect transfer/volume/host; смена сети/фон/звонок.
4. AVD `xmusic_api36` smoke пройден (только UI/компиляция/базовое воспроизведение x86_64; без заявлений о NPU/энергии).
5. Все цифры и оговорки занесены в `05-session-report.md`; неподдержанные адаптеры и блокеры перечислены явно.
