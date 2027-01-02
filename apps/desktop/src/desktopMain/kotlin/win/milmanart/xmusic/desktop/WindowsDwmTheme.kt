package win.milmanart.xmusic.desktop

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinDef
import com.sun.jna.platform.win32.WinReg
import java.awt.Window

/** Minimal JNA binding for the DWM window-attribute call used to switch the Windows title bar theme. */
interface DwmApi : StdCallLibrary {
    fun DwmSetWindowAttribute(hwnd: WinDef.HWND, dwAttribute: Int, pvAttribute: Pointer, cbAttribute: Int): Int

    companion object {
        val INSTANCE: DwmApi by lazy { Native.load("dwmapi", DwmApi::class.java) }
    }
}

private const val DWMWA_USE_IMMERSIVE_DARK_MODE = 20
private const val DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1 = 19
private const val SYSTEM_DARK_CACHE_MS = 2_000L
private const val PERSONALIZE_KEY = "Software\\Microsoft\\Windows\\CurrentVersion\\Themes\\Personalize"
private const val APPS_USE_LIGHT_THEME = "AppsUseLightTheme"
private const val SYSTEM_USES_LIGHT_THEME = "SystemUsesLightTheme"

private val systemDarkCacheLock = Any()
private var systemDarkCacheSet = false
private var systemDarkCachedAt = 0L
private var systemDarkCachedValue = true

/**
 * Reads Windows' `AppsUseLightTheme` personalization value (0 = dark apps / dark title bars). The result is cached
 * for 2 seconds; any registry error or non-Windows host falls back to `true` (dark) without throwing.
 */
fun isWindowsSystemDark(nowMs: () -> Long = { System.nanoTime() / 1_000_000L }): Boolean {
    val now = nowMs()
    synchronized(systemDarkCacheLock) {
        if (systemDarkCacheSet && now >= systemDarkCachedAt && now - systemDarkCachedAt < SYSTEM_DARK_CACHE_MS) {
            return systemDarkCachedValue
        }
    }
    val dark = if (DesktopOs.current() == DesktopOs.WINDOWS) {
        runCatching {
            Advapi32Util.registryGetIntValue(WinReg.HKEY_CURRENT_USER, PERSONALIZE_KEY, APPS_USE_LIGHT_THEME) == 0
        }.getOrDefault(true)
    } else {
        true
    }
    synchronized(systemDarkCacheLock) {
        systemDarkCacheSet = true
        systemDarkCachedAt = now
        systemDarkCachedValue = dark
    }
    return dark
}

/**
 * Reads Windows' taskbar/Start-menu theme (`SystemUsesLightTheme`: 0 = dark taskbar, 1 = light taskbar) for
 * choosing the high-contrast tray icon variant. Falls back to `isWindowsSystemDark()` if the value is missing or
 * unreadable, and to dark (light badge) on non-Windows/test hosts.
 */
fun isWindowsTaskbarDark(): Boolean {
    if (DesktopOs.current() != DesktopOs.WINDOWS) return true
    val value = runCatching {
        Advapi32Util.registryGetIntValue(WinReg.HKEY_CURRENT_USER, PERSONALIZE_KEY, SYSTEM_USES_LIGHT_THEME)
    }.getOrNull()
    return systemTaskbarDarkFromValue(value) ?: isWindowsSystemDark()
}

/** Resolves the `ui.theme` preference (`dark`/`light`/`system`, anything else treated as system). */
fun resolveEffectiveDark(themePref: String, systemDark: () -> Boolean = ::isWindowsSystemDark): Boolean =
    when (themePref.trim().lowercase()) {
        "dark" -> true
        "light" -> false
        else -> systemDark()
    }

/**
 * Applies the immersive dark/light title bar to [window] on Windows via `DwmSetWindowAttribute` (attribute 20,
 * falling back to 19 on Windows 10 builds before 1903). Best effort: returns false on non-Windows or any error.
 */
fun applyWindowTheme(window: Window, dark: Boolean): Boolean {
    if (DesktopOs.current() != DesktopOs.WINDOWS) return false
    return runCatching {
        val pointer = Native.getComponentPointer(window) ?: return@runCatching false
        val hwnd = WinDef.HWND(pointer)
        val value = Memory(4L).apply { setInt(0, if (dark) 1 else 0) }
        val dwm = DwmApi.INSTANCE
        val hr = dwm.DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE, value, 4)
        if (hr == 0) {
            true
        } else {
            dwm.DwmSetWindowAttribute(hwnd, DWMWA_USE_IMMERSIVE_DARK_MODE_BEFORE_20H1, value, 4) == 0
        }
    }.getOrDefault(false)
}
