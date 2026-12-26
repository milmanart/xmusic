# Удалённая разработка и выпуск OTA-обновлений xMusic

Документ описывает, как развернуть оба приватных репозитория на новой машине (Hermes, Dots и т.д.), запускать тесты и выпускать подписанные OTA-обновления без хранения ключей и секретов в git.

## 1. Структура репозиториев

Проект состоит из двух **приватных** репозиториев (`mobile/` исключён из корневого `.gitignore`):

```bash
git clone https://github.com/milmanart/xmusic.git
git clone https://github.com/milmanart/xmusic-mobile.git xmusic/mobile
```

Ветки:
- `xmusic`: `main`
- `xmusic-mobile`: `master`

## 2. Тестирование

- **Root / Windows / Connect (Python):**
  ```bash
  pytest -q
  ```
  На Windows перед запуском `pytest` изолируйте `APPDATA` во временную папку, чтобы тесты не затрагивали живые `%APPDATA%\xMusic` и `%APPDATA%\phoecord`:
  ```powershell
  $env:APPDATA = "$env:TEMP\xmusic_test_appdata"
  .\.venv\Scripts\python.exe -m pytest -q
  ```
- **Android (нужны JDK 21, Android SDK и NDK `27.0.12077973`):**
  ```bash
  cd mobile
  ./gradlew :shared:testAndroidHostTest :androidApp:testDebugUnitTest
  ```

## 3. Что нужно вне git для выпуска OTA-релизов

Ни один из этих файлов **нельзя** коммитить в репозиторий:

1. **`~/xMusic/signing/update-ed25519.pem`** — приватный Ed25519-ключ подписи OTA-манифестов, соответствующий публичному `publicKey` в `xmusic/update_config.json`.
2. **`~/xMusic/signing/android-release.jks`** и **`~/xMusic/signing/android-release.properties`** (`storeFile`, `storePassword`, `keyAlias`, `keyPassword`) — ключ подписи релизного Android APK (путь можно переопределить через `-Pxmusic.signing=<path>`).
3. **SSH-алиас `xserver` в `~/.ssh/config`** (или переменная `XMUSIC_SSH_HOST`) с SSH-ключом для деплоя обновлений и брокера в `/opt/apps/xmusic-connect`.
4. **Локальная папка моделей Focus pack**, передаваемая в Gradle через `-Pxmusic.release.qnnAssetsDir=<dir>`:
   - `qnn-models/inst_hq_4_u16u8.onnx`
   - `litert-models/inst_hq_4_fp16.tflite`
   Она нужна задаче `:androidApp:focusPack`, чтобы сгенерировать `assets/focus-pack.json` (его проверяет `tools/release.py android`).
5. **`.NET SDK`** для `tools/release.py windows` (сборка автономного `Uninstall xMusic.exe` из `tools/installer/csharp`).

## 4. Команды выпуска OTA

Важно: для Android коммитьте изменения в `mobile/` **до** сборки релизного APK — `tools/release.py android` проверяет, что время модификации APK новее последнего коммита в `mobile/`.

### Windows OTA
1. Поднять `__version__` в `xmusic/__init__.py`.
2. Запустить:
   ```bash
   python tools/release.py windows --notes "..." --notes-en "..."
   ```

### Android OTA
1. Поднять `versionCode` и `versionName` в `mobile/androidApp/build.gradle.kts`.
2. Закоммитить изменения в `mobile/`.
3. Собрать подписанный release APK:
   ```bash
   cd mobile
   ./gradlew :androidApp:assembleRelease -Pxmusic.release.qnnAssetsDir=<dir>
   ```
4. Опубликовать APK:
   ```bash
   python tools/release.py android --apk mobile/androidApp/build/outputs/apk/release/androidApp-release.apk --notes "..." --notes-en "..."
   ```

### Connect broker
Скопировать `connect_server/` на `xserver:/opt/apps/xmusic-connect/` и пересобрать контейнер:
```bash
docker compose up -d --build
```
