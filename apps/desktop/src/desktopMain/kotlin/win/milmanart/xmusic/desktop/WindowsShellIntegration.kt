package win.milmanart.xmusic.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.WString
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import java.util.concurrent.TimeUnit

/**
 * Side-effect port for Windows shell integration (AppUserModelID, HKCU uninstall registration and `.lnk`
 * shortcuts). Tests and non-Windows/smoke runs inject fakes or the no-op default and never touch the real
 * registry or user shell folders. All registry paths are HKCU-relative; there is no elevation/admin operation.
 */
interface WindowsShellPort {
    val isSupported: Boolean
    fun setAppUserModelId(appId: String): Boolean
    fun registryKeyExists(keyPath: String): Boolean
    fun setRegistryString(keyPath: String, valueName: String, value: String): Boolean
    fun setRegistryDword(keyPath: String, valueName: String, value: Int): Boolean
    fun deleteRegistryKeyIfExists(keyPath: String): Boolean
    fun createShortcut(
        lnkPath: Path,
        target: Path,
        arguments: String,
        workingDirectory: Path,
        iconPath: Path?,
        description: String,
        appUserModelId: String?,
    ): Boolean
    fun deleteFileIfExists(path: Path): Boolean
    fun desktopDirectory(): Path
    fun startMenuProgramsDirectory(): Path
}

/** Default port: Windows-only JNA/PowerShell implementation; a safe no-op (isSupported=false) elsewhere. */
object DefaultWindowsShellPort : WindowsShellPort {
    internal interface Shell32Extra : Library {
        fun SetCurrentProcessExplicitAppUserModelID(appId: WString): Int
    }

    private val shell32: Shell32Extra by lazy { Native.load("shell32", Shell32Extra::class.java) }

    override val isSupported: Boolean get() = DesktopOs.current() == DesktopOs.WINDOWS

    override fun setAppUserModelId(appId: String): Boolean {
        if (!isSupported) return false
        return runCatching { shell32.SetCurrentProcessExplicitAppUserModelID(WString(appId)) == 0 }.getOrDefault(false)
    }

    override fun registryKeyExists(keyPath: String): Boolean {
        if (!isSupported) return false
        return runCatching { Advapi32Util.registryKeyExists(WinReg.HKEY_CURRENT_USER, keyPath) }.getOrDefault(false)
    }

    override fun setRegistryString(keyPath: String, valueName: String, value: String): Boolean {
        if (!isSupported) return false
        return runCatching {
            Advapi32Util.registryCreateKey(WinReg.HKEY_CURRENT_USER, keyPath)
            Advapi32Util.registrySetStringValue(WinReg.HKEY_CURRENT_USER, keyPath, valueName, value)
            true
        }.getOrDefault(false)
    }

    override fun setRegistryDword(keyPath: String, valueName: String, value: Int): Boolean {
        if (!isSupported) return false
        return runCatching {
            Advapi32Util.registryCreateKey(WinReg.HKEY_CURRENT_USER, keyPath)
            Advapi32Util.registrySetIntValue(WinReg.HKEY_CURRENT_USER, keyPath, valueName, value)
            true
        }.getOrDefault(false)
    }

    override fun deleteRegistryKeyIfExists(keyPath: String): Boolean {
        if (!isSupported) return false
        return runCatching {
            if (Advapi32Util.registryKeyExists(WinReg.HKEY_CURRENT_USER, keyPath)) {
                // The xMusic uninstall key owns only values (no subkeys), so a plain key delete is sufficient.
                Advapi32Util.registryDeleteKey(WinReg.HKEY_CURRENT_USER, keyPath)
            }
            true
        }.getOrDefault(false)
    }

    override fun createShortcut(
        lnkPath: Path,
        target: Path,
        arguments: String,
        workingDirectory: Path,
        iconPath: Path?,
        description: String,
        appUserModelId: String?,
    ): Boolean {
        if (!isSupported) return false
        // Pass all values through environment variables so no path/text is interpolated into PowerShell code.
        val script = """
            ${'$'}ErrorActionPreference = 'Stop'
            ${'$'}shell = New-Object -ComObject WScript.Shell
            ${'$'}shortcut = ${'$'}shell.CreateShortcut(${'$'}env:XMUSIC_LNK)
            ${'$'}shortcut.TargetPath = ${'$'}env:XMUSIC_TARGET
            ${'$'}shortcut.Arguments = ${'$'}env:XMUSIC_ARGS
            ${'$'}shortcut.WorkingDirectory = ${'$'}env:XMUSIC_WORKDIR
            ${'$'}shortcut.Description = ${'$'}env:XMUSIC_DESC
            if (${'$'}env:XMUSIC_ICON) { ${'$'}shortcut.IconLocation = ${'$'}env:XMUSIC_ICON }
            ${'$'}shortcut.Save()
        """.trimIndent()
        return runCatching {
            val builder = ProcessBuilder(
                "powershell.exe",
                "-NoProfile",
                "-NonInteractive",
                "-ExecutionPolicy",
                "Bypass",
                "-Command",
                script,
            )
            val env = builder.environment()
            env["XMUSIC_LNK"] = lnkPath.toString()
            env["XMUSIC_TARGET"] = target.toString()
            env["XMUSIC_ARGS"] = arguments
            env["XMUSIC_WORKDIR"] = workingDirectory.toString()
            env["XMUSIC_ICON"] = iconPath?.let { "$it,0" } ?: ""
            env["XMUSIC_DESC"] = description
            builder.redirectErrorStream(true)
            val process = builder.start()
            val finished = process.waitFor(20, TimeUnit.SECONDS)
            if (!finished) {
                process.destroyForcibly()
                return@runCatching false
            }
            process.exitValue() == 0 && Files.isRegularFile(lnkPath)
        }.getOrDefault(false)
    }

    override fun deleteFileIfExists(path: Path): Boolean =
        runCatching { Files.deleteIfExists(path); true }.getOrDefault(false)

    override fun desktopDirectory(): Path {
        val profile = System.getenv("USERPROFILE")?.trim().orEmpty()
        return if (profile.isNotEmpty()) Paths.get(profile, "Desktop")
        else Paths.get(System.getProperty("user.home").orEmpty(), "Desktop")
    }

    override fun startMenuProgramsDirectory(): Path {
        val appData = System.getenv("APPDATA")?.trim().orEmpty()
        val base = if (appData.isNotEmpty()) Paths.get(appData)
        else Paths.get(System.getProperty("user.home").orEmpty(), "AppData", "Roaming")
        return base.resolve("Microsoft").resolve("Windows").resolve("Start Menu").resolve("Programs")
    }
}

internal data class ShellResult(
    val ok: Boolean,
    val changed: Boolean = false,
    val error: String? = null,
)

internal data class UninstallRegistration(
    val installRoot: String,
    val version: String,
    val publisher: String = "xMusic",
    val displayName: String = "xMusic",
    val iconPath: String? = null,
    val uninstallerPath: String? = null,
    val quietUninstallArguments: String = "--uninstall --quiet",
) {
    companion object {
        const val DEFAULT_DISPLAY_NAME = "xMusic"
        const val DEFAULT_PUBLISHER = "xMusic"
    }
}

internal data class ShortcutPolicy(
    val desktop: Boolean = false,
    val startMenu: Boolean = true,
)

/**
 * Stable Windows shell identity and optional install-time registration for xMusic.
 *
 * - `AppUserModelID = xMusic.Player` is applied to the current process before any window exists (non-smoke
 *   Windows only) so taskbar grouping/pinning and shortcuts share one identity.
 * - Uninstall registration is written only under
 *   `HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\xMusic` (no HKLM, no admin/elevation). Values:
 *   DisplayName, DisplayVersion, Publisher, DisplayIcon, InstallLocation, UninstallString, QuietUninstallString,
 *   NoModify=1, NoRepair=1.
 * - Desktop/Start Menu `.lnk` creation is optional via [ShortcutPolicy] (installer-controlled; the app itself
 *   does not create shortcuts at startup). Taskbar pinning is not attempted; owner policy is documented in
 *   packaging/windows/README.md.
 * - Smoke mode, non-Windows hosts and unsupported ports are complete no-ops (`ok=true, changed=false`).
 */
internal object WindowsShellIntegration {
    const val APP_USER_MODEL_ID = "xMusic.Player"
    const val UNINSTALL_KEY = "Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\xMusic"
    const val SHORTCUT_FILE_NAME = "xMusic.lnk"

    private const val MAX_VALUE_LENGTH = 1024
    private const val MAX_TEXT_LENGTH = 256

    /** Sets the process AppUserModelID before any top-level window is created. Never throws. */
    fun applyProcessIdentity(
        smoke: Boolean,
        os: DesktopOs = DesktopOs.current(),
        port: WindowsShellPort = DefaultWindowsShellPort,
    ): Boolean {
        if (smoke || os != DesktopOs.WINDOWS || !port.isSupported) return false
        return runCatching { port.setAppUserModelId(APP_USER_MODEL_ID) }.getOrDefault(false)
    }

    private fun safeText(value: String, maxLength: Int): Boolean =
        value.isNotEmpty() && value.length <= maxLength &&
            value.none { it == '\u0000' || it == '\r' || it == '\n' }

    private fun safeAbsolutePath(raw: String): Path? = runCatching {
        val trimmed = raw.trim()
        if (trimmed.isEmpty() || trimmed.length > MAX_VALUE_LENGTH) return null
        if (trimmed.any { it == '\u0000' || it == '\r' || it == '\n' || it == '"' }) return null
        val path = Paths.get(trimmed)
        if (!path.isAbsolute) return null
        val normalized = path.normalize()
        if (normalized.fileName == null && normalized.parent == null) return null
        normalized
    }.getOrNull()

    private fun isSameOrDescendant(candidate: Path, root: Path): Boolean {
        val c = candidate.toAbsolutePath().normalize().toString()
        val r = root.toAbsolutePath().normalize().toString()
        val ignoreCase = DesktopOs.current() == DesktopOs.WINDOWS
        if (c.equals(r, ignoreCase = ignoreCase)) return true
        val prefix = if (r.endsWith("\\") || r.endsWith("/")) r else r + java.io.File.separator
        return c.length > prefix.length && c.startsWith(prefix, ignoreCase = ignoreCase)
    }

    private fun quoteArg(value: String): String = "\"$value\""

    internal fun buildUninstallValues(registration: UninstallRegistration): Pair<Map<String, String>, Map<String, Int>>? {
        val root = safeAbsolutePath(registration.installRoot) ?: return null
        if (!DesktopLauncherProtocol.isSafeVersionName(registration.version)) return null
        if (!safeText(registration.displayName, MAX_TEXT_LENGTH)) return null
        if (!safeText(registration.publisher, MAX_TEXT_LENGTH)) return null
        if (!safeText(registration.quietUninstallArguments, MAX_TEXT_LENGTH)) return null

        val rootText = root.toString().trimEnd('\\', '/')
        val launcher = root.resolve("xMusic.exe")
        if (!isSameOrDescendant(launcher, root)) return null
        val uninstaller = if (registration.uninstallerPath != null) {
            safeAbsolutePath(registration.uninstallerPath) ?: return null
        } else {
            root.resolve("Uninstall xMusic.exe")
        }
        if (!isSameOrDescendant(uninstaller, root) || uninstaller == root) return null
        val icon = if (registration.iconPath != null) {
            safeAbsolutePath(registration.iconPath) ?: return null
        } else {
            launcher
        }
        if (!isSameOrDescendant(icon, root)) return null
        if (!safeText(uninstaller.toString(), MAX_VALUE_LENGTH)) return null

        val strings = linkedMapOf(
            "DisplayName" to registration.displayName,
            "DisplayVersion" to registration.version,
            "Publisher" to registration.publisher,
            "DisplayIcon" to "$icon,0",
            "InstallLocation" to rootText,
            "UninstallString" to quoteArg(uninstaller.toString()),
            "QuietUninstallString" to quoteArg(uninstaller.toString()) + " " + registration.quietUninstallArguments,
        )
        val dwords = linkedMapOf("NoModify" to 1, "NoRepair" to 1)
        return strings to dwords
    }

    /** Writes the HKCU uninstall entry. All values are validated before the first registry write. */
    fun registerUninstall(
        registration: UninstallRegistration,
        smoke: Boolean = false,
        os: DesktopOs = DesktopOs.current(),
        port: WindowsShellPort = DefaultWindowsShellPort,
    ): ShellResult {
        if (smoke || os != DesktopOs.WINDOWS || !port.isSupported) return ShellResult(ok = true, changed = false)
        val values = buildUninstallValues(registration)
            ?: return ShellResult(ok = false, error = "invalid uninstall registration values")
        val keyPath = UNINSTALL_KEY
        val existed = runCatching { port.registryKeyExists(keyPath) }.getOrDefault(false)
        val (strings, dwords) = values
        var failed: String? = null
        for ((name, value) in strings) {
            val written = runCatching { port.setRegistryString(keyPath, name, value) }.getOrDefault(false)
            if (!written) {
                failed = "cannot write registry value $name"
                break
            }
        }
        if (failed == null) {
            for ((name, value) in dwords) {
                val written = runCatching { port.setRegistryDword(keyPath, name, value) }.getOrDefault(false)
                if (!written) {
                    failed = "cannot write registry value $name"
                    break
                }
            }
        }
        if (failed != null) {
            if (!existed) runCatching { port.deleteRegistryKeyIfExists(keyPath) }
            return ShellResult(ok = false, error = failed)
        }
        return ShellResult(ok = true, changed = true)
    }

    /** Removes only xMusic's own HKCU uninstall key. */
    fun unregisterUninstall(
        smoke: Boolean = false,
        os: DesktopOs = DesktopOs.current(),
        port: WindowsShellPort = DefaultWindowsShellPort,
    ): ShellResult {
        if (smoke || os != DesktopOs.WINDOWS || !port.isSupported) return ShellResult(ok = true, changed = false)
        val existed = runCatching { port.registryKeyExists(UNINSTALL_KEY) }.getOrDefault(false)
        if (!existed) return ShellResult(ok = true, changed = false)
        val deleted = runCatching { port.deleteRegistryKeyIfExists(UNINSTALL_KEY) }.getOrDefault(false)
        return if (deleted) ShellResult(ok = true, changed = true)
        else ShellResult(ok = false, error = "cannot remove uninstall registry key")
    }

    fun createShortcuts(
        installRootRaw: String,
        policy: ShortcutPolicy,
        smoke: Boolean = false,
        os: DesktopOs = DesktopOs.current(),
        port: WindowsShellPort = DefaultWindowsShellPort,
    ): ShellResult {
        if (smoke || os != DesktopOs.WINDOWS || !port.isSupported) return ShellResult(ok = true, changed = false)
        val root = safeAbsolutePath(installRootRaw)
            ?: return ShellResult(ok = false, error = "invalid install root")
        val target = root.resolve("xMusic.exe")
        if (!safeText(target.toString(), MAX_VALUE_LENGTH)) {
            return ShellResult(ok = false, error = "invalid shortcut target")
        }
        val icon = root.resolve("xmusic.ico").takeIf { Files.isRegularFile(it) } ?: target
        val locations = ArrayList<Pair<String, Path>>()
        if (policy.desktop) {
            val dir = runCatching { port.desktopDirectory() }.getOrNull()
                ?: return ShellResult(ok = false, error = "desktop directory unavailable")
            locations.add("desktop" to dir.resolve(SHORTCUT_FILE_NAME))
        }
        if (policy.startMenu) {
            val dir = runCatching { port.startMenuProgramsDirectory() }.getOrNull()
                ?: return ShellResult(ok = false, error = "start menu directory unavailable")
            locations.add("start menu" to dir.resolve(SHORTCUT_FILE_NAME))
        }
        if (locations.isEmpty()) return ShellResult(ok = true, changed = false)
        var changed = false
        for ((label, lnk) in locations) {
            val created = runCatching {
                port.createShortcut(
                    lnkPath = lnk,
                    target = target,
                    arguments = "",
                    workingDirectory = root,
                    iconPath = icon,
                    description = "xMusic",
                    appUserModelId = APP_USER_MODEL_ID,
                )
            }.getOrDefault(false)
            if (!created) return ShellResult(ok = false, changed = changed, error = "cannot create $label shortcut")
            changed = true
        }
        return ShellResult(ok = true, changed = changed)
    }

    fun removeShortcuts(
        policy: ShortcutPolicy,
        smoke: Boolean = false,
        os: DesktopOs = DesktopOs.current(),
        port: WindowsShellPort = DefaultWindowsShellPort,
    ): ShellResult {
        if (smoke || os != DesktopOs.WINDOWS || !port.isSupported) return ShellResult(ok = true, changed = false)
        val paths = ArrayList<Path>()
        if (policy.desktop) runCatching { port.desktopDirectory() }.getOrNull()?.let { paths.add(it.resolve(SHORTCUT_FILE_NAME)) }
        if (policy.startMenu) runCatching { port.startMenuProgramsDirectory() }.getOrNull()?.let { paths.add(it.resolve(SHORTCUT_FILE_NAME)) }
        var changed = false
        for (path in paths) {
            val removed = runCatching { port.deleteFileIfExists(path) }.getOrDefault(false)
            if (!removed) return ShellResult(ok = false, changed = changed, error = "cannot remove shortcut")
            changed = true
        }
        return ShellResult(ok = true, changed = changed)
    }
}
