# 02 — Baseline-метрики xMusic (замер на 26.12.2026)

Назначение: зафиксировать измеренные исходные показатели Windows 0.3.53 и Android 0.1.73 до аддитивной работы в `unified/`, чтобы сравнивать unified-сборки с baseline на тех же устройствах и сценариях.

Методика: цифры версий/артефактов взяты из публичных `latest.json` (read-only), версии репозиториев — из git, результаты тестов — из фактических прогонов 26.12.2026 и XML-отчётов. В рамках подготовки этого документа сборки и тесты не перезапускались, существующие файлы не изменялись.

---

## 1. Версии и артефакты baseline

| Компонент | Версия / git | Артефакт из публичного `latest.json` | Размер | SHA-256 | Примечание |
|---|---|---|---|---|---|
| **Windows Desktop** | `0.3.53`, git `549595c` (ветка `feat/unified-multiplatform`, база — `main` 0.3.53) | `xMusic-0.3.53.zip` | **1 096 815 байт** | `b8b38e652b86e15f173b2fc376bc33083e151af790675f546f15c81c62a42a31` | `https://xmusic.milmanart.win/updates/windows/latest.json` (read-only на 26.12.2026) |
| **Android** | `0.1.73`, `versionCode 74`, git `ee06474` (ветка `master`, на 1 впереди `origin/master`) | `xMusic-0.1.73.apk` | **52 560 233 байт** | `bb0900bd21c4e4a2b4e33ee8cdbfe19b6ff1baac978fff8baba91ed909b8c9e4` | `https://xmusic.milmanart.win/updates/android/latest.json` (read-only); `minSdk: 26` |
| **Брокер Connect** | `proto: 2` (`PROTO = 2` в `connect_server/server.py`) | — | — | — | Совместимость рукопожатия `hello` требует строго `proto: 2` |

Состояние репозиториев на момент фиксации: рабочие деревья чистые; `xmusic/` — `feat/unified-multiplatform`; `mobile/` — `master` `ee06474`.

---

## 2. Baseline-тесты (реально прогнано 26.12.2026)

| Контур | Команда | Результат | Детали |
|---|---|---|---|
| **Windows Python (root pytest)** | `.venv\Scripts\python.exe -m pytest -q` (в `C:\Users\milma\RiderProjects\xMusic`) | **315 passed, 3 skipped, 4 warnings, 56.68 s** | Python 3.12.10 (`.venv`), база — `xmusic/`, `connect_server/`, `tests/`. |
| **Android shared (JVM host tests)** | `.\gradlew :shared:testAndroidHostTest` (с `JAVA_HOME` Oracle JDK 21.0.10) | **24 suites / 123 tests / 0 failures** (0 errors, 0 skipped) | XML: `mobile/shared/build/test-results/testAndroidHostTest/TEST-*.xml`; 24 файла, суммарно `tests=123`; время записи 26.12.2026 15:31:40. |
| **Android app (JVM unit tests)** | `.\gradlew :androidApp:testDebugUnitTest` | **13 suites / 63 tests / 0 failures** (0 errors, 0 skipped) | XML: `mobile/androidApp/build/test-results/testDebugUnitTest/TEST-*.xml`; 13 файлов, суммарно `tests=63`; время записи 26.12.2026 15:37:41. |

**Важно про Android-прогон:** ранее в тот же день Gradle завершился с `BUILD SUCCESSFUL`, задачи `:shared:testAndroidHostTest` и `:androidApp:testDebugUnitTest` были **up-to-date** — Gradle не пересобирал и не перезапускал их заново, а использовал уже имеющиеся результаты/отчёты. Итог по Android: **37 suites / 186 JVM-тестов / 0 failures** (123 + 63). Это host-JVM-тесты, не инструментальные тесты на устройстве и не `xcore_tests` на эмуляторе/устройстве.

Проверка количества по XML (одна команда):

```powershell
$d = 'shared\build\test-results\testAndroidHostTest'
$xmls = Get-ChildItem $d -Filter 'TEST-*.xml'
$total = 0; foreach ($f in $xmls) { [xml]$x = Get-Content $f.FullName; $total += [int]$x.testsuite.tests }
"files=$($xmls.Count) tests=$total"
```

---

## 3. Среда измерения (26.12.2026)

| Параметр | Значение | Откуда проверено |
|---|---|---|
| ОС | **Windows 11 Pro**, NT `10.0.26300.0`, build `26300` | `[System.Environment]::OSVersion`, `Win32_OperatingSystem` |
| Python | 3.12.10 (`.venv\Scripts\python.exe`) | `python --version` |
| Node.js | `v22.15.0` | `node --version` |
| JDK для Android | **Oracle JDK 21.0.10** (`21.0.10+8-LTS-217`; `JAVA_HOME=C:\Program Files\Java\jdk-21.0.10`) | `java -version` по явному пути; **в `PATH` по умолчанию стоит JDK 25.0.2** — для Gradle обязательно задавать `JAVA_HOME` |
| Gradle | **9.9.3** (wrapper, `gradle-wrapper.properties`) | `gradle-wrapper.properties` |
| Android Gradle Plugin | **9.5.3** | `mobile/gradle/libs.versions.toml` |
| Kotlin | **2.4.21** | `libs.versions.toml` |
| Compose Multiplatform | **1.12.2** | `libs.versions.toml` |
| Ktor / webrtc-kmp | Ktor `3.6.2` / `webrtc-kmp 0.125.11` | `libs.versions.toml` |
| Focus-рантаймы (Android) | ONNX Runtime Android `1.29.0`, QNN EP `2.8.0`, QNN runtime `2.52.0`, LiteRT `2.4.1` (`litert`, `litert-gpu`, `litert-npu-runtime-mediatek`) | `libs.versions.toml` |
| Android SDK | `compileSdk 37.2` (release 37, minor 2), `targetSdk 36`, `minSdk 26`; в SDK установлены `android-37.2` и др. | `mobile/androidApp/build.gradle.kts`, `mobile/shared/build.gradle.kts` |
| Android NDK / CMake | NDK **27.0.12077973**, CMake **3.22.1** | `mobile/androidApp/build.gradle.kts`, `local.properties` |
| Нативные библиотеки xcore | miniaudio **0.11.26**, libopus **1.6.1** | `mobile/xcore/third_party/*` |
| MSVC / Visual Studio | MSVC toolset **14.51.36231**, `cl.exe` **19.51.36260**, Visual Studio Community 2026 **18.10.3** (VS 18) | `vswhere`, `cl.exe` |
| Windows SDK | **10.0.26100** | `C:\Program Files (x86)\Windows Kits\10\Include` |
| Физические Android-устройства | **нет**: `adb devices` пуст | `adb devices` (26.12.2026) |
| iOS/macOS тулчейн | отсутствует (Windows-хост) | среда |

---

## 4. Что НЕ измерено и почему

| Метрика | Почему не измерено | Что нужно для измерения |
|---|---|---|
| Энергопотребление Android (mAh/Wh за сценарий, %/ч, wakeups) | Нет физического устройства; эмулятор не даёт достоверного энергопрофиля | Реальный Android-смартфон (желательно Snapdragon с QNN и MediaTek с LiteRT NPU), `dumpsys batterystats`, Perfetto/bugreport |
| Энергопотребление Windows (Вт·ч / средняя мощность, энергия за час) | Приложение не запускалось для длительного замера; нет внешнего ваттметра/данных `powercfg /energy` | Замер на том же ПК (ваттметр или `powercfg /batteryreport` для ноутбука, `powercfg /energy`, ETW `Microsoft-Windows-Kernel-Power`) |
| RAM/PSS/RSS в простое и под нагрузкой (Android и Windows) | Нет запусков на реальном устройстве/длительного soak | `adb shell dumpsys meminfo <pkg>`, `dumpsys procstats`, heap-профиль; на Windows — `Get-Process`/`Get-Counter`, ETW |
| Underruns / soft pauses за час (аудио) | Нет часового воспроизведения на устройстве с Focus и перемотками | Счётчики `xc_engine_status.underruns` и `soft_pauses` (Android); `engine.underflows` / события `buffer_stall` (Windows) в логах |
| Задержка переключения Focus (вкл/выкл, оригинал↔минус) и задержка появления минуса | Не выполнялись живые прогоны | Тайминги xcore/engine, `FocusDiagnostics`, время до первого готового сегмента; замер на слух/осциллографом при необходимости |
| Скорость ML: QNN HTP (Snapdragon), QNN GPU, LiteRT GPU/NPU MediaTek, NNAPI, XNNPACK, Windows DirectML FP16/CPU | Нет подходящих физических устройств; нет полного набора моделей/пакетов на тестовом стенде | Бенчмарк `LocalFocusEngine` (RTF на синтетическом блоке и на треке), `FocusDiagnostics` (stft/inference/istft/total мс на окно), напрямую QNN context compile time, DirectML время окна на целевом GPU |
| Время до первого звука (time-to-first-audio), задержка seek, задержка команды Focus host | Не измерялось на устройствах | `StreamLoader.firstAudioMs` (Android), логи Windows, `output_latency_ms` xcore, `adb shell dumpsys audio`, Perfetto-метки |
| Стабильность/вылеты за 60-минутный soak, ANR | Не выполнялся soak | `adb logcat -b crash`, `dumpsys activity exits`, CrashLog; Windows — журнал `xmusic.log`, WER |
| iOS/macOS метрики (память, энергия, задержки, Focus) | Нет macOS/iOS тулчейна и устройств; кода приложений для iOS/macOS ещё нет (iOS — M5) | Mac + iPhone/iPad (Xcode Instruments, MetricKit), Mac для macOS-сборки |

---

## 5. План измерений на целевых устройствах

Общий принцип: сравнивать baseline-сборку (`0.3.53` / `0.1.73`) и unified-сборку на **одном и том же устройстве**, одной сети, одной громкости/яркости, одном наборе треков и одинаковом сценарии; каждый сценарий — минимум 2 прогона, брать медиану/худший результат.

### 5.1. Android (физическое устройство)

Сценарии (экран выключен, Wi-Fi включён, фиксированная громкость, одинаковый плейлист):

- **S0 — простой:** приложение установлено, воспроизведение выключено, 15 мин.
- **S1 — стриминг без Focus:** 60 мин, микс Opus 251 (без Premium) и 774 (Premium), 10 перемоток, 10 next/prev, 3 паузы/продолжения.
- **S2 — Focus локально (NPU/GPU/CPU):** 30–60 мин с включённым Focus; зафиксировать закреплённый backend (`focus.pinned`), RTF, долю fallback.
- **S3 — Focus через ПК-хост:** 30–60 мин в одной LAN с Windows-хостом; считать, сколько времени играет хост-минус, сколько — локальный NPU и сколько — оригинал; проверить 2.5-с grace и 15-с gap grace.
- **S4 — Connect:** 30 мин с активным Connect (пульт/команды/transfers), экран выключен.

Инструменты и команды:

- **Энергия:** `adb shell dumpsys batterystats --reset` перед сценарием; после — `adb shell dumpsys batterystats --charged win.milmanart.xmusic` (или `adb shell dumpsys batterystats` с фильтром пакета), `adb bugreport <dir>`, Perfetto-трейс (Power/CPU/audio/scheduling) через `adb shell perfetto` / `record_android_trace`. Считать mAh/Wh на пакет, %/ч, wakeups, wakelocks (`FocusHostService` wake lock должен держаться только при активных job).
- **Память:** `adb shell dumpsys meminfo win.milmanart.xmusic` (TOTAL PSS, Java/Native/Graphics) в начале, после прогрева (5 мин), в конце; `adb shell dumpsys procstats --hours 1`; при подозрении на утечку — heap dump + Perfetto heap-профиль. Отдельно проверить, что RAM-окно xcore не растёт после перемоток (`PcmStore`/`ByteStore` eviction).
- **Аудио и underruns:** счётчики `xc_engine_status` (`underruns`, `soft_pauses`, `output_latency_ms`) через статус/диагностику или лог; `adb shell dumpsys audio` (output latency, audio focus), `adb shell dumpsys media_session`; `StreamLoader.firstAudioMs` из диагностики/лога; `adb logcat -v monotonic` для меток start → first audio → audible.
- **Focus/ML:** `FocusDiagnostics.report` (backend, pin, stft/inference/istft/total мс на чанк, RTF), время холодной компиляции QNN-контекста и тёплого прогрева (`prewarmCachedFocus`), число откатов на CPU/оригинал, число переключений источник→NPU.
- **Стабильность:** `adb logcat -b crash`, `adb shell dumpsys activity exits`, `adb shell dumpsys dropbox` (если доступно), локальный `CrashLog`/`StructuredLog`; 60-минутный soak без фатальных ошибок/ANR.
- **Сеть/батарея:** фиксировать тип сети и экран (выключен), температуру/thermal status, battery saver (должен быть выключен для основных замеров; отдельно — проверка уважения saver/thermal).

### 5.2. Windows Desktop

Сценарии: 60 мин стриминга без Focus; 30 мин с Focus на GPU (DirectML FP16, модель прогрета); простой 10 мин после выгрузки модели (300 с); режим GPU-хоста (ПК обслуживает телефон в той же LAN); 10 перемоток/next/пауз.

Инструменты:

- **Энергия/питание:** для ноутбука `powercfg /batteryreport` и `powercfg /energy /duration 300`; для ПК — внешний ваттметр/умный розетка (Wh за сценарий), ETW-трейс `Microsoft-Windows-Kernel-Power` через WPR/xperf; сравнить baseline и unified при одинаковой нагрузке.
- **RAM/CPU/GPU:** PowerShell-сэмплирование `Get-Process` (`WorkingSet64`, `PrivateMemorySize64`, `CPU`) для `python`/`xMusic`/`msedgewebview2`/`deno` и процесса сепаратора; `Get-Counter`; GPU-Z или `nvidia-smi dmon` (загрузка GPU, VRAM, частота); проверить, что после выключения Focus и 300 с простоя VRAM/RAM модели освобождаются, а UI/декодер не растут монотонно.
- **Аудио/латентность:** журнал `xmusic.log` — `underflows`, `buffer_stall`, `output_latency()`, параметры стрима; замер time-to-first-audio по меткам лога; статус `RenderScheduler` (`state/device/precision/gpu/ms`), время окна сепаратора (`ms/window`), число `buffer_stall`; для GPU-хоста — `host.state`, `job.ack` (device), задержку отмены по epoch.
- **Стабильность:** отсутствие ошибок в логе, WER, 60-минутный soak; проверить resume после обновления.

### 5.3. iOS/macOS (после появления тулчейна и устройств)

- **iOS (M5):** Xcode Instruments — Energy Log, Allocations/Leaks, Time Profiler, Signposts; MetricKit (энергия, память, зависания); XCTest performance для time-to-first-audio/seek/Focus; замеры только на реальном iPhone/iPad (симулятор не годится для аудио/энергии/NPU).
- **macOS:** Instruments (Energy, Allocations, Leaks, Time Profiler), `powermetrics`/Activity Monitor для энергии/памяти, замер xcore/Core Audio и Focus-бэкенда; сборка и замеры только на Mac.

---

## 6. Целевые пороги приёмки unified-версии

| Критерий | Порог | Как проверять |
|---|---|---|
| **Энергопотребление** | Рост ≤ **5 %** (цель) и не более **10 %** (жёсткий порог) относительно baseline на том же устройстве/сценарии; в простое — без роста | `dumpsys batterystats`/Perfetto на Android; ваттметр/`powercfg`/ETW на Windows; сравнение S0–S4 / Windows-сценариев |
| **RAM и утечки** | Нет заметного роста: steady-state PSS/RSS после прогрева без монотонного тренда; отклонение от baseline в пределах согласованного допуска (ориентир ≤5 % в установившемся режиме), пик при Focus не выше baseline + согласованный запас; 0 подтверждённых утечек | `dumpsys meminfo`/heap-профили; Windows `Get-Process`/ETW; 60-мин soak + цикл перемоток |
| **Стабильность аудио и приложения** | **0 новых underruns**, 0 новых вылетов/ANR/фатальных ошибок за 60 мин; `soft_pauses` не выше baseline (цель — 0 на Wi-Fi) | счётчики xcore `underruns`/`soft_pauses`; Windows `underflows`/`buffer_stall`; crash-логи/`dumpsys activity exits` |
| **ML/Focus/латентность** | Без деградации: RTF и время окна ML не хуже baseline (в пределах шума/≤5 %), time-to-first-audio и задержка переключения Focus/источника не хуже baseline; число fallback на CPU/оригинал не растёт; сохранены 2.5-с grace, 15-с gap grace, 1.3-с fade tail, 1-с рампа, буферные пороги 1.5/0.5/3 с | `FocusDiagnostics`, `benchmarkCandidates`/pin, `firstAudioMs`, логи/трейсы Perfetto/ETW; сравнение с baseline-прогоном на том же устройстве |
| **Функциональный паритет** | Все функции матрицы (`00-audit-matrix.md`) на целевой платформе либо явно отмечены как платформенное расширение/отсутствующая цель; существующие тесты (pytest + Android JVM) зелёные | прогон baseline-команд из раздела 7 + новые тесты unified |

---

## 7. Команды для воспроизведения baseline-тестов

```powershell
# Windows Python (root)
cd C:\Users\milma\RiderProjects\xMusic
.venv\Scripts\python.exe -m pytest -q
# Ожидание baseline: 315 passed, 3 skipped, 4 warnings (~56.7 s)

# Android JVM host/unit tests
cd C:\Users\milma\RiderProjects\xMusic\mobile
$env:JAVA_HOME = "C:\Program Files\Java\jdk-21.0.10"
$env:GRADLE_OPTS = "-Djavax.net.ssl.trustStoreType=Windows-ROOT"
.\gradlew :shared:testAndroidHostTest :androidApp:testDebugUnitTest
# Ожидание baseline: 24 suites / 123 tests + 13 suites / 63 tests, 0 failures
```

Примечания:

- В baseline-прогоне 26.12.2026 Android-задачи были **up-to-date** (Gradle `BUILD SUCCESSFUL`, без перекомпиляции/повторного выполнения). Для принудительного свежего прогона добавляют `--rerun-tasks`, но это уже пересборка/перезапуск, а не baseline-статус.
- Для чистого замера на реальном устройстве дополнительно нужны `adb devices` (должно быть непусто) и установленная release/qa-сборка; текущий baseline-прогон выполнен без устройства.
- Публичные `latest.json` для артефактов читать только read-only; приватные ключи, токены и cookies в документацию и логи не попадают.
