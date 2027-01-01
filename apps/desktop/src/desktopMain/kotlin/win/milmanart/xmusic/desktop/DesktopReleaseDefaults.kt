package win.milmanart.xmusic.desktop

/**
 * Package/runtime defaults that apply only to the Windows release app image.
 *
 * Dev staging (`stageDesktopRuntime`), `createDistributable`, tests and smoke runs never receive
 * [PROPERTY_RELEASE], so Connect stays off by default there. The release app image assembled by
 * `stageReleaseAppImage` (and therefore the installed app and shipped installer) adds `-Dxmusic.release=1` to its
 * `jvmArgs.txt`.
 */
internal object DesktopReleaseDefaults {
    const val PROPERTY_RELEASE = "xmusic.release"
    const val RELEASE_CONNECT_BROKER_URL = "wss://xmusic.milmanart.win/v1/ws"

    fun isEnabledProperty(raw: String?): Boolean = raw?.trim() == "1"

    fun isEnabled(): Boolean = isEnabledProperty(System.getProperty(PROPERTY_RELEASE))
}

/**
 * True only when a window-close request should hide the window to the tray and keep playback running. Close-to-tray
 * is always on when a tray icon is really installed (no user setting); without a tray or window, and always in smoke
 * mode, the close request exits through the normal bounded cleanup path. Explicit quit is the tray menu's Quit item.
 */
internal fun shouldHideWindowToTray(
    trayInstalled: Boolean,
    windowAvailable: Boolean,
    smokeMode: Boolean = false,
): Boolean = !smokeMode && trayInstalled && windowAvailable
