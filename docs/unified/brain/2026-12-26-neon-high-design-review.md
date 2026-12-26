<!-- gemini-flow plan | model: gemini-4-neon-high | utc: 20261226T200602Z | complete: True | workdir: C:\Users\milma\RiderProjects\xMusic -->

# Дизайн-ревью и план доработки `unified/` (xMusic Compose Multiplatform)

> Режим: read-only анализ по фактическому коду `C:\Users\milma\RiderProjects\xMusic` (ветка `feat/unified-multiplatform`, коммит `549595c`, untracked `unified/` и `docs/unified/`). Эталонные `xmusic/` и `mobile/` не изменялись.
> Примечание: в репозитории нет темы «Neon High» — канонический дизайн-код xMusic — **монохромный xCloud glass** (чёрный, белый, серые; красный только для ошибок; шрифт Onest; пружины `lively`/`soft`), зафиксированный в [app.css](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css) и [Theme.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Theme.kt).

---

## 1. Анализ проблемы и архитектуры (Problem & Architecture Analysis)

### Что уже сделано хорошо
В `unified/` уже собран рабочий вертикальный срез (W1–W8 по плану [2026-12-26-neon-xhigh-review.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/brain/2026-12-26-neon-xhigh-review.md)):
- **Единый `App` и сохранность состояния при resize:** `route`, `catalogHistory`, `PageCache`, `expanded`, `showQueue`, `settingsTab` подняты выше `BoxWithConstraints` в [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt#L215-L307) и [AdaptiveScaffold.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/AdaptiveScaffold.kt#L30-L80).
- **Честный `CapabilityRegistry`:** [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt#L294-L393) и [CapabilityUi.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/CapabilityUi.kt) убирают фиктивные переключатели и изолируют профиль `xMusic-Unified`.
- **Чистый lifecycle на Desktop:** [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt#L103-L181) и [Main.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt#L93-L183) реализуют ограниченный по времени идемпотентный shutdown и smoke-метрики.

### Ключевой архитектурный и UX-разрыв
Текущий `:ui` в `unified/` представляет собой **телефонный интерфейс из `mobile/shared`, обёрнутый в три новых desktop-контейнера** (`SideNavigationRail`, `MiniPlayerBar`, `NowPlayingPane`), без доводки самих экранов, плотности, мышиного/клавиатурного взаимодействия и визуального паритета с эталонным Windows UI ([index.html](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/index.html), [app.css](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css), [app.js](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.js)).

Из-за этого на реальном Windows-окне (особенно на дефолтном размере `900×640` из [DesktopOs.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopOs.kt#L134-L135)) возникают **критические поломки вёрстки и навигации**:
1. В правой панели `NowPlayingPane` на `900×640` пропадают кнопки управления воспроизведением (уходят под скрытый скролл), а названия треков в очереди сжимаются до **46 dp (~4–5 букв)**.
2. Горизонтальные полки `LazyRow` невозможно прокручивать обычной мышкой (нет стрелок `.row-nav`, нет скроллбаров, нет горизонтальной прокрутки колесом).
3. Из альбомов/плейлистов (`CollectionPage`) нельзя вернуться назад мышкой — нет кнопки «Назад».
4. Нарушены базовые правила дизайн-кода (все обычные тосты и выключенный звук рисуются красным цветом ошибки; Material3-диалоги/меню используют не Onest).
5. Не завершена финальная сдача W9/W10: отсутствует `docs/unified/05-session-report.md`, не синхронизирован манифест `sync-mobile.ps1`, ветка `feat/unified-multiplatform` не закоммичена.

---

## 2. Найденные баги, риски и крайние случаи (Bugs, Risks & Edge Cases)

### P0 — Критические дефекты (ломают базовое использование на Desktop)

1. **На дефолтном окне `900×640` в `NowPlayingPane` исчезают кнопки Play/Pause, Seek и Volume**
   - Где: [NowPlayingPane.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/NowPlayingPane.kt#L63-L171), [DesktopOs.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopOs.kt#L134-L135), [WindowLayout.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/WindowLayout.kt#L43).
   - Механизм: при `900×640` включается `EXPANDED`, при этом `useCompactArtwork(640f) == false` (порог 600 dp). Внутренняя высота карточки: `640 - 24 (outer) - 28 (inner) - 36 (SectionTitle) ≈ 552 dp`. Оба дочерних контейнера — верхняя `Column` ([NowPlayingPane.kt:72](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/NowPlayingPane.kt#L72)) и `QueueContent` ([NowPlayingPane.kt:168](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/NowPlayingPane.kt#L168)) — имеют `Modifier.weight(1f)` и делят высоту **50/50 (~276 dp на блок)**. При этом одна обложка `minOf(maxWidth, 260.dp)` занимает **260×260 dp**! Весь остальной блок (~510 dp: название, исполнитель, seek, кнопки транспорта, shuffle/repeat, громкость) оказывается **за пределами видимости внутри скрытого внутреннего скролла**.
   - Кроме того, когда `song == null`, панель всё равно рендерит двойной пустой экран: «Ничего не играет» сверху и «Очередь / Очередь пуста» снизу ([NowPlayingPane.kt:66-70, 163](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/NowPlayingPane.kt#L66-L70)).

2. **В очереди `NowPlayingPane` на текст трека остаётся 46 dp (~4–5 символов), в компактных полках Главной — 98 dp**
   - Где: [NowPlayingPane.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/NowPlayingPane.kt#L163-L170), [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L751-L755), [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1301-L1312), [Design.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Design.kt#L339-L361).
   - Расчёт для дефолтной панели `300 dp` ([WindowLayout.kt:48](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/desktopTest/kotlin/win/milmanart/xmusic/ui/WindowLayoutTest.kt#L48)): `300 - 12 (end pad) - 28 (card pad) = 260 dp`. Минус кнопка удаления `36 dp` → `TrackRow` получает `224 dp`. Внутри `TrackRow`: `20 (padding) + 28 (номер) + 36 (3×gap 12) + 44 (обложка) + 50 (длительность) = 178 dp`. На `Column(weight(1f))` с названием и автором остаётся **`224 - 178 = 46 dp`**!
   - Для сравнения: в эталонном [app.css](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css#L580-L593) и в `.home-track-group`, и в `.queue-panel-list` длительность и альбом скрываются, а отступы сжимаются.

3. **Горизонтальные полки (`LazyRow`) не прокручиваются обычной мышью на Windows**
   - Где: [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L304-L314) (`tileRow`), [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L671-L689) (`HomeFilters`), [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L748-L759) (`catalogShelf`), [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L764-L779) (`HomeTopics`).
   - В Compose Desktop `LazyRow` не перетаскивается мышью и не крутится вертикальным колесом (только Shift+Wheel или тачпад). Кнопки навигации влево/вправо (`.row-nav.prev`/`.next` как в [app.css](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css#L131-L140) и [app.js](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.js#L291-L300)) и `HorizontalScrollbar` отсутствуют.

4. **На странице альбома/плейлиста (`CollectionPage`) нет кнопки «Назад»**
   - Где: [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1861-L1955) vs [ArtistPage](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1785-L1789), [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt#L780-L781).
   - У `CollectionPage` даже нет параметра `onBack`. На Android выручает системный жест «Назад», а на Desktop пользователь с мышью вообще не имеет визуального способа вернуться из альбома/плейлиста.

5. **Горячие клавиши (`Space`, `Ctrl+F`, `Ctrl+←/→`, `Esc`) «умирают» после первого поиска**
   - Где: [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt#L487), [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt#L531-L562), [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L802), [Main.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt#L113-L117).
   - `rootFocus.requestFocus()` вызывается ровно один раз при старте. Когда пользователь нажимает Enter в `SearchPage`, вызывается `focus.clearFocus()` ([Pages.kt:802](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L802)), фокус снимается со всего дерева, и `Box.onPreviewKeyEvent` перестаёт получать события клавиатуры. Кроме того, `Window(...)` в `Main.kt` не передаёт `onPreviewKeyEvent`, а `DesktopShortcuts.kt:68` блокирует `Ctrl+F` при фокусе в поле настроек и не снимает фокус с поля поиска по `Esc`.

6. **Потеря ключевых функций плеера в зависимости от ширины окна**
   - **При ширине `≥840 dp` (`EXPANDED`):** [App.kt:501-504](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt#L501-L504) принудительно закрывает `ExpandedPlayer`, а в `NowPlayingPane` отсутствуют: **текст песни/субтитры**, **«О треке»** (альбом, год, биография), **кнопка Like** и **`RemotePlaybackLabel`**. На широком десктопе пользователь вообще лишается текста песен и сведений о треке.
   - **При ширине `<840 dp` (`COMPACT` / `MEDIUM`):** `VolumeRow` есть только в `NowPlayingPane` и `DevicesSheet` (для remote). Ни в `MiniPlayerBar`, ни в `ExpandedPlayer` ([PlayerBar.kt:284-600, 1011-1089](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L1011-L1089)) регулятора громкости нет — при окне уже `840 dp` на Desktop невозможно изменить громкость!

---

### P1 — Серьёзные визуальные, дизайн-системные и UX-дефекты

7. **Нарушение главного правила монохромного дизайн-кода («красный только для ошибок»)**
   - **Все тосты красные:** в [App.kt:809-810](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt#L809-L810) любой тост рендерится цветами `x.err` на `x.errContainer` — включая информационные («Добавлено в плейлист», «Вы вошли», «Имя устройства сохранено», «YouTube Music подключён»). Дополнительно: ключ `Platform.monoMs()` ([App.kt:798, 910](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt#L798)) при двух тостах в одну миллисекунду вызовет падение Compose `Duplicate key`.
   - **Красный значок mute:** в [PlayerBar.kt:892](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L892) выключенный звук красится в `x.err` вместо нейтральной иконки `VolumeOff` (`x.outline` / `x.onSurfaceVariant`).

8. **Тосты и уведомление «Скопировано» перекрывают `MiniPlayerBar` в `MEDIUM` (600–839 dp)**
   - Где: [App.kt:530, 789, 894](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt#L530).
   - `val chromeHeight = if (isCompact) chrome.height() else 0.dp` — в `MEDIUM` `MiniPlayerBar` занимает ~84 dp снизу, но `chromeHeight = 0.dp`, поэтому тосты и `volumeHud` ложатся прямо поверх кнопок плеера.

9. **Отсутствие desktop-интерактивности (требование `01-architecture-unified.md` §8 и ADR-006 не выполнено)**
   - В [Design.kt:104-124](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Design.kt#L104-L124) `pressable` / `pressableLong` задают `indication = null`: нет hover-подсветки, нет курсора `PointerIcon.Hand`, нет видимого focus-ring для клавиатурного `Tab` (`:focus-visible` из [app.css:52](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css#L52)).
   - Нет правого клика (ПКМ) ни на `TrackRow`, ни на `TileCard`, ни на `ArtistLine` — для меню трека на Windows приходится зажимать ЛКМ на 500 мс как на телефоне!
   - У `ArtistLine` ([Design.kt:298-335](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Design.kt#L298-L335)) нет подчёркивания имени исполнителя при наведении (решение владельца от 03.12.2026).
   - У `TileCard` ([Design.kt:376-388](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Design.kt#L376-L388)) нет hover-подъёма (`.lift`) и hover-кнопки Play (`.play-overlay`).
   - У `SeekRow` ([PlayerBar.kt:811-862](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L811-L862)) ползунок (`thumb`) и утолщение дорожки (`6→8 dp`) появляются только при drag, а не при hover; кроме того, при `frac == 0` и `frac == 1` thumb (`offset(w * frac - 7.dp)`) вылезает на 7 dp поверх таймкодов (та же проблема в `VolumeRow` [PlayerBar.kt:940](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L940)).
   - Нет `VerticalScrollbar` на `Stage` и `QueueContent`, и нет кнопки обновления (Refresh) на Desktop (где `PullToRefreshBox` недоступен мышкой).

10. **`SideNavigationRail` обрезает русские подписи, без логотипа и без пружинного индикатора**
    - Где: [SideNavigation.kt:42-96](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/SideNavigation.kt#L42-L96), [WindowLayout.kt:27](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/WindowLayout.kt#L27).
    - При `sideRailWidth = 88.dp`, `padding(start = 10.dp)` и `padding(horizontal = 6.dp)` на кнопку остаётся **66 dp** — слово «Библиотека» (10 букв, 10 sp) режется эллипсисом, особенно при 125–150% DPI Windows.
    - Нет бренда `xMusic` / `x` сверху (как в [index.html:14](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/index.html#L14) и [app.css:83-84, 519-520](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css#L83-L84)).
    - Нет плавного вертикального `rail-drop` (как в [Rail](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L973-L987) и [app.js:65-76](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.js#L65-L76)).
    - Используется `x.glassFill` вместо `x.glassFillSoft` (`.rail.glass.soft`).

11. **`LibraryPage` захардкодила 2 колонки с карточками `width = 300.dp`**
    - Где: [Pages.kt:1238-1247](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1238-L1247).
    - На широком окне (1280–1920 dp) сетка остаётся двухколоночной с огромным пустым пространством справа от каждой карточки (в эталоне `repeat(auto-fill, minmax(172px, 1fr))` — [app.css:142](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css#L142)).
    - В гостевом режиме на Desktop (`!ytSignedIn`, `downloadsEnabled = false`) вкладки «Библиотека | Загруженное» ([Pages.kt:1066-1071](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1066-L1071)) показывают одну и ту же карточку «Гостевой режим».

12. **Мобильные `ModalBottomSheet` и растянутые во всю ширину листы на Desktop**
    - [ActionsSheet.kt:34, 75](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/ActionsSheet.kt#L34): `SongActionsSheet` и `TileActionsSheet` всегда открывают мобильный `ModalBottomSheet` со стопкой pill-кнопок вместо компактного desktop-контекстного меню / центрированной glass-карточки со строками меню (`.menu-item` в [app.css:415-418](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css#L415-L418)).
    - [ConnectViews.kt:519, 643, 703](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/ConnectViews.kt#L519): `DevicesSheet`, `YtSyncSheet`, `YtSyncShowSheet` имеют `fillMaxWidth()` без `widthIn(max = 460.dp)` — растягиваются на весь монитор.
    - [PersonalizationUi.kt:67, 133](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PersonalizationUi.kt#L67): использует сырые Material3 `AlertDialog` и `TextButton` вместо `.glass(..., x.glassFillStrong)` + `Btn`; `BackupPasswordDialog` не маскирует пароль (`PasswordVisualTransformation`) и не вызывает `trackTextInputFocus`.

13. **Недоделки Desktop-хоста (`Main.kt`)**
    - [Main.kt:153-162](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt#L153-L162): **`onCopyText` не передан в `App(...)`** (`null` по умолчанию) — на Desktop вообще не работает копирование названий, исполнителей и журнала воспроизведения!
    - [Main.kt:113-117](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt#L113-L117): не задана иконка окна `icon` (показывается стандартная иконка Java вместо графитового логотипа xMusic).
    - [Main.kt:197-215](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt#L197-L215): `AudioEngineUnavailableBanner` обёрнут в голый `MaterialTheme` вне `XTheme` (чужой шрифт, хардкод `0xFF8C1D18`, нет `.glass()`, перекрывает `PageTitle`, нет кнопок «Скрыть» / «Повторить»).
    - В тёмной теме Windows 11 системная шапка окна остаётся белой (нет `DWMWA_USE_IMMERSIVE_DARK_MODE`).

14. **Язык, дублирование и инженерный жаргон в Настройках + разъехавшийся профиль языка**
    - **Переключение языка не обновляет `CapabilityRegistry`:** [DesktopGraph.kt:298](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt#L298) запекает RU/EN-строки один раз при старте. После переключения `Настройки → Язык → English` все `CapabilityStatusRow` остаются на русском до перезапуска.
    - **Дубли и жаргон в UI:**
      - [Pages.kt:1511-1552](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1511-L1552): `FOCUS_LOCAL` при наличии `onFocusModuleToggle` выводится дважды подряд (в карточке «Шумоподавление» и в карточке «Focus»).
      - [Pages.kt:1428-1431](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1428-L1431): двойной префикс «Гостевой режим · Недоступно: Desktop-срез работает только в гостевом режиме…».
      - [Pages.kt:1554-1567](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1554-L1567): двойное объяснение недоступности EQ.
      - [DesktopGraph.kt:311-368](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt#L311-L368): пользовательские настройки показывают внутренние термины (`:audio`, `xcore`, `connect = null`, `desktop-срез`, `ML Kit`, `Python-разделитель`).
    - **Разные каталоги профиля:** [AppLanguage.desktop.kt:12-14](file:///C:/Users/milma/RiderProjects/xMusic/unified/base/src/desktopMain/kotlin/win/milmanart/xmusic/AppLanguage.desktop.kt#L12-L14) пишет `language.txt` в `%APPDATA%\xMusic-Unified` (игнорируя `-Dxmusic.desktop.profileDir`), тогда как [DesktopOs.kt:65-66](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopOs.kt#L65-L66) хранит `prefs.json` в `%LOCALAPPDATA%\xMusic-Unified`.

---

### P2 — Полировка дизайн-системы, типографики и мелкие баги

15. **Потерян `hazeSource(haze)` в `App.kt`:** [App.kt:73, 445](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt#L73) импортирует `hazeSource` и создаёт `HazeState`, но нигде не навешивает `.hazeSource(haze)` на сцену страниц — живой блюр в `ExpandedPlayer` на `COMPACT` фактически не работает.
16. **Типографика Material3 не использует Onest:** [Theme.kt:111-113](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Theme.kt#L111-L113) не передаёт `typography` в `MaterialTheme(...)`, поэтому `DropdownMenuItem` ([Pages.kt:1196](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1196), [PlayerBar.kt:697](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L697)), `AlertDialog` и `TextButton` рендерятся системным шрифтом вместо Onest. Сами `DropdownMenu` без `containerColor = x.glassFillStrong` и `RoundedCornerShape(16.dp)`.
17. **Пропорции и отступы на Desktop vs `app.css`:**
    - `HomeChip` ([Pages.kt:717](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L717)): `vertical = 15.dp` делает чипы высотой ~50 dp (в [app.css:118](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css#L118) — `padding: 8px 14px; min-height: 36px`).
    - `SearchPage` ([Pages.kt:831-876](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L831-L876)): нет кнопки очистки (`×`) внутри поля поиска; строка поиска тянется на 100% ширины (в эталоне `max-width: 640px`); чипы фильтров (`search-filters`) показываются даже до первого запроса (`r == null`); нет пустой подсказки на старте.
    - `SettingsPage` ([Pages.kt:1371-1577, 1708-1717](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1708-L1717)): карточки не ограничены `widthIn(max = 860.dp)` ([app.css:421](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css#L421)), а `SetRow` всегда вертикальный даже на широком экране (без горизонтального ряда и разделителей `outlineVariant`).
    - `ExpandedPlayer` ([PlayerBar.kt:339-342, 401-590](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L339-L342)): в `MEDIUM` нет ограничения ширины (`widthIn(max = 640.dp)`), а загрузка текста песни стартует только после ручного скролла без какой-либо визуальной подсказки, что текст ниже.
    - `Segment` ([Design.kt:192-211](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Design.kt#L192-L211)): потеряна скользящая пружинная пилюля (`movePill`), хотя KDoc обещает её.
    - Мелкие баги в `Pages.kt`: дублирующийся импорт `rememberLazyListState` ([Pages.kt:32, 36](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L32-L36)), `collectAsState()` вместо `collectAsStateWithLifecycle()` ([Pages.kt:1061, 1590](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1061)), `O(N²)` `shelf.tiles.indexOf(tile)` ([Pages.kt:753](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L753)), `ArtistPage` не передаёт `onTileLongPress` в `tileRow` ([Pages.kt:1852](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1852)), `Switch` в [ConnectViews.kt:386, 414](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/ConnectViews.kt#L386) без монохромных `SwitchDefaults.colors`.
18. **Незавершённые пункты W9/W10:** отсутствует `docs/unified/05-session-report.md`, не прогнан финальный `sync-mobile.ps1 -Mode Check` после правок UI, `unified/` и `docs/unified/` не закоммичены.

---

## 3. Подробный план доработки (Detailed Actionable Plan)

Все правки вносятся **только внутри `unified/` и `docs/unified/`**. `mobile/`, `xmusic/`, `connect_server/` не трогаем. Поведение `COMPACT` (<600 dp) для телефонов сохраняется 1-в-1.

### Фаза 1 — Исправление P0-дефектов вёрстки, навигации и шорткатов

1. **Пересобрать геометрию `NowPlayingPane` и вернуть доступ к Тексту / «О треке» / Like**
   - Файлы: [NowPlayingPane.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/NowPlayingPane.kt), [WindowLayout.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/WindowLayout.kt), [PlayerBar.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt), [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt).
   - Изменения:
     - В `WindowLayout.kt`: увеличить `SIDE_PANE_MIN_WIDTH_DP` с `300f` до `320f` (оставив `EXPANDED_BREAKPOINT_DP = 840f` или `900f` с проверкой `MIN_MAIN_CONTENT_WIDTH_DP = 420f`, при 900 dp: `900 - 92 - 320 = 488 >= 420`), поднять `SHORT_WINDOW_HEIGHT_DP` до `700f` (либо рассчитывать размер обложки динамически от `maxHeight`: `coverSize = when { maxHeight < 660.dp -> 0.dp; maxHeight < 780.dp -> 136.dp; else -> minOf(maxWidth - 28.dp, 200.dp) }` — при `height < 660dp` использовать компактную горизонтальную шапку: обложка `56×56 dp` слева + название/исполнитель справа, как в `.np`!).
     - В `NowPlayingPane`: **убрать `weight(1f, fill = false)` с верхнего блока плеера**! Верхний блок (шапка трека, seek, транспорт, громкость) должен всегда занимать свою естественную высоту (`wrapContentHeight()`), без обрезания и без вложенного скролла, а всё оставшееся место ниже (`weight(1f)`) отдавать нижней секции с `Segment`: **`Очередь | Текст | О треке`**.
     - При `song == null`: рендерить один цельный центрированный empty-state (`EmptyCard`-стиль без дублирования «Очередь пуста»).
     - Добавить в `NowPlayingPane` кнопку Like (с проверкой `signedIn`/`onSignIn`), `RemotePlaybackLabel`, и вкладки `Текст` (переиспользовать извлечённый из `ExpandedPlayer` composable `TrackLyricsPane`) и `О треке` (переиспользовать содержимое `TrackInfoDialog` без модального окна).
     - В `ExpandedPlayer` и `MiniPlayerBar`: добавить опциональный `VolumeRow` / иконку громкости с компактным поповером для Desktop, когда `layout != WindowLayout.EXPANDED` (прокинуть флаг `showVolumeControl: Boolean`, на Android `false`, на Desktop `true`), чтобы громкость была доступна на **любой** ширине окна.

2. **Сделать `TrackRow` адаптивным по плотности (очередь и компактные полки)**
   - Файлы: [Design.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Design.kt), [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt).
   - Изменения:
     - В `TrackRow(...)` добавить параметры `compact: Boolean = false` (скрывает номер и длительность, уменьшает `thumb` до `40.dp`, `gap = 10.dp`, `horizontal padding = 8.dp`) и `trailing: (@Composable () -> Unit)? = null` (hover-действия и кнопка удаления в очереди).
     - В `QueueContent` ([Pages.kt:1304](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1304)): при отображении в `NowPlayingPane` передавать `compact = true` — освобождается `+90 dp` ширины (итого `~155–210 dp` на название/автора вместо 46 dp!).
     - В `catalogShelf` ([Pages.kt:751](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L751)): увеличить ширину колонки с `276.dp` до `300.dp` (на не-compact) и передавать `compact = true` + корректный индекс `chunkIdx * 4 + rowIdx + 1` вместо `shelf.tiles.indexOf(tile)`.

3. **Добавить горизонтальную навигацию мышью на все `LazyRow` и вертикальные скроллбары**
   - Файлы: [Design.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Design.kt), [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt), новые platform actuals `DesktopScroll.kt` (`commonMain`/`desktopMain`/`androidMain`/`iosMain`).
   - Изменения:
     - Создать обёртку `HorizontalShelfRow(state, content)` (аналог `rowScroll` из [app.js:291-300](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.js#L291-L300)):
       - На `MEDIUM`/`EXPANDED` показывать круглые кнопки `.row-nav.prev` / `.row-nav.next` (`40.dp`, `glass(..., x.glassFillStrong)`, появляются при `canScrollBackward` / `canScrollForward`, анимированный `animateScrollBy(±step)`).
       - В `desktopMain` добавить `expect/actual` для `HorizontalScrollbar` / `VerticalScrollbar` (в монохромном стиле `surfaceContainerHigh`, `RoundedCornerShape(999.dp)` как в [app.css:53-55](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css#L53-L55)) и обработку `Shift+Wheel` / горизонтального колеса.
     - Подключить `HorizontalShelfRow` в `tileRow`, `HomeFilters`, `HomeTopics`, `catalogShelf` (compact) и `search-filters`.
     - Подключить `PlatformVerticalScrollbar(list)` в `Stage` ([Pages.kt:186](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L186)) и `QueueContent` ([Pages.kt:1300](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L1300)).

4. **Добавить кнопку «Назад» в `CollectionPage` и кнопку «Обновить» на Desktop**
   - Файлы: [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt), [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt).
   - Изменения:
     - Добавить параметр `onBack: (() -> Unit)? = null` в `CollectionPage`, передать `::leaveCollection` из [App.kt:780](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt#L780).
     - Отрисовать в шапке `CollectionPage` над `.hero` аккуратную pill-кнопку `← Назад` (`XIcons.Back`), с `testTag("collection-back")`.
     - В `Stage` / заголовке `HomePage` и `LibraryPage` при `layout != WindowLayout.COMPACT` и `onRefresh != null`: показывать компактную иконку обновления рядом с `PageTitle` (вместо недоступного мышкой `PullToRefreshBox`, который оставить только для `COMPACT`).

5. **Починить жизненный цикл фокуса и шорткатов (`DesktopShortcuts`)**
   - Файлы: [DesktopShortcuts.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/DesktopShortcuts.kt), [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt), [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt), [Main.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt).
   - Изменения:
     - Вынести единый диспетчер `ShortcutController` (или колбэк `onWindowKeyEvent: (KeyEvent) -> Boolean`), подключаемый **на уровне `Window(onPreviewKeyEvent = ...)`** в [Main.kt:113](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt#L113) (с сохранением `Box.onPreviewKeyEvent` для Compose UI-тестов).
     - В `SearchPage.run()` ([Pages.kt:802](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L802)) после `focus.clearFocus()` возвращать фокус на `rootFocus` (если передан) и позволять `Esc` внутри `BasicTextField` снимать фокус (возвращая `ShortcutAction.BLUR_INPUT`).
     - Разрешить `Ctrl/⌘ + F` даже когда фокус в другом текстовом поле (например, имя устройства), и добавить `M` (mute), `↑`/`↓` или `Ctrl+↑`/`↓` (громкость ±5%), `←`/`→` без модификаторов (перемотка ±5 с, когда не в текстовом поле).

---

### Фаза 2 — Монохромный дизайн-код, desktop-эргономика мыши/клавиатуры и диалоги

6. **Исправить семантику цветов: тосты и громкость (строгий монохром)**
   - Файлы: [Theme.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Theme.kt), [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt), [PlayerBar.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt), [Icons.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Icons.kt).
   - Изменения:
     - В `App.kt`: заменить `Pair<Long, String>` на `data class ToastMsg(val id: Long, val text: String, val kind: ToastKind)` с монотонным счётчиком `nextToastId++` (исключить коллизию ключей!). `ToastKind.INFO` → `x.glassFillStrong` + `x.onSurface`; `ToastKind.ERROR` → `x.errContainer` + `x.err`.
     - В `App.kt:530`: учитывать высоту `MiniPlayerBar` в `MEDIUM` (`val toastBottom = when { isCompact -> chrome.height() + 8.dp; layout == WindowLayout.MEDIUM && ui.current != null -> 88.dp; else -> 16.dp }`).
     - В `Icons.kt`: добавить `XIcons.VolumeOff`. В `PlayerBar.kt:885-893`: при `frac <= 0.02f` рисовать `XIcons.VolumeOff` с `tint = x.outline` (НЕ `x.err`!).
     - В `Theme.kt`: добавить `Typography` на базе `onest()` и передать его в `MaterialTheme(colorScheme = scheme, typography = xTypography(font), content = content)` — все Material3-меню и диалоги автоматически перейдут на Onest.

7. **Добавить hover, курсор, focus-ring, ПКМ-меню и hover-оверлей карточек**
   - Файлы: [Design.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Design.kt), [PlayerBar.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt), [ActionsSheet.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/ActionsSheet.kt).
   - Изменения:
     - В `Design.kt`: обновить `pressable` / `pressableLong`:
       - Отслеживать `collectIsHoveredAsState()` и `collectIsFocusedAsState()` через общий `MutableInteractionSource`.
       - Добавлять `PointerIcon.Hand` (`pointerHoverIcon(PointerIcon.Hand)`), мягкую hover-подсветку (`x.surfaceContainer` / `x.surfaceContainerHigh`), и `border(2.dp, x.primary, shape)` при keyboard focus (`:focus-visible`).
       - Добавить helper `Modifier.onSecondaryClick(onContextMenu: () -> Unit)` (через `pointerInput` / `PointerEventType.Press` + `buttons.isSecondaryPressed`), подключить его к `TrackRow`, `TileCard`, `ArtistLine`, и заголовку текущего трека — правый клик на Desktop открывает те же действия, что long-press на телефоне!
     - В `ArtistLine`: добавить `PointerIcon.Hand` и `TextDecoration.Underline` на hover (для наведённого имени исполнителя) + ПКМ-копирование.
     - В `TileCard`: добавить hover-подъём (`translationY = -3.dp` на `soft()` пружине) и круглую hover-кнопку Play в правом нижнем углу обложки для треков/альбомов/плейлистов (`.play-overlay` из [app.css:149-153](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css#L149-L153)).
     - В `SeekRow` и `VolumeRow` ([PlayerBar.kt:811-943](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/PlayerBar.kt#L811-L943)): отслеживать hover для показа `thumb` и увеличения `trackH` (`6→8 dp`); зажать `offset` thumb внутри `[0.dp, maxWidth - 14.dp]` (исправить наезд на таймкоды при 0%/100%); добавить `PointerIcon.Hand`.
     - В `ActionsSheet.kt`: при `LocalWindowLayout.current != WindowLayout.COMPACT` рендерить не мобильный `ModalBottomSheet`, а компактный glass-`Dialog` (`widthIn(max = 320.dp)`, `RoundedCornerShape(18.dp)`, `x.glassFillStrong`) со строками меню full-width (иконка + текст + hover highlight, как `.menu-item` в [app.css:416-418](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css#L416-L418)).
     - В `ConnectViews.kt`: добавить `widthIn(max = 460.dp)` на карточки `DevicesSheet`, `YtSyncSheet`, `YtSyncShowSheet` (центрировать в `Dialog`-стиле на Desktop); монохромные цвета `SwitchDefaults.colors` на `Switch`.
     - В `PersonalizationUi.kt`: заменить сырой `AlertDialog`/`TextButton` на единый glass-`Dialog` + `Btn`; в `BackupPasswordDialog` добавить `PasswordVisualTransformation` и `trackTextInputFocus`.
     - В `DropdownMenu` (`Pages.kt:1194`, `PlayerBar.kt:696`): задать `containerColor = x.glassFillStrong`, `shape = RoundedCornerShape(16.dp)`.

8. **Довести `SideNavigationRail`, `Segment`, `LibraryPage`, `SearchPage`, `SettingsPage` и вернуть `hazeSource`**
   - Файлы: [SideNavigation.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/SideNavigation.kt), [WindowLayout.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/WindowLayout.kt), [Design.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Design.kt), [Pages.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt), [App.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/App.kt).
   - Изменения:
     - `SideNavigationRail`:
       - При ширине `≥1120 dp` показывать широкий сайдбар `208.dp` с логотипом `xMusic` и горизонтальными строками (`Icon + Text(14sp Medium)`), как в [app.css:76, 83-93](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css#L76); при `600..1119 dp` — компактный rail `76.dp` с `x` сверху и иконками с tooltip (без обрезаемого 10sp текста «Библиот…»!).
       - Добавить вертикальный пружинный `rail-drop` (анимируемый `top`/`bottom` как в `Rail` из `PlayerBar.kt:973-987`).
       - Использовать `x.glassFillSoft` (`.rail.glass.soft`).
     - `Segment` ([Design.kt:192-211](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Design.kt#L192-L211)): вернуть скользящую пилюлю (`onGloballyPositioned` + `Animatable` по `x`/`width` на пружине `lively()`).
     - `HomeChip` ([Pages.kt:717](file:///C:/Users/milma/RiderProjects/xMusic/unified/ui/src/commonMain/kotlin/win/milmanart/xmusic/ui/Pages.kt#L717)): уменьшить вертикальный padding на не-compact до `vertical = 8.dp` (`minHeight = 36.dp`, 1-в-1 с [app.css:118](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css#L118)), оставив `12–14.dp` на `COMPACT` под палец.
     - `SearchPage`: ограничить поле поиска `widthIn(max = 640.dp)`, добавить кнопку очистки `XIcons.Close` при `cache.query.isNotEmpty()`, скрывать `search-filters` пока `r == null && submitted.isBlank()`, показать аккуратную подсказку при пустом экране.
     - `LibraryPage`: заменить `items.chunked(2)` на адаптивное число колонок от доступной ширины (`cols = maxOf(2, (contentWidthDp / 184).toInt())`, `TileCard` занимает `Modifier.fillMaxWidth()` внутри `Box(Modifier.weight(1f))`); при `!ytSignedIn && !downloadsEnabled` скрывать бесполезный сегмент «Библиотека | Загруженное».
     - `SettingsPage`: ограничить ширину контента `widthIn(max = 860.dp)`; в `SetRow` на не-compact переходить на горизонтальный `Row` с разделителем `1.dp` `x.outlineVariant` сверху (как `.set-row` в [app.css:422-426](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/app.css#L422-L426)); убрать дублирующуюся карточку `FOCUS_LOCAL` и дублирующийся `StatusLine` в `Equalizer`.
     - `App.kt`: вернуть `.hazeSource(haze)` на контейнер контента при `isCompact` (и не тратить GPU-ресурсы на Haze в `MEDIUM`/`EXPANDED`), почистить дубликат импорта и `collectAsStateWithLifecycle` в `Pages.kt`, прокинуть `onTileLongPress` в `ArtistPage`.

---

### Фаза 3 — Полировка Desktop-хоста и чистота текстов возможностей

9. **Подключить буфер обмена, иконку окна, тёмную шапку Windows и нормальный баннер xcore в `Main.kt`**
   - Файлы: [Main.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/Main.kt), [DesktopGraph.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/apps/desktop/src/desktopMain/kotlin/win/milmanart/xmusic/desktop/DesktopGraph.kt), [AppLanguage.desktop.kt](file:///C:/Users/milma/RiderProjects/xMusic/unified/base/src/desktopMain/kotlin/win/milmanart/xmusic/AppLanguage.desktop.kt).
   - Изменения:
     - Передать `onCopyText = ::copyToDesktopClipboard` в `App(...)` в `Main.kt` (`Toolkit.getDefaultToolkit().systemClipboard.setContents(StringSelection(text), null)`).
     - Скопировать графитовый `xmusic-logo.png` в ресурсы `:apps:desktop` и передать `icon = painterResource(...)` в `Window(...)`.
     - Перенести `AudioEngineUnavailableBanner` внутрь `XTheme` (либо стилизовать токенами `XColors.errContainer`/`err` + `Onest` + `.glass()`), поставить его как non-overlapping top-bar внутри `Column` над `AdaptiveScaffoldLayout` (не поверх `PageTitle`!) с кнопкой закрытия.
     - Синхронизировать системный заголовок окна Windows 11 с `XColors.dark` (если JNA не подключаем в этом срезе — зафиксировать в плане, либо задать `window.background = java.awt.Color(x.bg.toArgb())` чтобы убрать белую вспышку при открытии/ресайзе окна!).
     - В `DesktopGraph.kt`: сделать обновление `CapabilityRegistry` реактивным к смене языка (пересчитывать `desktopCapabilities` при смене `Lang.current`, либо хранить в `FeatureState` стабильный `ReasonCode` без запечённого текста, а детальные инженерные тексты показывать только при `developerMode = true`!). Заменить инженерный жаргон (`:audio`, `xcore`, `connect = null`, `desktop-срез`) на чистые пользовательские формулировки в `CapabilityUi.kt` / `DesktopGraph.kt`.
     - В `AppLanguage.desktop.kt`: выровнять путь `language.txt` с `DesktopProfile` (`-Dxmusic.desktop.profileDir` → `%LOCALAPPDATA%\xMusic-Unified`), чтобы тесты и переносные запуски не читали/не писали в `%APPDATA%`.

---

### Фаза 4 — Финализация W9/W10 (отчёт, синхронизация, коммит)

10. **Обновить манифест `sync-mobile`, оформить `05-session-report.md` и закрыть QA-гейт**
    - Файлы: [upstream-manifest.json](file:///C:/Users/milma/RiderProjects/xMusic/unified/tools/upstream-manifest.json), новый `docs/unified/05-session-report.md`, [03-adr.md](file:///C:/Users/milma/RiderProjects/xMusic/docs/unified/03-adr.md) (обновить таблицу статусов ADR-009 со ссылкой на отчёт).
    - Изменения:
      - Обновить `targetSha256` и режим `adapt` для изменённых файлов `:ui` в `upstream-manifest.json`, убедиться что `sync-mobile.ps1 -Mode Check` проходит с кодом 0.
      - Собрать свежие результаты всех тестов (`--rerun-tasks`), XML-подсчёт по каждому модулю, cold-start + RSS через `stageDesktopRuntime`, проверку `xmusic/`/`mobile/` на отсутствие изменений — и зафиксировать фактические цифры в `docs/unified/05-session-report.md`.

---

## 4. План верификации и тестирования (Verification & Test Plan)

### 4.1. Новые автотесты (добавить в `unified/ui/src/desktopTest` и `unified/apps/desktop/src/desktopTest`)
1. **`NowPlayingPaneLayoutTest` (`AdaptiveUiTest.kt`):**
   - При окне `900×640` и играющем треке кнопка `testTag("play")`, `testTag("seek")`, `testTag("volume")` и первый элемент очереди **все видны (`assertIsDisplayed()`) без прокрутки**, а ширина текстового узла трека в очереди `>= 120.dp`.
   - В `NowPlayingPane` переключение вкладок `Очередь → Текст → О треке` работает и не ломает воспроизведение.
   - При `song == null` не отображается двойной пустой экран.
2. **`DesktopErgonomicsTest` (`AdaptiveUiTest.kt`):**
   - `CollectionPage` отображает `testTag("collection-back")`, клик возвращает на предыдущий экран.
   - `DesktopShortcuts`: после `performClick()` на поле поиска → `performImeAction()` (`Search`) → `Space` снова вызывает `togglePlay`, `Ctrl+F` снова фокусирует поиск.
   - Информационный тост не использует `errContainer` (монохром), а в `MEDIUM` (`720×640`) его нижняя граница выше `MiniPlayerBar`.
   - `SideNavigationRail` при `1200 dp` показывает полные не обрезанные подписи и бренд `xMusic`; при `720 dp` — компактный режим без обрезания текста.
   - Смена `Lang.set("en")` обновляет текст `CapabilityStatusRow` в `SettingsPage` на английский без перезапуска.
3. **`DesktopSupportTest`:**
   - `AppLanguage.desktop` уважает `-Dxmusic.desktop.profileDir` и не трогает `%APPDATA%`.
   - `copyToDesktopClipboard` / `DesktopGraph` smoke без падений в headless-окружении.

### 4.2. Команды полной проверки (выполнять с `JAVA_HOME=C:\Program Files\Java\jdk-21.0.10`)
```powershell
# 1. Компиляция Desktop + Android библиотек unified
cd C:\Users\milma\RiderProjects\xMusic\unified
$env:JAVA_HOME = 'C:\Program Files\Java\jdk-21.0.10'
$env:GRADLE_OPTS = '-Djavax.net.ssl.trustStoreType=Windows-ROOT'
.\gradlew.bat compileKotlinDesktop compileAndroidMain :apps:desktop:classes --console=plain

# 2. Свежий прогон всех тестов unified (без up-to-date кэша)
.\gradlew.bat desktopTest testAndroidHostTest :apps:desktop:test --rerun-tasks --console=plain

# 3. JNI smoke xcore.dll
.\gradlew.bat :audio:jniSmoke --rerun-tasks --console=plain

# 4. Холодный старт и чистый выход без Gradle daemon
.\gradlew.bat :apps:desktop:stageDesktopRuntime --console=plain
.\apps\desktop\build\stage\xmusic.bat --smoke-exit-ms=3000

# 5. Сверка манифеста синхронизации с mobile/
powershell -ExecutionPolicy Bypass -File .\tools\sync-mobile.ps1 -Mode Check
powershell -ExecutionPolicy Bypass -File .\tools\test-sync-mobile.ps1

# 6. Non-regression эталонного Windows Python
cd C:\Users\milma\RiderProjects\xMusic
.venv\Scripts\python.exe -m pytest -q
```

### 4.3. Ручная визуальная матрица приёмки (на живом окне `:apps:desktop:run`)
Проверить каждый размер в **Light + Dark** и **RU + EN**:
- `420×560` (`COMPACT`): плавающий нижний rail, `CompactPlayerBar`, разворот `ExpandedPlayer`, наличие регулятора громкости на Desktop.
- `640×640` и `839×640` (`MEDIUM`): компактный левый rail, `MiniPlayerBar` без перекрытия тостами, `QueueSheet`, `CollectionPage` кнопка «Назад».
- `900×640` (дефолт, `EXPANDED` short): обложка компактная, Play/Seek/Volume видны сразу без скролла, названия в очереди читаемы, переключение `Очередь | Текст | О треке`.
- `1280×800` / `1920×1080` (`EXPANDED` wide): широкий сайдбар `xMusic`, адаптивная сетка Библиотеки (3–5+ колонок), горизонтальные полки Главной листаются кнопками `<` / `>`, ПКМ на треке/карточке открывает компактное меню, копирование в буфер обмена работает, hover-подчёркивание авторов и focus-ring при Tab работают.
- Запуск **без `xcore.dll`**: баннер в стиле `XTheme` не закрывает заголовок страницы, каталог открывается.

---

## 5. Рекомендации и открытые вопросы (Recommendations & Open Questions)

### Рекомендации
1. **Единый «живой» монохром без компромиссов:** не добавлять цветные акценты в баннеры/тосты/mute; оставить красный строго для `Load.Error`, `ToastKind.ERROR` и `AudioEngineUnavailableBanner`.
2. **Не дублировать мобильные паттерны там, где есть desktop-эквивалент:** на ширине `≥600 dp` `ModalBottomSheet` и `PullToRefreshBox` воспринимаются чужеродно — заменить на компактное контекстное меню/диалог и кнопку обновления.
3. **Убрать белую вспышку окна при старте:** в `Main.kt` до показа контента выставить `composeWindow.background` в цвет текущей темы (`#0B0B0B` / `#EEEEEE`), а на Windows 11 в следующем шаге подключить `DwmSetWindowAttribute(20, dark)` для тёмного системного заголовка.

### Открытые вопросы для владельца
1. **Компоновка плеера на широком Desktop (`≥840 dp`):** оставлять выбранную в ADR-006 схему с **правой панелью `NowPlayingPane`** (как Spotify Desktop) + вкладками `Очередь | Текст | О треке`, или ближе к эталонному Python xMusic ([index.html](file:///C:/Users/milma/RiderProjects/xMusic/xmusic/ui/index.html)) — **полноширинный нижний плеер** + выдвижная панель очереди? *(План выше доводит до ума текущую схему с правой панелью, не ломая ADR-006.)*
2. **Поведение заголовка окна на Windows 11:** достаточно ли синхронизации тёмного системного titlebar через DWM, или нужен полностью кастомный frameless-заголовок в стиле xCloud glass?
3. **Готовность к коммиту в `feat/unified-multiplatform`:** после выполнения Фаз 1–4 и формирования `docs/unified/05-session-report.md` делать один чистый коммит или разбить на серию логических коммитов (`unified` инфраструктура / ядро / адаптивный UI / доки)?
