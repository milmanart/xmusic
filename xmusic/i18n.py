"""Interface language: the one picked in Settings, else Russian when Windows' display language is Russian, else English.

Russian text is the key (the source is written in Russian); ``EN`` holds the English. ``_()`` for Python,
``Api.i18n()`` hands the same table to the UI, so there is one place to translate. The language is fixed for the
whole run (the YouTube clients, the tray and the window all read it at start); a new choice applies after a restart.
"""
from __future__ import annotations

import ctypes
import json
import os

LANGUAGES = ("ru", "en")


def system_language() -> str:
    try:
        lang_id = ctypes.windll.kernel32.GetUserDefaultUILanguage()
        return "ru" if (lang_id & 0x3FF) == 0x19 else "en"  # LANG_RUSSIAN
    except Exception:  # noqa: BLE001
        return "en"


def chosen_language() -> str:
    """The «Язык» setting, read straight from settings.json (this module loads before Settings): "" = system."""
    try:
        from .paths import config_dir

        data = json.loads((config_dir() / "settings.json").read_text(encoding="utf-8"))
        value = str(data.get("language") or "").strip().lower() if isinstance(data, dict) else ""
        return value if value in LANGUAGES else ""
    except Exception:  # noqa: BLE001
        return ""


def detect() -> str:
    override = (os.environ.get("XMUSIC_LANG") or "").strip().lower()
    if override in LANGUAGES:
        return override
    return chosen_language() or system_language()


LANG = detect()


def _(text: str, **kw) -> str:
    out = EN.get(text, text) if LANG == "en" else text
    return out.format(**kw) if kw else out


EN: dict[str, str] = {
    "Вкл": "On",
    "Скачать трек": "Download track", "Скачать плейлист": "Download playlist",
    "Скачать альбом": "Download album", "Умные загрузки": "Smart downloads",
    "Подключить папку": "Connect folder", "Сменить папку": "Change folder",
    "Удалить загрузку": "Remove download", "Сохраняю…": "Saving…",
    "Сохранено {n} из {total}": "Saved {n} of {total}",
    "До 25 треков · 500 МБ · от двух прослушиваний за 30 дней": "Up to 25 tracks · 500 MB · at least two plays in 30 days",
    "Вручную — только выбранные вами треки. Умное — автоматически сохраняет любимые треки (4+ прослушивания за 30 дней) и удаляет не прослушанные за 30 дней в пределах лимита.":
        "Manual — only tracks you save yourself. Smart — automatically keeps favourite tracks (4+ plays in 30 days) and deletes tracks unplayed for 30 days within the limit.",
    "Выбери папку со своей музыкой. Имена файлов — Исполнитель - Название или ID трека.": "Select your music folder. Name files Artist - Title or use the track ID.",
    "Папка с музыкой": "Music folder", "Вручную": "Manual", "МБ": "MB",
    "Пока нет загрузок": "No downloads yet", "Все загрузки": "All downloads",
    "Не удалось сохранить": "Could not save", "Файл не найден или недоступен": "File not found or unavailable",
    # greetings and common
    "Доброй ночи": "Good night", "Доброе утро": "Good morning", "Добрый день": "Good afternoon",
    "Добрый вечер": "Good evening", "Не получилось": "Something went wrong",
    "Слушать следующим": "Play next", "Добавить в очередь": "Add to queue", "Убрать из очереди": "Remove from queue",
    "Убрать из понравившихся": "Remove from liked", "Нравится": "Like",
    "Поиск": "Search", "Песни, альбомы, исполнители": "Songs, albums, artists", "Песни": "Songs",
    "Видео": "Videos", "Исполнители": "Artists", "Фильтры поиска": "Search filters",
    "Альбомы": "Albums", "Плейлисты": "Playlists", "Ничего не нашлось": "Nothing found",
    "Новинки": "New releases", "Чарты": "Charts", "Слушать всё": "Play all",
    "Скачанное": "Downloads", "Загруженное": "Uploads", "Песни": "Songs", "Профили": "Profiles", "Подкасты": "Podcasts",
    "Фильтры библиотеки": "Library filters", "Сортировка библиотеки": "Library sort", "Недавние действия": "Recent activity",
    "Недавно добавленные": "Recently added", "По алфавиту": "Alphabetical", "В обратном порядке": "Reverse alphabetical",
    "Скачанные треки YouTube Music хранятся на устройстве": "YouTube Music downloads stay on the device",
    "Показать ещё": "Show more",
    "Для вас": "For you", "Навигатор": "Explore", "Все": "All", "Фильтры рекомендаций": "Recommendation filters",
    "Новые альбомы и синглы": "New albums and singles", "Настроения и жанры": "Moods and genres",
    "В тренде": "Trending", "Рекомендации ещё загружаются": "Recommendations are still loading",
    "Библиотека": "Library", "Ваша музыка — после входа": "Your music appears after you sign in",
    "Понравившиеся и плейлисты из YouTube Music.": "Liked songs and playlists from YouTube Music.",
    "Войти через Google": "Sign in with Google", "Понравившиеся": "Liked songs", "Автоплейлист": "Auto playlist",
    "Альбом": "Album", "Плейлист": "Playlist", "{n} треков": "{n} tracks", "Слушать": "Play",
    "Перемешать": "Shuffle", "Здесь пока пусто": "Nothing here yet", "Очередь": "Queue",
    "Очередь пуста": "The queue is empty",
    "Включите песню — дальше подтянется радио по ней, как в YouTube Music.":
        "Play a song — a radio based on it will follow, like in YouTube Music.",
    "Сейчас и далее": "Now and next", "Настройки": "Settings", "Главная": "Home", "Назад": "Back",
    "Обновить": "Update", "Навигация": "Navigation", "Пауза / играть": "Pause / play", "Дальше": "Next",
    "Позиция": "Position", "Громкость": "Volume", "Аккаунт": "Account", "Предыдущий": "Previous",
    # quality
    "Подстраивается под интернет: на быстром — максимум, при медленном или затыках — легче, чтобы не прерывалось.":
        "Follows your connection: the best on a fast one, lighter when it is slow or stalls, so playback never stops.",
    "Максимум, что YouTube отдаёт вашему аккаунту.": "The best YouTube gives your account.",
    "Экономит трафик. В режиме фокуса звук из такого потока заметно проще.":
        "Saves data. In Focus mode, audio from this stream sounds noticeably simpler.",
    "Качество звука": "Audio quality", "Поток": "Stream",
    "Новое качество включится со следующего трека": "The new quality starts with the next track",
    "Авто": "Auto", "Высокое": "High", "Экономия": "Data saver",
    "Сейчас играет: {x} кбит/с": "Now playing: {x} kbps",
    "Качество воспроизведения": "Playback quality", "Высокое · Premium": "High · Premium", "Стандартное": "Standard",
    "Лучшее для этого трека": "Best for this track", "Ваш аккаунт": "Your account", "Уже играет": "Playing now",
    "Вход не выполнен": "Not signed in", "Без Premium": "No Premium", "Подстраивается под интернет": "Follows your connection",
    "Максимум для вашего аккаунта": "The best for your account", "Меньше трафика, звук проще": "Less data, simpler sound",
    "Переключаю текущий трек…": "Switching the current track…", "Все настройки звука": "All audio settings",
    "{x} кбит/с": "{x} kbps", "{x} кГц": "{x} kHz", "До ~{x} МБ/час": "Up to ~{x} MB/hour",
    "нажмите, чтобы изменить": "click to change",
    # artist page, copy menu
    "Исполнитель": "Artist", "Открыть исполнителя": "Open the artist", "Популярные треки": "Top songs",
    "Все песни": "All songs", "Синглы и EP": "Singles & EPs", "Похожие исполнители": "Fans might also like",
    "исполнитель не найден": "artist not found", "Копировать": "Copy", "Скопировано: {x}": "Copied: {x}",
    "Не удалось скопировать": "Couldn't copy",
    "Не подключено — войдите через Google или введите код с другого устройства":
        "Not connected — sign in with Google or enter a code from another device",
    "Выберите аккаунт Google в открывшемся браузере…": "Choose your Google account in the browser that opened…",
    "Не получилось войти: ": "Couldn't sign in: ", "Аккаунт xMusic Connect": "xMusic Connect account",
    "Вход через Google: то же имя и почта, аккаунт создаётся сам":
        "Sign in with Google: your name and email, the account is created for you",
    "Или код с другого устройства": "Or a code from another device", "Отмена": "Cancel",
    "Вход через Google для Connect ещё не настроен": "Google sign-in for Connect is not set up yet",
    "Вы вошли в xMusic Connect": "You're signed in to xMusic Connect",
    "Аккаунт xMusic Connect удалён": "Your xMusic Connect account was deleted",
    "Удалить аккаунт xMusic Connect со всеми устройствами, очередью и историей? Это нельзя отменить.":
        "Delete the xMusic Connect account with all devices, the queue and history? This cannot be undone.",
    "Подтвердите вход в Google в открывшемся браузере…": "Confirm the Google sign-in in the browser that opened…",
    "Не получилось: ": "Didn't work: ", "Отменено": "Cancelled", "Удалить аккаунт…": "Delete account…",
    "Удалить аккаунт xMusic Connect": "Delete the xMusic Connect account",
    "Все данные на сервере синхронизации, на всех устройствах": "All data on the sync server, on every device",
    "Синхронизация с Google включится после входа в аккаунт": "Google sync turns on after you sign in",
    "Синхронизация с Google не подключена": "Google sync is not connected",
    "Google-аккаунт": "Google account",
    "Аккаунт xMusic создаётся из вашего Google-аккаунта; отдельного логина нет":
        "The xMusic account is created from your Google account; there is no separate login",
    "Подключить сейчас": "Connect now",
    "Синхронизация с Google включена": "Google sync is connected",
    "Подключить синхронизацию": "Connect sync",
    "Данные синхронизации": "Sync data",
    "Удалить данные синхронизации": "Delete sync data",
    "Подтвердите вход в Google в браузере…": "Confirm the Google sign-in in the browser…",
    "Рекомендации, лайки, плейлисты и синхронизация устройств":
        "Recommendations, likes, playlists and device sync",
    "Синхронизация устройств": "Device sync",
    "Не удалось перевести воспроизведение": "Couldn't transfer playback",
    "Подтвердите Google-аккаунт, чтобы видеть ваши устройства":
        "Confirm your Google account to see your devices",
    "Включить": "Enable",
    "Настройки устройств": "Device settings",
    "Удалить данные синхронизации на сервере (очередь, историю и список устройств)? Это нельзя отменить.":
        "Delete sync data on the server (queue, history and device list)? This cannot be undone.",
    "Данные синхронизации удалены": "Sync data deleted",
    # focus mode (vocal removal for distraction-free flow)
    "Окна без перекрытия. Самая низкая нагрузка, подойдёт слабому железу и процессору.":
        "Windows without overlap. The lowest load, fits weak hardware and the CPU.",
    "Перекрывающиеся окна без швов и денойз модели. Чистый фон без «эха», нагрузка ~1/3 видеокарты на 15–20 с за трек.":
        "Seamless overlapping windows and model denoise. Clean background sound without echo at ~1/3 GPU load for 15–20 s per track.",
    "Вчетверо перекрытые окна и денойз. Максимально чистый фоновый звук, вдвое тяжелее «Баланса».":
        "Four-fold overlapping windows and denoise. The cleanest background sound, twice as heavy as Balanced.",
    "Режим фокуса": "Focus mode", "Качество": "Quality", "Где считать": "Run on",
    "DirectML работает на видеокартах NVIDIA, AMD и Intel": "DirectML works on NVIDIA, AMD and Intel graphics",
    "Видеокарта": "GPU", "Процессор": "CPU", "Щадящий режим": "Gentle mode",
    "Фоновая подготовка следующего трека идёт неспешно и уступает видеокарту играм":
        "Background work goes slowly and leaves the GPU to games",
    "Убирает вокал в реальном времени, чтобы музыка шла фоном и не отвлекала от дел. Когда «Фокус» выключен, модель ничего не считает, а через несколько минут выгружается из памяти. Весь звук — только в оперативной памяти, на диск ничего не пишется.":
        "Removes vocals in real time so music flows in the background without distracting you. While Focus is off, the model computes nothing and unloads after a few minutes. All audio stays in RAM; nothing is written to disk.",
    "Лёгкое": "Light", "Баланс": "Balanced", "Максимум": "Maximum",
    "Модель выгружена — ресурсы не тратятся": "Model unloaded — no resources used",
    "Готово к работе: {x}": "Ready: {x}", "Модель загружена: {x}": "Model loaded: {x}",
    "Готовлю фокус: {x} · {ms} мс на окно": "Preparing Focus: {x} · {ms} ms per window",
    "Запускаю модель…": "Starting the model…", "Скачиваю модель (56 МБ): {p} %": "Downloading the model (56 MB): {p} %",
    "Ошибка: ": "Error: ", "Ошибка модели: ": "Model error: ",
    "сеть: поток устарел": "network: stream expired",
    "Фокус": "Focus", "Скачиваю модель · {p} %": "Downloading the model · {p} %",
    "Режим фокуса включён": "Focus mode on", "Фокус включён — выключить": "Focus on — turn off",
    # keys
    "Не задано": "Not set", "Клавиши": "Keys", "Режим фокуса: вкл/выкл": "Focus mode: on/off",
    "Это сочетание занято другой программой": "Another program uses this shortcut",
    "Работает из любой программы": "Works from any program", "Медиаклавиши": "Media keys",
    "Пауза, следующий и предыдущий трек с клавиатуры": "Pause, next and previous track from the keyboard",
    "Нажмите сочетание…": "Press a shortcut…", "Нужны Ctrl/Alt/Shift + клавиша": "Use Ctrl/Alt/Shift + a key",
    # discord
    "встроенное": "built-in", "Статус в Discord": "Discord status", "Показывать, что я слушаю": "Show what I'm listening to",
    "«Слушает YouTube Music»: песня, исполнитель, обложка и полоса времени":
        "“Listening to YouTube Music”: song, artist, cover and a progress bar",
    "Отмечать «Фокус»": "Mark “Focus”", "Друзья увидят, что вы в режиме фокуса": "Friends see that you're in Focus mode",
    "Своё приложение Discord (необязательно)": "Your own Discord application (optional)",
    "Пусто — встроенное приложение xMusic": "Empty — xMusic's built-in application",
    "Подключено к Discord": "Connected to Discord", "Выключено": "Off",
    "Нет приложения Discord: обновите xMusic": "No Discord application: update xMusic",
    "Discord не запущен — подключусь, когда он откроется": "Discord isn't running — will connect when it opens",
    "На паузе": "Paused", "Режим фокуса · xMusic": "Focus mode · xMusic",
    "Играет в xMusic": "Playing in xMusic", "Слушать в YouTube Music": "Listen on YouTube Music",
    # sound and look
    "Системное по умолчанию": "System default", "Звук и оформление": "Sound and look", "Устройство вывода": "Output device",
    "Тема": "Theme", "Как в Windows": "Like Windows", "Светлая": "Light", "Тёмная": "Dark", "О программе": "About",
    "xMusic {v} — открытый клиент YouTube Music для Windows с режимом фокуса (MDX-Net Inst HQ 4, ONNX). Шрифт Onest (OFL).":
        "xMusic {v} — an open YouTube Music client for Windows with Focus mode (MDX-Net Inst HQ 4, ONNX). Onest font (OFL).",
    "Эквалайзер": "Equalizer", "Свой": "Custom", " Гц": " Hz",
    "Применяется сразу, без щелчков. «Выкл» — звук как есть, без обработки.":
        "Applies at once, without clicks. “Off” leaves the sound untouched.",
    "Выкл": "Off", "Чёткость": "Clarity", "Басы": "Bass", "Громко": "Loud", "Вокал": "Vocal", "Акустика": "Acoustic",
    "Электроника": "Electronic", "1к": "1k", "2к": "2k", "4к": "4k", "8к": "8k", "16к": "16k",
    # account
    "Аккаунт Google": "Google account", "Выйти": "Sign out",
    "Ваши рекомендации, лайки и плейлисты из YouTube Music": "Your recommendations, likes and playlists from YouTube Music",
    "Войти": "Sign in", "Окно входа Google открыто": "The Google sign-in window is open",
    "Войдите в окне Google": "Sign in in the Google window",
    "Выберите аккаунт и войдите как обычно. Окно закроется само.": "Choose an account and sign in as usual. The window closes by itself.",
    "Показать окно": "Show the window", "Вход в Google · {host}": "Google sign-in · {host}",
    "Вы вошли": "Signed in", "Вы вышли": "Signed out", "Вход слетел — войдите снова": "You were signed out — sign in again",
    "войдите в аккаунт, чтобы ставить лайки": "sign in to like songs",
    # player
    "Ничего не играет": "Nothing is playing", "Найдите песню в поиске": "Find a song in Search",
    "Реклама YouTube · {s} с": "YouTube ad · {s} s", "Получаю поток…": "Getting the stream…", "Загрузка…": "Loading…",
    "Качество потока: {x} кбит/с": "Stream quality: {x} kbps", "RAM {x} МБ": "RAM {x} MB",
    "Не удалось воспроизвести «{t}»: {e}": "Couldn't play “{t}”: {e}", "Следующим: {t}": "Next: {t}",
    "В очереди: {t}": "Queued: {t}", "нет треков": "no tracks", "YouTube не отдал аудиопоток": "YouTube gave no audio stream",
    "ffmpeg не запустился: {e}": "ffmpeg didn't start: {e}", "ffmpeg не найден": "ffmpeg not found", "сеть: {e}": "network: {e}",
    "Устройство вывода недоступно: {e}": "Output device unavailable: {e}",
    "Сочетание {k} занято другой программой": "Another program uses {k}",
    "модель не запустилась вовремя": "the model didn't start in time", "процесс модели завершился: {e}": "the model process ended: {e}",
    "модель не ответила": "the model didn't answer",
    "ffmpeg не найден: установите его (winget install Gyan.FFmpeg) и запустите снова":
        "ffmpeg not found: install it (winget install Gyan.FFmpeg) and start again",
    # updates
    "Обновить до {v}": "Update to {v}", "Обновляю…": "Updating…", "Версия {a} → {b}": "Version {a} → {b}",
    "Проверить обновления": "Check for updates", "Проверяю…": "Checking…",
    "Не удалось проверить обновления": "Couldn't check for updates",
    "Доступна версия {v}": "Version {v} is available", "Установлена последняя версия": "You're on the latest version",
    "Проверка обновлений доступна только в установленной версии":
        "Update checks are available in the installed build only",
    "Адрес сервера": "Server address", "встроенный": "built-in",
    "Из файла настроек; при неверном адресе список устройств пуст":
        "From the settings file; a wrong address leaves the device list empty",
    "не удалось проверить обновления": "couldn't check for updates", "Скачиваю…": "Downloading…",
    "Скачиваю… {p} %": "Downloading… {p} %",
    "архив обновления повреждён (размер или SHA-256 не совпали)": "the update archive is damaged (size or SHA-256 mismatch)",
    "файл обновления превышает допустимый размер": "the update file exceeds the allowed size",
    "ответ обновления превышает допустимый размер": "the update response exceeds the allowed size",
    "недопустимая ссылка в архиве": "invalid symlink in the archive",
    "недопустимый размер файла в архиве": "invalid entry size in the archive",
    "архив обновления слишком велик после распаковки": "the unpacked update archive is too large",
    "дублирующийся путь в архиве": "duplicate path in the archive",
    "Распаковываю…": "Unpacking…", "недопустимый путь в архиве": "invalid path in the archive",
    "в архиве нет приложения": "the archive has no app", "Ставлю зависимости…": "Installing dependencies…", "ошибка": "error",
    "Перезапускаю…": "Restarting…", "Обновление не установилось: {e}": "The update didn't install: {e}",
    "xMusic — YouTube Music с режимом фокуса": "xMusic — YouTube Music with Focus mode",
    # connect
    "Устройства Connect": "Connect devices",
    "Играет на другом устройстве": "Playing on another device",
    "Переключить сюда": "Switch here",
    "Устройство не выбрано": "No device selected",
    "Играет на {d}": "Playing on {d}",
    "Не подключено — введите 6-значный код с другого устройства": "Not connected — enter a 6-digit code from another device",
    "Подключено{n}": "Connected{n}",
    "Нет связи с сервером — переподключение…": "Connection lost — reconnecting…",
    "Код из 6 цифр": "6-digit code",
    "Введите 6 цифр": "Enter 6 digits",
    "Устройство подключено": "Device linked",
    "Повтор": "Repeat",
    "Перемешать": "Shuffle",
    "Подключить": "Link",
    "Подключить устройство": "Link device",
    "Синхронизация очереди, пульт и перенос звука между ПК и телефоном": "Sync queue, remote control and handoff between PC and phone",
    "Показать код для телефона": "Show code for phone",
    "Отключено от Connect": "Signed out of Connect",
    "Отвязать это устройство": "Unlink this device",
    "Добавить устройство": "Add a device",
    "Код действует 5 минут": "Code is valid for 5 minutes",
    "в сети": "online",
    "не в сети": "offline",
    "активно": "active",
    "та же сеть": "same network",
    " (это)": " (this)",
    "Играть здесь": "Play here",
    "Переключить": "Switch",
    "Отвязать": "Unlink",
    "Устройства": "Devices",
    "Имя ПК в сети": "PC name",
    "Имя устройства": "Device name",
    "Хост Фокуса": "Focus host",
    "хост Фокуса": "Focus host",
    "Сейчас хост «{name}». Включите здесь, и там он выключится": "The host is now “{name}”. Switch it on here and it turns off there",
    "Считать минус для телефонов в этой Wi-Fi сети. Хост у аккаунта один": "Compute Focus for phones on this Wi-Fi. An account has one host",
    "Хост Фокуса теперь «{name}», здесь он выключен": "“{name}” is now the Focus host; it is off here",
    "Хост Фокуса на этом ПК выключен": "Focus host is off on this PC",
    "другом устройстве": "another device",
    "Воспроизведение на устройстве": "Play on a device",
    "Настройки Connect": "Connect settings",
    "Сейчас играет": "Playing now",
    "Открыть трек": "Open track",
    "Обложка": "Cover",
    "Видео": "Video",
    "Караоке": "Karaoke",
    "Загружаю субтитры…": "Loading captions…",
    "Субтитры YouTube недоступны": "YouTube captions unavailable",
    "Текст песни": "Lyrics", "Субтитры YouTube": "YouTube captions",
    "Загружаю текст песни…": "Loading lyrics…", "Текст песни недоступен": "Lyrics unavailable",
    "Об исполнителе": "About the artist",
    "Слушателей в месяц · {n}": "Monthly listeners · {n}",
    "Подписчики · {n}": "Subscribers · {n}",
    "Популярное · {x}": "Popular · {x}",
    "Альбомы и синглы": "Albums and singles",
    "Режим разработчика": "Developer mode",
    "Включить дев-мод": "Enable developer mode",
    "Выключить дев-мод": "Disable developer mode",
    "Диагностика Focus": "Focus diagnostics",
    "Не удалось сохранить настройки": "Could not save settings",
    "О треке": "Track details",
    "Длительность": "Duration",
    "Год": "Year",
    "Клип недоступен": "Video unavailable",
    "Не в сети": "Offline",
    "Нет устройств": "No devices",
    "Сначала войдите в YouTube Music на ПК": "Sign in to YouTube Music on PC first",
    "Синхронизация устройств не подключена": "Device sync is not connected",
    "Сессия YouTube Music передана на телефон": "YouTube Music session sent to phone",
    "Сессия YouTube Music сохранена на телефоне": "YouTube Music session saved on phone",
    "Телефон не смог сохранить сессию: {e}": "Phone could not save session: {e}",
    "Отправлено на телефон, жду сохранения…": "Sent to phone, waiting for confirmation…",
    "Новое устройство": "New device",
    "Разрешить": "Allow",
    "Отклонить": "Deny",
    "Подключение устройства": "Link device",
    "Подтвердите вход": "Approve sign-in",
    "Вход на телефоне по QR": "QR sign-in on phone",
    "Передайте сессию YouTube Music на Android без ввода пароля": "Transfer your YouTube Music session to Android without entering your password",
    "Показать QR": "Show QR",
    "Выберите Google-аккаунт в xMusic на телефоне и наведите камеру на этот код": "Pick your Google account in xMusic on your phone and point the camera at this code",
    "Генерирую QR-код…": "Generating QR code…",
    "Обновить": "Refresh",
    "Закрыть": "Close",
    "Не удалось создать QR-код": "Couldn't generate QR code",
    "Код действует {t}": "Code valid for {t}",
    "Код истёк — нажмите «Обновить»": "Code expired — click Refresh",
    "Открыть YouTube Music": "Open YouTube Music", "Пока пусто": "Nothing here yet",
    # recommended genres on Home and Settings -> Downloads
    "Рекомендуемые жанры": "Recommended genres",
    "Загрузки": "Downloads", "Сохранение песен": "Saved songs", "Режим": "Mode",
    "Вручную": "Manual", "Умное": "Smart",
    "Вручную — только выбранные вами треки. Умное — автоматически сохраняет любимые треки (2+ прослушивания за 30 дней) в пределах лимита.":
        "Manual — only tracks you save yourself. Smart — automatically keeps favourite tracks (2+ plays in 30 days) within the limit.",
    "Максимум памяти": "Storage limit",
    "Занято {used} МБ из {limit} МБ · {n} треков": "{used} MB used of {limit} MB · {n} tracks",
    "Папка с музыкой": "Music folder", "Подключена": "Connected", "Не подключена": "Not connected",
    "Сменить папку": "Change folder", "Подключить папку": "Connect folder",
    "Своя музыка в WebM Opus. Имя файла — Исполнитель - Название или ID трека. Ручные загрузки не удаляются автоматически.":
        "Personal WebM Opus files. Name files Artist - Title or use the track ID. Manual downloads are never evicted automatically.",
    "500 МБ": "500 MB", "1 ГБ": "1 GB", "2 ГБ": "2 GB", "5 ГБ": "5 GB",
    "Настройки загрузок": "Download settings",
    "Режим сохранения, лимит памяти и папка с музыкой — в Настройках → Загрузки":
        "Saving mode, storage limit and music folder live in Settings → Downloads",
    # settings categories and hotkeys
    "Общие": "General", "Воспроизведение": "Playback", "Горячие клавиши": "Hotkeys", "Оформление": "Appearance",
    "Звук": "Sound", "Плей / пауза": "Play / pause", "Следующий трек": "Next track", "Предыдущий трек": "Previous track",
    "Фокус: вкл/выкл": "Focus on/off", "Громче": "Volume up", "Тише": "Volume down", "Сбросить": "Clear",
    "Уже у «{a}»": "Already used by «{a}»", "Занято другой программой": "Taken by another app",
    "Нажмите на поле, затем сочетание с Ctrl, Alt, Shift или Win (F1–F24 можно без них). Esc — отмена. Клавиши работают из любой программы.":
        "Click a field, then press a shortcut with Ctrl, Alt, Shift or Win (F1–F24 work alone). Esc cancels. "
        "The keys work from any program.",
    # language
    "Язык": "Language", "По умолчанию — язык Windows": "Windows' language by default",
    "Язык сменится после перезапуска": "The language changes after a restart",
    "Перезапустить сейчас": "Restart now",
    "Несколько треков подряд не загрузились, воспроизведение остановлено. Проверьте интернет":
        "Several tracks in a row failed to load, playback stopped. Check your connection", "Не удалось перезапустить: {e}": "Couldn't restart: {e}",
    # action sheets and row scrolling
    "Прокрутить влево": "Scroll left", "Прокрутить вправо": "Scroll right",
    "Добавить в плейлист": "Add to playlist", "В конец очереди": "Add to queue",
    "Копировать название": "Copy title", "Открыть исполнителя": "Open artist", "Открыть альбом": "Open album",
    "Открыть": "Open", "Добавлено в плейлист: {t}": "Added to playlist: {t}",
    # Discord Phoenix / PhoeCord filter
    "Показывать в Discord только xMusic": "Show only xMusic in Discord",
    "Скрывает в Discord все статусы и активности (игры, Spotify и прочее), кроме нашего приложения. Работает в Discord Phoenix через PhoeCord":
        "Hides all Discord statuses and activities (games, Spotify and others) except our app. Works in Discord Phoenix via PhoeCord",
    "Показывать Custom Status": "Show Custom Status",
    "Если выключено — скрывает и ваш текстовый статус, оставляя в Discord только xMusic":
        "When off, hides your custom text status too, leaving only xMusic visible in Discord",
    "Повторить": "Retry",
    "Применяю фильтр Discord…": "Applying Discord filter…",
    "Фильтр «только xMusic» настроен в PhoeCord": "xMusic-only filter is configured in PhoeCord",
    "Запущен классический Discord — закройте его полностью из трея и откройте Discord Phoenix через PhoeCord":
        "Classic Discord is running — fully quit it from the tray and launch Discord Phoenix via PhoeCord",
    "Фильтр установлен — перезапустите Discord Phoenix, чтобы он применился":
        "Filter installed — restart Discord Phoenix to activate it",
    "PhoeCord не найден — фильтр работает в Discord Phoenix через PhoeCord":
        "PhoeCord not found — filtering requires PhoeCord with Discord Phoenix",
    "Неподдерживаемая конфигурация PhoeCord — фильтр не изменён":
        "Unsupported PhoeCord layout — filter was not modified",
    "В PhoeCord уже стоит изменённая копия плагина — не перезаписываю":
        "A modified copy of this plugin is already installed in PhoeCord — not overwriting",
    "PhoeCord сейчас занят другим действием": "PhoeCord is busy with another operation",
    "Ошибка фильтра Discord: {e}": "Discord filter error: {e}",
    "Ошибка фильтра Discord": "Discord filter error",
    # Personalization / 10-mood preferences
    "Персонализация и предпочтения": "Personalization & preferences",
    "Учитывать историю настроений": "Learn mood preferences",
    "Запоминает ваши выборы по времени суток, дням недели и месяцам и синхронизирует их с аккаунтом Connect. На Android дополнительно учитываются датчики":
        "Learns your mood choices by time of day, weekday and month and syncs them across your Connect account. Android also uses device sensors",
    "Стереть историю предпочтений": "Erase preference history",
    "История предпочтений очищена": "Preference history erased",
    "Не удалось очистить историю": "Couldn't erase preference history",
}
