# xMusic Only Presence (PhoeCord plugin)

WASM-плагин для [PhoeCord](https://github.com/Nanda070/phoecord) (Discord Phoenix): оставляет в статусе Discord только активность **xMusic (Listening)** и, по желанию, **Custom Status**. Игры, Spotify и любые другие активности вырезаются из исходящих Gateway-кадров ещё до отправки на сервер Discord.

## Что фильтруется

- `op 3` (`PRESENCE_UPDATE`) — поле `d.activities`;
- `op 2` (`IDENTIFY`) — поле `d.presence.activities` (чтобы игра/Spotify не «мигнули» при запуске или переподключении).

Правила для элемента `activities`:

| Активность | Решение |
|---|---|
| `type == 2` (Listening), `application_id` в списке `allowed_app_ids` | оставить |
| `type == 4` (Custom Status), `keep_custom_status == true` | оставить |
| всё остальное (Playing/Streaming/Watching/Competing, Spotify без разрешённого `application_id`, неизвестные/битые элементы) | удалить |

Если ничего не удалено, плагин возвращает `Pass` и PhoeCord пересылает исходный кадр без изменений. Если удалены все активности, отправляется `Changed` с `activities: []` (кадр никогда не отбрасывается, чтобы не сломать обновление статуса).

## Настройки

Хранятся в `%APPDATA%\phoecord\config.toml` в секции `[plugins.xmusic_only_presence]`:

- `allowed_app_ids` — список ID приложений Discord, активность которых считается xMusic. По умолчанию `["1576693200893120772"]` (встроенное приложение xMusic). Если в настройках xMusic указан собственный `discord_client_id`, добавьте его сюда.
- `keep_custom_status` — сохранять ли Custom Status (по умолчанию `true`).
- `debug_log` — писать в лог PhoeCord строки вида `op 3: activities 3 -> 1` (по умолчанию `false`; токены, названия треков и текст статуса не логируются).

## Сборка

Нужны Rust 1.88+ и цель `wasm32-wasip2`:

```powershell
rustup target add wasm32-wasip2
cargo test
cargo build --release --target wasm32-wasip2
```

Готовый компонент: `target\wasm32-wasip2\release\xmusic_only_presence.wasm` (~70 КБ).

## Установка

Пакет — папка с `plugin.toml`, `plugin.wasm` (переименованный собранный `.wasm`) и `i18n\`:

```powershell
New-Item -ItemType Directory -Force package\i18n
Copy-Item plugin.toml package\
Copy-Item target\wasm32-wasip2\release\xmusic_only_presence.wasm package\plugin.wasm
Copy-Item i18n\*.ftl package\i18n\
& "$env:LOCALAPPDATA\PhoeCord\phoecord.exe" install package --yes
```

После установки перезапустите Discord через ярлык **Discord Phoenix (PhoeCord)** (или `phoecord launch --channel phoenix`), если Phoenix уже был открыт без PhoeCord.

## Ограничения

- Фильтруются только исходящие кадры этого компьютера. Активности с телефона, консоли, другого ПК или подключённых интеграций (Spotify/игры в «Подключениях») нужно отключать в самом Discord.
- Плагин не требует прав (`rights = []`), не вызывает сетевых/REST-методов и не читает файлы.
- Мод-загрузчик и проксирование трафика Discord формально нарушают ToS Discord; используйте на свой риск.
- Совместимость: PhoeCord `1.5.7+`, Plugin API v1 (заморожен), Discord Phoenix 2.0.x.
