package win.milmanart.xmusic.desktop

import com.sun.jna.Library
import com.sun.jna.Native
import com.sun.jna.WString
import com.sun.jna.platform.win32.Advapi32
import com.sun.jna.platform.win32.Advapi32Util
import com.sun.jna.platform.win32.WinReg
import com.sun.jna.platform.win32.WinNT
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.util.Base64
import java.util.concurrent.TimeUnit

/** Result of reading an HKCU registry key; distinguishes a missing key from a lookup error. */
sealed class RegistrySnapshotResult {
    data class Ok(
        val exists: Boolean,
        val strings: Map<String, String> = emptyMap(),
        val dwords: Map<String, Int> = emptyMap(),
    ) : RegistrySnapshotResult()
    data class Error(val message: String) : RegistrySnapshotResult()
}

/**
 * Side-effect port for Windows shell integration (AppUserModelID, HKCU uninstall registration and `.lnk`
 * shortcuts). Tests and non-Windows/smoke runs inject fakes or the no-op default and never touch the real
 * registry or user shell folders. All registry paths are HKCU-relative; there is no elevation/admin operation.
 */
interface WindowsShellPort {
    val isSupported: Boolean
    fun setAppUserModelId(appId: String): Boolean
    fun registrySnapshot(keyPath: String): RegistrySnapshotResult
    fun registryKeyExists(keyPath: String): Boolean =
        (registrySnapshot(keyPath) as? RegistrySnapshotResult.Ok)?.exists == true
    fun setRegistryString(keyPath: String, valueName: String, value: String): Boolean
    fun setRegistryDword(keyPath: String, valueName: String, value: Int): Boolean
    fun deleteRegistryKeyIfExists(keyPath: String): Boolean
    fun restoreRegistryKey(keyPath: String, snapshot: RegistrySnapshotResult.Ok): Boolean
    fun createShortcut(
        lnkPath: Path,
        target: Path,
        arguments: String,
        workingDirectory: Path,
        iconPath: Path?,
        description: String,
        appUserModelId: String?,
    ): Boolean
    fun shortcutExists(lnkPath: Path): Boolean
    fun shortcutTarget(lnkPath: Path): Path?
    fun repairOwnedShortcuts(target: Path, appUserModelId: String): Boolean
    fun notifyShellChanged(): Boolean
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

    private const val SHORTCUT_HELPER_CS = """
using System;
using System.Runtime.InteropServices;
public static class XMusicShortcutIdentity {
    [StructLayout(LayoutKind.Sequential, Pack = 4)]
    struct PROPERTYKEY { public Guid fmtid; public uint pid; }
    [StructLayout(LayoutKind.Sequential)]
    struct PROPVARIANT {
        public ushort vt; public ushort r1; public ushort r2; public ushort r3;
        public IntPtr p; public IntPtr p2;
    }
    [ComImport, Guid("886d8eeb-8cf2-4446-8d02-cdba1dbdcf99"), InterfaceType(ComInterfaceType.InterfaceIsIUnknown)]
    interface IPropertyStore {
        [PreserveSig] int GetCount(out uint cProps);
        [PreserveSig] int GetAt(uint iProp, out PROPERTYKEY pkey);
        [PreserveSig] int GetValue(ref PROPERTYKEY key, out PROPVARIANT pv);
        [PreserveSig] int SetValue(ref PROPERTYKEY key, ref PROPVARIANT pv);
        [PreserveSig] int Commit();
    }
    [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
    static extern int SHGetPropertyStoreFromParsingName(string path, IntPtr bindCtx, uint flags, ref Guid riid, out IPropertyStore store);
    [DllImport("ole32.dll")]
    static extern int PropVariantClear(ref PROPVARIANT pv);
    [DllImport("shell32.dll", CharSet = CharSet.Unicode)]
    static extern void SHChangeNotify(int eventId, uint flags, string item, IntPtr extra);
    static PROPERTYKEY Key() {
        PROPERTYKEY k = new PROPERTYKEY();
        k.fmtid = new Guid("9F4C2855-9F79-4B39-A8D0-E1D42DE1D5F3");
        k.pid = 5;
        return k;
    }
    static IPropertyStore Open(string path, uint flags) {
        Guid iid = new Guid("886d8eeb-8cf2-4446-8d02-cdba1dbdcf99");
        IPropertyStore store;
        int hr = SHGetPropertyStoreFromParsingName(path, IntPtr.Zero, flags, ref iid, out store);
        if (hr != 0) return null;
        return store;
    }
    public static string LastFailure = "";
    public static bool Set(string path, string appId) {
        LastFailure = "";
        try {
            IPropertyStore store = Open(path, 2);
            if (store == null) { LastFailure = "open-rw-failed"; return false; }
            PROPERTYKEY key = Key();
            PROPVARIANT pv = new PROPVARIANT();
            pv.vt = 31;
            pv.p = Marshal.StringToCoTaskMemUni(appId);
            try {
                int hr = store.SetValue(ref key, ref pv);
                if (hr != 0) { LastFailure = "setvalue-0x" + hr.ToString("x8"); return false; }
                hr = store.Commit();
                if (hr != 0) { LastFailure = "commit-0x" + hr.ToString("x8"); return false; }
            } finally {
                PropVariantClear(ref pv);
            }
            string actual;
            // Verify through the same open store: reopening a .lnk property store while the first store is
            // still alive can fail (get-open-failed), even though the committed value is present.
            if (!ReadStore(store, out actual)) return false;
            if (!string.Equals(actual, appId, StringComparison.Ordinal)) { LastFailure = "value-mismatch"; return false; }
            SHChangeNotify(0x00002000, 0x0005, path, IntPtr.Zero);
            return true;
        } catch (Exception ex) {
            LastFailure = "exception:" + ex.GetType().Name;
            return false;
        }
    }
    static bool ReadStore(IPropertyStore store, out string value) {
        value = null;
        PROPERTYKEY key = Key();
        PROPVARIANT pv;
        int hr = store.GetValue(ref key, out pv);
        if (hr != 0) { LastFailure = "getvalue-0x" + hr.ToString("x8"); return false; }
        try {
            if (pv.vt != 31 || pv.p == IntPtr.Zero) { LastFailure = "get-vt-" + pv.vt; return false; }
            value = Marshal.PtrToStringUni(pv.p);
            if (value == null) { LastFailure = "get-null-string"; return false; }
            return true;
        } finally {
            PropVariantClear(ref pv);
        }
    }
    public static bool Get(string path, out string value) {
        value = null;
        try {
            // Open read-write as well: some shell item stores return a reduced store (or fail) for GPS_DEFAULT
            // while GPS_READWRITE always exposes the AppUserModel property after Commit.
            IPropertyStore store = Open(path, 2);
            if (store == null) { LastFailure = "get-open-failed"; return false; }
            return ReadStore(store, out value);
        } catch (Exception ex) {
            LastFailure = "get-exception:" + ex.GetType().Name;
            return false;
        }
    }
    public static string GetValue(string path) {
        string value;
        return Get(path, out value) ? value : null;
    }
    public static void NotifyAll() {
        // The string overload accepts null for the item argument; passing IntPtr.Zero here would not compile.
        SHChangeNotify(0x08000000, 0, (string)null, IntPtr.Zero);
    }
}
"""

    private fun helperBase64(): String =
        Base64.getEncoder().encodeToString(SHORTCUT_HELPER_CS.toByteArray(Charsets.UTF_8))

    private fun powershell(command: String, env: Map<String, String>, timeoutSeconds: Long = 30): Pair<Int, String> {
        val builder = ProcessBuilder(
            "powershell.exe",
            "-NoProfile",
            "-NonInteractive",
            "-ExecutionPolicy",
            "Bypass",
            "-Command",
            command,
        )
        val environment = builder.environment()
        for ((key, value) in env) environment[key] = value
        builder.redirectErrorStream(true)
        val process = builder.start()
        val output = StringBuilder()
        val reader = Thread {
            runCatching {
                process.inputStream.bufferedReader(Charsets.UTF_8).use { stream ->
                    stream.forEachLine { line -> output.append(line).append('\n') }
                }
            }
        }
        reader.start()
        val finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS)
        if (!finished) {
            process.destroyForcibly()
            return -1 to output.toString()
        }
        reader.join(1000)
        return process.exitValue() to output.toString()
    }

    override val isSupported: Boolean get() = DesktopOs.current() == DesktopOs.WINDOWS

    override fun setAppUserModelId(appId: String): Boolean {
        if (!isSupported) return false
        return runCatching { shell32.SetCurrentProcessExplicitAppUserModelID(WString(appId)) == 0 }.getOrDefault(false)
    }

    override fun registrySnapshot(keyPath: String): RegistrySnapshotResult {
        if (!isSupported) return RegistrySnapshotResult.Error("unsupported platform")
        return runCatching {
            val handleRef = WinReg.HKEYByReference()
            val rc = Advapi32.INSTANCE.RegOpenKeyEx(WinReg.HKEY_CURRENT_USER, keyPath, 0, WinNT.KEY_READ, handleRef)
            if (rc == 2 || rc == 3) return RegistrySnapshotResult.Ok(exists = false)
            if (rc != 0) return RegistrySnapshotResult.Error("RegOpenKeyEx failed: $rc")
            try {
                val values = Advapi32Util.registryGetValues(WinReg.HKEY_CURRENT_USER, keyPath)
                val strings = LinkedHashMap<String, String>()
                val dwords = LinkedHashMap<String, Int>()
                for ((name, value) in values) {
                    when (value) {
                        is String -> strings[name] = value
                        is Int -> dwords[name] = value
                        else -> return RegistrySnapshotResult.Error("unsupported registry value type for $name")
                    }
                }
                RegistrySnapshotResult.Ok(exists = true, strings = strings, dwords = dwords)
            } finally {
                if (handleRef.value != null) Advapi32.INSTANCE.RegCloseKey(handleRef.value)
            }
        }.getOrElse { RegistrySnapshotResult.Error(it::class.simpleName ?: "registry lookup error") }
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

    override fun restoreRegistryKey(keyPath: String, snapshot: RegistrySnapshotResult.Ok): Boolean {
        if (!isSupported) return false
        return runCatching {
            if (!deleteRegistryKeyIfExists(keyPath)) return false
            if (!snapshot.exists) return true
            for ((name, value) in snapshot.strings) {
                if (!setRegistryString(keyPath, name, value)) return false
            }
            for ((name, value) in snapshot.dwords) {
                if (!setRegistryDword(keyPath, name, value)) return false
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
        if (appUserModelId.isNullOrEmpty()) return false
        runCatching { Files.createDirectories(lnkPath.parent) }
        // Pass all values through environment variables so no path/text is interpolated into PowerShell code.
        val command = """
            ${'$'}ErrorActionPreference = 'Stop'
            ${'$'}shell = New-Object -ComObject WScript.Shell
            ${'$'}shortcut = ${'$'}shell.CreateShortcut(${'$'}env:XMUSIC_LNK)
            ${'$'}shortcut.TargetPath = ${'$'}env:XMUSIC_TARGET
            ${'$'}shortcut.Arguments = ${'$'}env:XMUSIC_ARGS
            ${'$'}shortcut.WorkingDirectory = ${'$'}env:XMUSIC_WORKDIR
            ${'$'}shortcut.Description = ${'$'}env:XMUSIC_DESC
            if (${'$'}env:XMUSIC_ICON) { ${'$'}shortcut.IconLocation = ${'$'}env:XMUSIC_ICON }
            ${'$'}shortcut.Save()
            # Release the WScript.Shell COM objects so the .lnk file is not held open when the property store writes.
            [void][System.Runtime.InteropServices.Marshal]::FinalReleaseComObject(${'$'}shortcut)
            [void][System.Runtime.InteropServices.Marshal]::FinalReleaseComObject(${'$'}shell)
            ${'$'}shortcut = ${'$'}null
            ${'$'}shell = ${'$'}null
            if (-not ('XMusicShortcutIdentity' -as [type])) { Add-Type -TypeDefinition ([Text.Encoding]::UTF8.GetString([Convert]::FromBase64String(${'$'}env:XMUSIC_IDENTITY_CS_B64))) }
            if (-not ([XMusicShortcutIdentity]::Set(${'$'}env:XMUSIC_LNK, ${'$'}env:XMUSIC_AUMID))) { Write-Output ('shortcut-identity: ' + [XMusicShortcutIdentity]::LastFailure); exit 3 }
        """.trimIndent()
        val (code, createOutput) = runCatching {
            powershell(
                command,
                mapOf(
                    "XMUSIC_LNK" to lnkPath.toString(),
                    "XMUSIC_TARGET" to target.toString(),
                    "XMUSIC_ARGS" to arguments,
                    "XMUSIC_WORKDIR" to workingDirectory.toString(),
                    "XMUSIC_ICON" to (iconPath?.let { "$it,0" } ?: ""),
                    "XMUSIC_DESC" to description,
                    "XMUSIC_AUMID" to appUserModelId,
                    "XMUSIC_IDENTITY_CS_B64" to helperBase64(),
                ),
            )
        }.getOrElse { return false }
        if (code != 0 || !Files.isRegularFile(lnkPath)) {
            System.err.println("shell: shortcut helper failed code=$code: ${createOutput.take(400).replace(lnkPath.toString(), "<lnk>")}")
            return false
        }
        // Verify the stored AUMID via IPropertyStore (Get uses [out] parameter by ref through C# wrapper).
        val verify = """
            ${'$'}ErrorActionPreference = 'Stop'
            if (-not ('XMusicShortcutIdentity' -as [type])) { Add-Type -TypeDefinition ([Text.Encoding]::UTF8.GetString([Convert]::FromBase64String(${'$'}env:XMUSIC_IDENTITY_CS_B64))) }
            ${'$'}value = [XMusicShortcutIdentity]::GetValue(${'$'}env:XMUSIC_LNK)
            if (-not ${'$'}value) { exit 3 }
            if (${'$'}value -ne ${'$'}env:XMUSIC_AUMID) { exit 4 }
        """.trimIndent()
        val (verifyCode, verifyOutput) = runCatching {
            powershell(
                verify,
                mapOf(
                    "XMUSIC_LNK" to lnkPath.toString(),
                    "XMUSIC_AUMID" to appUserModelId,
                    "XMUSIC_IDENTITY_CS_B64" to helperBase64(),
                ),
            )
        }.getOrElse { return false }
        if (verifyCode != 0) {
            System.err.println("shell: shortcut verify failed code=$verifyCode: ${verifyOutput.take(400).replace(lnkPath.toString(), "<lnk>")}")
        }
        return verifyCode == 0
    }

    override fun shortcutExists(lnkPath: Path): Boolean =
        runCatching { Files.exists(lnkPath, LinkOption.NOFOLLOW_LINKS) }.getOrDefault(false)

    override fun shortcutTarget(lnkPath: Path): Path? {
        if (!isSupported) return null
        if (!Files.isRegularFile(lnkPath, LinkOption.NOFOLLOW_LINKS)) return null
        val command = """
            ${'$'}ErrorActionPreference = 'Stop'
            ${'$'}shell = New-Object -ComObject WScript.Shell
            ${'$'}shortcut = ${'$'}shell.CreateShortcut(${'$'}env:XMUSIC_LNK)
            if (${'$'}shortcut.TargetPath) { Write-Output ${'$'}shortcut.TargetPath }
        """.trimIndent()
        val (code, output) = runCatching { powershell(command, mapOf("XMUSIC_LNK" to lnkPath.toString())) }
            .getOrElse { return null }
        if (code != 0) return null
        val line = output.lineSequence().map { it.trim() }.firstOrNull { it.isNotEmpty() } ?: return null
        return runCatching { Paths.get(line).toAbsolutePath().normalize() }.getOrNull()
    }

    override fun repairOwnedShortcuts(target: Path, appUserModelId: String): Boolean {
        if (!isSupported) return false
        val command = """
            ${'$'}ErrorActionPreference = 'Stop'
            ${'$'}target = [System.IO.Path]::GetFullPath(${'$'}env:XMUSIC_TARGET)
            ${'$'}dirs = @()
            if (${'$'}env:USERPROFILE) {
                ${'$'}dirs += (Join-Path ${'$'}env:USERPROFILE 'Desktop')
            }
            if (${'$'}env:APPDATA) {
                ${'$'}dirs += (Join-Path ${'$'}env:APPDATA 'Microsoft\Windows\Start Menu\Programs')
                ${'$'}dirs += (Join-Path ${'$'}env:APPDATA 'Microsoft\Internet Explorer\Quick Launch\User Pinned\TaskBar')
                ${'$'}dirs += (Join-Path ${'$'}env:APPDATA 'Microsoft\Internet Explorer\Quick Launch\User Pinned\StartMenu')
            }
            ${'$'}shell = New-Object -ComObject WScript.Shell
            ${'$'}matches = @()
            foreach (${'$'}dir in ${'$'}dirs) {
                if (-not (Test-Path -LiteralPath ${'$'}dir -PathType Container)) { continue }
                foreach (${'$'}lnk in @(Get-ChildItem -LiteralPath ${'$'}dir -Recurse -Filter '*.lnk' -Force -ErrorAction SilentlyContinue)) {
                    ${'$'}shortcut = ${'$'}shell.CreateShortcut(${'$'}lnk.FullName)
                    ${'$'}targetPath = ${'$'}shortcut.TargetPath
                    ${'$'}lnkPath = ${'$'}lnk.FullName
                    [void][System.Runtime.InteropServices.Marshal]::FinalReleaseComObject(${'$'}shortcut)
                    ${'$'}shortcut = ${'$'}null
                    if (-not ${'$'}targetPath) { continue }
                    ${'$'}resolved = [System.IO.Path]::GetFullPath(${'$'}targetPath)
                    if ([string]::Equals(${'$'}resolved, ${'$'}target, [System.StringComparison]::OrdinalIgnoreCase)) {
                        ${'$'}matches += ${'$'}lnkPath
                    }
                }
            }
            [void][System.Runtime.InteropServices.Marshal]::FinalReleaseComObject(${'$'}shell)
            ${'$'}shell = ${'$'}null
            if (-not ('XMusicShortcutIdentity' -as [type])) { Add-Type -TypeDefinition ([Text.Encoding]::UTF8.GetString([Convert]::FromBase64String(${'$'}env:XMUSIC_IDENTITY_CS_B64))) }
            ${'$'}failed = ${'$'}false
            foreach (${'$'}lnkPath in ${'$'}matches) {
                if (-not ([XMusicShortcutIdentity]::Set(${'$'}lnkPath, ${'$'}env:XMUSIC_AUMID))) {
                    Write-Output ('repair failed: ' + ${'$'}lnkPath + ' (' + [XMusicShortcutIdentity]::LastFailure + ')')
                    ${'$'}failed = ${'$'}true
                }
            }
            if (${'$'}failed) { exit 5 }
            [XMusicShortcutIdentity]::NotifyAll()
        """.trimIndent()
        val (code, output) = runCatching {
            powershell(
                command,
                mapOf(
                    "XMUSIC_TARGET" to target.toString(),
                    "XMUSIC_AUMID" to appUserModelId,
                    "XMUSIC_IDENTITY_CS_B64" to helperBase64(),
                ),
            )
        }.getOrElse { return false }
        if (code != 0) {
            System.err.println("shell: repair helper failed code=$code: ${output.take(400)}")
        }
        return code == 0
    }

    override fun notifyShellChanged(): Boolean {
        if (!isSupported) return false
        val command = """
            ${'$'}ErrorActionPreference = 'Stop'
            if (-not ('XMusicShortcutIdentity' -as [type])) { Add-Type -TypeDefinition ([Text.Encoding]::UTF8.GetString([Convert]::FromBase64String(${'$'}env:XMUSIC_IDENTITY_CS_B64))) }
            [XMusicShortcutIdentity]::NotifyAll()
        """.trimIndent()
        val (code, _) = runCatching { powershell(command, mapOf("XMUSIC_IDENTITY_CS_B64" to helperBase64())) }
            .getOrElse { return false }
        return code == 0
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
 *   Windows only) so taskbar grouping/pinning and shortcuts share one identity. Created and repaired shortcuts
 *   store `System.AppUserModel.ID` through IPropertyStore, verified after writing, including pinned shortcuts.
 * - Uninstall registration is written only under
 *   `HKCU\Software\Microsoft\Windows\CurrentVersion\Uninstall\xMusic` (no HKLM, no admin/elevation). Every write
 *   snapshots the prior key first (distinguishing missing from lookup errors), verifies ownership/InstallLocation
 *   (accepting legacy `rmdir /s` uninstall strings for migration), and restores the exact prior values on failure.
 * - Desktop/Start Menu `.lnk` creation is optional via [ShortcutPolicy] (installer-controlled; the app itself
 *   does not create shortcuts at startup); existing owned shortcuts (including pinned links) are repaired and the
 *   shell is notified. Removal verifies the shortcut target belongs to the same install root before deleting.
 * - Smoke mode, non-Windows hosts and unsupported ports are complete no-ops (`ok=true, changed=false`).
 */
internal object WindowsShellIntegration {
    const val APP_USER_MODEL_ID = "xMusic.Player"
    const val UNINSTALL_KEY = "Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\xMusic"
    const val SHORTCUT_FILE_NAME = "xMusic.lnk"
    const val INSTALL_MARKER_NAME = "xmusic-install.json"
    const val INSTALL_MARKER_CONTENT =
        "{\"schemaVersion\":1,\"product\":\"xMusic\",\"marker\":\"xmusic-install-v1\"}\n"

    private const val MAX_VALUE_LENGTH = 1024
    private const val MAX_TEXT_LENGTH = 256
    private const val MAX_MARKER_BYTES = 4096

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

    private fun pathEquals(a: Path, b: Path, ignoreCase: Boolean = true): Boolean {
        val left = a.toAbsolutePath().normalize().toString()
        val right = b.toAbsolutePath().normalize().toString()
        return left.equals(right, ignoreCase = ignoreCase)
    }

    /** Validates the installation ownership marker for an absolute plain install root. */
    internal fun validateInstallRoot(rootRaw: String): Path? = runCatching {
        val root = safeAbsolutePath(rootRaw) ?: return null
        if (DesktopPathSafety.isLinkOrReparsePoint(root)) return null
        val attrs = Files.readAttributes(root, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!attrs.isDirectory || attrs.isSymbolicLink || attrs.isOther) return null
        val marker = root.resolve(INSTALL_MARKER_NAME)
        if (DesktopPathSafety.isLinkOrReparsePoint(marker)) return null
        val markerAttrs = Files.readAttributes(marker, java.nio.file.attribute.BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!markerAttrs.isRegularFile || markerAttrs.size() <= 0 || markerAttrs.size() > MAX_MARKER_BYTES) return null
        val content = String(Files.readAllBytes(marker), Charsets.UTF_8)
        if (content != INSTALL_MARKER_CONTENT) return null
        root
    }.getOrNull()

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

    /** Recognizes legacy `rmdir /s` uninstall command strings for this exact installation root. */
    internal fun isLegacyRmdirUninstallString(value: String, installRoot: Path): Boolean {
        val trimmed = value.trim()
        if (trimmed.isEmpty()) return false
        val regex = Regex(
            "^(?:cmd(?:\\.exe)?\\s+/c\\s+)?rmdir\\s+/s(?:\\s+/q)?\\s+(?:\"([^\"]+)\"|(\\S.*))$",
            RegexOption.IGNORE_CASE,
        )
        val match = regex.matchEntire(trimmed) ?: return false
        val rawPath = (match.groupValues[1].ifEmpty { match.groupValues[2] }).trim()
        if (rawPath.isEmpty()) return false
        val parsed = safeAbsolutePath(rawPath) ?: return false
        return pathEquals(parsed, installRoot)
    }

    /** Writes the HKCU uninstall entry transactionally: snapshot -> validate ownership -> write/restore. */
    fun registerUninstall(
        registration: UninstallRegistration,
        smoke: Boolean = false,
        os: DesktopOs = DesktopOs.current(),
        port: WindowsShellPort = DefaultWindowsShellPort,
    ): ShellResult {
        if (smoke || os != DesktopOs.WINDOWS || !port.isSupported) return ShellResult(ok = true, changed = false)
        val values = buildUninstallValues(registration)
            ?: return ShellResult(ok = false, error = "invalid uninstall registration values")
        val root = validateInstallRoot(registration.installRoot)
            ?: return ShellResult(ok = false, error = "install root is not a validated xMusic installation")
        val keyPath = UNINSTALL_KEY
        val snapshot = runCatching { port.registrySnapshot(keyPath) }
            .getOrElse { RegistrySnapshotResult.Error(it::class.simpleName ?: "registry lookup error") }
        if (snapshot is RegistrySnapshotResult.Error) {
            return ShellResult(ok = false, error = "cannot read uninstall registry key: ${snapshot.message}")
        }
        val before = snapshot as RegistrySnapshotResult.Ok
        if (before.exists) {
            val existingLocation = before.strings["InstallLocation"]
            val existingUninstall = before.strings["UninstallString"]
            val ownedBySameRoot = existingLocation != null && runCatching {
                val existing = safeAbsolutePath(existingLocation)
                existing != null && pathEquals(existing, root)
            }.getOrDefault(false)
            val legacyOwned = existingUninstall != null && isLegacyRmdirUninstallString(existingUninstall, root)
            if (!ownedBySameRoot && !legacyOwned) {
                return ShellResult(ok = false, error = "uninstall key belongs to another installation or is not owned")
            }
        }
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
            val restored = runCatching { port.restoreRegistryKey(keyPath, before) }.getOrDefault(false)
            return ShellResult(
                ok = false,
                error = if (restored) failed else "$failed (and registry rollback failed)",
            )
        }
        return ShellResult(ok = true, changed = true)
    }

    /** Removes xMusic's own HKCU uninstall key only after verifying it belongs to a marked installation. */
    fun unregisterUninstall(
        installRoot: String? = null,
        smoke: Boolean = false,
        os: DesktopOs = DesktopOs.current(),
        port: WindowsShellPort = DefaultWindowsShellPort,
    ): ShellResult {
        if (smoke || os != DesktopOs.WINDOWS || !port.isSupported) return ShellResult(ok = true, changed = false)
        val snapshot = runCatching { port.registrySnapshot(UNINSTALL_KEY) }
            .getOrElse { RegistrySnapshotResult.Error(it::class.simpleName ?: "registry lookup error") }
        if (snapshot is RegistrySnapshotResult.Error) {
            return ShellResult(ok = false, error = "cannot read uninstall registry key: ${snapshot.message}")
        }
        val current = snapshot as RegistrySnapshotResult.Ok
        if (!current.exists) return ShellResult(ok = true, changed = false)
        val locationText = current.strings["InstallLocation"]
            ?: return ShellResult(ok = false, error = "uninstall key has no InstallLocation")
        val recorded = validateInstallRoot(locationText)
            ?: return ShellResult(ok = false, error = "uninstall key does not reference a marked xMusic installation")
        if (installRoot != null) {
            val expected = validateInstallRoot(installRoot)
                ?: return ShellResult(ok = false, error = "install root is not a validated xMusic installation")
            if (!pathEquals(recorded, expected)) {
                return ShellResult(ok = false, error = "uninstall key belongs to another installation")
            }
        }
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
        val root = validateInstallRoot(installRootRaw)
            ?: return ShellResult(ok = false, error = "invalid or unmarked install root")
        val target = root.resolve("xMusic.exe")
        if (!safeText(target.toString(), MAX_VALUE_LENGTH)) {
            return ShellResult(ok = false, error = "invalid shortcut target")
        }
        val icon = root.resolve("xmusic.ico").takeIf { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) } ?: target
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
        if (locations.isEmpty()) {
            val repairedEmpty = runCatching { port.repairOwnedShortcuts(target, APP_USER_MODEL_ID) }.getOrDefault(false)
            if (!repairedEmpty) return ShellResult(ok = false, error = "cannot repair owned shortcuts")
            runCatching { port.notifyShellChanged() }
            return ShellResult(ok = true, changed = false)
        }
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
        val repaired = runCatching { port.repairOwnedShortcuts(target, APP_USER_MODEL_ID) }.getOrDefault(false)
        if (!repaired) return ShellResult(ok = false, changed = changed, error = "cannot repair owned shortcuts")
        val notified = runCatching { port.notifyShellChanged() }.getOrDefault(false)
        if (!notified) return ShellResult(ok = false, changed = changed, error = "cannot notify shell")
        return ShellResult(ok = true, changed = changed)
    }

    fun removeShortcuts(
        policy: ShortcutPolicy,
        installRoot: String? = null,
        smoke: Boolean = false,
        os: DesktopOs = DesktopOs.current(),
        port: WindowsShellPort = DefaultWindowsShellPort,
    ): ShellResult {
        if (smoke || os != DesktopOs.WINDOWS || !port.isSupported) return ShellResult(ok = true, changed = false)
        val root = installRoot?.let { validateInstallRoot(it) }
            ?: return ShellResult(ok = false, error = "validated install root required for safe shortcut removal")
        val expected = root.resolve("xMusic.exe")
        val paths = ArrayList<Pair<String, Path>>()
        if (policy.desktop) {
            val dir = runCatching { port.desktopDirectory() }.getOrNull()
                ?: return ShellResult(ok = false, error = "desktop directory unavailable")
            paths.add("desktop" to dir.resolve(SHORTCUT_FILE_NAME))
        }
        if (policy.startMenu) {
            val dir = runCatching { port.startMenuProgramsDirectory() }.getOrNull()
                ?: return ShellResult(ok = false, error = "start menu directory unavailable")
            paths.add("start menu" to dir.resolve(SHORTCUT_FILE_NAME))
        }
        var changed = false
        for ((label, path) in paths) {
            val exists = runCatching { port.shortcutExists(path) }.getOrDefault(false)
            if (!exists) continue
            val target = runCatching { port.shortcutTarget(path) }.getOrNull()
                ?: return ShellResult(ok = false, changed = changed, error = "cannot verify $label shortcut ownership")
            if (!pathEquals(target, expected)) {
                return ShellResult(ok = false, changed = changed, error = "$label shortcut belongs to another installation")
            }
            val removed = runCatching { port.deleteFileIfExists(path) }.getOrDefault(false)
            if (!removed) return ShellResult(ok = false, changed = changed, error = "cannot remove $label shortcut")
            changed = true
        }
        if (changed) runCatching { port.notifyShellChanged() }
        return ShellResult(ok = true, changed = changed)
    }
}
