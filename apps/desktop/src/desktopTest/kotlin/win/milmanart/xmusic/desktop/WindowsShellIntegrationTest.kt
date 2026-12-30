package win.milmanart.xmusic.desktop

import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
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
        val repairedShortcuts = ArrayList<Pair<Path, String>>()
        var failStringName: String? = null
        var failShortcutIndex: Int? = null
        var createShortcutCalls = 0
        var throwOnWrite: Boolean = false
        var registryLookupError: String? = null
        var failRepair = false
        var failNotify = false
        var notifyCount = 0

        override fun setAppUserModelId(appId: String): Boolean {
            events.add("aumid:$appId")
            if (throwOnWrite) throw IllegalStateException("injected")
            aumidCalls.add(appId)
            return true
        }

        override fun registrySnapshot(keyPath: String): RegistrySnapshotResult {
            events.add("regSnapshot:$keyPath")
            if (throwOnWrite) throw IllegalStateException("injected")
            registryLookupError?.let { return RegistrySnapshotResult.Error(it) }
            val strings = registryStrings[keyPath]
            val dwords = registryDwords[keyPath]
            if (strings == null && dwords == null) {
                return RegistrySnapshotResult.Ok(exists = false)
            }
            return RegistrySnapshotResult.Ok(
                exists = true,
                strings = strings?.toMap() ?: emptyMap(),
                dwords = dwords?.toMap() ?: emptyMap(),
            )
        }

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

        override fun restoreRegistryKey(keyPath: String, snapshot: RegistrySnapshotResult.Ok): Boolean {
            events.add("regRestore:$keyPath")
            registryStrings.remove(keyPath)
            registryDwords.remove(keyPath)
            if (!snapshot.exists) return true
            if (snapshot.strings.isNotEmpty()) registryStrings[keyPath] = LinkedHashMap(snapshot.strings)
            if (snapshot.dwords.isNotEmpty()) registryDwords[keyPath] = LinkedHashMap(snapshot.dwords)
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
            if (appUserModelId.isNullOrEmpty()) return false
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

        override fun shortcutExists(lnkPath: Path): Boolean = shortcuts.containsKey(lnkPath.toString())

        override fun shortcutTarget(lnkPath: Path): Path? = shortcuts[lnkPath.toString()]?.target

        override fun repairOwnedShortcuts(target: Path, appUserModelId: String): Boolean {
            events.add("repair:$appUserModelId")
            if (failRepair) return false
            for ((key, call) in shortcuts.toList()) {
                if (call.target.toAbsolutePath().normalize() == target.toAbsolutePath().normalize()) {
                    shortcuts[key] = call.copy(appUserModelId = appUserModelId)
                    repairedShortcuts.add(call.lnkPath to appUserModelId)
                }
            }
            return true
        }

        override fun notifyShellChanged(): Boolean {
            if (failNotify) return false
            notifyCount++
            events.add("notifyShell")
            return true
        }

        override fun deleteFileIfExists(path: Path): Boolean {
            events.add("delete:$path")
            deletedFiles.add(path)
            shortcuts.remove(path.toString())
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

    private fun makeInstallRoot(base: Path, name: String = "xMusic"): Path {
        val root = base.resolve(name)
        Files.createDirectories(root)
        Files.writeString(root.resolve("xMusic.exe"), "MZ", Charsets.UTF_8)
        Files.writeString(root.resolve(WindowsShellIntegration.INSTALL_MARKER_NAME), WindowsShellIntegration.INSTALL_MARKER_CONTENT, Charsets.UTF_8)
        return root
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
    fun uninstallRegistrationWritesExactHkcuValuesTransactionally() {
        val base = tempDir()
        try {
            val port = FakeShellPort(base)
            val root = makeInstallRoot(base, "Program Files/xMusic")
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

            // Existing key value is overwritten by same-root upgrade.
            port.setRegistryString(key, "DisplayVersion", "0.4.0")
            assertTrue(WindowsShellIntegration.registerUninstall(registration, os = DesktopOs.WINDOWS, port = port).ok)
            assertEquals("0.5.0-unified", port.registryStrings[key]?.get("DisplayVersion"))

            // Another installation's key is not overwritten.
            val other = makeInstallRoot(base, "other/xMusic")
            port.setRegistryString(key, "InstallLocation", other.toString())
            val refused = WindowsShellIntegration.registerUninstall(registration, os = DesktopOs.WINDOWS, port = port)
            assertFalse(refused.ok)
            assertEquals(other.toString(), port.registryStrings[key]?.get("InstallLocation"))
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun invalidRegistrationAndFailuresRestoreSnapshotsAndLookupErrorsFailClosed() {
        val base = tempDir()
        try {
            val port = FakeShellPort(base)
            val root = makeInstallRoot(base)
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

            // Write failure on a fresh key removes the partial key.
            port.failStringName = "DisplayVersion"
            val failed = WindowsShellIntegration.registerUninstall(
                UninstallRegistration(root.toString(), "1.0.0"),
                os = DesktopOs.WINDOWS,
                port = port,
            )
            assertFalse(failed.ok)
            assertNotNull(failed.error)
            assertFalse(port.registryKeyExists(WindowsShellIntegration.UNINSTALL_KEY))
            assertTrue(port.events.any { it.startsWith("regRestore:") })

            // Write failure on an existing key restores all prior values exactly (no partial overwrite).
            port.failStringName = null
            val key = WindowsShellIntegration.UNINSTALL_KEY
            port.registryStrings[key] = linkedMapOf("DisplayName" to "Old", "InstallLocation" to root.toString())
            port.registryDwords[key] = linkedMapOf("NoModify" to 1, "OldDword" to 7)
            port.events.clear()
            port.failStringName = "Publisher"
            val restoreFailed = WindowsShellIntegration.registerUninstall(
                UninstallRegistration(root.toString(), "2.0.0", publisher = "New"),
                os = DesktopOs.WINDOWS,
                port = port,
            )
            assertFalse(restoreFailed.ok)
            val restoredStrings = assertNotNull(port.registryStrings[key])
            assertEquals(mapOf("DisplayName" to "Old", "InstallLocation" to root.toString()), restoredStrings.toMap())
            val restoredDwords = assertNotNull(port.registryDwords[key])
            assertEquals(mapOf("NoModify" to 1, "OldDword" to 7), restoredDwords.toMap())

            // Lookup error is distinguished from missing key and aborts before any writes.
            port.failStringName = null
            port.registryLookupError = "access denied"
            port.events.clear()
            val lookupFail = WindowsShellIntegration.registerUninstall(
                UninstallRegistration(root.toString(), "1.0.0"),
                os = DesktopOs.WINDOWS,
                port = port,
            )
            assertFalse(lookupFail.ok)
            assertTrue(lookupFail.error.orEmpty().contains("access denied"))
            assertTrue(port.events.none { it.startsWith("regStr:") || it.startsWith("regDword:") })
            port.registryLookupError = null

            // Exceptions from the port are contained and reported.
            port.throwOnWrite = true
            val thrown = WindowsShellIntegration.registerUninstall(
                UninstallRegistration(root.toString(), "1.0.0"),
                os = DesktopOs.WINDOWS,
                port = port,
            )
            assertFalse(thrown.ok)
            port.throwOnWrite = false

            // Unmarked install root is refused before touching registry.
            val unmarked = base.resolve("unmarked")
            Files.createDirectories(unmarked)
            port.events.clear()
            assertFalse(
                WindowsShellIntegration.registerUninstall(
                    UninstallRegistration(unmarked.toString(), "1.0.0"),
                    os = DesktopOs.WINDOWS,
                    port = port,
                ).ok,
            )
            assertTrue(port.events.isEmpty())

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
    fun legacyRmdirUninstallStringsAreRecognizedForMigration() {
        val base = tempDir()
        try {
            val root = makeInstallRoot(base)
            val canonical = root.toAbsolutePath().normalize()
            assertTrue(WindowsShellIntegration.isLegacyRmdirUninstallString("cmd /c rmdir /s /q \"$canonical\"", canonical))
            assertTrue(WindowsShellIntegration.isLegacyRmdirUninstallString("cmd.exe /C RMDIR /S /Q \"$canonical\"", canonical))
            assertTrue(WindowsShellIntegration.isLegacyRmdirUninstallString("rmdir /s /q \"$canonical\"", canonical))
            assertFalse(WindowsShellIntegration.isLegacyRmdirUninstallString("cmd /c rmdir /s /q \"${base.resolve("other")}\"", canonical))
            assertFalse(WindowsShellIntegration.isLegacyRmdirUninstallString("rmdir /q", canonical))
            assertFalse(WindowsShellIntegration.isLegacyRmdirUninstallString("\"$canonical\\Uninstall xMusic.exe\" --uninstall --quiet", canonical))

            // Registering over a legacy rmdir-owned key is allowed (migration to the shipped uninstaller).
            val port = FakeShellPort(base)
            val key = WindowsShellIntegration.UNINSTALL_KEY
            port.registryStrings[key] = linkedMapOf(
                "DisplayName" to "xMusic",
                "InstallLocation" to canonical.toString(),
                "UninstallString" to "cmd /c rmdir /s /q \"$canonical\"",
            )
            val migrated = WindowsShellIntegration.registerUninstall(
                UninstallRegistration(canonical.toString(), "1.0.0"),
                os = DesktopOs.WINDOWS,
                port = port,
            )
            assertTrue(migrated.ok, migrated.error)
            assertEquals("\"" + canonical.resolve("Uninstall xMusic.exe") + "\"", port.registryStrings[key]?.get("UninstallString"))
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun unregisterVerifiesOwnershipAndRemovesOnlyOwnKey() {
        val base = tempDir()
        try {
            val port = FakeShellPort(base)
            val root = makeInstallRoot(base)
            val key = WindowsShellIntegration.UNINSTALL_KEY
            port.registryStrings[key] = linkedMapOf(
                "DisplayName" to "xMusic",
                "InstallLocation" to root.toString(),
            )
            port.registryStrings["Software\\Other\\Keep"] = linkedMapOf("x" to "1")

            // Mismatched expected root refuses without deleting.
            val other = makeInstallRoot(base, "other/xMusic")
            val mismatch = WindowsShellIntegration.unregisterUninstall(installRoot = other.toString(), os = DesktopOs.WINDOWS, port = port)
            assertFalse(mismatch.ok)
            assertTrue(port.registryKeyExists(key))

            val removed = WindowsShellIntegration.unregisterUninstall(installRoot = root.toString(), os = DesktopOs.WINDOWS, port = port)
            assertTrue(removed.ok)
            assertTrue(removed.changed)
            assertFalse(port.registryKeyExists(key))
            assertTrue(port.registryKeyExists("Software\\Other\\Keep"))
            val again = WindowsShellIntegration.unregisterUninstall(installRoot = root.toString(), os = DesktopOs.WINDOWS, port = port)
            assertTrue(again.ok)
            assertFalse(again.changed)

            // Key pointing at unmarked directory refuses removal.
            val unmarked = base.resolve("unmarked")
            Files.createDirectories(unmarked)
            port.registryStrings[key] = linkedMapOf("InstallLocation" to unmarked.toString())
            assertFalse(WindowsShellIntegration.unregisterUninstall(os = DesktopOs.WINDOWS, port = port).ok)
            assertTrue(port.registryKeyExists(key))
            port.deleteRegistryKeyIfExists(key)

            // Lookup error fails closed.
            port.registryLookupError = "denied"
            val lookup = WindowsShellIntegration.unregisterUninstall(installRoot = root.toString(), os = DesktopOs.WINDOWS, port = port)
            assertFalse(lookup.ok)
            port.registryLookupError = null

            val noop = FakeShellPort(base)
            assertTrue(WindowsShellIntegration.unregisterUninstall(installRoot = root.toString(), smoke = true, os = DesktopOs.WINDOWS, port = noop).ok)
            assertTrue(noop.events.isEmpty())
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun shortcutsSetAumidRepairPinnedAndVerifyOwnershipBeforeRemoval() {
        val base = tempDir()
        try {
            val port = FakeShellPort(base)
            val root = makeInstallRoot(base)
            val result = WindowsShellIntegration.createShortcuts(
                root.toString(),
                ShortcutPolicy(desktop = true, startMenu = true),
                os = DesktopOs.WINDOWS,
                port = port,
            )
            assertTrue(result.ok, result.error)
            assertEquals(2, port.shortcuts.size)
            val desktopPath = base.resolve("Desktop").resolve("xMusic.lnk")
            val desktop = assertNotNull(port.shortcuts[desktopPath.toString()])
            assertEquals(root.resolve("xMusic.exe"), desktop.target)
            assertEquals(root, desktop.workingDirectory)
            assertEquals("xMusic.Player", desktop.appUserModelId)
            assertEquals("xMusic", desktop.description)
            assertEquals(2, port.repairedShortcuts.size)
            assertTrue(port.repairedShortcuts.all { it.second == "xMusic.Player" })
            assertTrue(port.notifyCount >= 1)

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

            // Failure creating the second shortcut reports partial change without throwing.
            val failing = FakeShellPort(base)
            failing.failShortcutIndex = 1
            val partial = WindowsShellIntegration.createShortcuts(root.toString(), ShortcutPolicy(desktop = true, startMenu = true), os = DesktopOs.WINDOWS, port = failing)
            assertFalse(partial.ok)
            assertTrue(partial.changed)
            // Repair/notify failures are reported.
            val repairFail = FakeShellPort(base)
            repairFail.failRepair = true
            assertFalse(WindowsShellIntegration.createShortcuts(root.toString(), ShortcutPolicy(desktop = true), os = DesktopOs.WINDOWS, port = repairFail).ok)
            val notifyFail = FakeShellPort(base)
            notifyFail.failNotify = true
            assertFalse(WindowsShellIntegration.createShortcuts(root.toString(), ShortcutPolicy(desktop = true), os = DesktopOs.WINDOWS, port = notifyFail).ok)

            // Invalid/unmarked root rejected before any port call.
            val invalid = FakeShellPort(base)
            assertFalse(WindowsShellIntegration.createShortcuts("relative", ShortcutPolicy(desktop = true), os = DesktopOs.WINDOWS, port = invalid).ok)
            val unmarked = base.resolve("unmarked")
            Files.createDirectories(unmarked)
            assertFalse(WindowsShellIntegration.createShortcuts(unmarked.toString(), ShortcutPolicy(desktop = true), os = DesktopOs.WINDOWS, port = invalid).ok)
            assertTrue(invalid.events.isEmpty())

            // Removal verifies target ownership before deleting; mismatched shortcut is refused.
            val removePort = FakeShellPort(base)
            assertTrue(WindowsShellIntegration.createShortcuts(root.toString(), ShortcutPolicy(desktop = true, startMenu = true), os = DesktopOs.WINDOWS, port = removePort).ok)
            val otherRoot = makeInstallRoot(base, "other/xMusic")
            val startMenuLnk = base.resolve("Start Menu").resolve("Programs").resolve("xMusic.lnk")
            removePort.shortcuts[startMenuLnk.toString()] = removePort.shortcuts[startMenuLnk.toString()]!!.copy(target = otherRoot.resolve("xMusic.exe"))
            val refusedRemove = WindowsShellIntegration.removeShortcuts(ShortcutPolicy(desktop = true, startMenu = true), installRoot = root.toString(), os = DesktopOs.WINDOWS, port = removePort)
            assertFalse(refusedRemove.ok)
            assertTrue(removePort.shortcutExists(startMenuLnk))
            // Remove the owned desktop shortcut only when targeting just desktop policy.
            val desktopOnly = WindowsShellIntegration.removeShortcuts(ShortcutPolicy(desktop = true, startMenu = false), installRoot = root.toString(), os = DesktopOs.WINDOWS, port = removePort)
            assertTrue(desktopOnly.ok, "desktop-only removal failed: ${desktopOnly.error}")
            assertFalse(removePort.shortcutExists(desktopPath))
            assertFalse(WindowsShellIntegration.removeShortcuts(ShortcutPolicy(desktop = true), installRoot = null, os = DesktopOs.WINDOWS, port = removePort).ok)

            // Smoke/non-Windows no-ops.
            val noop = FakeShellPort(base)
            assertTrue(WindowsShellIntegration.createShortcuts(root.toString(), ShortcutPolicy(desktop = true), smoke = true, os = DesktopOs.WINDOWS, port = noop).ok)
            assertTrue(WindowsShellIntegration.createShortcuts(root.toString(), ShortcutPolicy(desktop = true), os = DesktopOs.OTHER, port = noop).ok)
            assertTrue(WindowsShellIntegration.removeShortcuts(ShortcutPolicy(desktop = true), installRoot = root.toString(), os = DesktopOs.OTHER, port = noop).ok)
            assertTrue(noop.events.isEmpty())
        } finally {
            deleteTree(base)
        }
    }
}
