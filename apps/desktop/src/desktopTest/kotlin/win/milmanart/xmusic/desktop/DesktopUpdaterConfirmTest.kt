package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.desktop.update.UpdateActivator
import win.milmanart.xmusic.desktop.update.UpdateFailureException
import win.milmanart.xmusic.desktop.update.UpdateFailureKind
import win.milmanart.xmusic.desktop.update.UpdateInstalledTarget
import win.milmanart.xmusic.desktop.update.UpdateManifest
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DesktopUpdaterConfirmTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-updater-confirm-test-")

    private fun deleteTree(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (Files.isSymbolicLink(path) || Files.isRegularFile(path)) {
            runCatching { Files.deleteIfExists(path) }
            return
        }
        runCatching {
            Files.newDirectoryStream(path).use { it.toList() }
        }.getOrDefault(emptyList()).forEach { deleteTree(it) }
        runCatching { Files.deleteIfExists(path) }
    }

    private fun archive(dir: Path, entries: List<TestZipEntry>, version: String = "9.9.9"): Pair<Path, UpdateManifest> {
        val zip = TestZips.build(entries)
        val manifest = TestZips.manifestFor(version, zip)
        val path = dir.resolve(manifest.file)
        Files.write(path, zip)
        return path to manifest
    }

    private fun completeOldVersion(root: Path, version: String) {
        val app = root.resolve("versions").resolve(version).resolve("app")
        Files.createDirectories(app.resolve("lib"))
        Files.writeString(app.resolve("jvmArgs.txt"), "-cp\nlib/app.jar\nMainKt\n", Charsets.UTF_8)
        Files.writeString(app.resolve("lib").resolve("app.jar"), "old", Charsets.UTF_8)
    }

    @Test
    fun activationPreservesRolledBackFromWritesPendingAndConfirmPrunesOldVersions() {
        val dir = tempDir()
        try {
            val version = "0.5.0-unified"
            val root = TestZips.createInstalledRoot(
                dir,
                version = version,
                previous = "0.4.0",
                pending = false,
                tries = 0,
                startedAt = 555L,
                rolledBackFrom = "0.4.0",
            )
            completeOldVersion(root, "0.4.0")
            completeOldVersion(root, "0.1.0")
            // Stale staging left by an interrupted older update must be cleaned before extraction.
            val staleStage = root.resolve("versions").resolve(".9.9.9.tmp")
            Files.createDirectories(staleStage.resolve("app"))
            Files.writeString(staleStage.resolve("app").resolve("old.txt"), "stale", Charsets.UTF_8)
            Files.writeString(root.resolve("unrelated.txt"), "keep", Charsets.UTF_8)

            val (zipPath, manifest) = archive(dir, TestZips.validUpdateEntries("9.9.9"))
            val backupRoot = dir.resolve("backups")
            val activator = UpdateActivator(backupRoot)
            val handle = activator.activate(
                UpdateInstalledTarget(root, version),
                manifest,
                zipPath,
                backupRoot,
            )
            assertEquals("9.9.9", handle.version)
            assertEquals(version, handle.previous)
            assertEquals(listOf("xMusic.exe", "xmusic.ico", "Uninstall xMusic.exe"), handle.promotedRootFiles)
            assertFalse(Files.exists(staleStage, LinkOption.NOFOLLOW_LINKS), "stale staging must be cleaned")
            assertTrue(Files.isDirectory(root.resolve("versions").resolve("9.9.9").resolve("app")))
            assertTrue(Files.isRegularFile(root.resolve("versions").resolve("9.9.9").resolve("app").resolve("jvmArgs.txt")))
            assertContentEquals("new-launcher-9.9.9".toByteArray(), Files.readAllBytes(root.resolve("xMusic.exe")))
            assertContentEquals("new-icon-9.9.9".toByteArray(), Files.readAllBytes(root.resolve("xmusic.ico")))
            assertContentEquals(
                "new-uninstaller-9.9.9".toByteArray(),
                Files.readAllBytes(root.resolve("Uninstall xMusic.exe")),
            )

            val current = TestZips.readCurrent(root)
            assertEquals("9.9.9", current.version)
            assertEquals(version, current.previous, "previous must be the old non-pending current version")
            assertTrue(current.pending)
            assertEquals(0, current.tries)
            assertEquals(0L, current.startedAt)
            assertEquals("0.4.0", current.rolledBackFrom, "rolledBackFrom semantics preserved")

            // Backup of replaced root files exists until commit.
            val backupDir = Files.list(backupRoot).use { it.toList() }.single()
            assertTrue(Files.isRegularFile(backupDir.resolve("xMusic.exe")))
            assertContentEquals("old-launcher".toByteArray(), Files.readAllBytes(backupDir.resolve("xMusic.exe")))
            handle.commit()
            assertFalse(Files.exists(backupDir, LinkOption.NOFOLLOW_LINKS))
            assertFalse(handle.rollback(), "rollback after commit must be refused")

            // Stale staging created after commit is pruned by confirmStarted as well.
            val laterStage = root.resolve("versions").resolve(".1.2.3.tmp")
            Files.createDirectories(laterStage)
            val installed = InstalledLaunch(root, "9.9.9", root.resolve("current.json"), current, null)
            val confirm = DesktopLauncherProtocol.confirmStarted(installed)
            assertTrue(confirm.ok, confirm.error)
            assertTrue(confirm.stateChanged)
            assertEquals(setOf("9.9.9", version), confirm.keptVersions.toSet())
            assertTrue(confirm.removedVersions.contains("0.1.0"))
            assertTrue(confirm.removedVersions.contains("0.4.0"))
            assertFalse(Files.exists(root.resolve("versions").resolve("0.1.0"), LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(root.resolve("versions").resolve("0.4.0"), LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(laterStage, LinkOption.NOFOLLOW_LINKS))
            assertTrue(Files.exists(root.resolve("versions").resolve("9.9.9")))
            assertTrue(Files.exists(root.resolve("versions").resolve(version)))
            assertTrue(Files.isRegularFile(root.resolve("unrelated.txt")), "unrelated root files preserved")
            val confirmed = TestZips.readCurrent(root)
            assertFalse(confirmed.pending)
            assertEquals(0, confirmed.tries)
            assertEquals(version, confirmed.previous)
            assertEquals("0.4.0", confirmed.rolledBackFrom)
            assertEquals(current, confirmed.copy(pending = true))
            val second = DesktopLauncherProtocol.confirmStarted(installed)
            assertTrue(second.ok)
            assertFalse(second.stateChanged, "confirmation must be idempotent")
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun activationRollbackRestoresPreviousCurrentAndPromotedRootFiles() {
        val dir = tempDir()
        try {
            val version = "0.5.0-unified"
            val root = TestZips.createInstalledRoot(dir, version = version, rolledBackFrom = "0.4.0")
            val oldCurrent = Files.readAllBytes(root.resolve("current.json"))
            val oldLauncher = Files.readAllBytes(root.resolve("xMusic.exe"))
            val oldIcon = Files.readAllBytes(root.resolve("xmusic.ico"))
            val oldUninstaller = Files.readAllBytes(root.resolve("Uninstall xMusic.exe"))
            val (zipPath, manifest) = archive(dir, TestZips.validUpdateEntries("9.9.9"))
            val backupRoot = dir.resolve("backups")
            val activator = UpdateActivator(backupRoot)
            val handle = activator.activate(UpdateInstalledTarget(root, version), manifest, zipPath, backupRoot)
            assertEquals("9.9.9", TestZips.readCurrent(root).version)
            assertTrue(handle.rollback())
            assertContentEquals(oldCurrent, Files.readAllBytes(root.resolve("current.json")), "old current.json restored")
            assertContentEquals(oldLauncher, Files.readAllBytes(root.resolve("xMusic.exe")))
            assertContentEquals(oldIcon, Files.readAllBytes(root.resolve("xmusic.ico")))
            assertContentEquals(oldUninstaller, Files.readAllBytes(root.resolve("Uninstall xMusic.exe")))
            assertFalse(Files.exists(root.resolve("versions").resolve("9.9.9"), LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(root.resolve("versions").resolve(".9.9.9.tmp"), LinkOption.NOFOLLOW_LINKS))
            useBackupEntries(backupRoot) { children -> assertTrue(children.isEmpty(), "rollback cleans backups") }
            assertTrue(handle.rollback(), "rollback is idempotent")
        } finally {
            deleteTree(dir)
        }
    }

    private fun useBackupEntries(backupRoot: Path, check: (List<Path>) -> Unit) {
        val children = if (Files.isDirectory(backupRoot)) {
            Files.list(backupRoot).use { it.toList() }
        } else {
            emptyList()
        }
        check(children)
    }

    @Test
    fun promotionFailureRollsBackEarlierPromotionsAndLeavesCurrentUntouched() {
        val dir = tempDir()
        try {
            val version = "0.5.0-unified"
            val root = TestZips.createInstalledRoot(dir, version = version)
            val oldCurrent = Files.readAllBytes(root.resolve("current.json"))
            val oldLauncher = Files.readAllBytes(root.resolve("xMusic.exe"))
            val oldIcon = Files.readAllBytes(root.resolve("xmusic.ico"))
            // Make the third optional root target invalid (directory instead of plain file).
            Files.delete(root.resolve("Uninstall xMusic.exe"))
            Files.createDirectory(root.resolve("Uninstall xMusic.exe"))
            val (zipPath, manifest) = archive(dir, TestZips.validUpdateEntries("9.9.9"))
            val backupRoot = dir.resolve("backups")
            val activator = UpdateActivator(backupRoot)
            assertEquals(
                UpdateFailureKind.INSTALL_FAILED,
                assertFailsWith<UpdateFailureException> {
                    activator.activate(UpdateInstalledTarget(root, version), manifest, zipPath, backupRoot)
                }.kind,
            )
            assertContentEquals(oldCurrent, Files.readAllBytes(root.resolve("current.json")))
            assertContentEquals(oldLauncher, Files.readAllBytes(root.resolve("xMusic.exe")))
            assertContentEquals(oldIcon, Files.readAllBytes(root.resolve("xmusic.ico")))
            assertTrue(Files.isDirectory(root.resolve("Uninstall xMusic.exe")))
            assertFalse(Files.exists(root.resolve("versions").resolve("9.9.9"), LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(root.resolve("versions").resolve(".9.9.9.tmp"), LinkOption.NOFOLLOW_LINKS))
            useBackupEntries(backupRoot) { assertTrue(it.isEmpty()) }
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun currentJsonWriteFailureRollsBackPromotionsAndLeavesPreviousCurrentIntact() {
        val dir = tempDir()
        try {
            val version = "0.5.0-unified"
            val root = TestZips.createInstalledRoot(dir, version = version)
            val oldCurrent = Files.readAllBytes(root.resolve("current.json"))
            val oldLauncher = Files.readAllBytes(root.resolve("xMusic.exe"))
            val oldIcon = Files.readAllBytes(root.resolve("xmusic.ico"))
            // Force the atomic current.json temp path to be unusable (a directory, not a plain regular file).
            Files.createDirectory(root.resolve("current.json.tmp"))
            val (zipPath, manifest) = archive(dir, TestZips.validUpdateEntries("9.9.9"))
            val backupRoot = dir.resolve("backups")
            val activator = UpdateActivator(backupRoot)
            assertEquals(
                UpdateFailureKind.INSTALL_FAILED,
                assertFailsWith<UpdateFailureException> {
                    activator.activate(UpdateInstalledTarget(root, version), manifest, zipPath, backupRoot)
                }.kind,
            )
            assertContentEquals(oldCurrent, Files.readAllBytes(root.resolve("current.json")))
            assertContentEquals(oldLauncher, Files.readAllBytes(root.resolve("xMusic.exe")))
            assertContentEquals(oldIcon, Files.readAllBytes(root.resolve("xmusic.ico")))
            assertFalse(Files.exists(root.resolve("versions").resolve("9.9.9"), LinkOption.NOFOLLOW_LINKS))
            assertTrue(Files.isDirectory(root.resolve("current.json.tmp")))
            useBackupEntries(backupRoot) { assertTrue(it.isEmpty()) }
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun interruptedOrInvalidStagingIsCleanedAndExistingVersionIsNeverOverwritten() {
        val dir = tempDir()
        try {
            val version = "0.5.0-unified"
            val root = TestZips.createInstalledRoot(dir, version = version)
            val oldCurrent = Files.readAllBytes(root.resolve("current.json"))
            val backupRoot = dir.resolve("backups")
            val activator = UpdateActivator(backupRoot)

            // Layout validation failure: jvmArgs declares xcore dir but xcore.dll is absent.
            val badLayoutEntries = TestZips.validUpdateEntries("9.9.9", includeRootFiles = false)
                .filterNot { it.name == "app/xcore.dll" }
            val (badLayoutZip, badLayoutManifest) = archive(dir, badLayoutEntries)
            assertEquals(
                UpdateFailureKind.LAYOUT_INVALID,
                assertFailsWith<UpdateFailureException> {
                    activator.activate(UpdateInstalledTarget(root, version), badLayoutManifest, badLayoutZip, backupRoot)
                }.kind,
            )
            assertFalse(Files.exists(root.resolve("versions").resolve(".9.9.9.tmp"), LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(root.resolve("versions").resolve("9.9.9"), LinkOption.NOFOLLOW_LINKS))
            assertContentEquals(oldCurrent, Files.readAllBytes(root.resolve("current.json")))

            // Invalid jvmArgs paths and unsafe archive names are rejected without leaving staging.
            val unsafeArchives = listOf(
                TestZips.validUpdateEntries("9.9.9", includeRootFiles = false)
                    .filterNot { it.name == "app/jvmArgs.txt" } +
                    TestZipEntry("app/jvmArgs.txt", "-cp\n../escape.jar\nMainKt\n".toByteArray()),
                TestZips.validUpdateEntries("9.9.9", includeRootFiles = false)
                    .filterNot { it.name == "app/jvmArgs.txt" } +
                    TestZipEntry("app/jvmArgs.txt", "-cp\nC:\\lib\\app.jar\nMainKt\n".toByteArray()),
                TestZips.validUpdateEntries("9.9.9", includeRootFiles = false) +
                    TestZipEntry("runtime/extra.dll", "unlisted".toByteArray()),
                TestZips.validUpdateEntries("9.9.9", includeRootFiles = false) +
                    TestZipEntry("app\\lib\\app.jar", "backslash".toByteArray()),
                TestZips.validUpdateEntries("9.9.9", includeRootFiles = false) +
                    TestZipEntry("app/lib/CON.txt", "reserved".toByteArray()),
                TestZips.validUpdateEntries("9.9.9", includeRootFiles = false) +
                    TestZipEntry("app/lib/a.jar:stream", "ads".toByteArray()),
            )
            for (entries in unsafeArchives) {
                val (zipPath, manifest) = archive(dir, entries)
                val failure = assertFailsWith<UpdateFailureException> {
                    activator.activate(UpdateInstalledTarget(root, version), manifest, zipPath, backupRoot)
                }
                assertTrue(
                    failure.kind == UpdateFailureKind.LAYOUT_INVALID || failure.kind == UpdateFailureKind.ARCHIVE_UNSAFE,
                    "unexpected failure kind ${failure.kind}",
                )
                assertFalse(Files.exists(root.resolve("versions").resolve(".9.9.9.tmp"), LinkOption.NOFOLLOW_LINKS))
                assertFalse(Files.exists(root.resolve("versions").resolve("9.9.9"), LinkOption.NOFOLLOW_LINKS))
                assertContentEquals(oldCurrent, Files.readAllBytes(root.resolve("current.json")))
            }

            // Already-present version directory is never overwritten.
            val existing = root.resolve("versions").resolve("9.9.9")
            Files.createDirectories(existing.resolve("app"))
            Files.writeString(existing.resolve("app").resolve("marker.txt"), "keep", Charsets.UTF_8)
            val (zipPath, manifest) = archive(dir, TestZips.validUpdateEntries("9.9.9"))
            assertEquals(
                UpdateFailureKind.INSTALL_FAILED,
                assertFailsWith<UpdateFailureException> {
                    activator.activate(UpdateInstalledTarget(root, version), manifest, zipPath, backupRoot)
                }.kind,
            )
            assertTrue(Files.isRegularFile(existing.resolve("app").resolve("marker.txt")))
            assertContentEquals(oldCurrent, Files.readAllBytes(root.resolve("current.json")))
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun pendingOldCurrentKeepsPreviousRollbackTarget() {
        val dir = tempDir()
        try {
            val version = "0.5.0-unified"
            val root = TestZips.createInstalledRoot(
                dir,
                version = version,
                previous = "0.4.0",
                pending = true,
                tries = 2,
                startedAt = 123L,
                rolledBackFrom = "0.4.0",
            )
            val (zipPath, manifest) = archive(dir, TestZips.validUpdateEntries("9.9.9"))
            val backupRoot = dir.resolve("backups")
            val handle = UpdateActivator(backupRoot).activate(
                UpdateInstalledTarget(root, version),
                manifest,
                zipPath,
                backupRoot,
            )
            assertEquals("0.4.0", handle.previous, "old pending current keeps old confirmed previous")
            val state = TestZips.readCurrent(root)
            assertEquals("0.4.0", state.previous)
            assertTrue(state.pending)
            assertEquals(0, state.tries)
            assertEquals(0L, state.startedAt)
            handle.commit()
            assertNotNull(TestZips.readCurrent(root))
        } finally {
            deleteTree(dir)
        }
    }
}
