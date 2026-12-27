<!-- gemini-flow plan | model: gemini-4-neon-xhigh | utc: 20261227T165655Z | complete: True | workdir: C:\Users\milma\RiderProjects\xMusic -->

# Дополнение к аудиту паритета Windows-десктопа xMusic (0.3.53 → Unified KMP)

Настоящий документ продолжает и завершает аудит [2026-12-27-astra-parity-audit.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-27-astra-parity-audit.md) (оборванный на строке 152) с учётом фактического состояния `main` (`HEAD c39cb07`, включая merge **W1** `375fec0`, **W4** `785beee`, **W5** `4b990b7`; **W2** и **W7** в работе; **W3, W6, W8** в очереди), плана P5–P10 ([2026-12-27-neon-xhigh-unfinished-audit-plan.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-27-neon-xhigh-unfinished-audit-plan.md)) и спецификации W1–W8 ([2026-12-27-astra-p5-p7-fixes-spec.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-27-astra-p5-p7-fixes-spec.md)).

---

## 1. Problem & Architecture Analysis + Prioritized Verdict

### 1.1 Текущее архитектурное состояние на `main` (`c39cb07`)

Unified-стек (10 KMP-модулей + C++17 `native/xcore` + WinRT `native/win_smtc`) имеет прочный фундамент, но **даже после завершения всех P5–P10 и W1–W8 не даст 100% паритета со старым `old/xmusic-desktop` (0.3.53)** по нескольким сквозным причинам:

1. **Инвариант 48 кГц в `xcore` и `:player`:** [PcmStore](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/pcmstore.h#L49-L102), [Track](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/track.cpp#L13-L64), 14 делителей `/ 48` в [Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L468) и `OFFLOAD_SR = 48_000` в [XaFrame.kt](file:///C:/Users/milma/RiderProjects/xMusic/offload/src/commonMain/kotlin/win/milmanart/xmusic/offload/XaFrame.kt#L8-L113) завязаны на 48 кГц stereo s16. Значит, **любой декодер AAC/MP4 и локальных форматов обязан ресемплировать PCM в 48 кГц внутри `xcore` до записи в `PcmStore`** — тогда ни движок, ни плеер, ни Focus/offload не ломаются.
2. **Семантический разрыв P5–P10 vs `old/xmusic-desktop`:**
   - **P6.3 / P8** проектируют нативный выбор WASAPI-устройства и C++ FIR EQ, но не закрывают 6 настраиваемых хоткеев, независимый тумблер `media_keys`, 150 мс дедуп SMTC↔хоткеи, DWM-тему заголовка окна и мгновенное переключение качества текущего трека.
   - **P9** описывает OIDC/cookies/JS-решатель/QR, но не охватывает `account_info` YouTube (имя/фото/статус Premium), независимую `probe_premium`, сброс 401 YouTube-сессии без выхода из Connect, и встроенное автосвязывание Connect в окне входа.
   - **P10a / P10b** закрывают базовый ORT+DirectML и WebRTC-транспорт, но оставляют без реализации десктопные пресеты качества Focus (`light`/`balanced`/`max` с 2×/4× Hann overlap и `denoise`), выбор устройства (`auto`/`gpu`/`cpu`), режим `low_load`, live-диагностику и перенос отсутствующих в `desktopMain` мостов (`MdxNative`, `XCoreHostBridge`, `XcoreHostSource`, `AnswererHostLink`).
   - **P10c** упоминает только `jpackage` и концепцию `DesktopUpdater`, без полноценного Windows-интеграционного контура (`AppUserModelID = xMusic.Player`, ярлыки Start Menu/Desktop/Taskbar, `Uninstall`, Ed25519-манифест с откатом `tries > 2`, `confirm_started`, перезапуск с сохранением `playing` intent).
   - **Загрузки (`DesktopDownloads`):** в unified это сетевой кеш Opus/WebM с общим бюджетом 1 ГБ, а в старом desktop — **входная папка локальной медиатеки пользователя** с 8 расширениями и отдельным smart-бюджетом, не вытесняющим ручные файлы.
3. **Разрыв между уже смерженными W4/W5 и ожидающим W8:** на `HEAD c39cb07` адаптеры W4 и W5 уже в `main`, но [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt) и [Main.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt) ещё не переключены на них (подробно в §2.1).

### 1.2 Prioritized Verdict (что обязательно сверх P5–P10 и W1–W8)

**Обязательно для полного паритета Windows-десктопа (Release Gate, в порядке приоритета):**

| Приоритет | Пакет | Суть сверх P5–P10 / W1–W8 | Почему обязательно |
|---|---|---|---|
| **P0 — Релизные гейты и целостность** | **R0** | Десктопный `ChoiceOrigin` (`PC_LOCAL`), профиль персонализации desktop+Focus вместо `scoreMobile`, SMTC guard при `remoteDevice != null`, добивка H1/M6/M7/M8/L4 поверх W1–W8 | Без R0 ломаются веса персонализации ПК и SMTC захватывает системную панель при удалённом воспроизведении. |
| **P0 — Базовый YouTube/аккаунт** | **R1** *(расширяет P9)* | YouTube `account_info` (имя/фото/Premium), независимая `probe_premium`, 401-инвалидация только YouTube-сессии, защищённое окно входа (WebView2 helper или системный OIDC `implicit`/PKCE по `google_oauth.json`), E2EE QR `yt.sync.*` (send+receive), координированный `logout` | Без этого десктоп не даёт паритета аккаунта, библиотеки, лайков и Premium-индикации. |
| **P0 — Качество воспроизведения и устойчивость** | **R2** | Исправление обхода `repeat="one"`/`shuffle` при gapless, тормоз после 3 ошибок подряд (`MAX_FAILED_IN_ROW = 3`), мгновенный `requality(now=True)` из поповера/Connect, `warm` на ховере, радио-контекст и `generation` на любой не-offline очереди, `context` в `publish/yield` + fallback в `take`, guest circuit breaker, `offsetStartMilliseconds == 0` в ad-wait, передача `EngineEvent.Buffering` в `AudioNetworkSpeed.stall()` | Закрывает реальные поведенческие баги плеера, потерю контекста при передаче с/на телефон и бесконечный цикл пропусков. |
| **P1 — Кодеки по ADR-008** | **R3** | AAC/MP4 fallback в `xcore` (Windows Media Foundation + ресемплинг в 48 кГц), itag `141`/`140`/`139` (`141` = Premium наравне с `774`), интерактивный поповер качества (`#npBadge` аналог с `best`, `mbHour`, переключением «сейчас»), совместимость `DesktopDownloads` с AAC/MP4 | Зафиксировано решением владельца в [03-adr.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/03-adr.md#L3): основной WebM/Opus, обязательный fallback AAC/MP4 (без этого часть треков на Windows не играет). |
| **P1 — Focus/ML desktop & Host** | **R5** *(расширяет P10a/b)* | Пресеты `light`/`balanced`/`max` (overlap 1/2/4 + `denoise`), выбор `device` (`auto`/`gpu`/`cpu`), `low_load` (pacing + `BELOW_NORMAL` + `D3DKMT`), urgent fast-start, 1.25 с fade-off grace, worker-процесс с `UNLOAD_AFTER_S=300`, live-отчёт в Settings/Dev, перенос `MdxNative`/`XCoreHostBridge`/`XcoreHostSource`/`AnswererHostLink` в desktop, согласование `HostGrid` с пресетом overlap | P10a/b без R5 даёт лишь базовый 1-pass разделитель без настроек, контроля нагрузки/VRAM и диагностики. |
| **P1 — Повседневный Windows UX** | **R6** *(расширяет P6.3/P8)* | 6 настраиваемых глобальных хоткеев (включая Focus `Ctrl+Alt+V` и громкость ±5%) + `media_keys` + 150 мс дедуп с SMTC + best-effort регистрация без отката, UI выбора output-устройства, UI 10-полосного EQ с 7 пресетами + сохранение `eq_preset`/`eq_custom`, нативная DWM-рамка заголовка (`20`/`19`), динамический заголовок окна, `Ctrl+а` для поиска | Без R6 теряются ключевые привычки Windows-пользователя (медиаклавиши, Focus по хоткею, тёмная рамка, EQ/устройство). |
| **P1 — Установка и автообновление** | **R8a + R8b** *(расширяет P10c)* | **R8a:** Windows-установщик поверх `jpackage` app-image, `AppUserModelID = xMusic.Player`, ярлыки Start Menu/Desktop/Taskbar, `HKCU\...\Uninstall\xMusic`, тихий деинсталлятор и миграция legacy uninstall. **R8b:** `DesktopUpdater` (Ed25519, расписание старт/4 ч/600 с фокус, версионная структура + откат `ATTEMPT_GAP_S=120s` / `tries > 2`, `confirm_started`, `restart`/`quit_for_update` с сохранением `playing=true` и ожиданием mutex 60 с) | Без R8a/R8b невозможно заменить старый установленный Windows-клиент и безопасно доставлять обновления. |
| **P2 — Каталог, медиа, локальная библиотека** | **R4** | Лайк в строке трека с синхронизацией дубликатов, асинхронный repair метаданных очереди (артист/альбом/тайтл), allowlist/экранирование `open_link`, desktop `TrackVideo` + синхронизация клипа с `outputLatencyMs` + виджеты `#npHover`/`.artist-preview` *(видео-блок можно выделить в подэтап R4b)* | Заметный визуальный/функциональный паритет, но не блокирует прослушивание и базовую миграцию. |
| **P2 — Офлайн-библиотека** | **R7** | Выбор и сканирование пользовательской папки музыки (8 расширений, защита от symlink/junction/дублей имён), разделение smart-бюджета (500 МБ по умолчанию, 100 МБ–10 ГБ) и manual-файлов, декодирование локальных WAV/FLAC/MP3/OGG/M4A/AAC в `xcore`, точная замена членства в `groups` и удаление `history[vid]` при ручном `remove()` | Закрывает разрыв продуктовой семантики из [2026-12-27-astra-parity-audit.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-27-astra-parity-audit.md#L113-L118). |

**Опционально (P3 — не блокирует паритет ядра, делается по решению владельца):**
- **R9a — Discord Rich Presence** (`discord_enabled`, `discord_client_id`, `discord_show_instrumental`, именованный канал `\\.\pipe\discord-ipc-*`, кнопки/обложки/Focus-бейдж). Умеренный объём (~450–600 LOC на Kotlin/JNA без тяжёлых зависимостей), низкий риск.
- **R4b — Видео-клипы на десктопе** (`TrackVideo.desktop.kt`, `#npHover`, `clipSurface.sync`). Требует внешней медиа-зависимости на JVM (Media Foundation / JavaFX / VLCJ) и замера `output_latency_ms` в `xcore`.

**Осознанно вне скоупа (Out-of-Scope — не переносить в unified-ядро):**
- **R9b — PhoeCord integration** (рекомендуется **не переносить** — детали и оценка объёма в §3 R9b и §5.1).
- Все механизмы, обусловленные Python/pywebview-стеком (`ping`, `log_js`, `pywebview` local-URL/drop guard в основном окне, pip pin-installer в `updater.py`, legacy OAuth `oauth-token.bin`, пустой `yt-dlp` Python-пул как постоянный рантайм). Подробнее в §5.1.

---

## 2. Bugs, Risks & Edge Cases Found + Аудит таблиц Astra

### 2.1 Подтверждённые баги и риски в unified-коде (`HEAD c39cb07`)

#### А. Актуализация статусов P5–P7 Review IDs после merge W1, W4, W5
Строка 151 в [2026-12-27-astra-parity-audit.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-27-astra-parity-audit.md#L151) была написана до merge **W5** (`4b990b7`). Фактический статус на `HEAD c39cb07`:
- **Закрыты полностью:** **B2, L1, L2, L3, L5** (W5: реестр handle + `shared_ptr<SmtcState>` + `weak_ptr<CallbackContext>` + drain в [win_smtc_jni.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/win_smtc/src/win_smtc_jni.cpp) и [WindowsSmtcBridge.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/WindowsSmtcBridge.kt), `PowerDebounce` в [WindowsPowerEvents.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/WindowsPowerEvents.kt), квотирование argfile в [apps/desktop/build.gradle.kts](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/build.gradle.kts#L150-L209)), а также **L6, M12** (W1: [DesktopTestBroker.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopTest/kotlin/win/milmanart/xmusic/desktop/DesktopTestBroker.kt), [DesktopConnect.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopConnect.kt#L94-L113)).
- **Сломано/недоподключено на `main` до merge W8 (критичный стык!):**
  1. **H1 (регрессия на `main` прямо сейчас):** W5 перевёл `WindowsPowerEvents.isSupported` в семантику «работает сейчас» (`false` до `start()`), но [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt#L227) по-прежнему проверяет `if (integration.powerEvents.isSupported)` перед `start()` — монитор сна **никогда не запускается**.
  2. **M6:** [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt#L146-L156) и [L400-L402](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt#L400-L402) всё ещё зовут старые `restoreIfIdle`/`saveCurrent` вместо W4 `restorePending`/`saveCurrentSerial`.
  3. **M7 (хвост):** [Main.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt#L149) создаёт `DesktopGraph` синхронно внутри `remember` на EDT.
  4. **M8:** [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt#L257-L260) при power-resume зовёт `player.retryAudioDevice()`, который в [Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L240-L248) безусловно ставит `wantPlay = true` и вызывает `engine.play(15)` (автозапуск паузированного трека после сна!).
- **Открыты (ожидают W2/W3/W6/W7/W8):** **B1, H2–H9, M1–M5, M9–M11, L4** (в т.ч. английские строки трея в [Main.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt#L252-L253) и приоритет сырого английского `state.message` над локализованным `ReasonCode` в [CapabilityUi.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/CapabilityUi.kt#L151-L168)).

#### Б. Новые баги и архитектурные риски (сверх W1–W8, адресны в R0–R8)
1. **Gapless-предзагрузка обходит `repeat="one"` и `shuffle=true` (R2):** [Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L1858-L1872) (`maybePreload`) всегда ставит `engine.setNext(queue[index + 1])`; [engine.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/engine.cpp#L521-L543) бесшовно переключается и шлёт `XC_EV_TRACK_CHANGED`; [Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L2196-L2216) прямо делает `index = it.index + 1`, полностью минуя ветки повтора и шаффла. *(Примечание: проверка показала, что и в старом [player.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/player.py#L294-L301) `_sync_roles` имел аналогичный дефект — в R2 его следует закрыть окончательно.)*
2. **Кнопка «Далее» в UI отключена при `repeat="all"` / `shuffle=true` на последнем треке (R2):** [NowPlayingPane.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/NowPlayingPane.kt#L322) и [PlayerBar.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L284) проверяют только `ui.index + 1 < ui.queue.size`.
3. **Нет тормоза последовательных ошибок (R2):** [Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L1745-L1750) при сбое резолва бесконечно перескакивает вперёд каждые 2.5 с; фатальные не-логиновые ошибки `StreamLoader` ([L1813-L1825](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L1813-L1825)) могут только показать тост без остановки/перехода.
4. **SMTC публикует удалённое воспроизведение в Windows (R0/R6):** [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt#L215) и [DesktopIntegration.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopIntegration.kt#L297-L314) отправляют метаданные в системный SMTC даже при `ui.remoteDevice != null`, тогда как старый [app.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/app.py#L467-L473) очищает SMTC при remote-воспроизведении (управлять телефоном через системный медиа-флайаут ПК не предполагалось, если не решено иначе).
5. **Хардкод мобильных `ChoiceOrigin` в общем `Player` (R0):** [Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L800) (`800, 811, 856, 867, 1710, 1947, 2120, 2180, 2211`) прописывает `PHONE_LOCAL`/`PHONE_TO_PC`/`PC_REMOTE` жёстко, что искажает веса и телеметрию на десктопе.
6. **Отсутствуют desktop-версии нативных мостов Focus/Host (R5):** `MdxNative.kt` и `XCoreHostBridge.kt` лежат только в `audio/src/androidMain/...`, а `XcoreHostSource.kt` и `AnswererHostLink.kt` — только в `offload/src/androidMain/...`, хотя [xcore_jni_desktop.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/desktop/xcore_jni_desktop.cpp) уже экспортирует все 36 JNI-функций (`mdxForward`, `mdxInverse`, `hostTrackCreate/Decode/Evict`).
7. **Нет silent-device watchdog и `output_latency_ms` на Windows в `xcore` (R2/R4/R6):** [engine.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/engine.cpp#L762) возвращает `-1`, а [L799](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/engine.cpp#L799) проверяет только `!ma_device_is_started(&dev_)`, не отслеживая зависший WASAPI-поток, где `data_cb` молчит >3 с.
8. **Хардкод `premium = (itag == 774)` и «Opus only» (R3):** [Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt#L629) не считает `itag 141` (AAC 256) Premium-потоком; [Models.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/Models.kt#L176) зашивает `"Opus $kbps"`; [InnerTube.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/InnerTube.kt#L715) отсеивает всё кроме `audio/webm`.
9. **`InnerTube` передаёт локализованный `hl` вместо `en` для каталога (R2/R4 риск):** в старом [ytmusic.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/providers/ytmusic.py#L147-L151) намеренно зафиксирован `language="en"` — иначе YouTube локализует имена артистов и ломает разбор строк статистики/фильтров поиска. Стоит проверить регрессионными фикстурами в unified при `Lang.current == "ru"`.
10. **Отсутствует `UpdateCard` текст для desktop-установщика (R8b):** [UpdateCard.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/UpdateCard.kt#L71-L74) для `State.PERMISSION` прямо ссылается на настройки Android.

---

### 2.2 Проверка таблиц Astra на ошибки, уточнения и пропуски

В целом 5 таблиц в [2026-12-27-astra-parity-audit.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-27-astra-parity-audit.md) точны по подсчётам (**28 публичных полей `Settings`**, **73 публичных метода `Api`**) и корректны по ссылкам на строки. Однако при проверке по коду найдены следующие **пропуски и неточности**, которые следует добавить в таблицы:

#### А. Уточнения к существующим строкам Astra
1. **Таблица 5, строка 151 (P5–P7 review IDs):** устарела относительно `HEAD c39cb07` — W5 (`4b990b7`) закрыл **B2, L1, L2, L3, L5**; **H1** и **M6/M7/M8** перешли в состояние «адаптер готов, ждёт проводки W8».
2. **Таблица 3, строка 102 (`premium` itags):** отмечено только `774`, хотя старый [ytmusic.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/providers/ytmusic.py#L43-L48) и [decoder.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/audio/decoder.py#L46-L66) считают Premium **оба** `774` (Opus 256) и `141` (AAC 256).
3. **Таблица 5, строка 148 (`discord_rpc.py`):** стоит уточнить, что при паузе старый клиент **очищает** присутствие (не показывает паузу, несмотря на наличие ассета `paused.png` в `discord_app.json`), использует `glob` по `\\.\pipe\discord-ipc-*` без пробного open/close (критично для одноразового канала Discord Phoenix), добивает 1-символьные строки U+2009 и подставляет HTTPS CDN URL для встроенных бейджей (`https://xmusic.milmanart.win/focus.png`).
4. **Таблица 1, строка 18 (`eq_custom` + `eq_preset`):** в старом [app.js](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/ui/app.js#L1494-L1527) при перетаскивании любого ползунка на встроенном пресете остальные 9 полос копируются из этого пресета в `custom` (с debounce 120 мс), а в [settings.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/settings.py#L108-L109) есть миграция устаревшего `audio_quality = "normal"` → `"auto"`.
5. **Таблица 1, строка 35 (`language`):** в старом desktop смена языка требовала рестарта (баннер «Перезапустить»), в unified (`Lang.current`) — **живая перерисовка без перезапуска** (улучшение, но локализация трея всё ещё ждёт W8).
6. **Таблица 5, строка 142 (`smtc.py`):** в старом `smtc.py` **не было** миниатюры, timeline и seek — unified `win_smtc` уже превосходит старый клиент по возможностям, но нуждается в remote-guard (R0) и 150 мс дедупе с хоткеями (R6).

#### Б. Полностью пропущенные в таблицах Astra сущности и поведения (дополнительные строки)

| Область / файл в `old/xmusic-desktop` | Что пропущено в таблицах Astra | Состояние в unified / целевой пакет |
|---|---|---|
| **Установщик C# и релиз-пайплайн** (`tools/installer/csharp/{Program,Bridge,Payload,FolderPicker}.cs`, `setup_ui.html`, `build_installer.py`, `tools/release.py`) | Весь однофайловый `.NET 4.8 + WebView2` установщик/деинсталлятор с PE-трейлерами (`XMSETUP1`/`XMUNIN01`), минимальной UAC-подготовкой ACL (`--prepare <root> <sid>`), выбором диска, откатом `.xmusic-bak-*`, установкой `DenoLand.Deno` через `winget`, тихим деинсталлятором и подписанием `setup.json` (`xmusic-setup-v1\n`) + `latest.json` (Ed25519). | Missing → **R8a / R8b** (заменить/совместить с `jpackage` + тонким лаунчером/установщиком). |
| **Hover-карточка видео на плеере (`#npHover`)** ([app.js](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/ui/app.js#L1985-L2067)) | При наведении/фокусе на обложку/название в нижней панели через 190 мс открывается карточка с беззвучным синхронным клипом. | Missing → **R4 (подэтап R4b, опционально)**. |
| **Hover-карточка артиста (`.artist-preview`)** ([app.js](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/ui/app.js#L1900-L1983)) | При наведении на имя артиста через 230 мс показывается карточка с портретом, слушателями, биографией или «Популярное · 3 трека». | Missing → **R4**. |
| **Синхронизация видеоклипа с `outLatency`** ([app.js](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/ui/app.js#L1681-L1710), [engine.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/audio/engine.py#L290-L302)) | Расчёт `outLatency = stream + eq + ring`, подстройка `playbackRate` (`0.8..1.25`) при дрейфе `0.03..0.6 с` и адаптивный `lead` (`0.05..1.0 с`) при seek >0.6 с. | Missing (`output_latency_ms = -1` на Windows) → **R4b + P6.3/P8**. |
| **Блок «Об исполнителе» на странице трека** ([app.js](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/ui/app.js#L1926-L1944)) + **ленивые тексты** (`IntersectionObserver`, [L1753-L1790](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/ui/app.js#L1753-L1790)) | Внутри экрана трека встроены топ-3 трека + топ-3 альбома артиста (`showTrackArtistHighlights`), а тексты/субтитры грузятся только при докрутке. | Partial (в `PlayerBar.kt` есть переход к артисту и вкладка текста, но нет встроенных хитов/альбомов) → **R4**. |
| **Контекстное меню по ПКМ и 480 мс long-press** (`openSongMenu`, `openTileMenu`, `COPYABLE`, [app.js](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/ui/app.js#L168-L290)) | Единое контекстное меню на строках треков, плитках и заголовках плеера/страниц. | Partial (в unified — кнопка `⋯` / диалог действий; нет нативного ПКМ-меню на строках/плитках/заголовках) → **R4 / R6**. |
| **Автосвязывание Connect в окне входа YouTube** (`_connect_auto_link`, [app.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/app.py#L755-L855)) | После получения `__Secure-3PAPISID` то же окно WebView2 проходит OIDC `prompt=none` (12 с) → `prompt=consent` (180 с) → откат в системный браузер при `disallowed_useragent`/`/signin/rejected`, и перепривязывает Connect при смене `google_sub`. | Missing → **R1**. |
| **3-слойный seekbar (`#seekInst`) и динамический заголовок окна** ([app.js](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/ui/app.js#L1628)) | Отрисовка до 64 сегментов готового инструментала на полосе прогресса; `document.title = "$title — $artist"`. | Partial (`SeekRow` в unified не рисует разрывные сегменты Focus; `Main.kt` ставит статический `title = "xMusic"`) → **R5 / R6**. |
| **Поиск: продвижение `Видео` выше `Песни` (`topHit`)** ([app.js](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/ui/app.js#L793-L810)) + **`Ctrl+а` на русской раскладке** ([L2475](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/ui/app.js#L2475)) | При совпадении ≥60% токенов запроса с первым видео полка Видео поднимается над Песнями; шорткат поиска работает и в RU-раскладке. | Missing → **R4 / R6**. |
| **Focus fade-off grace 1.25 с** ([player.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/player.py#L742-L769)) и **FIFO-курсор `play_next`** ([L707-L717](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/player.py#L707-L717)) | Задержка остановки рендера Focus на 1.25 с, чтобы 1.0 с плавный кроссфейд не ушёл в тишину; повторные `play_next` вставляют треки в порядке добавления, а не в обратном. | Missing / проверить `Player.playNext` → **R2 / R5**. |
| **Встроенный `truststore` системных сертификатов Windows** ([app.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/app.py#L141-L143)) | Поддержка корпоративных/антивирусных корневых сертификатов Windows. | **Done** (`configureWindowsTrustStore()` в [Main.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt#L128) — добавить строку как закрытую!). |
| **Паритетная проверка «чего НЕ БЫЛО в старом клиенте»** | В `old/xmusic-desktop` **отсутствовали**: drag-and-drop перестановка очереди, история/подсказки поиска, регулировка громкости колесом мыши над слайдером, системный трей (в unified трей уже **сверх** паритета). | Не требовать в рамках паритет-приёмки. |

---

## 3. Detailed Actionable Plan — Acceptance Packages R0..R9

Ниже приведены самодостаточные приёмочные пакеты **R0..R9** (с разбивкой R8a/R8b и R9a/R9b). Они **не дублируют** уже специфицированные W1–W8 и P5–P10, а явно опираются на них и закрывают ровно остаточный разрыв.

---

### R0 — Персонализация (desktop-профиль), безопасность, SMTC-границы и закрытие хвостов W1–W8

- **Приоритет:** P0 (делать сразу после merge W2, W3, W6, W7, W8).
- **Зависимости:** W1–W8 должны быть смержены в `main`.
- **Цель:** Устранить мобильные перекосы в общей персонализации/плеере на десктопе, не допускать публикацию чужого remote-воспроизведения в системный SMTC, обеспечить строгую локализацию capability-статусов.
- **Файлы unified-репозитория:**
  - [Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt)
  - [MoodPriorV2.kt](file:///C:/Users/milma/RiderProjects/xMusic/personalization/src/commonMain/kotlin/win/milmanart/xmusic/personalization/MoodPriorV2.kt) *(внимание: это copy-файл в `sync-mobile.ps1` — использовать аддитивный desktop-скоринг или согласованное изменение с синхронизацией!)*
  - [DesktopPersonalizationService.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopPersonalizationService.kt)
  - [DesktopIntegration.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopIntegration.kt)
  - [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt)
  - [CapabilityUi.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/CapabilityUi.kt) *(проверить хвост L4 после W7)*
- **Конкретные задачи и сигнатуры:**
  1. **Параметризация `ChoiceOrigin` в `Player`:** добавить конструкторный параметр `private val hostDeviceKind: ChoiceDeviceKind = ChoiceDeviceKind.PHONE` (enum `PHONE`, `PC` в `:player` или `:personalization`). Вынести helper `private fun localOrigin(remote: Boolean): ChoiceOrigin` → для `PC`: локальные действия пишут `ChoiceOrigin.PC_LOCAL`, удалённые с телефона `ChoiceOrigin.PHONE_TO_PC`, а в `DesktopGraph.kt` передавать `ChoiceDeviceKind.PC`. Заменить все 9 жёстких мест (`800, 811, 856, 867, 1710, 1947, 2120, 2180, 2211`).
  2. **Desktop-контекст для `MoodPriorV2`:** не ломая `sync-mobile.ps1 -Mode Check` (если `MoodPriorV2.kt` остаётся copy-файлом), либо добавить в `:personalization` отдельный desktop-вызов `MoodPriorV2.score(input, deviceType = "desktop", focusActive = ...)` (если sync обновляется с Android), либо передавать `isDesktop` через существующую точку вызова `HomeSessionCoordinator` с фикстурами весов из `old/xmusic-desktop/xmusic/personalization.py:726ff` (без commute-бонуса и с live Focus prior).
  3. **SMTC remote-guard:** в `DesktopIntegration.mediaSessionState(ui: PlayerUi, pr: ProgressUi): MediaSessionState?` возвращать `null` (очистка SMTC), когда `ui.remoteDevice != null` (или при явном флаге `allowRemoteSmtc = false`), чтобы Windows media flyout не перехватывал управление чужим устройством и не показывал ложный локальный статус.
  4. **Проверка закрытия H1/M6/M7/M8/L4 после W8:** убедиться, что `DesktopGraph` больше не проверяет `powerEvents.isSupported` до `start()`, не вызывает `retryAudioDevice()` на power-resume, `CapabilityUi.capabilityStatusText` отдаёт локализованный текст по `ReasonCode` без сырых английских строк.
- **Критерии приёмки и тесты:**
  - `PlayerDesktopOriginTest`: локальный клик на desktop пишет `ChoiceOrigin.PC_LOCAL` в `ChoiceTracker`, передача на телефон — `PC_TO_PHONE`.
  - `MoodPriorDesktopFixtureTest`: сравнение ранжирования чипов на фикстуре с эталонным `old/xmusic-desktop` (без мобильного commute-перекоса).
  - `DesktopIntegrationOsTest`: при `ui.remoteDevice = "Pixel"` `mediaSessionState` возвращает `null` и вызывает `bridge.clear()`.
- **Риски:** затрагивание copy-файлов (`MoodPriorV2.kt`, `HomeSessionCoordinator.kt`) потребует соблюдения контракта `tools/sync-mobile.ps1 -Mode Check` — проверять перед коммитом.

---

### R1 — YouTube/Google вход, аккаунт, Premium-проба, 401 и E2EE QR (`yt.sync.*`)

- **Приоритет:** P0 (расширяет и детализирует фазу **P9**).
- **Зависимости:** P5, W1–W8.
- **Цель:** Полный паритет аутентификации YouTube Music и Google Connect на Windows: вход через защищённое окно и/или QR с телефона, отображение YouTube-аккаунта (имя, фото, статус Premium), независимая проба Premium, обработка 401 без разрыва Connect, JS-решатель для Premium `774`/`141`.
- **Файлы unified-репозитория:**
  - `net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/`: [InnerTube.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/InnerTube.kt), [Models.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/Models.kt)
  - `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/`: новые `DesktopJsSolver.kt`, `DesktopGoogleAuth.kt`, `DesktopYouTubeAuth.kt`, `DesktopYtSyncHost.kt`, [DesktopSecretStore.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopSecretStore.kt) (использовать уже готовый `DesktopSecretStores.youtubeSession(profileDir)`!), [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt), [Main.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt)
  - Опционально (для прямого YouTube-входа на Windows без телефона): мини-утилита `native/win_auth_webview/` (C++/Win32 WebView2, ~300 LOC, запускается как отдельный изолированный helper-процесс, отдаёт cookies через stdout/pipe и завершается, профиль InPrivate/удаляется сразу).
  - `ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/`: [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt), [ConnectViews.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/ConnectViews.kt), [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt)
- **Конкретные задачи и сигнатуры:**
  1. **YouTube `accountInfo()` и `probePremium()` в `:net`:**
     - В `Models.kt`: `data class YouTubeAccount(val name: String, val photoUrl: String?, val premium: Boolean? = null)`.
     - В `InnerTube.kt`:
       - `suspend fun accountInfo(): YouTubeAccount?` (вызов `account/account_menu` с `SAPISIDHASH`, кеш до смены cookie).
       - `suspend fun probePremium(probeVideoId: String = "rrTMQweIUzs"): Boolean` — резолвит probe-трек с `preferMaximum = true`, возвращает `true` если найден `itag 774` или `141` (`premiumState: StateFlow<Boolean?>`, обычные треки только повышают до `true`, никогда не роняют в `false`).
       - `@Volatile var onUnauthorized: (() -> Unit)? = null` — в `remix()` при HTTP `401` на авторизованном вызове вызывать `onUnauthorized?.invoke()`.
  2. **Хранение YouTube cookies (`DesktopYouTubeAuth.kt`):**
     - Использовать существующий `DesktopSecretStores.youtubeSession(profileDir)` (`secrets/youtube.v1.dpapi`, отдельная DPAPI entropy от Connect).
     - `class DesktopYouTubeAuth(store: SecretStore, yt: InnerTube, connect: DesktopConnect?)`:
       - `val account: StateFlow<YouTubeAccount?>`
       - `val loginState: StateFlow<YouTubeLoginState>` (`Idle`, `Open`, `Error(msg)`)
       - `suspend fun restoreOnStart()`: загружает cookies → `yt.setCookie(...)` → фоново обновляет `accountInfo()` и `probePremium()`.
       - `fun onSessionExpired()`: очищает **только** YouTube cookies (`store.clear()`, `yt.setCookie(null)`), не разрывая Connect, и шлёт локализованное событие «Вход слетел — войдите снова».
       - `suspend fun signOutAll()`: очищает YouTube cookies **и** вызывает `connect?.signOut()` (полный выход, как `app.py:868-875`).
  3. **Вход в YouTube (два взаимодополняющих пути):**
     - **Путь A — E2EE QR `yt.sync.*` (`DesktopYtSyncHost.kt`):** реализовать `onShowYtSyncQr` / `onRefreshYtSyncQr` / `onCloseYtSyncQr` (и приём с телефона, и отдачу с ПК) поверх уже готовых `ConnectClient.ytSync*` + `Qr.kt` + `YtSyncShowSheet` ([App.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt#L1099-L1115)). Работает без WebView2 и без Deno для самого входа!
     - **Путь B — Защищённое WebView2-окно входа (`native/win_auth_webview`):** отдельный процесс с InPrivate WebView2 (без JS-моста, allowlist хостов `*.google.<tld>` и `*.youtube.com`, таймаут 30 мин, защита от повторного открытия — re-focus существующего окна). По появлению `__Secure-3PAPISID` на `music.youtube.com` считывает cookies для `.youtube.com` и **в том же окне** опционально выполняет `_connect_auto_link` (OIDC `prompt=none` 12 с → `prompt=consent` 180 с → fallback в системный браузер на `disallowed_useragent`/`/signin/rejected`, перепривязка Connect при смене `google_sub`).
  4. **Google OIDC loopback (`DesktopGoogleAuth.kt`):**
     - Поддержать оба режима как в [google_signin.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/connect/google_signin.py#L1-L256): конфиг `google_oauth.json` (`web_client_id`, опционально `desktop_client_id`, порты `53682..53684`). При наличии `desktop_client_id` — Auth Code + PKCE (`S256`), иначе `implicit` (`response_type=id_token`, JS-POST на `/done` с `Cache-Control: no-store`, `Referrer-Policy: no-referrer`, проверкой `state`, `nonce` и `aud == cid`).
     - Передать `onGoogleSignIn` (с отменой `cancel()` и обработкой `connect_delete_account` / смены аккаунта) в `App(...)`.
  5. **Desktop `JsChallengeSolver` (`DesktopJsSolver.kt`):**
     - Реализовать [JsChallengeSolver](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/JsChallengeSolver.kt#L7-L14) поверх постоянного изолированного процесса `deno run --no-prompt --no-remote --no-lock --node-modules-dir=none --no-config --no-npm --allow-read=<ejs>,<worker>` со скриптом `_solver_worker.js` + `yt_dlp_ejs` (LRU на 4 плеера, таймаут 20 с с `destroyForcibly()`, лимит буфера 16 МБ / 1 МБ, поиск `deno.exe` в `<install>/tools`, `<profile>/tools`, `PATH`, `WinGet\Links`). Передать в `InnerTube(..., jsSolver = desktopJsSolver)` в [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt#L564).
  6. **UI аккаунта (`App.kt`, `Pages.kt`, `ConnectViews.kt`):** отображать имя/аватар/статус Premium YouTube в шапке Настроек / нижней зоне боковой панели (аналог `.rail-foot #accountBtn`), отдельно от Connect-профиля, и корректно переводить `YOUTUBE_SIGN_IN → Ready`.
- **Критерии приёмки и тесты:**
  - `DesktopGoogleAuthTest`: loopback PKCE и `implicit` (`/done`, проверка `state`/`nonce`/`aud`, отмена, занятый порт `53682` → `53683`).
  - `DesktopYouTubeAuthTest`: DPAPI round-trip, 401 чистит YouTube без разрыва Connect, `signOutAll` чистит оба; `probePremium` с мок-ответом (`774`/`141` → `true`, только `251` → `false`, обычный UGC-трек не сбрасывает `true`).
  - `DesktopJsSolverTest`: мок-воркер отвечает, таймаут 20 с убивает зависший процесс, отсутствие `deno` деградирует чисто без краша.
  - `DesktopYtSyncTest`: E2EE AES-256-GCM раунд-трип `yt.sync.req/res/ack` через loopback-брокер.
- **Риски:** бинарник `deno.exe` (~100 МБ) увеличивает дистрибутив — в R8a рекомендуется либо ставить его через `winget`/`tools` опционально (как делал `xMusicSetup.exe`), либо упаковывать отдельно и честно показывать в `CapabilityRegistry`, что без `deno` недоступен только Premium `774`/auth-потоки.

---

### R2 — Плеер, резолвер, радио, yield/take и надёжность воспроизведения

- **Приоритет:** P0.
- **Зависимости:** W4, W8 (для консистентного `Player.kt` без конфликтов).
- **Цель:** Убрать подтверждённые поведенческие баги плеера и восстановить недостающую логику резолвера и Connect-передачи.
- **Файлы unified-репозитория:**
  - [Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt)
  - [StreamLoader.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/StreamLoader.kt)
  - [QueueWindow.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/QueueWindow.kt)
  - [InnerTube.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/InnerTube.kt)
  - [AudioQualityPolicy.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/net/AudioQualityPolicy.kt) *(факт. путь `net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/AudioQualityPolicy.kt`)*
  - [engine.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/engine.cpp)
  - [PlayerBar.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt), [NowPlayingPane.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/NowPlayingPane.kt)
- **Конкретные задачи и сигнатуры:**
  1. **Gapless + `repeat="one"` / `shuffle` fix (`Player.kt`):**
     - В `maybePreload()` (`L1858-L1881`) определять **следующий трек по фактическому правилу перехода** `nextIndexForAutoAdvance(u): Int?`: при `repeatMode == "one"` не ставить `engine.setNext(...)` (либо ставить `null`, чтобы `XC_EV_TRACK_ENDED` перезапустил текущий); при `shuffleOn` заранее выбрать детерминированный `plannedShuffleNext` и предзагружать именно его; при `repeatMode == "all"` на последнем элементе предзагружать `index = 0`.
     - В обработчике `EngineEvent.TrackChanged` (`L2196-L2216`) сверять `event.trackId` с `nextSlot.trackId` и переводить `index` на `nextSlot.queueIndex`, а не слепо `index + 1`. При смене `repeatMode`/`shuffleOn` сбрасывать `dropNext()` и пересчитывать предзагрузку.
     - В [NowPlayingPane.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/NowPlayingPane.kt#L322) и [PlayerBar.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L284): `canNext = ui.index + 1 < ui.queue.size || ui.repeatMode == "all" || (ui.shuffleOn && ui.queue.size > 1)`.
  2. **Тормоз после 3 ошибок подряд (`MAX_FAILED_IN_ROW = 3`):**
     - Добавить счётчик `private var failedInRow = 0` в `Player.kt` (сброс в `0` при успешном старте воспроизведения/ручном выборе).
     - В `startAt` и фатальном не-логиновом callback `StreamLoader`: инкрементировать `failedInRow`; если `< 3` и есть следующий трек — отложенный переход (2.5 с), иначе остановка с понятным состоянием ошибки в `PlayerUi.error`.
  3. **Мгновенная смена качества (`requality(now: Boolean)`):**
     - Добавить `fun setQuality(q: Quality, applyNow: Boolean = false)` в `Player.kt`.
     - При `applyNow == false` (настройка в «Звук») — текущее поведение (`dropNext()`).
     - При `applyNow == true` (поповер качества и входящая Connect-команда `set_quality` в `Player.kt:2034-2045`) — сохранить `posMs = currentCursorMs()` и `wasPlaying = wantPlay`, закрыть `cur` и `next`, переоткрыть текущий трек с новым `Quality` в той же позиции и состоянии (если воспроизведение удалённое — отправить Connect `set_quality`).
  4. **Ховер-прогрев (`warm`) и кеш потоков (`InnerTube.kt` + `Player.kt`):**
     - В `InnerTube.kt`: LRU-кеш `streamCache` (до 40 записей, TTL 20 мин или 30 с при signed-in `HIGH` fallback без 774/141) + дедупликация одновременных запросов по `(videoId, tier)` через `CompletableDeferred` (аналог `_inflight` в `ytmusic.py`).
     - `fun warm(videoId: String)` в `Player.kt` / `InnerTube.kt` с одиночным семафором (`Semaphore(1)`, non-blocking tryAcquire — если уже греется другой трек, пропускаем).
  5. **Радио-контекст, `generation` и `yield`/`take` (`Player.kt`, `QueueWindow.kt`):**
     - Разрешить автопродление радио при приближении к концу **любой не-offline очереди** (`queueContext != "downloads"`), сохраняя `radioGeneration: Long` (инкремент при каждом `playSong`/`playQueue`/`set_queue`) чтобы поздний ответ радио не дописывался в новую очередь.
     - Передавать `context` (`queueContext`) в `publishState` (`L681`) и `handleConnectYield` (`L2135`), и сохранять его в `set_queue` (`L1994`).
     - В `handleConnectTake` (`L2143-L2183`): если трек из состояния брокера отсутствует в присланной очереди, синтезировать однотрековую очередь из `state.track` (как `player.py:1055-1065`) вместо молчаливого `return false`.
     - В `QueueWindow.kt`: добавить проверку лимита `200_000` байт JSON при сохранении минимального окна (и обрезку раздутых метаданных, чтобы не ломать 20-трековый минимум).
     - Проверить и при необходимости довести `playNext` до FIFO-курсора (`nextInsertAt` привязанный к текущему треку, как `player.py:707-717`).
  6. **Устойчивость резолвера и буферизации (`InnerTube.kt`, `Player.kt`, `engine.cpp`):**
     - Расширить `ClientHealth` (3 сбоя → 30 мин cooldown) на **гостевые** клиенты (`VISIONOS`, `ANDROID_VR`, только на транспортные/пустые ошибки, не на geo/age-блокировку).
     - В `adWaitMs()` ([InnerTube.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/InnerTube.kt#L792-L815)): добавить проверку `offsetStartMilliseconds == 0` в `adTimeOffset`, сохраняя потолок `30_000 ms`.
     - В `Player.kt:2255` (`EngineEvent.Buffering`): считать последовательные события `buffering == 1` на текущем треке и при `>= 2` вызывать `netSpeed.stall()` (как `player.py:481-484`).
     - В `native/xcore/src/engine.cpp:799` (`housekeeping_locked`): добавить **3-секундный silent-callback watchdog** — если `running_` и `!pub_silent_`, но `sh_->gen` не растёт >3000 мс, закрыть и переоткрыть аудиоустройство (с ограничением backoff, чтобы не зациклиться при битом драйвере).
- **Критерии приёмки и тесты:**
  - `PlayerRepeatShuffleGaplessTest`: 3-трековая очередь с предзагруженным `next`: при `repeat="one"` трек повторяется (не перескакивает на `index+1`); при `shuffle=true` переходит на выбранный shuffle-индекс; при `repeat="all"` на последнем треке бесшовно переходит на `0`.
  - `PlayerFailureBrakeTest`: 4 битых трека подряд → ровно 3 попытки и остановка с `ui.error != null`.
  - `PlayerRequalityNowTest`: `setQuality(LOW, applyNow = true)` переоткрывает текущий трек в той же позиции (`±200 ms`) и сохраняет `playing`; `applyNow = false` оставляет текущий слот нетронутым.
  - `PlayerRadioAndTakeTest`: radio продлевает не-downloads плейлист, отбрасывает устаревший `radioGeneration`, `take` без очереди синтезирует трек из state.
  - `InnerTubeHealthAndAdTest`: 3 ошибки гостевого клиента включают 30-мин cooldown; `offsetStartMilliseconds == 0` корректно распознаётся; `warm()` дедуплицирует одновременный `stream()`.
  - `xcore_tests`: тест silent-watchdog на mock-счётчике `gen`.
- **Риски:** синхронизация `Player.kt` с `apps/android` (изменения общие, поэтому обязательны тесты обоих хостов и прогон `:player:desktopTest :apps:android:testDebugUnitTest`).

---

### R3 — AAC/MP4 fallback в `xcore`, загрузки, бейджи и поповер качества (ADR-008)

- **Приоритет:** P1 (прямое решение владельца в [03-adr.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/03-adr.md#L3): **WebM/Opus основной, AAC/MP4 fallback**).
- **Зависимости:** R2 (для `requality(now=True)` и `StreamInfo`), P6.3 желательно раньше, но не строго.

#### Архитектурный выбор декодера AAC/MP4 для `xcore`
Сравнение вариантов для `native/xcore`:
- **Рекомендуемый вариант — встроенный ISO-BMFF (MP4/fMP4) демуксер (~350–450 LOC C++17) + Windows Media Foundation AAC MFT (`CLSID_CMSAACDecMFT` / `mfplat.dll`, `mfuuid.lib`) на Windows (+ `AudioToolbox` на Apple и `AMediaCodec` на Android в будущем) + встроенный в `miniaudio.h` `ma_resampler` (уже скомпилирован!).**
  - **Почему это лучший выбор:**
    1. **Нулевые сторонние GPL/LGPL-зависимости и 0 МБ роста бинарника** (в отличие от FFmpeg ~30–50 МБ и лицензионных рисков LGPL/патентов AAC). Media Foundation входит в Windows 10/11 и лицензирован Microsoft.
    2. **Полное сохранение архитектуры `ByteStore` → `DemuxDecoder` → `PcmStore(48 kHz)`:** `ByteStore` продолжает качать разреженные 256 КБ страницы по HTTP Range; наш MP4-демуксер читает `ftyp`/`moov`/`sidx`/`moof`/`mdat` прямо из `ByteStore` (абсолютно аналогично `webm.cpp`), вычисляет `need_from`/`need_to` и `cues` (из `sidx` для fMP4 DASH YouTube или `stsz`/`stco`/`stsc`/`stts` для обычного M4A из R7!), подаёт сырые AAC-access-units в MFT, а выходной PCM (обычно 44.1 кГц float/s16) прогоняет через `ma_resampler` в **48 кГц stereo s16** прямо в `PcmStore`.
    3. **Seek, gapless и латентность:**
       - *Seek:* MP4 `sidx` (у DASH YouTube itag 141/140/139 всегда есть `sidx` в начале файла!) или `stss`/`stts` даёт точное смещение байтов; при seek декодер сбрасывает MFT (`MFT_MESSAGE_COMMAND_FLUSH`) + `ma_resampler_reset()`, делает preroll 2 AAC-фреймов (2048 сэмплов ≈ 46 мс) и обрезает ровно до целевого 48 кГц сэмпла — точность и скорость идентичны Opus.
       - *Gapless:* парсим `elst` (edit list) / `iTunSMPB` encoder delay (~1024–2112 сэмплов) и `media_duration`, дожимаем хвост `ma_resampler` в конце потока и ставим точный `orig.set_end(exact_end_48k)` — `engine.cpp` делает бесшовный переход в `data_cb` без единого щелчка.
       - *Латентность:* декодирование и ресемплинг целиком идут на фоне в `decoder`-потоке, `data_cb` по-прежнему читает только готовые 48 кГц страницы из `PcmStore` → **+0 мс к аудио-латентности и 0 аллокаций в `data_cb`**.
       - *Совместимость с Focus/Offload:* `orig_read()` отдаёт чистый 48 кГц PCM — **локальный Focus на ПК работает с AAC-треками автоматически!** Для WebRTC-офлоада `FocusHostCore` по-прежнему предпочитает WebM/Opus (и проверяет `container == "webm"`); для AAC-трека клиент использует локальный Focus или переоткрывает Opus, если доступен.
- **Альтернатива (отклонена как основная, допустима только как кроссплатформенный запас):** `FFmpeg/libav` — слишком тяжёлая поставка, сложная сборка под MSVC/NDK/Apple и юридические/патентные нюансы распространения AAC-декодера; `fdk-aac` — нестандартная лицензия (несовместима с рядом сторов).

#### Файлы unified-репозитория
- `native/xcore/`:
  - `src/demux_decoder.h` *(новый интерфейс)*
  - `src/mp4_demux.h`, `src/mp4_demux.cpp` *(новый ISO-BMFF парсер: `ftyp`, `moov`/`trak`/`mdia`/`minf`/`stbl`/`esds`, `elst`, `sidx`, `moof`/`traf`/`trun`, `mdat`)*
  - `src/aac_mf_decoder.cpp` *(новый Windows Media Foundation MFT декодер + `ma_resampler` → 48 кГц)*
  - [track.h](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/track.h), [track.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/track.cpp) *(магический sniff в `try_header_locked`: EBML `0x1A45DFA3` → `WebmOpusDecoder`; `ftyp`/`styp`/`sidx` → `Mp4AacDecoder`)*
  - [CMakeLists.txt](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/CMakeLists.txt) *(на `WIN32` динамическая загрузка `mfplat.dll` или линковка `mfplat`/`mfuuid`)*
- `:net`:
  - [AudioQualityPolicy.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/AudioQualityPolicy.kt): расширить лестницы itag с приоритетом Opus → AAC fallback (`HIGH = [774, 141, 251, 140, 250, 249, 139]`, `NORMAL = [251, 140, 250, 249, 139, 774, 141]`, `LOW = [250, 249, 139, 251, 140]`), добавить `val PREMIUM_ITAGS = setOf(774, 141)`.
  - [InnerTube.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/InnerTube.kt#L715): принимать `audio/webm` и `audio/mp4` (когда платформа поддерживает AAC — флаг `allowAacMp4: Boolean`, `true` на Windows после инициализации MFT), добавить `IOS_PRODUCER` (или аналог) в fallback-цепочку при недоступности Opus, вычислять `best: BestStreamInfo` (лучший формат среди всех найденных для бейджа).
  - [Models.kt](file:///C:/Users/milma/RiderProjects/xMusic/net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/Models.kt#L160-L176): расширить `StreamInfo`: `codec: String` (`"opus"`/`"aac"`/`"offline"`/и т.д.), `container: String` (`"webm"`/`"mp4"`/и т.д.), `sampleRateHz: Int`, `mbHour: Int`, `premium: Boolean` (`itag in PREMIUM_ITAGS`), `best: BestFormatSummary?`; вычислять `label` как `"Opus $kbps"` / `"AAC $kbps"` / `"Offline"`.
- `:player` & `apps/desktop`:
  - [Player.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt): убрать хардкод `itag == 774`, брать `info.premium`; передать `StreamInfo` summary в `PlayerUi` (для поповера качества).
  - [Downloads.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Downloads.kt) и [DesktopDownloads.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopDownloads.kt#L692-L699): `downloadTrackAudio` возвращает `DownloadedStream(bytes, codec, container, itag)`; заменить `isOpusWebmHeader` на `isSupportedAudioHeader(bytes)` (принимает WebM/Opus и MP4 `ftyp` + `moov`/`sidx`, а в R7 и локальные форматы); сохранять `container`/`codec` в `index.json`.
- `:ui`:
  - [PlayerBar.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L1006-L1016) и [NowPlayingPane.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/NowPlayingPane.kt#L267): сделать `QualityBadge` **кликабельным** — открывать поповер качества (уровень + Premium, `~mbHour МБ/ч`, `codec · kbps · kHz`, «Лучшее для этого трека», статус аккаунта YouTube Premium, 3 радио-переключателя `Авто`/`Высокое`/`Экономия` с вызовом `setQuality(q, applyNow = true)`, кнопка «Настройки звука»).

- **Критерии приёмки и тесты:**
  - `xcore_tests`: декодирование fMP4/AAC (44.1 кГц → 48 кГц), проверка `orig_read` на совпадение с эталонным PCM (RMS/SNR > 60 дБ), seek в середину/конец, gapless переход Opus→AAC и AAC→Opus без щелчков и потерь сэмплов, 0 утечек COM/MFT на 50 циклах создания/удаления треков.
  - `InnerTubeAacPolicyTest`: при наличии 251 и 140 выбирается 251 (Opus первичен); при отсутствии Opus выбирается 140/141 (AAC fallback); `141` и `774` оба дают `premium = true`.
  - `DesktopDownloadsFormatTest`: скачивание и валидация обоих WebM/Opus и MP4/AAC, отбраковка мусора.
  - `QualityPopoverUiTest`: клик по бейджу `AAC 128` / `Opus 256` открывает поповер, выбор режима триггерит `applyNow = true`.
- **Риски:** особенности `MFStartup`/`MFShutdown` и COM apartment в decoder-потоке (вызывать `CoInitializeEx(COINIT_MULTITHREADED)` + `MFStartup(MF_VERSION, MFSTARTUP_LITE)` на потоке декодера с refcount, не трогая UI/WinRT STA-потоки!). Для N-версий Windows без Media Feature Pack — проверять `LoadLibrary("mfplat.dll")` и честно возвращать `aacSupported = false` (деградация до WebM/Opus-only без краша).

---

### R4 — Метаданные, лайк в строке, ссылки и клипы/превью на десктопе

- **Приоритет:** P2 (R4a — обязательный UX-паритет; R4b — видео/ховер-клипы опционально).
- **Зависимости:** R1 (лайки), R2 (очередь/контекст).
- **Файлы unified-репозитория:**
  - `player/src/commonMain/kotlin/win/milmanart/xmusic/player/Player.kt`
  - `net/src/commonMain/kotlin/win/milmanart/xmusic/innertube/InnerTube.kt`
  - `ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/`: [Design.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Design.kt#L657-L733), [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt), [PlayerBar.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt), [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt)
  - `ui/src/desktopMain/kotlin/win/milmanart/xmusic/ui/TrackVideo.desktop.kt` *(R4b)*
  - `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt` *(валидация `openLink`)*
- **Конкретные задачи и сигнатуры:**
  - **R4a (обязательно):**
    1. **Лайк в строке трека и синхронизация дубликатов:** добавить в `Player` общий реактивный кэш `val likedOverrides: StateFlow<Map<String, Boolean>>` (обновляется при `setLike(videoId, liked)` и `refreshLiked()`). В [Design.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Design.kt#L657-L733) добавить опциональную кнопку сердца в `TrackRow` (видна при `signedIn` на ховере или если лайкнуто) — переключение мгновенно обновляет все дубликаты `videoId` на экране и в `NowPlayingPane`.
    2. **Асинхронный repair метаданных очереди:** в `Player.kt` после открытия трека (если `artistId == null` или `album == null` или `title == videoId` после восстановления из `resume`/Connect) фоново вызывать `yt.trackMedia(videoId)` / `yt.findTrackArtist(...)` и патчить элемент очереди (`updateTrackMetadata`), не сбрасывая воспроизведение.
    3. **Безопасность `open_link`:** ввести allowlist префиксов (`https://music.youtube.com/`, `https://www.youtube.com/`, `https://myaccount.google.com/`, `https://discord.com/developers/`) и URL-кодирование `videoId`/`browseId`/`channelId` перед вызовом `Desktop.getDesktop().browse(...)`.
    4. **Паритет экранов каталога/трека:** ПКМ-контекстное меню на `TrackRow`/плитках/заголовках (`PointerEventType.Press` + `isSecondaryPressed`), продвижение полки `Видео` в поиске (`topHit`), встроенные топ-3 трека/альбома в блоке «Об исполнителе» на экране трека, hover-карточка артиста (`.artist-preview`, 230 мс).
  - **R4b (опциональный видео-паритет):**
    1. Реализовать `output_latency_ms()` на Windows в [engine.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/engine.cpp#L762) через WASAPI `IAudioClient::GetStreamLatency` + `ma_device.playback.internalPeriodSizeInFrames * internalPeriods` (+ задержка EQ после P8).
    2. Реализовать `TrackVideo.desktop.kt` (нативный лёгкий Media Foundation `IMFSourceReader` → Compose `ImageBitmap` видео-декодер в `native/win_video` без тяжёлого VLC/JavaFX, либо VLCJ по решению владельца) с логикой синхронизации `clipSurface.sync` (`heard = pos - outLatency`, `playbackRate` `0.8..1.25` на дрейфе `0.03..0.6 с`, адаптивный seek-ahead `lead` `0.05..1.0 с`), перевести `TRACK_VIDEO → Ready`, добавить `#npHover` (190 мс).
- **Критерии приёмки и тесты:**
  - `TrackRowLikeSyncTest`: клик сердца в списке обновляет обе копии трека и `PlayerBar`.
  - `PlayerMetadataRepairTest`: трек из Connect без `album`/`artistId` дозаполняется после открытия.
  - `DesktopOpenLinkSecurityTest`: `javascript:`, `file://`, `https://evil.example/` отклоняются; ID с `&`/`#` экранируются.
- **Риски:** R4b тянет видеодекодер (H.264 MP4) — именно поэтому рекомендуется отделить его от R4a и принимать отдельным решением.

---

### R5 — Focus/ML Desktop, пресеты, worker, live-отчёт и Host Quality

- **Приоритет:** P1 (расширяет и конкретизирует **P10a + P10b**).
- **Зависимости:** P5, W7/W8 (модель capability и контролы Focus Host).

#### Архитектура десктопного Focus/ML и Host
1. **Воркер-процесс vs in-process JNI:** **использовать отдельный выделенный worker-процесс (`xmusic-focus-worker.exe` на C++17 с ONNX Runtime + DirectML C API)**, управляемый из `apps/desktop` через Named Shared Memory (`CreateFileMappingW`, два 2 МБ буфера спектра `[1, 4, 2560, 256]` float32 + короткий pipe/event IPC).
   - **Почему worker, а не in-process JNI:** DirectML/D3D12 кэширует кучи VRAM в пределах процесса — единственный **гарантированный** способ освободить VRAM через `UNLOAD_AFTER_S = 300 с` (как `separation/worker.py`) и пережить падение GPU-драйвера (`DXGI_ERROR_DEVICE_REMOVED`) без падения JVM плеера — завершить child-процесс. Дополнительно child запускается с `BELOW_NORMAL_PRIORITY_CLASS` и вызывает `D3DKMTSetProcessSchedulingPriorityClass(..., BELOW_NORMAL=1)` при `low_load = true`, не затрагивая аудиопоток основного процесса!
2. **Общие нативные мосты в `desktopMain`:** вынести/скопировать `MdxNative.kt` и `XCoreHostBridge.kt` из `audio/src/androidMain` в `audio/src/commonMain` + `desktopMain` (учитывая `sync-mobile.ps1` — лучше добавить парные файлы в `audio/src/desktopMain` и `offload/src/desktopMain`, не трогая Android copy-файлы!). В `xcore_jni_desktop.cpp` все JNI-экспорты `mdxForward/Inverse` и `hostTrackCreate/Decode/Evict` **уже готовы**.
3. **Пресеты качества и `HostGrid`:**
   - В `old/xmusic-desktop` пресеты: `light` (`overlap=1, denoise=false`), `balanced` (`overlap=2, denoise=true`), `max` (`overlap=4, denoise=true`).
   - В unified [HostGrid.kt](file:///C:/Users/milma/RiderProjects/xMusic/offload/src/commonMain/kotlin/win/milmanart/xmusic/offload/host/HostGrid.kt#L9-L13) и [FocusHostCore.kt](file:///C:/Users/milma/RiderProjects/xMusic/offload/src/commonMain/kotlin/win/milmanart/xmusic/offload/host/FocusHostCore.kt#L586-L635) шаг выдачи хоста по протоколу фиксирован `STEP_48 = 278_640` сэмплов (`~5.805 с`).
   - **Чистое решение без ломки мобильного протокола:** сохранить внешнюю сетку пакетов `HostGrid.STEP_48`, а многопроходный overlap (2×/4× периодический Hann) + `denoise` (`0.5 * run(spec) - 0.5 * run(-spec)`) выполнять **внутри `DesktopMdxSeparator`**, запрашивая у `XcoreHostSource` / `Track.origRead` расширенный контекст (`[start - halfChunk, start + STEP_48 + halfChunk]`) и аккумулируя взвешенную сумму ровно на отрезок `STEP_48`. Для urgent первого окна (`ahead < 4 s`) при `overlap > 1` выполнять быстрый 1-pass (`denoise=false`) как в `render.py:281-296`, затем при желании дорендеривать.

#### Файлы unified-репозитория
- Новый нативный проект `native/win_focus_worker/` (C++17, Microsoft.ML.OnnxRuntime.DirectML C API, DXGI enumeration с пропуском WARP/software `Flags & 2`, `D3DKMT` priority, FP16 auto-convert/cache `.fp16.onnx`, `PlacementReport` из strict DirectML / ORT-профайлера).
- `audio/src/desktopMain/kotlin/win/milmanart/xmusic/audio/`: новые `MdxNative.kt`, `XCoreHostBridge.kt`.
- `ml/src/desktopMain/kotlin/win/milmanart/xmusic/ml/`: реализовать реальный `WindowsDirectMlBridge.kt` (на замену `UnwiredWindowsDirectMlBridge`), `DesktopFocusModelCatalog.kt` (`UVR-MDX-NET-Inst_HQ_4.onnx`, 59,074,342 B, SHA-256 `3c4b5b9b05090fdf238f38ba5046813982d50e2a652e9cb3324ea79720c3c9c8` через существующий `FileArtifactStore`).
- `offload/src/commonMain/kotlin/win/milmanart/xmusic/offload/`:
  - [LocalFocus.kt](file:///C:/Users/milma/RiderProjects/xMusic/offload/src/commonMain/kotlin/win/milmanart/xmusic/offload/LocalFocus.kt): добавить опциональные поля/настройки `FocusPreset { LIGHT, BALANCED, MAX }`, `FocusDevicePref { AUTO, GPU, CPU }`, `data class FocusLiveReport(val phase: String, val device: String?, val gpuName: String?, val precision: String?, val lastWindowMs: Int?, val ramMb: Int?, val downloadPct: Int?, val error: String?)`, и `val liveReport: StateFlow<FocusLiveReport?>` (с дефолтом `MutableStateFlow(null)` чтобы не ломать Android!).
  - [OffloadClient.kt](file:///C:/Users/milma/RiderProjects/xMusic/offload/src/commonMain/kotlin/win/milmanart/xmusic/offload/OffloadClient.kt#L148-L165): убрать хардкод `"NPU"` в `focusBadge()` для desktop-бэкендов (использовать `GPU` / `CPU` / `Focus` по `device`).
- `offload/src/desktopMain/kotlin/win/milmanart/xmusic/offload/`:
  - [RtcLink.desktop.kt](file:///C:/Users/milma/RiderProjects/xMusic/offload/src/desktopMain/kotlin/win/milmanart/xmusic/offload/RtcLink.desktop.kt): реальная реализация поверх `libdatachannel` (маленький C++ JNI мост, без 60 МБ Chromium libwebrtc) с обязательным `IceFilter` (LAN-only).
  - Новые `DesktopLocalFocus.kt` (планировщик: `URGENT_LEAD=4s`, `LOOKAHEAD=10s`, `NEXT_PRERENDER=6s` за 20 с до конца, `low_load` pacing `lastMs * 2.0`, 1.25 с fade-off grace, fallback на CPU после 2 сбоев, `UNLOAD_AFTER_S=300`), `XcoreHostSource.desktop.kt`, `AnswererHostLink.desktop.kt`.
- `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/`:
  - Новый `DesktopFocusHostController.kt` (роль `connect_gpu_host` в `FilePrefs`, публикация честных `gpu_host`/`host_available`/`host_load` в `DesktopConnect`, `FocusHostCore` + перехват роли).
  - [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt): персистентность `focus.quality`, `focus.device`, `focus.low_load`, `focus.instrumental`, `connect.gpu_host`; подключение `DesktopLocalFocus` и `DesktopFocusHostController`; публикация `FOCUS_LOCAL`, `FOCUS_GPU`, `FOCUS_HOST` в `CapabilityRegistry` (строго с `PlacementReport.Verified` для GPU!).
- `ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/`:
  - [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1598-L1690): в `SettingsTab.PLAYBACK` — селекторы пресета (`Лёгкое`/`Баланс`/`Максимум`), устройства (`Авто`/`GPU`/`CPU`), тумблер `Низкая нагрузка`; в Developer Mode — карточка живого отчёта `#focusDiagnostics` (состояние `off`/`idle`/`ready`/`rendering`/`loading`/`downloading`/`error`, `GPU`, `FP16/FP32`, `ms/window`, `RAM MB`).
  - [PlayerBar.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt): отображение полосы готовых сегментов инструментала на `SeekRow` (`#seekInst` аналог) и динамический tooltip кнопки Focus (включая назначенный хоткей из R6).

- **Критерии приёмки и тесты:**
  - `DesktopFocusWorkerTest`: запуск воркера, 1 прогон на тестовом спектре, проверка `PlacementReport.Verified` (DirectML) и CPU fallback после 2 инжектированных сбоев, подтверждение выхода child-процесса и падения VRAM/RSS после `UNLOAD_AFTER` (с коротким таймаутом в тесте).
  - `DesktopFocusPresetsTest`: сравнение `light` (1×), `balanced` (2×+denoise), `max` (4×+denoise) на синтетическом синусе — отсутствие стыков на границах окон (Δ < -60 dBFS), корректный urgent fast-start и 1.25 с fade-off grace.
  - `DesktopFocusHostLoopbackTest`: `FocusHostCore` + `RtcLink.desktop` (loopback ICE LAN) отдают `XaFrame` по сетке `HostGrid.STEP_48` с `overlap=2`, корректно репортят `host_load`/`busy` и снимают хост при выключении.
  - `FocusSettingsUiTest`: изменение пресета/устройства/`low_load` сохраняется в `FilePrefs` и вызывает `reconfigure()`; live-отчёт обновляется в Developer Mode.
- **Риски:** поставка `onnxruntime.dll` + `DirectML.dll` (~45–60 МБ); конвертация FP16 (если делать в C++/ONNX без Python `onnxconverter_common` — лучше либо подготовить/подписать готовый FP16-артефакт в `ModelManifest` наряду с FP32, либо использовать встроенный ORT graph optimizer / отдельный мини-конвертер). **Рекомендация архитектора:** хранить отдельный подписанный SHA-256 FP16-артефакт в `ModelManifest` или загружать FP32 и конвертировать 1-раз без Python (простой protobuf-проход float32→float16 initializer'ов в 150 строк Kotlin/C++ с `keep_io_types=true`!).

---

### R6 — Windows Shell: 6 хоткеев, `media_keys`, вывод звука UI, EQ-пресеты, DWM-тема, заголовок

- **Приоритет:** P1 (расширяет **P6.3** и **P8**).
- **Зависимости:** W5, W8, **P6.3** (нативный выбор WASAPI-устройства в `xcore`), **P8** (нативный C++ FIR EQ в `xcore`).
- **Цель:** Довести Windows-интеграцию и вкладку настроек «Звук» / «Горячие клавиши» до полного паритета со старым desktop.
- **Файлы unified-репозитория:**
  - `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/`: [WindowsIntegration.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/WindowsIntegration.kt), [DesktopIntegration.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopIntegration.kt), [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt), [Main.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt), [DesktopSettingsCard.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopSettingsCard.kt), новый `WindowsDwmTheme.kt`
  - `ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/`: [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1453-L1820), [DesktopShortcuts.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/DesktopShortcuts.kt), [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt)
  - `audio/src/commonMain/kotlin/win/milmanart/xmusic/audio/AudioEngine.kt` *(добавить `OutputDevice`, `listOutputDevices()`, `setOutputDevice(id: String?)`, `setEq(profile: EqProfile)` из P6.3/P8)*
- **Конкретные задачи и сигнатуры:**
  1. **6 настраиваемых хоткеев + `media_keys` + 150 мс дедуп (`WindowsIntegration.kt`, `DesktopIntegration.kt`):**
     - Расширить `enum class HotkeyAction { PLAY_PAUSE, NEXT, PREV, TOGGLE_FOCUS, VOLUME_UP, VOLUME_DOWN }`.
     - В `FilePrefs`: ключи `hotkey.play_pause` (`""`), `hotkey.next` (`""`), `hotkey.prev` (`""`), `hotkey.instrumental` (`"Ctrl+Alt+V"`), `hotkey.volume_up` (`""`), `hotkey.volume_down` (`""`), `hotkey.media_keys` (`"1"`).
     - В `parseHotkey()` (`WindowsIntegration.kt:252-290`): разрешить **одиночные `F1..F24`** и **медиаклавиши** (`MediaPlayPause=0xB3`, `MediaNext=0xB0`, `MediaPrev=0xB1`, `MediaStop=0xB2`), расширить словарь (стрелки, `Space`, `Enter`, `Tab`, `Esc`, `Backspace`, `Insert`, `Delete`, `Home`, `End`, `PageUp`, `PageDown`, `Pause`, `A-Z`, `0-9`).
     - Изменить регистрацию в `WindowsGlobalHotkeys`: **best-effort** по каждой комбинации (конфликт одной не откатывает остальные!), возвращать `HotkeyRegistrationResult(registered: Map<HotkeyAction, String>, failed: Map<HotkeyAction, String>)`. Конфликты `Media*` игнорировать молча; конфликты пользовательских хоткеев показывать в UI («Занято другой программой») и тостом.
     - Добавить общий `MediaActionDeduplicator(windowMs: Long = 150L)` в `DesktopGraph`: единая точка входа для `PLAY_PAUSE`/`NEXT`/`PREV` из SMTC и `WindowsGlobalHotkeys` (включая маппинг SMTC `Play`→toggle только если пауза, `Pause`→toggle только если играет). `VOLUME_UP`/`VOLUME_DOWN` сдвигают громкость на `±0.05` с сохранением.
     - Новая 4-я вкладка настроек `SettingsTab.HOTKEYS` (только на desktop): тумблер «Медиаклавиши», рекордер 6 комбинаций с перехватом дублей («Уже у …») и кнопкой «Очистить».
  2. **DWM-тема рамки окна и динамический заголовок (`WindowsDwmTheme.kt`, `Main.kt`):**
     - Через JNA `dwmapi.dll` (`DwmSetWindowAttribute` для `DWMWA_USE_IMMERSIVE_DARK_MODE = 20` и fallback `19`) обновлять заголовок AWT-окна Compose реактивно при смене `ui.theme` и системной темы Windows (`AppsUseLightTheme` — подписка на реестр или проверка при `WM_SETTINGCHANGE`/фокусе).
     - В `Main.kt`: сделать `savedTheme` реактивным `StateFlow`/snapshot state и привязать `Window(title = ...)` к `player.ui`: `"${t.title} — ${t.artist}"` (или `"xMusic"` при простое).
  3. **Вывод звука UI (поверх P6.3):**
     - В `SettingsTab.PLAYBACK` на desktop добавить dropdown «Устройство вывода» («По умолчанию» + список из `engine.listOutputDevices()`), сохранять стабильный ID в `audio.device`, переоткрывать поток без запуска паузированного трека; обновлять список при открытии вкладки и после `powerResume`.
  4. **Эквалайзер UI и сохранение обоих полей (поверх P8):**
     - Сохранять `audio.eq_preset` (`"flat"`..`"electronic"`/`"custom"`) **и** `audio.eq_custom` (10 CSV-значений) **раздельно** (даже когда выбран встроенный пресет, чтобы возврат на `custom` не терял пользовательскую кривую). При перетаскивании ползунка на встроенном пресете копировать остальные 9 полос этого пресета в `custom` (debounce 120 мс).
  5. **Шорткат `Ctrl+а` в окне:** в [DesktopShortcuts.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/DesktopShortcuts.kt) матчить `Key.F` по физическому keyCode/сканкоду независимо от RU/EN раскладки.
  6. **Язык трея:** закрывается в W8; в R6 дополнительно проверить динамическое обновление подписи `Play`/`Pause` в контекстном меню трея при переключении `Lang.current`.
- **Критерии приёмки и тесты:**
  - `WindowsHotkeysParityTest`: парсер принимает `F1..F24`, `MediaPlayPause`, `Ctrl+Alt+V`; конфликт одного бинда не откатывает остальные; дедупликатор гасит парный SMTC+hotkey в пределах 150 мс и пропускает >150 мс; дублирование комбо в настройках снимает его со старого действия.
  - `DesktopEqSettingsTest`: выбор пресета не затирает `audio.eq_custom`; сдвиг 1 ползунка на `bass` переводит в `custom` с остальными 9 полосами от `bass`.
  - `DesktopDwmThemeTest`: корректная резолюция `isDark` для `system`/`light`/`dark`, безопасный no-op на non-Windows.
- **Риски:** на Windows 10 < 1903 `DWMWA_USE_IMMERSIVE_DARK_MODE=20` возвращает `E_INVALIDARG` — обязательно делать fallback на атрибут `19` и игнорировать ошибки без падения.

---

### R7 — Офлайн-папка-библиотека, smart/manual семантика и локальные форматы

- **Приоритет:** P2.
- **Зависимости:** R3 (`DemuxDecoder` + `ma_resampler` в `xcore`).
- **Цель:** Вернуть исходную продуктовую семантику офлайн-раздела `old/xmusic-desktop`: локальная папка музыки пользователя как источник, чёткое разделение smart-бюджета и manual-файлов, поддержка 8 локальных форматов в `xcore`.
- **Файлы unified-репозитория:**
  - `native/xcore/`:
    - [miniaudio_impl.c](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/miniaudio_impl.c#L1-L19): **убрать `#define MA_NO_DECODING`** — это мгновенно открывает встроенные в `miniaudio.h` (Public Domain / MIT-0) декодеры **WAV, FLAC, MP3** (`miniaudio.h:62133, 62569, 62870`) с нулевыми внешними зависимостями!
    - Новые `src/miniaudio_file_decoder.cpp` (WAV/FLAC/MP3 через `ma_decoder` с custom `onRead`/`onSeek` поверх `ByteStore` и авто-ресемплингом `ma_decoder_config_init(ma_format_s16, 2, 48000)`!) и `src/ogg_decoder.cpp` (Ogg Opus через уже слинкованный `libopus` + опционально `stb_vorbis` для Ogg Vorbis; M4A/AAC уже закрыт в R3).
    - [track.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/track.cpp): magic sniff для `fLaC`, `RIFF..WAVE`, `ID3`/MPEG sync, `OggS`, `ftyp` (M4A/AAC), `0x1A45DFA3` (WebM/Opus).
  - `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/`:
    - [DesktopDownloads.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopDownloads.kt), новый `DesktopMusicFolderScanner.kt`
  - `player/src/commonMain/kotlin/win/milmanart/xmusic/player/`:
    - [Downloads.kt](file:///C:/Users/milma/RiderProjects/xMusic/player/src/commonMain/kotlin/win/milmanart/xmusic/player/Downloads.kt) *(расширить `DownloadsState` опциональными полями `folderName: String? = null`, `smartBytes: Long`, `manualBytes: Long`, `manualCount: Int`)*
  - `ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/`:
    - [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1704-L1815) (`DownloadSettingsCard` — кнопка выбора локальной папки, отображение только basename папки, раздельный счётчик manual/smart, слайдер smart-лимита 100 МБ–10 ГБ с пресетами 500 МБ / 1 ГБ / 2 ГБ / 5 ГБ).
- **Конкретные задачи и сигнатуры:**
  1. **Сканер локальной папки (`DesktopMusicFolderScanner.kt`):**
     - `fun indexFolder(root: Path): Map<String, Path?>` — обходит дерево, пропуская `.hidden` каталоги, символические ссылки и Windows junctions (`BasicFileAttributes.isSymbolicLink` + проверка reparse point через JNA/NIO `isOther`).
     - Расширения: `{.webm, .opus, .ogg, .mp3, .flac, .m4a, .wav, .aac}`.
     - Нормализованный stem → если обнаружен дубликат stem, помечать как `null` (отказ от неоднозначного сопоставления, как `downloads.py:44-58`).
     - Порядок поиска для трека: сначала `videoId.lowercase()`, затем `"$artist - $title".trim().lowercase()`.
     - Копирование найденного файла в приватный кэш `<profile>/downloads/<sha256(vid)>.audio` через `.part` (лимит `128 MiB` на файл, резерв свободного места `size + 32 MiB`, проверка `Files.size == entry.size` при чтении). В UI показывать только `root.fileName.toString()`.
  2. **Разделение smart и manual семантики (`DesktopDownloads.kt`):**
     - **Бюджет применяется ТОЛЬКО к smart-загрузкам:** дефолт `500 MiB`, диапазон `100 MiB..10 GiB`, лимит количества smart-треков `max(25, min(1000, budget / 20 MiB))`.
     - Ручные сохранения (`manual = true`) **никогда не учитываются** в smart-бюджете и **никогда не вытесняются** smart-очисткой; повторное ручное сохранение smart-трека повышает флаг `entry.manual = true`.
     - `saveGroup(groupId, title, ids)` **заменяет** список треков в `groups[groupId]`, а не бесконечно мержит старые ID.
     - `remove(videoId)` удаляет файл, вычищает пустые группы и **удаляет `history[videoId]`**, чтобы smart-режим не перекачал удалённый вручную трек обратно.
     - Сохранить независимость сетевых загрузок от локальной папки: при наличии локальной папки — искать в ней первым, при отсутствии — качать из сети (если разрешено) или явно переключать источник (решение зафиксировано ниже в §5.2).
- **Критерии приёмки и тесты:**
  - `xcore_tests`: декодирование тестовых WAV, FLAC, MP3, Ogg Opus, M4A/AAC (в т.ч. 44.1 кГц и 24-bit FLAC) → валидный 48 кГц stereo s16 PCM, корректный `seek` и `end_samples`.
  - `DesktopMusicFolderScannerTest`: пропуск `.git`/`.hidden`, symlink/junction, неоднозначного дубликата stem; матчинг по `videoId` и `Artist - Title`; отказ при файле >128 МБ.
  - `DesktopDownloadsSemanticsTest`: 10 ручных файлов на 800 МБ не мешают smart-бюджету 500 МБ и не вытесняются; `remove()` удаляет запись из `history`; `saveGroup()` заменяет состав группы.
- **Риски:** `ma_decoder` на MP3/FLAC без полного индекса при seek в `ByteStore` — поскольку локальные файлы целиком лежат на диске (`OfflineFile`), для них `ByteStore` заполняется синхронно/быстро, и `onSeek` работает мгновенно; для потокового воспроизведения из сети `miniaudio` декодеры не используются.

---

### R8 — Установщик/Windows-оболочка (R8a) и `DesktopUpdater` + перезапуск (R8b)

- **Приоритет:** P1 (расширяет и конкретизирует **P10c**).
- **Зависимости:** P5, W4, W5, W6, W8.

#### Как сочетать `jpackage` (P10c) со старой схемой версий, ярлыков и отката
Чистый `jpackage --type msi/exe` не поддерживает атомарные версионные директории `<root>/versions/<v>/` с откатом после 2 неуспешных запусков и быструю дельта/ZIP-доставку. При этом перетаскивать Python-инфраструктуру `launcher.pyw`/`requirements.lock` бессмысленно.
**Рекомендуемая архитектура (гибрид `jpackage app-image` + нативный лаунчер/установщик):**
- **Сборка:** Gradle `jpackage --type app-image` (или `createDistributable` Compose Multiplatform) собирает самодостаточный рантайм (`runtime/` — минимизированный `jlink` JRE ~45–60 МБ) и папку приложения (`app/` — JAR'ы + `xcore.dll` + `win_smtc.dll` + `xmusic-focus-worker.exe`).
- **Версионная раскладка на диске (прямой наследник `old/xmusic-desktop`):**
  ```text
  <install_root>/
    xMusic.exe                  ← крошечный нативный C++20/Win32 лаунчер (~80 КБ, без .NET/Python!)
    Uninstall xMusic.exe        ← нативный деинсталлятор (или тот же C# WebView2 setup/uninstall с обновлённым payload)
    xmusic.ico
    current.json                ← {version, previous, pending, tries, started_at, rolledBackFrom}
    runtime/                    ← общий jlink JRE (обновляется только при смене runtime_sha256!)
    models/                     ← общие ML-модели (переживают обновления!)
    versions/
      <ver>/
        app/                    ← JARs, xcore.dll, win_smtc.dll, jvmArgs.txt
  ```
- **Огромный выигрыш:** обычное обновление перекачивает только `versions/<ver>/app` (~15–25 МБ без JRE и без моделей!), `xMusic.exe` за 5 мс читает `current.json`, реализует `ATTEMPT_GAP_S = 120 s` и откат при `tries > 2`, и запускает `runtime/bin/javaw.exe @versions/<ver>/app/jvmArgs.txt`.

#### R8a — Установщик, ярлыки, `AppUserModelID` и деинсталлятор
- **Файлы unified-репозитория:**
  - `apps/desktop/build.gradle.kts` *(добавить `jlink`/app-image таск + упаковку release-архива `xMusic-<ver>-win-x64.zip` + генерацию `latest.json`)*
  - Новый `native/win_launcher/` (`launcher.cpp` → `xMusic.exe`: чтение `current.json`, логика `ATTEMPT_GAP_S=120s`/`tries > 2`/откат, проброс `--after-update`, запуск `javaw.exe`)
  - Новый `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/WindowsShellIntegration.kt` (JNA + COM `IShellLinkW` / `IPropertyStore` / `SetCurrentProcessExplicitAppUserModelID`):
    - `const val APP_USER_MODEL_ID = "xMusic.Player"` (вызывать в самом начале `Main.kt` до создания AWT/Compose окна!).
    - `fun syncShellRegistration(installRoot: Path, version: String)`: копирует `xmusic.ico` + `SHChangeNotify(0x08000000)`, создаёт/чинит ярлык `%APPDATA%\Microsoft\Windows\Start Menu\Programs\xMusic.lnk`, обновляет AUMID/иконку на Start Menu, Desktop и Taskbar `User Pinned\TaskBar\*.lnk`, регистрирует `HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\xMusic` (`DisplayName`, `DisplayVersion`, `Publisher`, `DisplayIcon`, `InstallLocation`, `UninstallString`, `QuietUninstallString`, `NoModify=1`, `NoRepair=1`), мигрирует legacy-строки `rmdir /s`.
  - Новый `tools/installer/` (адаптация проверенного однофайлового C# `xMusicSetup.exe` / `Uninstall xMusic.exe` из `old/xmusic-desktop/tools/installer/csharp/` под раскладку `runtime/` + `versions/<v>/app/` + опциональная установка `DenoLand.Deno` через `winget`, сохранение `--prepare <root> <sid>` для `Program Files`, `--uninstall --quiet` и `SelfDeleteLater`, а также безопасное удаление без затрагивания данных при отказе пользователя).
- **Критерии приёмки и тесты R8a:**
  - `WindowsLauncherRollbackTest` (нативный C++ тест): corrupt `current.json` → восстановление из новейшей полной `versions/<v>`; 2 запуска в пределах 120 с считаются 1 попыткой; 3-я разнесённая неудачная попытка откатывает на `previous` и пишет `rolledBackFrom`.
  - `WindowsShellIntegrationTest`: проверка парсинга/миграции legacy `UninstallString`, формирования реестровых значений (на тестовом HKCU-подключе `Software\xMusic-Test\...` — без мутации реального Uninstall!).
  - Сборка `stageDesktopReleaseZip` + smoke-запуск через `xMusic.exe --smoke-exit-ms=3000`.

#### R8b — `DesktopUpdater`, расписание, подтверждение старта и `restart` с play-intent
- **Файлы unified-репозитория:**
  - Новые `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopUpdater.kt` и `DesktopRelaunch.kt`
  - [DesktopResume.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopResume.kt) *(расширить для explicit `kind = "restart"` / `"update"` с сохранением `playing: Boolean` и TTL 600 с, перемоткой `-1000 ms`, не меняя paused-инвариант для `kind = "auto"` из W4!)*
  - [SingleInstanceLock.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/SingleInstanceLock.kt) *(добавить режим `--after-update`: ожидание освобождения lock до 60 с с шагом 500 мс вместо немедленного выхода!)*
  - [Main.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt), [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt)
  - [UpdateCard.kt](file:///C:/Users/milma/RiderProjects/xMusic/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/UpdateCard.kt#L71-L74) *(платформенно-нейтральная локализация для desktop)*
  - [Ed25519.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Ed25519.kt) *(переиспользовать уже готовый Ed25519-верификатор; ключ совпадает с `update_config.json`: `937a2a4a...`)*
- **Конкретные задачи и сигнатуры:**
  1. **Детекция режима (`dev` vs `installed`):** проверять `installRoot()` (`appDir.parent.name == "versions"` и наличие `<root>/xMusic.exe`). В `dev`-режиме — `UPDATES = Unavailable(REASON_DEV_BUILD)` (проверка доступна только при явном override `XMUSIC_UPDATE_FEED` / `<profile>/update_feed.txt`).
  2. **`DesktopUpdater : UpdateControl`:**
     - Расписание: проверка при старте, каждые `4 ч`, при `onWindowVisible`/`onForeground` с троттлингом `600 с`, плюс ручная `check()`.
     - Верификация манифеста (`latest.json` + `latest.json.sig`): Ed25519 по сырым байтам, лимит манифеста `256 KiB`, подписи `4 KiB`, архива `350 MiB`, распаковки `1 GiB`; валидация `version` (`^\d+(?:\.\d+){1,3}$`), `file` (только basename `.zip`), `size`, `sha256` (64 hex), локализованные `notes`/`notes_en`.
     - Безопасная распаковка: запрет zip-slip (`normalize().startsWith(stageDir)`), симлинков, дубликатов имён без учёта регистра, переполнения распакованного размера.
     - Staged установка в `versions/.<ver>.tmp` → атомарный rename в `versions/<ver>` → промоут `xmusic.ico`, `xMusic.exe`, `Uninstall xMusic.exe` (при наличии в архиве) → атомарная запись `current.json` (`pending = true, tries = 0`) → сохранение resume с `kind = "update"` и фактическим `playing` → запуск `xMusic.exe --after-update` → чистый `shutdownBlocking()` и выход.
     - `confirmStarted()`: вызывается после успешной инициализации `DesktopGraph` и показа окна → ставит `pending = false, tries = 0`, удаляет старые версии кроме `{cur.version, cur.previous, runningVersion}` и мусорные `.*.tmp`.
  3. **Явный `restart()` (`DesktopRelaunch.kt`):** нужен как минимум при изменении `connect.url` ([DesktopSettingsCard.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopSettingsCard.kt#L113-L170)) и при применении обновления: сохраняет `resume.record.v1` с `kind = "restart"`, `playing = currentWantPlay`, запускает новый экземпляр с `--after-update`, корректно закрывает граф. При старте с `kind in ("restart", "update")` и возрасте `< 600 s` — восстанавливает на `max(0, posMs - 1000)` и, если `playing == true`, запускает воспроизведение.
  4. **UI обновлений:** передать `updates = graph.updater` в `App(...)` ([Main.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt#L398)) + кнопку обновления в нижней части бокового рельса (аналог `#updateBtn`) и кнопку «Проверить обновления» в «О программе».
- **Критерии приёмки и тесты R8b:**
  - `DesktopUpdaterLoopbackTest` (локальный HTTP mock-сервер + эфемерная Ed25519-пара, 0 прод-запросов!): валидная подпись → загрузка → SHA-256 → распаковка → `current.json` `pending=true`; битая подпись / несовпадение SHA-256 / zip-slip `../evil` / дубль кейса `App.jar`+`app.jar` / превышение 1 GiB → строгий отказ без мутации `current.json`.
  - `DesktopUpdaterConfirmTest`: `confirmStarted()` сбрасывает `pending`, сохраняет `{current, previous}` и удаляет `v-old-1`, `.tmp`.
  - `DesktopRelaunchResumeTest`: `kind="auto"` всегда паркуется на паузе (W4 инвариант сохранён!), а `kind="update"` / `"restart"` `< 600 s` восстанавливает с `-1 s` и сохраняет `playing = true`; `--after-update` дожидается освобождения `SingleInstanceLock`.
- **Риски:** перенесение существующих пользователей со старого `%LOCALAPPDATA%\xMusic` на `xMusic-Unified` — сейчас профили намеренно изолированы ([DesktopOs.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopOs.kt)), решение об одноразовом импорте/миграции данных при замене 0.3.53 вынесено в §5.2.

---

### R9 — Опциональные Discord-интеграции: Discord RPC (R9a) и PhoeCord (R9b)

#### R9a — Discord Rich Presence (опционально, P3 — разумный объём, низкий риск)
- **Охват и объём:** ~450–600 LOC чистого Kotlin + JNA (`Kernel32` для Windows Named Pipe `\\.\pipe\discord-ipc-*`), **без внешних библиотек**.
- **Файлы unified-репозитория:**
  - Новые `apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/WindowsDiscordRpc.kt` и `DiscordRpcConfig.kt`
  - [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt), [DesktopSettingsCard.kt](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopSettingsCard.kt)
- **Ключевые детали паритета (из [discord_rpc.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/discord_rpc.py#L22-L312)):**
  - Настройки в `FilePrefs`: `discord.enabled` (default `"1"` или opt-in `"0"` — уточнить с владельцем), `discord.client_id` (`""` → fallback `1576693200893120772`, валидация uint64 `1 <= v < 2^64`), `discord.show_instrumental` (`"1"`).
  - **Критичный нюанс IPC:** перебирать `\\.\pipe\discord-ipc-*` через `FindFirstFileW`/`FindNextFileW` (выбирая минимальный индекс `<n>`) **без пробного открытия+закрытия канала**, иначе сломается одноразовый канал Discord Phoenix!
  - Бинарный протокол Discord IPC (8-байтный LE-заголовок `op: Int, len: Int` + UTF-8 JSON: handshake `op=0`, frame `op=1`, ping/pong `op=3/4`, таймаут handshake 10 с).
  - Payload: при `track == null || !playing` отправлять `CLEAR_ACTIVITY` (пауза не отображается); `type = 2` (LISTENING), `status_display_type = 1` (STATE — артист) или `2` (DETAILS), паддинг 1-символьных строк пробелом `U+2009`, `small_image` HTTPS CDN URL (`https://xmusic.milmanart.win/focus.png` для Focus) для встроенного `client_id` и строковый ключ для кастомного ID, кнопка «Слушать в YouTube Music», фиксированные timestamps `start/end`, coalescing `MIN_INTERVAL = 4 s`, пропуск дублей `60 s`, реконнект `15 s` / `5 s`, статусы `off`/`no-client-id`/`discord-not-running`/`connected`.
- **Критерии приёмки и тесты:**
  - `WindowsDiscordRpcTest`: тест протокола на локальном тестовом Windows Named Pipe (`\\.\pipe\xmusic-test-ipc-*`): handshake, payload со всеми полями, 1-символьный паддинг `U+2009`, очистка на паузе, валидация `client_id`, rate-limit 4 с и реконнект при разрыве.
- **Риски:** низкие (полная изоляция в отдельном фоновом корутинном/IO-потоке; ошибка/отсутствие Discord никак не влияет на плеер).

#### R9b — PhoeCord presence filter (рекомендация: **OUT OF SCOPE**, не переносить)
- **Реальный объём переноса (подтверждено кодом):**
  - В старом клиенте это **916 строк сложного системного кода** ([phoecord.py](file:///C:/Users/milma/RiderProjects/xMusic/old/xmusic-desktop/xmusic/phoecord.py)) + **781 строка Rust WASM-плагина** (`wasm32-wasip2`, 70 КБ `plugin.wasm` + 6 файлов ресурсов) + **115 строк C#-логики в деинсталляторе** (`Bridge.cs:745-859`) + UI-секция с 10 состояниями и кнопкой `retry_discord_filter`.
  - Включает: обход 32 уровней reparse points, кросс-процессный именованный mutex `Local\xMusic.PhoeCordPresence`, вызов внешнего `phoecord.exe` CLI с ретраями `WinError 32`, инспекцию запущенного `Discord.exe` через `CreateToolhelp32Snapshot` + `QueryFullProcessImageNameW` (`phoenix-` vs `\discord\app-`), хирургический comment-preserving парсер/патчер `%APPDATA%\phoecord\config.toml`, receipt-файл с SHA-256 всех 6 файлов плагина, adopt-логику и обязательный `--uninstall-cleanup`.
- **Риски (высокие):**
  1. **Формальное нарушение Discord ToS** (MITM-модификация Gateway-фреймов через сторонний мод-лоадер — явно отмечено в собственном `README.md:58` плагина).
  2. **Хрупкая внешняя зависимость:** работает только с Discord Phoenix (не со стандартным Discord) и ломается при любом изменении CLI/формата `phoecord.exe` или схемы Discord Gateway ETF/JSON.
  3. **Риск поломки чужого конфига пользователя** (`%APPDATA%\phoecord\config.toml`) и конфликтов при деинсталляции.
  4. **Несоразмерная стоимость поддержки** в кроссплатформенном KMP-приложении.
- **Если владелец всё-таки потребует R9b:** оформить строго как **независимый внешний опциональный компонент/утилиту**, а не часть KMP-ядра, и запускать только при явном opt-in пользователя.

---

## 4. Verification & Test Plan

### 4.1 Базовый регрессионный контур (обязателен после каждого пакета R0..R9)
Команды для Windows PowerShell (`JAVA_HOME='C:\Program Files\Java\jdk-21.0.10'`):
1. `.\native\xcore\scripts\build_windows.cmd` и `.\native\xcore\build\windows-x64\xcore_tests.exe` → `OK (0 failures)`.
2. `.\native\win_smtc\scripts\build_windows.cmd` → сборка `win_smtc.dll` без предупреждений.
3. `.\gradlew.bat compileKotlinDesktop compileAndroidMain desktopTest testAndroidHostTest :apps:android:testDebugUnitTest :apps:android:compileDebugKotlin --rerun-tasks --console=plain` → 0 failures/errors.
4. `powershell -ExecutionPolicy Bypass -File .\tools\sync-mobile.ps1 -Mode Check` и `powershell -ExecutionPolicy Bypass -File .\tools\test-sync-mobile.ps1` → PASS (гарантирует, что copy-файлы Android не рассинхронизированы).
5. `.\gradlew.bat :apps:desktop:stageDesktopRuntime :apps:desktop:verifyDesktopArgfile` и `.\apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=3000` → exit 0, `audioEngine="Ready"`, 0 висящих процессов `java.exe`, 0 сетевых обращений к прод-брокеру/OTA.

### 4.2 Матрица приёмки по пакетам

| Пакет | Автоматические тесты (CI / локально, 0 прод-трафика) | Ручная Windows-проверка на изолированном профиле |
|---|---|---|
| **R0** | `PlayerDesktopOriginTest`, `MoodPriorDesktopFixtureTest`, `DesktopIntegrationOsTest` (remote→SMTC clear), `CapabilityUiTest` (RU/EN) | Воспроизведение на телефоне через Connect не показывает трек в системном флайауте Windows; смена языка мгновенно обновляет трей и статусы. |
| **R1** | `DesktopGoogleAuthTest` (loopback PKCE + implicit), `DesktopYouTubeAuthTest` (DPAPI, 401, logout), `DesktopJsSolverTest`, `DesktopYtSyncTest` (loopback broker) | Вход в YouTube (QR и/или WebView2), проверка отображения имени/фото/Premium, вход в Библиотеку/Лайки, проигрывание Premium `774`, проверка ревокации cookies (401 не сбрасывает Connect). |
| **R2** | `PlayerRepeatShuffleGaplessTest`, `PlayerFailureBrakeTest`, `PlayerRequalityNowTest`, `PlayerRadioAndTakeTest`, `InnerTubeHealthAndAdTest`, `xcore_tests` (silent watchdog) | Повтор одного трека (10 с до конца → бесшовный перезапуск), shuffle на последнем треке, 3 битых трека → стоп, смена качества из поповера «сейчас» без потери позиции, передача сессии на телефон и обратно с сохранением радио. |
| **R3** | `xcore_tests` (fMP4/AAC 44.1→48 кГц, seek, Opus↔AAC gapless, 50 циклов без утечек COM/MFT), `InnerTubeAacPolicyTest`, `DesktopDownloadsFormatTest`, `QualityPopoverUiTest` | Воспроизведение трека при принудительном AAC-only (`AAC 128`/`AAC 256` бейдж), работа Focus поверх AAC-трека, скачивание и офлайн-воспроизведение AAC. |
| **R4** | `TrackRowLikeSyncTest`, `PlayerMetadataRepairTest`, `DesktopOpenLinkSecurityTest` (+ при R4b: `ClipSyncMathTest`) | Лайк в списке синхронизирует все дубликаты; ПКМ-меню на треках и плитках; открытие ссылок в браузере; (R4b: клип в синхроне с аудио при включённом и выключенном EQ). |
| **R5** | `DesktopFocusWorkerTest` (DirectML `PlacementReport.Verified`, CPU fallback, `UNLOAD` освобождает процесс), `DesktopFocusPresetsTest` (`light`/`balanced`/`max`), `DesktopFocusHostLoopbackTest`, `FocusSettingsUiTest` | Реальный DX12 GPU: загрузка модели (SHA-256), сравнение `light`/`balanced`/`max`, замер загрузки GPU при `low_load=true`, исчезновение `xmusic-focus-worker.exe` и освобождение VRAM через 5 мин простоя, живой отчёт в Dev Mode, раздача Focus на Android в LAN. |
| **R6** | `WindowsHotkeysParityTest` (6 хоткеев + `F1..F24` + `Media*` + 150 мс SMTC дедуп), `DesktopEqSettingsTest`, `DesktopDwmThemeTest` | Запись всех 6 хоткеев (включая `Ctrl+Alt+V` для Focus и `F9`), аппаратные медиаклавиши не дают двойного срабатывания с SMTC, тёмная/светлая системная рамка окна меняется в реальном времени, переключение наушники↔колонки на паузе не запускает звук, `Ctrl+а` в RU-раскладке открывает Поиск. |
| **R7** | `xcore_tests` (WAV/FLAC/MP3/Ogg/M4A → 48 кГц), `DesktopMusicFolderScannerTest` (symlink/junction/дубли/128 МБ), `DesktopDownloadsSemanticsTest` | Выбор реальной папки с FLAC/MP3/M4A, воспроизведение из локального кеша без сети, ручное сохранение сверх smart-лимита не вытесняется, удаление трека не вызывает повторную smart-загрузку. |
| **R8a/b** | `WindowsLauncherRollbackTest`, `WindowsShellIntegrationTest` (тестовый HKCU), `DesktopUpdaterLoopbackTest` (Ed25519, SHA-256, zip-slip, size caps), `DesktopUpdaterConfirmTest`, `DesktopRelaunchResumeTest` | Установка на чистую папку и `Program Files`, проверка иконки/группировки на панели задач (`xMusic.Player`), тихий деинсталлятор; локальное loopback-обновление: обновление → перезапуск `--after-update` с продолжением воспроизведения → проверка отката при падении новой версии. |
| **R9a** | `WindowsDiscordRpcTest` (тестовый Named Pipe, U+2009, clear on pause, 4 с rate limit) | Подключение к реальному Discord, проверка обложки, бейджа Focus, кнопки «Слушать в YouTube Music», очистки при паузе. |

---

## 5. Out-of-Scope, Recommendations & Open Questions + Verification Notes

### 5.1 Осознанно вне скоупа (Out-of-Scope — не переносить)

1. **R9b — PhoeCord presence filter (`phoecord.py`, Rust WASM-плагин, TOML/CLI-редактор, `--uninstall-cleanup`):** нарушение Discord ToS, привязка к неофициальному Discord Phoenix, ~1800 LOC сложного хрупкого кода с риском повредить сторонний конфиг.
2. **Инфраструктура Python / `pywebview`:**
   - `Api.ping`, `Api.log_js`, `Api.__init__` / generic `_call` (заменены JVM-логированием, `CrashLog` и типобезопасными колбэками).
   - Защита встроенного браузера `app.py:24-109, 304-352` (local-URL check, чистка stale WebView-папок, блокировка external drag-and-drop в основном окне — в Compose Desktop нет DOM/навигации; изоляцию перенести **только** в отдельный WebView2-хелпер входа в R1).
   - `pip` / `requirements.lock` dependency-diff инсталлятор в `updater.py` (заменён версионным `versions/<v>/app/` на JVM).
   - Пул `yt-dlp` Python-процессов (`ytmusic.py:475-498`) как постоянный бэкенд (в unified прямое `InnerTube` + `Deno`/`yt_dlp_ejs` JS-решатель; если потребуется аварийный fallback — только как внешний конфигурируемый кли-инструмент, не встроенный Python).
   - Устаревший `auth.py` OAuth revoke для `oauth-token.bin` (относится только к сборкам 2025–2026 до перехода на cookies).
3. **Функции, отсутствующие и в старом Windows-десктопе (не путать с паритетом):**
   - Drag-and-drop перестановка очереди, история/подсказки поиска, прокрутка громкости колесом мыши.
   - Офлайн-перевод субтитров на ПК (на Android это ML Kit; на старом Windows-десктопе его не было).
   - Виджет рабочего стола (Android-only `PlayerWidget`).
4. **Платформенные треки E1–E3 (macOS / физический Android NPU / iOS):** заблокированы отсутствием Mac/Xcode/физических устройств; вне Windows-паритета.

### 5.2 Рекомендации и открытые вопросы владельцу

Для финализации дорожной карты после завершения W2, W3, W6, W7, W8 требуется подтверждение владельца всего по **5 коротким решениям**:

1. **R1 — способ прямого YouTube-входа на Windows:** достаточно ли связки **E2EE QR с телефона (`yt.sync.*`) + Google OIDC в системном браузере** на первом этапе, или отдельный **изолированный WebView2 helper-процесс** (`native/win_auth_webview`) нужен сразу в первом релизе Windows-клиента?
2. **R3 — стратегия AAC/MP4 в `xcore`:** подтверждаете ли предложенную архитектуру **встроенный ISO-BMFF демуксер + Windows Media Foundation MFT + `ma_resampler` → 48 кГц** (0 внешних зависимостей, 0 лицензионных проблем, совместимо с локальным Focus), с последующим `AudioToolbox` на macOS/iOS?
3. **R4b и R9a/R9b — состав опционального паритета:**
   - Включать ли **R9a (Discord RPC)** в план после R8 (и по умолчанию `enabled=true` или opt-in `false`)?
   - Подтверждаете ли перенос **R9b (PhoeCord)** в Out-of-Scope?
   - Нужен ли **R4b (`TrackVideo` / `#npHover` видео на ПК)** в ближайших релизах или отложить после R8?
4. **R7 — приоритет локальной папки vs сетевых загрузок:** при выбранной пользователем локальной папке музыки сохраняем гибрид (сначала ищем совпадение в папке, иначе качаем из сети при ручном/smart сохранении), или в режиме папки полностью отключаем сетевое скачивание?
5. **R8a — миграция профиля при замене 0.3.53:** оставлять unified-профиль `%LOCALAPPDATA%\xMusic-Unified` изолированным до финального cutover, а в установщике R8a предусмотреть явный одноразовый мастер переноса настроек/истории из `%APPDATA%\xMusic`?

### 5.3 Рекомендуемый порядок исполнения после merge W2, W3, W6, W7, W8

1. **Волна 1 (ядро и стабильность):** **R0** + **R2** + **P6.3** (выбор WASAPI-устройства и `output_latency_ms` в `xcore`).
2. **Волна 2 (аккаунт и звук):** **P9 + R1** (YouTube/Google/QR/Deno) параллельно с **P8 + R6** (C++ FIR EQ + 6 хоткеев + DWM + UI звука/EQ).
3. **Волна 3 (форматы и медиа):** **R3** (AAC/MP4 в `xcore` + поповер качества) → **R7** (локальные форматы WAV/FLAC/MP3/OGG + папка-библиотека) + **R4a** (лайк в строке, repair, контекстные меню).
4. **Волна 4 (ML и релиз):** **P10a/b + R5** (DirectML worker, пресеты, `low_load`, live-отчёт, WebRTC Focus Host) → **P10c + R8a/R8b** (`jpackage` app-image + `xMusic.exe` лаунчер + установщик + `DesktopUpdater`) → опционально **R9a** (Discord RPC) и **R4b** (`TrackVideo`).

---

### 5.4 Verification Notes (фактически проверенные файлы)

Все выводы выше опираются на прямое чтение исходного кода (без запуска мутирующих команд и без правки файлов):

- **Планы, обзоры и ADR (`docs/unified/`):**
  - [2026-12-27-astra-parity-audit.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-27-astra-parity-audit.md) (строки 1–152)
  - [2026-12-27-astra-p5-p7-fixes-spec.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-27-astra-p5-p7-fixes-spec.md) (полностью, W1–W8)
  - [2026-12-27-astra-review-p5-p7.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-27-astra-review-p5-p7.md) (B1–B2, H1–H9, M1–M12, L1–L6)
  - [2026-12-27-neon-xhigh-unfinished-audit-plan.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-27-neon-xhigh-unfinished-audit-plan.md) (P5–P10)
  - [2026-12-27-parity-recheck-draft.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-27-parity-recheck-draft.md)
  - [03-adr.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/03-adr.md) (ADR-001..ADR-009, решение владельца по ADR-008)
- **Unified-репозиторий (`HEAD c39cb07`, после merge W1 `375fec0`, W4 `785beee`, W5 `4b990b7`):**
  - `native/xcore/`: [CMakeLists.txt](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/CMakeLists.txt), [include/xcore.h](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/include/xcore.h), [src/engine.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/engine.cpp), [src/track.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/track.cpp), [src/webm.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/webm.cpp), [src/bytestore.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/bytestore.cpp), [src/pcmstore.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/pcmstore.cpp), [src/mdx_stft.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/mdx_stft.cpp), [src/miniaudio_impl.c](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/src/miniaudio_impl.c), [desktop/xcore_jni_desktop.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/xcore/desktop/xcore_jni_desktop.cpp)
  - `native/win_smtc/`: [src/win_smtc_jni.cpp](file:///C:/Users/milma/RiderProjects/xMusic/native/win_smtc/src/win_smtc_jni.cpp)
  - `:audio`, `:base`, `:net`, `:player`, `:ml`, `:offload`, `:ui`: `AudioEngine.kt`, `AudioEngine.desktop.kt`, `XCoreNative.kt`, `dsp/*`, `Lang.kt`, `CapabilityRegistry.kt`, `AudioQualityPolicy.kt`, `Models.kt`, `JsChallengeSolver.kt`, `InnerTube.kt`, `StreamLoader.kt`, `Downloads.kt`, `QueueWindow.kt`, `ServerResume.kt`, `Player.kt`, `ModelDescriptor.kt`, `MlRuntime.kt`, `VerificationReports.kt`, `SeparatorProvider.kt`, `FileArtifactStore.kt`, `WindowsDirectMlBridge.kt`, `LocalFocus.kt`, `OffloadClient.kt`, `RtcLink.desktop.kt`, `XaFrame.kt`, `HostGrid.kt`, `FocusHostCore.kt`, `App.kt`, `Pages.kt`, `PlayerBar.kt`, `NowPlayingPane.kt`, `Design.kt`, `ConnectViews.kt`, `CapabilityUi.kt`, `UpdateCard.kt`, `UpdateUi.kt`, `TrackVideo.desktop.kt`, `Theme.kt`, `DesktopShortcuts.kt`
  - `apps/desktop/`: [build.gradle.kts](file:///C:/Users/milma/RiderProjects/xMusic/apps/desktop/build.gradle.kts), `Main.kt`, `DesktopGraph.kt`, `DesktopSettingsCard.kt`, `DesktopIntegration.kt`, `WindowsIntegration.kt`, `WindowsSmtcBridge.kt`, `WindowsPowerEvents.kt`, `DesktopDownloads.kt`, `DesktopConnect.kt`, `DesktopSecretStore.kt`, `DesktopResume.kt`, `SingleInstanceLock.kt`, `DesktopPersonalizationStore.kt`, `DesktopPersonalizationService.kt`, `FilePrefs.kt`, `DesktopOs.kt`, `Ed25519.kt`
- **Эталонный `old/xmusic-desktop` (`@549595c`, v0.3.53):**
  - `xmusic/`: `settings.py`, `api.py`, `app.py`, `player.py`, `downloads.py`, `integration.py`, `updater.py`, `update_config.json`, `discord_rpc.py`, `discord_app.json`, `phoecord.py`, `hotkeys.py`, `smtc.py`, `netspeed.py`, `auth.py`, `secure_store.py`, `paths.py`, `render.py`, `cache.py`, `track.py`, `personalization.py`
  - `xmusic/audio/`: `bytestore.py`, `decoder.py`, `engine.py`, `eq.py`, `resample.py`, `track_audio.py`
  - `xmusic/providers/`: `ytmusic.py`, `resolver.py`, `_solver_worker.js`
  - `xmusic/connect/`: `client.py`, `google_signin.py`, `google_oauth.json`, `host.py`
  - `xmusic/separation/`: `models.py`, `mdx.py`, `stft.py`, `worker.py`
  - `xmusic/ui/`: `index.html`, `app.js`, `app.css`
  - `xmusic/resources/phoecord/xmusic_only_presence/*` и `tools/`: `launcher.pyw`, `release.py`, `installer/build_installer.py`, `installer/csharp/{Program,Bridge,Payload,FolderPicker}.cs`, `phoecord-xmusic-presence/src/lib.rs`
