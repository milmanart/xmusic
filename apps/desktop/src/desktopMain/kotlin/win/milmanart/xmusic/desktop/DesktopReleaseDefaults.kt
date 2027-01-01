package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.innertube.Prefs

/**
 * Package/runtime defaults that apply only to the Windows release app image.
 *
 * Dev staging (`stageDesktopRuntime`), `createDistributable`, tests and smoke runs never receive
 * [PROPERTY_RELEASE], so Connect stays off by default and close-to-tray stays opt-in there. The release app image
 * assembled by `stageReleaseAppImage` (and therefore the installed app and shipped installer) adds
 * `-Dxmusic.release=1` to its `jvmArgs.txt`.
 */
internal object DesktopReleaseDefaults {
    const val PROPERTY_RELEASE = "xmusic.release"
    const val RELEASE_CONNECT_BROKER_URL = "wss://xmusic.milmanart.win/v1/ws"
    const val PREF_CLOSE_TO_TRAY = "ui.closeToTray"

    fun isEnabledProperty(raw: String?): Boolean = raw?.trim() == "1"

    fun isEnabled(): Boolean = isEnabledProperty(System.getProperty(PROPERTY_RELEASE))
}

/**
 * Effective close-to-tray preference: an explicit user choice (`"0"`/`"1"`) always wins; an absent key follows the
 * release default. Dev/test profiles and smoke runs stay opt-in/off.
 */
internal fun closeToTraySetting(
    prefs: Prefs,
    releaseMode: Boolean = DesktopReleaseDefaults.isEnabled(),
    smokeMode: Boolean = false,
): Boolean {
    if (smokeMode) return false
    return when (prefs.get(DesktopReleaseDefaults.PREF_CLOSE_TO_TRAY)?.trim()) {
        "0" -> false
        "1" -> true
        else -> releaseMode
    }
}

/**
 * True only when a window-close request should hide the window to the tray and keep playback running. Without a
 * really installed tray (or without an available window) the close request exits through the normal cleanup path.
 */
internal fun shouldHideWindowToTray(
    prefs: Prefs,
    trayInstalled: Boolean,
    windowAvailable: Boolean,
    releaseMode: Boolean = DesktopReleaseDefaults.isEnabled(),
    smokeMode: Boolean = false,
): Boolean {
    if (smokeMode || !trayInstalled || !windowAvailable) return false
    return closeToTraySetting(prefs, releaseMode = releaseMode, smokeMode = false)
}
