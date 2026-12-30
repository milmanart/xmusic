package win.milmanart.xmusic.desktop.update

import win.milmanart.xmusic.tr

/** Safe, path-free failure categories of the desktop updater. */
internal enum class UpdateFailureKind {
    INVALID_FEED,
    CHECK_FAILED,
    NETWORK,
    MANIFEST_TOO_LARGE,
    BAD_SIGNATURE,
    BAD_MANIFEST,
    BAD_VERSION,
    BAD_FILE,
    BAD_SIZE,
    BAD_SHA,
    DOWNLOAD_FAILED,
    DAMAGED,
    ARCHIVE_UNSAFE,
    ARCHIVE_TOO_LARGE,
    LAYOUT_INVALID,
    INSTALL_FAILED,
    NOT_INSTALLED,
    LAUNCH_FAILED,
}

/** Internal updater exception carrying only a safe category; never raw paths, URLs or response bodies. */
internal class UpdateFailureException(val kind: UpdateFailureKind) : Exception(kind.name)

/** Localized, user-facing text for a failure category. Never includes paths, URLs or server details. */
internal fun updateFailureMessage(kind: UpdateFailureKind): String = when (kind) {
    UpdateFailureKind.INVALID_FEED -> tr(
        "Некорректный адрес канала обновлений",
        "The update feed address is invalid",
    )
    UpdateFailureKind.CHECK_FAILED -> tr(
        "Не удалось проверить обновления",
        "Could not check for updates",
    )
    UpdateFailureKind.NETWORK, UpdateFailureKind.DOWNLOAD_FAILED -> tr(
        "Не удалось скачать обновление",
        "Could not download the update",
    )
    UpdateFailureKind.MANIFEST_TOO_LARGE, UpdateFailureKind.BAD_MANIFEST -> tr(
        "Описание обновления повреждено",
        "The update manifest is damaged",
    )
    UpdateFailureKind.BAD_SIGNATURE -> tr(
        "Подпись описания обновления не прошла проверку",
        "The update manifest signature did not verify",
    )
    UpdateFailureKind.BAD_VERSION -> tr(
        "Обновление не подходит для этой версии",
        "This update is not compatible with this build",
    )
    UpdateFailureKind.BAD_FILE, UpdateFailureKind.BAD_SIZE, UpdateFailureKind.BAD_SHA,
    UpdateFailureKind.DAMAGED, UpdateFailureKind.ARCHIVE_TOO_LARGE -> tr(
        "Файл обновления повреждён",
        "The update file is damaged",
    )
    UpdateFailureKind.ARCHIVE_UNSAFE, UpdateFailureKind.LAYOUT_INVALID -> tr(
        "Архив обновления небезопасен",
        "The update archive is not safe to install",
    )
    UpdateFailureKind.NOT_INSTALLED -> tr(
        "Установка обновлений доступна только в установленной версии",
        "Updates can only be installed in an installed build",
    )
    UpdateFailureKind.LAUNCH_FAILED -> tr(
        "Не удалось запустить новую версию",
        "Could not start the new version",
    )
    UpdateFailureKind.INSTALL_FAILED -> tr(
        "Не удалось установить обновление",
        "Could not install the update",
    )
}
