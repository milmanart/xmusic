package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.desktop.update.SafeZipExtractor
import win.milmanart.xmusic.desktop.update.UpdateActivator
import win.milmanart.xmusic.desktop.update.UpdateFailureException
import win.milmanart.xmusic.desktop.update.UpdateFailureKind
import win.milmanart.xmusic.desktop.update.UpdateInstalledTarget
import java.nio.file.Files
import java.nio.file.Path
import java.nio.file.Paths
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

/**
 * Regression gates for the Windows OTA payload format. The full release ZIP uses the install/portable layout
 * (`current.json`, `manifest.json`, `runtime/`, `versions/<ver>/app/...`) and is rejected by the updater's
 * SafeZipExtractor as ARCHIVE_UNSAFE. The OTA archive must contain only `app/...` with forward-slash entries.
 */
class DesktopUpdatePayloadCompatibilityTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-update-payload-test-")

    private fun deleteTree(path: Path) {
        if (!Files.exists(path)) return
        Files.walk(path).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
        }
    }

    @Test
    fun appOnlyUpdatePayloadActivatesWithoutPromotingRootFiles() {
        val dir = tempDir()
        try {
            val oldVersion = "0.6.1"
            val newVersion = "0.6.3"
            val root = TestZips.createInstalledRoot(dir, version = oldVersion)
            val oldCurrent = Files.readAllBytes(root.resolve("current.json"))
            val oldLauncher = Files.readAllBytes(root.resolve("xMusic.exe"))
            val oldIcon = Files.readAllBytes(root.resolve("xmusic.ico"))
            val zipBytes = TestZips.validUpdateZip(newVersion, includeRootFiles = false)
            val manifest = TestZips.manifestFor(
                newVersion,
                zipBytes,
                file = "xMusic-$newVersion-win-x64-update.zip",
            )
            val zipPath = dir.resolve(manifest.file)
            Files.write(zipPath, zipBytes)
            val backupRoot = dir.resolve("backups")
            val activator = UpdateActivator(backupRoot)

            val handle = activator.activate(
                UpdateInstalledTarget(root, oldVersion),
                manifest,
                zipPath,
                backupRoot,
            )
            assertEquals(emptyList(), handle.promotedRootFiles, "OTA payload must not promote root launcher/icon")
            assertContentEquals(oldLauncher, Files.readAllBytes(root.resolve("xMusic.exe")))
            assertContentEquals(oldIcon, Files.readAllBytes(root.resolve("xmusic.ico")))
            assertTrue(Files.isRegularFile(root.resolve("versions").resolve(newVersion).resolve("app").resolve("jvmArgs.txt")))
            assertTrue(Files.isRegularFile(root.resolve("versions").resolve(newVersion).resolve("app").resolve("lib").resolve("app.jar")))
            val current = TestZips.readCurrent(root)
            assertEquals(newVersion, current.version)
            assertEquals(oldVersion, current.previous)
            assertTrue(current.pending)
            handle.commit()
            assertContentEquals(oldLauncher, Files.readAllBytes(root.resolve("xMusic.exe")))
            assertFalse(oldCurrent.contentEquals(Files.readAllBytes(root.resolve("current.json"))))
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun fullReleaseArchiveLayoutIsRejectedAsUnsafe() {
        val dir = tempDir()
        try {
            val entries = listOf(
                TestZipEntry("current.json", """{"version":"0.6.2","previous":"","pending":false,"tries":0,"started_at":0,"rolledBackFrom":""}""".toByteArray()),
                TestZipEntry("manifest.json", """{"schemaVersion":1,"kind":"full","version":"0.6.2"}""".toByteArray()),
                TestZipEntry("xMusic.exe", "launcher".toByteArray()),
                TestZipEntry("runtime/bin/javaw.exe", "javaw".toByteArray()),
                TestZipEntry("versions/0.6.2/app/jvmArgs.txt", "-cp\nlib/desktop-desktop.jar\nMainKt\n".toByteArray()),
                TestZipEntry("versions/0.6.2/app/lib/desktop-desktop.jar", "jar".toByteArray()),
            )
            val zipBytes = TestZips.build(entries)
            val manifest = TestZips.manifestFor("0.6.2", zipBytes)
            val zipPath = dir.resolve(manifest.file)
            Files.write(zipPath, zipBytes)

            val root = TestZips.createInstalledRoot(dir, version = "0.6.1")
            val oldCurrent = Files.readAllBytes(root.resolve("current.json"))
            val backupRoot = dir.resolve("backups")
            val failure = assertFailsWith<UpdateFailureException> {
                UpdateActivator(backupRoot).activate(
                    UpdateInstalledTarget(root, "0.6.1"),
                    manifest,
                    zipPath,
                    backupRoot,
                )
            }
            assertEquals(UpdateFailureKind.ARCHIVE_UNSAFE, failure.kind)
            assertContentEquals(oldCurrent, Files.readAllBytes(root.resolve("current.json")))
            assertFalse(Files.exists(root.resolve("versions").resolve("0.6.2")))

            // Direct extractor check as well: root current.json is the first unsafe entry in the full release zip.
            val stage = Files.createDirectory(dir.resolve("direct-stage"))
            val direct = assertFailsWith<UpdateFailureException> { SafeZipExtractor.extract(zipPath, stage) }
            assertEquals(UpdateFailureKind.ARCHIVE_UNSAFE, direct.kind)
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun realReleaseUpdatePayloadPassesInstalledUpdaterExtractorAndRollback() {
        val configured = System.getProperty("xmusic.updatePayloadZip")?.trim().orEmpty()
        if (configured.isEmpty()) return // Local runs use synthetic payload gates; CI passes the real built artifact.
        val configuredPath = Paths.get(configured)
        val zipPath = (if (configuredPath.isAbsolute) {
            configuredPath
        } else {
            var repo = Paths.get("").toAbsolutePath().normalize()
            while (repo != null && !Files.isRegularFile(repo.resolve("settings.gradle.kts"))) repo = repo.parent
            (repo ?: Paths.get("").toAbsolutePath()).resolve(configuredPath)
        }).toAbsolutePath().normalize()
        assertTrue(Files.isRegularFile(zipPath), "configured real update payload missing: $zipPath")
        val dir = tempDir()
        try {
            val stage = Files.createDirectory(dir.resolve("real-stage"))
            SafeZipExtractor.extract(zipPath, stage)
            val rootEntries = Files.list(stage).use { stream -> stream.map { it.fileName.toString() }.toList() }
            assertEquals(listOf("app"), rootEntries, "real OTA payload must contain only app/")
            val app = stage.resolve("app")
            assertTrue(Files.isRegularFile(app.resolve("jvmArgs.txt")))
            assertTrue(Files.isRegularFile(app.resolve("xcore.dll")))
            assertTrue(Files.isRegularFile(app.resolve("win_smtc.dll")))
            assertTrue(Files.isRegularFile(app.resolve("xmusic-focus-worker.exe")))
            assertTrue(Files.isRegularFile(app.resolve("xmusic-rtc-worker.exe")))
            assertTrue(Files.isRegularFile(app.resolve("xmusic-video-worker.exe")))
            assertTrue(Files.isRegularFile(app.resolve("lib").resolve("desktop-desktop.jar")))
            for (forbidden in listOf(
                "manifest.json",
                "current.json",
                "version-manifest.json",
                "xmusic-install.json",
                "runtime",
                "versions",
                "xMusic.exe",
                "xmusic.ico",
                "Uninstall xMusic.exe",
            )) {
                assertFalse(Files.exists(stage.resolve(forbidden)), "forbidden root item in real OTA payload: $forbidden")
            }
            val argText = Files.readString(app.resolve("jvmArgs.txt"), Charsets.UTF_8)
            assertTrue(argText.contains("-Dxmusic.release=1"))
            assertTrue(argText.contains("win.milmanart.xmusic.desktop.MainKt"))

            // Apply the real payload to a simulated installed 0.6.1 layout, then verify rollback restores it.
            val version = DesktopGraph.APP_VERSION
            val installDir = Files.createDirectory(dir.resolve("installed-copy"))
            val installedRoot = TestZips.createInstalledRoot(installDir, version = "0.6.1")
            val oldCurrent = Files.readAllBytes(installedRoot.resolve("current.json"))
            val oldLauncher = Files.readAllBytes(installedRoot.resolve("xMusic.exe"))
            val zipBytes = Files.readAllBytes(zipPath)
            val manifest = TestZips.manifestFor(version, zipBytes, file = zipPath.fileName.toString())
            val backupRoot = dir.resolve("backups")
            val activator = UpdateActivator(backupRoot)
            val handle = activator.activate(
                UpdateInstalledTarget(installedRoot, "0.6.1"),
                manifest,
                zipPath,
                backupRoot,
            )
            assertEquals(emptyList(), handle.promotedRootFiles)
            assertContentEquals(oldLauncher, Files.readAllBytes(installedRoot.resolve("xMusic.exe")))
            val current = TestZips.readCurrent(installedRoot)
            assertEquals(version, current.version)
            assertEquals("0.6.1", current.previous)
            assertTrue(current.pending)
            assertTrue(Files.isRegularFile(installedRoot.resolve("versions").resolve(version).resolve("app").resolve("jvmArgs.txt")))
            assertTrue(handle.rollback(), "update rollback must restore the 0.6.1 copy")
            assertContentEquals(oldCurrent, Files.readAllBytes(installedRoot.resolve("current.json")))
            assertFalse(Files.exists(installedRoot.resolve("versions").resolve(version)))
            assertContentEquals(oldLauncher, Files.readAllBytes(installedRoot.resolve("xMusic.exe")))

            // Re-apply and commit, matching the successful DesktopUpdater activation flow.
            val retry = activator.activate(
                UpdateInstalledTarget(installedRoot, "0.6.1"),
                manifest,
                zipPath,
                backupRoot,
            )
            retry.commit()
            assertEquals(version, TestZips.readCurrent(installedRoot).version)
        } finally {
            deleteTree(dir)
        }
    }
}
