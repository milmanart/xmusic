# xMusic — unified multiplatform client (KMP + Compose Multiplatform)

Единый проект xMusic для Windows, Android, iOS и macOS: общая бизнес-логика, модели, сеть, Connect (`proto: 2`), персонализация и адаптивный UI на Kotlin Multiplatform + Compose Multiplatform; нативное аудиоядро `native/xcore` (C++17, C ABI + JNI); платформенные модули для ОС, фоновых сервисов, ML-ускорителей и Focus.

Это основной репозиторий проекта (ветка `main`). Старые реализации сохранены для сравнения и не удалены:

- `old/xmusic-desktop` — прежний Windows-клиент (Python + WebView2 + PyAV/FFmpeg + ONNX Runtime/DirectML), версия 0.3.53, ветка `main`; в архиве также осталась ветка `feat/unified-multiplatform` с историей первого среза unified.
- `old/xmusic-mobile` — прежний Android-клиент (KMP shared + Compose + androidApp + xcore), версия 0.1.73 (versionCode 74), ветка `master`.

`old/` добавлен в `.gitignore` основного репозитория; старые репозитории сохраняют собственную git-историю и позволяют сверять поведение.

Последние OTA-артефакты, перенесённые с сервера перед очисткой `site/updates/{windows,android}` (скачаны и сверены по SHA-256 27.12.2026): `old/xmusic-desktop/releases/windows/` (latest.json(.sig), setup.json(.sig), `xMusic-0.3.53.zip`, `xMusic-Setup-0.3.11.exe`, `xMusic-Setup-0.3.42.exe`, см. `RELEASES.md`) и `old/xmusic-mobile/releases/android/` (latest.json(.sig), `xMusic-0.1.73.apk`, см. `RELEASES.md`). Папки `releases/` добавлены в локальные `.git/info/exclude` старых репозиториев, чтобы не раздувать их git, но файлы лежат рядом.

## Структура

| Путь | Назначение |
|---|---|
| `base/` | `Platform`, язык, диагностика, реестр возможностей `capability/*` (FeatureKey/FeatureState/CapabilityRegistry) |
| `net/` | InnerTube-клиент, модели (`Prefs`), качество аудио, JSON-утилиты |
| `connect/` | Connect `proto: 2` (клиент, модели, HTTP/WebSockets, SecretStore) |
| `audio/` | контракт `AudioEngine`/`AudioTrack`, платформенные движки, JNI, EQ-профиль/пресеты/FIR-дизайнер (`audio/.../dsp`) |
| `personalization/` | ChoiceTracker, HomeSessionCoordinator, HomeFilterRanker, MoodPriorV2, ShadowEvaluator, PersonalizationStore, Telemetry |
| `audiomood/` | DSP-признаки настроения (mel96, streaming aggregator) |
| `offload/` | Focus offload, LAN-only WebRTC-сигналинг, `FocusHostCore`, host-источники |
| `player/` | `Player`, `StreamLoader`, очередь, gapless/предзагрузка, downloads-контракт, server resume |
| `ui/` | общий Compose MP UI, дизайн xMusic (монохром, Onest, glass), адаптивный каркас (compact/medium/expanded), capability-gating, шорткаты |
| `ml/` | расширяемые контракты локальных моделей (устройства/форматы/веса/целостность/реестр/runtime/fallback/верификация размещения) |
| `native/xcore/` | C++ аудиоядро (Opus/WebM, RAM-only ByteStore/PcmStore, miniaudio, STFT/реверс, host-track), desktop JNI и Windows-сборка |
| `apps/desktop/` | desktop-приложение (Windows JVM, macOS — тот же `desktopMain`): окно, `DesktopGraph`, изолированный профиль `xMusic-Unified`, опциональный Connect с DPAPI, офлайн-загрузки, Windows tray/глобальные хоткеи/sleep inhibit, desktop-настройки, smoke-режим |
| `apps/android/` | Android host-приложение unified-проекта (перенесено из `old/xmusic-mobile/androidApp`): Activity/Compose, QNN/LiteRT/ORT Focus, Keystore, Updater, FocusPack; debug APK собирается и проверяется на AVD |
| `tools/` | `sync-mobile.ps1` (односторонняя сверка с `old/xmusic-mobile`), self-tests, `upstream-manifest.json` |
| `docs/unified/` | аудит-матрица, архитектура, baseline, ADR, чеклист Mac/iOS, итоговый отчёт и статус ревью |

## Быстрый старт (Windows, JDK 21)

```powershell
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21.0.10'
cd C:\Users\milma\RiderProjects\xMusic

# 1) Сначала нативный xcore (DLL + xcore_tests.exe); JNI smoke в Gradle загружает xcore.dll
.\native\xcore\scripts\build_windows.cmd
.\native\xcore\build\windows-x64\xcore_tests.exe

# 2) Компиляция и все тесты (desktop + Android host; JNI smoke требует собранный xcore.dll)
.\gradlew.bat compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest --continue

# 3) desktop-приложение: staging и smoke-режим
.\gradlew.bat :apps:desktop:stageDesktopRuntime
.\apps\desktop\build\stage\xmusic.bat
.\apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=3000

# 4) Сверка проекта с архивным mobile-репозиторием
powershell -ExecutionPolicy Bypass -File .\tools\test-sync-mobile.ps1
powershell -ExecutionPolicy Bypass -File .\tools\sync-mobile.ps1 -Mode Check
```

Для сборки Android-целей нужен Android SDK (`local.properties` или `ANDROID_HOME`); для `xcore` — MSVC + CMake/Ninja из Android SDK CMake.

## Текущий статус

Общие KMP-модули компилируются под desktop и Android-библиотеки; Android host-приложение перенесено в `apps/android` (debug APK собирается, 63 unit-теста и smoke на AVD `xmusic_api36`). Windows desktop-приложение умеет: гостевой каталог/поиск/воспроизведение через `xcore`, адаптивный UI с capability-gating, опциональный Connect `proto: 2` (явное включение через профиль/`XMUSIC_CONNECT_URL`, валидация URL, DPAPI-хранилище токена с привязкой к endpoint, привязка по 6-значному коду, приглашение устройства с QR/таймером, устройства/переименование/передача/отзыв, durable sign-out), офлайн-загрузки (постоянный индекс и файлы в профиле, WebM/Opus-валидация, smart-режим, восстановление после сбоев, удаление открытых файлов отложено), Windows-интеграцию (AWT tray, JNA `RegisterHotKey` по opt-in, JNA `SetThreadExecutionState` только во время реального локального воспроизведения, close-to-tray по явной настройке) и desktop-карточку настроек. ML-контракты, EQ-профиль/FIR-дизайн, инструмент синхронизации и документация на месте; эталонные реализации в `old/` не изменялись.

Осознанно не подключено/не перенесено (подробно — `docs/unified/05-session-report.md`, `docs/unified/06-review-and-verification.md`): iOS-приложение и macOS-нативные адаптеры (Keychain/Now Playing/трей), SMTC и power-broadcast suspend/resume, Google/YouTube-вход и QR-обмен YouTube-сессией, Focus/RTC и реальные ML-ускорители desktop (ORT/DirectML/CoreML/QNN/LiteRT на реальных устройствах), C++ FIR DSP в тракте `xcore`, AAC/MP4-декодер, JS-решатель Premium, SQLite/durable-персонализация на desktop (сейчас in-memory), обновления/OTA на desktop, Keychain/Secret Service (вне Windows секреты сеансовые). Энергопотребление/underruns/60-мин soak на реальных устройствах, реальные Android-устройства (Snapdragon/MediaTek NPU) и iOS/macOS-сборка — блокеры, требующие устройств/Mac.

## Документация

- `docs/unified/00-audit-matrix.md` — матрица функций Windows/Android/iOS/macOS.
- `docs/unified/01-architecture-unified.md` — архитектура и границы модулей.
- `docs/unified/02-baseline-metrics.md` — baseline-метрики и план измерений.
- `docs/unified/03-adr.md` — ADR-001…009.
- `docs/unified/04-mac-ios-checklist.md` — чеклист сборки/проверки на Mac/iOS.
- `docs/unified/05-session-report.md` — итоговый отчёт среза.
- `docs/unified/06-review-and-verification.md` — что проверено/кем и остаточные риски.
- `docs/unified/brain/` — планы и ревью консультантов (Astra 6.3, Neon high/xhigh).
