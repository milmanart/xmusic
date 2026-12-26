# 06 — Ревью и дополнительная верификация (27.12.2026)

Этот файл фиксирует, какие внешние ревью реально состоялись, что было найдено/исправлено, и что проверено оркестратором самостоятельно. Отчёт не приписывает модели выводов, которых они не делали.

## 1. Внешние ревью и их фактический статус

| Модель / канал | Что сделано | Статус |
|---|---|---|
| **Opus 5.5 (Antigravity)** | План миграции не получен: вызовы обрывались (пустой/промежуточный ответ, затем 429 quota exhausted); по решению владельца Opus убран из цепочки | не использован |
| **Astra 6.3 xhigh (Codex)** | Получен и использован план миграции и ревью плана (`brain/2026-12-26-astra-6.3-plan.md`). Код-ревью через `codex-flow` дважды не смогло прочитать локальные файлы (модель работала без доступа к локальному shell/untracked-файлам, ветка не была на GitHub); запуск через OpenAI-субагента упёрся в `usage limit` | план — да; ревью кода — нет (внешний блокер) |
| **Neon high (Antigravity)** | Полное дизайн-ревью (`brain/2026-12-26-neon-high-design-review.md`) и дизайн-проход через `agy.exe`: адаптивный UI/ПК/Android-компенсация, NowPlayingPane, TrackRow, полки, шорткаты, монохром, hover/ПКМ, SideNavigationRail, настройки, capability-тексты, desktop-хост (clipboard/иконка/фон/баннер). По его отчёту и независимому прогону: `:ui` 41 desktop / 5 Android host, desktop app 26 desktop, всего 543 теста, 0 падений | выполнено |
| **Neon xhigh (Antigravity)** | Финальное ревью всего кода запускалось несколько раз. Последний проход успел внести часть исправлений до квоты: `EngineTap.read` guard (`AudioEngine.android.kt`, `AudioEngine.desktop.kt`), проверка `out.size >= 11` в `XCoreHostBridge.info`, синхронизированный getter `StructuredLog.persistHook`, изоляция `XCORE_ENABLE_TEST_NO_DEVICE` под `#ifdef` + CMake-дефиниция только для тестовой статической сборки, `tap_start` guard, проверки длин массивов/`ExceptionCheck` в `android/xcore_jni.cpp`. Затем `Individual quota reached` (Antigravity), сброс ~через 1 ч 56 мин | частично: правки внесены и проверены; полный отчёт модели не получен |
| **Оркестратор (самопроверка)** | Сверка полноты переноса, сравнение core-файлов с `mobile/`, проверка expect/actual, статический скан, полные прогоны Gradle/xcore/smoke/sync, ревью ключевых изменений | выполнено (см. ниже) |

## 2. Проверка полноты переноса

- `mobile/shared/src`: **115 файлов** → 114 в `unified/` по модулям, 1 (`MoodPriorV2Test.kt`) перенесён в `personalization/src/desktopTest` с ресурсом (5/5 тестов). Пропущенных нет.
- `mobile/xcore`: **412 общих файлов**; добавлены `desktop/xcore_jni_desktop.cpp`, `scripts/build_windows.cmd`, `README.desktop.md`; изменены `CMakeLists.txt`, `android/xcore_jni.cpp`, `src/engine.cpp`, `src/miniaudio_impl.c`, `tests/xcore_tests.cpp` (портативность, тестовый режим, JNI-hardening). Пропущенных нет.
- Все `expect` (15 шт., включая новые `PlatformScroll`: `isDesktopPlatform`, `PlatformVerticalScrollbar`, `PlatformHorizontalScrollbar`) имеют `actual` в androidMain/desktopMain/iosMain.
- Core-файлы (не UI) отличаются от эталона только заявленными исправлениями: снятие `internal` для межмодульной видимости, deadlock `ensureVisitor`, блокировки/`close`/`shutdown`, `closeHttpClient`, JNI-проверки, `XCoreHostBridge`, тестовый `XCORE_TEST_NO_DEVICE`, перенос `MoodPriorV2Test`. Логика входа/Connect auth/InnerTube cookies не переписывалась.
- **Не перенесено осознанно:** `mobile/androidApp` host-слой (PlaybackService, FocusHostService, LocalFocusEngine QNN/LiteRT/ORT, FocusPack, Updater, виджеты, Keystore-интеграция, SQLite-персонализация, WebView-решатель и т.д.), Python-десктоп `xmusic/`, iOS-приложение и macOS-нативные адаптеры. Существующие реализации остаются рабочими эталонами.

## 3. Найденные и исправленные баги (сводно)

1. **InnerTube.ensureVisitor deadlock** (двойной `withLock`): исправлен; тест `InnerTubeVisitorTest` (MockEngine, cold prefs, `withTimeout(5s)`).
2. **XCoreEngine/XCoreTrack lifecycle**: локи, идемпотентный `close()`, порядок `engine→track`, новый экземпляр на desktop, `EngineTap` attach/detach под локом; `EngineTap.read` guard и `XCoreHostBridge.info` size-check (Neon xhigh); JNI-проверки длин массивов и `ExceptionCheck` в desktop- и Android-мостах (Neon xhigh — Android-мост); `tap_start` guard (Neon xhigh).
3. **Shutdown/exit**: `Player.shutdown()`, `OffloadClient.close()`, `ConnectClient.close()/stop()` с таймаутом, `AudioEngine.close()`, `Platform.desktop.closeHttpClient()`, `DesktopGraph.shutdown()`; smoke exit 0 без зависших Java-процессов.
4. **Потокобезопасность**: `InMemoryPersonalizationStore` и `StructuredLog` (вкл. getter `persistHook`) под `platformLocked`.
5. **Тестовый хук xcore**: `XCORE_ENABLE_TEST_NO_DEVICE` только в тестовой сборке (Neon xhigh), боевой DLL не содержит env-переключателя.
6. **UI/дизайн**: P0/P1/P2 из дизайн-ревью Neon high (NowPlayingPane/вкладки/empty-state, адаптивный TrackRow, горизонтальные полки/скроллбары, «Назад»/обновление, шорткаты/фокус, громкость на любой ширине, монохром тостов/mute, hover/ПКМ, SideNavigationRail 208/76dp, адаптивная сетка Library, Settings max 860dp/горизонтальные SetRow, Onest Typography, capability-тексты, desktop-хост: clipboard/иконка/фон/баннер/язык-реактивные capability).
7. **Профиль/язык**: `AppLanguage.desktop` использует `-Dxmusic.desktop.profileDir`/`xMusic-Unified`; строки capability обновляются при смене языка.
8. **Sync-инструмент**: `sync-mobile.ps1` + manifest (114 записей: 76 copy, 38 adapt), 124 self-test assertions PASS, `-Mode Check` PASS.

## 4. Финальные фактические проверки (27.12.2026, ~00:05–00:10)

- `.\gradlew.bat compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest --rerun-tasks --continue --console=plain` → **BUILD SUCCESSFUL** (166 задач, 6m48s): desktop **309** (base 15, net 17, connect 6, audio 39 [вкл. 4 JNI smoke], personalization 34, audiomood 2, offload 39, player 21, ui 41, ml 69, apps/desktop 26) + Android host **234** (base 15, net 17, connect 6, audio 35, personalization 29, audiomood 2, offload 39, player 21, ui 5, ml 65); **всего 543 теста, 0 failures/errors/skipped**; XML-подсчёт.
- `native/xcore/scripts/build_windows.cmd` → DLL + `xcore_tests.exe` собраны; `xcore_tests.exe` **OK (0 failures)** ×3 после финальных правок.
- `:apps:desktop:stageDesktopRuntime` → 88 jar; `apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=3000` → exit 0, elapsed 14.3 с (после пересборки/холодного JIT), `firstFrameMs=10182`, heap 25.6 MiB, `xcore 0.1.0 (opus 1.6.1, miniaudio 0.11.26)`, `audioEngine="Ready"`; ранее прогретые прогоны: `firstFrameMs=2430–2565`, elapsed 6.3 с, WS 332.8 MiB / Private 385.4 MiB, heap 24–32 MiB, зависших `java.exe` — 0.
- `sync-mobile.ps1 -Mode Generate` → Manifest unchanged/PASS; `-Mode Check` → PASS (114 entries, 0 errors/warnings/unlisted).
- Статический скан: жёстких путей пользователя в исходниках нет (в `build_windows.cmd` заменён на `%LOCALAPPDATA%`), `TODO/FIXME/HACK` в новом коде нет, секретов/приватных ключей в `unified/`/`docs/unified/` не найдено, `mobile/` чист, `git status` вне `unified/`/`docs/unified/` пуст.
- Root pytest: baseline в начале сессии 315 passed/3 skipped; финальный перепрогон 313 passed/3 skipped/2 failed по среде: `test_phoecord...` видит запущенный классический Discord (`classic_discord`), `test_gpu_host...` флейк по таймингу (одиночно прошёл). Код эталона не изменялся.

## 5. Остаточные риски (самопроверка)

- **Визуальная проверка**: снят и просмотрен один скриншот 900×640 (при 125% DPI — MEDIUM, тёмная тема); адаптивные брейкпоинты, expanded-панель, светлая тема, EN/RU, низкие/широкие окна проверены Compose UI-тестами (41), но не все вживую.
- **Шорткаты/фокус** проверены UI-тестом, не на живом окне.
- **Audio**: JNI smoke и открытие реального `xcore.dll` подтверждены; реальное воспроизведение трека на слух и 60-мин soak/underruns/энергия не проверялись.
- **ML/EQ**: контракты/EQ-дизайн покрыты тестами; реальные ускорители (QNN/LiteRT/DirectML/CoreML) и C++ FIR DSP в тракт не подключены.
- **Connect/Focus/RTC/Downloads/Updates/tray/SMTC/sleep inhibit** в unified-срезе не подключены; существующие реализации не тронуты.
- **Android host/iOS/macOS/устройства/энергопотребление** — блокеры, честно перечислены в `05-session-report.md` §5 и `04-mac-ios-checklist.md`.
- **Внешнее финальное ревью Neon xhigh** не завершено из-за квоты; при возобновлении квоты имеет смысл запустить его повторно с фокусом на трёх областях: `Player.shutdown/ConnectClient.close`, `ml`-контракты и UI-регрессии при `capabilities == null`.

## 6. Вердикт самопроверки

Вертикальный срез **пригоден к демонстрации и дальнейшей разработке на Windows**: проект собирается (desktop+Android-библиотеки), 543 теста зелёные, `xcore` DLL и тесты работают, desktop-приложение запускается/рисует окно/завершается без зависаний, гостевой InnerTube работает, sync-инструмент и документация готовы; эталоны не изменены. **Не является завершённой миграцией всех платформ**: Android host-приложение, iOS/macOS, реальные ML-ускорители, DSP EQ, Connect/Focus/RTC/фон и измерения энергии/устройств остаются следующими этапами (блокеры зафиксированы).
