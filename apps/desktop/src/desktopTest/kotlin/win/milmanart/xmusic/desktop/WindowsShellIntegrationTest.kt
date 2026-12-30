package win.milmanart.xmusic.desktop

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WindowsShellIntegrationTest {
    private data class ShortcutCall(
        val lnkPath: Path,
        val target: Path,
        val arguments: String,
        val workingDirectory: Path,
        val iconPath: Path?,
        val description: String,
        val appUserModelId: String?,
    )

    private class FakeShellPort(private val root: Path) : WindowsShellPort {
        override var isSupported: Boolean = true
        val aumidCalls = ArrayList<String>()
        val registryStrings = LinkedHashMap<String, LinkedHashMap<String, String>>()
        val registryDwords = LinkedHashMap<String, LinkedHashMap<String, Int>>()
        val events = ArrayList<String>()
        val shortcuts = LinkedHashMap<String, ShortcutCall>()
        val deletedFiles = ArrayList<Path>()
        var failStringName: String? = null
        var failShortcutIndex: Int? = null
        var createShortcutCalls = 0
        var throwOnWrite: Boolean = false

        override fun setAppUserModelId(appId: String): Boolean {
            events.add("aumid:$appId")
            if (throwOnWrite) throw IllegalStateException("injected")
            aumidCalls.add(appId)
            return true
        }

        override fun registryKeyExists(keyPath: String): Boolean =
            registryStrings.containsKey(keyPath) || registryDwords.containsKey(keyPath)

        override fun setRegistryString(keyPath: String, valueName: String, value: String): Boolean {
            events.add("regStr:$keyPath/$valueName")
            if (throwOnWrite) throw IllegalStateException("injected")
            if (valueName == failStringName) return false
            registryStrings.getOrPut(keyPath) { LinkedHashMap() }[valueName] = value
            return true
        }

        override fun setRegistryDword(keyPath: String, valueName: String, value: Int): Boolean {
            events.add("regDword:$keyPath/$valueName")
            if (throwOnWrite) throw IllegalStateException("injected")
            registryDwords.getOrPut(keyPath) { LinkedHashMap() }[valueName] = value
            return true
        }

        override fun deleteRegistryKeyIfExists(keyPath: String): Boolean {
            events.add("regDelete:$keyPath")
            registryStrings.remove(keyPath)
            registryDwords.remove(keyPath)
            return true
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
            events.add("shortcut:$lnkPath")
            if (throwOnWrite) throw IllegalStateException("injected")
            if (failShortcutIndex == createShortcutCalls) {
                createShortcutCalls++
                return false
            }
            createShortcutCalls++
            shortcuts[lnkPath.toString()] = ShortcutCall(
                lnkPath, target, arguments, workingDirectory, iconPath, description, appUserModelId,
            )
            return true
        }

        override fun deleteFileIfExists(path: Path): Boolean {
            events.add("delete:$path")
            deletedFiles.add(path)
            return true
        }

        override fun desktopDirectory(): Path = root.resolve("Desktop")

        override fun startMenuProgramsDirectory(): Path = root.resolve("Start Menu").resolve("Programs")
    }

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-shell-test-")

    private fun deleteTree(path: Path) {
        if (!Files.exists(path)) return
        if (!DesktopPathSafety.isLinkOrReparsePoint(path)) {
            val attrs = runCatching {
                Files.readAttributes(path, java.nio.file.attribute.BasicFileAttributes::class.java, java.nio.file.LinkOption.NOFOLLOW_LINKS)
            }.getOrNull()
            if (attrs?.isDirectory == true) {
                runCatching { Files.newDirectoryStream(path).use { it.toList() } }.getOrDefault(emptyList()).forEach { deleteTree(it) }
            }
        }
        runCatching { Files.deleteIfExists(path) }
    }

    @Test
    fun processIdentityIsStableAndSkippedInSmokeAndNonWindows() {
        val base = tempDir()
        try {
            val port = FakeShellPort(base)
            assertTrue(WindowsShellIntegration.applyProcessIdentity(smoke = false, os = DesktopOs.WINDOWS, port = port))
            assertEquals(listOf("xMusic.Player"), port.aumidCalls)
            assertEquals("xMusic.Player", WindowsShellIntegration.APP_USER_MODEL_ID)
            assertTrue(WindowsShellIntegration.applyProcessIdentity(smoke = false, os = DesktopOs.WINDOWS, port = port))
            assertEquals(listOf("xMusic.Player", "xMusic.Player"), port.aumidCalls)

            val noop = FakeShellPort(base)
            assertFalse(WindowsShellIntegration.applyProcessIdentity(smoke = true, os = DesktopOs.WINDOWS, port = noop))
            assertFalse(WindowsShellIntegration.applyProcessIdentity(smoke = false, os = DesktopOs.OTHER, port = noop))
            noop.isSupported = false
            assertFalse(WindowsShellIntegration.applyProcessIdentity(smoke = false, os = DesktopOs.WINDOWS, port = noop))
            assertTrue(noop.aumidCalls.isEmpty())
            assertTrue(noop.events.isEmpty())

            val throwing = FakeShellPort(base)
            throwing.throwOnWrite = true
            assertFalse(WindowsShellIntegration.applyProcessIdentity(smoke = false, os = DesktopOs.WINDOWS, port = throwing))
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun uninstallRegistrationWritesExactHkcuValues() {
        val base = tempDir()
        try {
            val port = FakeShellPort(base)
            val root = base.resolve("Program Files").resolve("xMusic")
            val registration = UninstallRegistration(
                installRoot = root.toString(),
                version = "0.5.0-unified",
                publisher = "Example Publisher",
            )
            val result = WindowsShellIntegration.registerUninstall(
                registration,
                smoke = false,
                os = DesktopOs.WINDOWS,
                port = port,
            )
            assertTrue(result.ok, result.error)
            assertTrue(result.changed)
            val key = WindowsShellIntegration.UNINSTALL_KEY
            assertEquals("Software\\Microsoft\\Windows\\CurrentVersion\\Uninstall\\xMusic", key)
            assertFalse(key.startsWith("HKLM", ignoreCase = true) || key.contains("HKLM"))
            val strings = assertNotNull(port.registryStrings[key])
            assertEquals("xMusic", strings["DisplayName"])
            assertEquals("0.5.0-unified", strings["DisplayVersion"])
            assertEquals("Example Publisher", strings["Publisher"])
            assertEquals(root.resolve("xMusic.exe").toString() + ",0", strings["DisplayIcon"])
            assertEquals(root.toString(), strings["InstallLocation"])
            assertEquals("\"" + root.resolve("Uninstall xMusic.exe") + "\"", strings["UninstallString"])
            assertEquals(
                "\"" + root.resolve("Uninstall xMusic.exe") + "\" --uninstall --quiet",
                strings["QuietUninstallString"],
            )
            assertEquals(1, port.registryDwords[key]?.get("NoModify"))
            assertEquals(1, port.registryDwords[key]?.get("NoRepair"))
            // Every registry mutation targets only the single HKCU uninstall key.
            for (event in port.events) {
                if (event.startsWith("regStr:") || event.startsWith("regDword:") || event.startsWith("regDelete:")) {
                    assertTrue(event.contains(key), "unexpected registry key in $event")
                }
            }
            // No shortcut or filesystem side effects happen during registry registration.
            assertTrue(port.shortcuts.isEmpty())
            assertTrue(port.deletedFiles.isEmpty())
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun invalidRegistrationAndFailuresLeaveNoPartialNewKey() {
        val base = tempDir()
        try {
            val port = FakeShellPort(base)
            val root = base.resolve("xMusic")
            val badCases = listOf(
                UninstallRegistration(installRoot = "relative/root", version = "1.0.0"),
                UninstallRegistration(installRoot = root.toString(), version = "../evil"),
                UninstallRegistration(installRoot = root.toString(), version = "1.0.0.tmp"),
                UninstallRegistration(installRoot = root.toString(), version = "1.0.0", publisher = ""),
                UninstallRegistration(installRoot = root.toString(), version = "1.0.0", publisher = "line\nbreak"),
                UninstallRegistration(installRoot = root.toString(), version = "1.0.0", displayName = ""),
                UninstallRegistration(
                    installRoot = root.toString(),
                    version = "1.0.0",
                    uninstallerPath = base.resolve("elsewhere").resolve("Uninstall.exe").toString(),
                ),
                UninstallRegistration(
                    installRoot = root.toString(),
                    version = "1.0.0",
                    iconPath = base.resolve("elsewhere").resolve("x.ico").toString(),
                ),
            )
            for (bad in badCases) {
                val result = WindowsShellIntegration.registerUninstall(bad, os = DesktopOs.WINDOWS, port = port)
                assertFalse(result.ok, "expected rejection for $bad")
            }
            assertTrue(port.events.isEmpty(), "validation failures must not touch the registry")

            // Write failure on a fresh key deletes the partial key.
            port.failStringName = "DisplayVersion"
            val failed = WindowsShellIntegration.registerUninstall(
                UninstallRegistration(root.toString(), "1.0.0"),
                os = DesktopOs.WINDOWS,
                port = port,
            )
            assertFalse(failed.ok)
            assertNotNull(failed.error)
            assertFalse(port.registryKeyExists(WindowsShellIntegration.UNINSTALL_KEY))
            assertTrue(port.events.any { it.startsWith("regDelete:") })

            // Exceptions from the port are contained and reported.
            port.failStringName = null
            port.throwOnWrite = true
            val thrown = WindowsShellIntegration.registerUninstall(
                UninstallRegistration(root.toString(), "1.0.0"),
                os = DesktopOs.WINDOWS,
                port = port,
            )
            assertFalse(thrown.ok)

            // Smoke/non-Windows/unsupported ports are complete no-ops.
            val noop = FakeShellPort(base)
            assertTrue(WindowsShellIntegration.registerUninstall(UninstallRegistration(root.toString(), "1.0.0"), smoke = true, os = DesktopOs.WINDOWS, port = noop).ok)
            assertTrue(WindowsShellIntegration.registerUninstall(UninstallRegistration(root.toString(), "1.0.0"), os = DesktopOs.OTHER, port = noop).ok)
            noop.isSupported = false
            assertTrue(WindowsShellIntegration.registerUninstall(UninstallRegistration(root.toString(), "1.0.0"), os = DesktopOs.WINDOWS, port = noop).ok)
            assertTrue(noop.events.isEmpty())
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun unregisterRemovesOnlyOwnKey() {
        val base = tempDir()
        try {
            val port = FakeShellPort(base)
            val key = WindowsShellIntegration.UNINSTALL_KEY
            port.registryStrings[key] = linkedMapOf("DisplayName" to "xMusic")
            port.registryStrings["Software\\Other\\Keep"] = linkedMapOf("x" to "1")
            val removed = WindowsShellIntegration.unregisterUninstall(os = DesktopOs.WINDOWS, port = port)
            assertTrue(removed.ok)
            assertTrue(removed.changed)
            assertFalse(port.registryKeyExists(key))
            assertTrue(port.registryKeyExists("Software\\Other\\Keep"))
            val again = WindowsShellIntegration.unregisterUninstall(os = DesktopOs.WINDOWS, port = port)
            assertTrue(again.ok)
            assertFalse(again.changed)
            val noop = FakeShellPort(base)
            assertTrue(WindowsShellIntegration.unregisterUninstall(smoke = true, os = DesktopOs.WINDOWS, port = noop).ok)
            assertTrue(noop.events.isEmpty())
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun shortcutsFollowOptionalPolicyAndAreSafelyRemoved() {
        val base = tempDir()
        try {
            val port = FakeShellPort(base)
            val root = base.resolve("xMusic")
            Files.createDirectories(root)
            Files.writeString(root.resolve("xMusic.exe"), "MZ", Charsets.UTF_8)

            val result = WindowsShellIntegration.createShortcuts(
                root.toString(),
                ShortcutPolicy(desktop = true, startMenu = true),
                os = DesktopOs.WINDOWS,
                port = port,
            )
            assertTrue(result.ok, result.error)
            assertEquals(2, port.shortcuts.size)
            val desktop = assertNotNull(port.shortcuts[base.resolve("Desktop").resolve("xMusic.lnk").toString()])
            assertEquals(root.resolve("xMusic.exe"), desktop.target)
            assertEquals(root, desktop.workingDirectory)
            assertEquals("xMusic.Player", desktop.appUserModelId)
            assertEquals("xMusic", desktop.description)

            // Default policy: no desktop shortcut, Start Menu only.
            val otherPort = FakeShellPort(base)
            val defaultPolicy = WindowsShellIntegration.createShortcuts(
                root.toString(),
                ShortcutPolicy(),
                os = DesktopOs.WINDOWS,
                port = otherPort,
            )
            assertTrue(defaultPolicy.ok)
            assertEquals(1, otherPort.shortcuts.size)
            assertNotNull(otherPort.shortcuts[base.resolve("Start Menu").resolve("Programs").resolve("xMusic.lnk").toString()])

            // No shortcuts requested -> no port calls.
            val emptyPort = FakeShellPort(base)
            val none = WindowsShellIntegration.createShortcuts(root.toString(), ShortcutPolicy(desktop = false, startMenu = false), os = DesktopOs.WINDOWS, port = emptyPort)
            assertTrue(none.ok)
            assertFalse(none.changed)
            assertTrue(emptyPort.shortcuts.isEmpty())

            // Failure creating the second shortcut reports partial change without throwing.
            val failing = FakeShellPort(base)
            failing.failShortcutIndex = 1
            val partial = WindowsShellIntegration.createShortcuts(root.toString(), ShortcutPolicy(desktop = true, startMenu = true), os = DesktopOs.WINDOWS, port = failing)
            assertFalse(partial.ok)
            assertTrue(partial.changed)

            // Invalid install root rejected before any port call.
            val invalid = FakeShellPort(base)
            assertFalse(WindowsShellIntegration.createShortcuts("relative", ShortcutPolicy(desktop = true), os = DesktopOs.WINDOWS, port = invalid).ok)
            assertTrue(invalid.events.isEmpty())

            // Removal touches only the policy's shortcut files.
            val removePort = FakeShellPort(base)
            val removed = WindowsShellIntegration.removeShortcuts(ShortcutPolicy(desktop = true, startMenu = true), os = DesktopOs.WINDOWS, port = removePort)
            assertTrue(removed.ok)
            assertEquals(2, removePort.deletedFiles.size)
            assertTrue(removePort.deletedFiles.all { it.fileName.toString() == "xMusic.lnk" })

            // Smoke/non-Windows no-ops.
            val noop = FakeShellPort(base)
            assertTrue(WindowsShellIntegration.createShortcuts(root.toString(), ShortcutPolicy(desktop = true), smoke = true, os = DesktopOs.WINDOWS, port = noop).ok)
            assertTrue(WindowsShellIntegration.createShortcuts(root.toString(), ShortcutPolicy(desktop = true), os = DesktopOs.OTHER, port = noop).ok)
            assertTrue(WindowsShellIntegration.removeShortcuts(ShortcutPolicy(desktop = true), os = DesktopOs.OTHER, port = noop).ok)
            assertTrue(noop.events.isEmpty())
        } finally {
            deleteTree(base)
        }
    }
}
