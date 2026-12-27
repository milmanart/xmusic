package win.milmanart.xmusic.desktop

import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertTrue

class DesktopRunProfileTest {
    private data class EntrySnapshot(
        val relative: String,
        val directory: Boolean,
        val size: Long,
        val modified: FileTime,
        val bytes: List<Byte>?,
    )

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-run-profile-test-")

    private fun deleteTree(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (!DesktopPathSafety.isLinkOrReparsePoint(path)) {
            val attrs = runCatching {
                Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            }.getOrNull()
            if (attrs?.isDirectory == true) {
                runCatching {
                    Files.newDirectoryStream(path).use { stream -> stream.toList() }
                }.getOrDefault(emptyList()).forEach { deleteTree(it) }
            }
        }
        runCatching { Files.deleteIfExists(path) }
    }

    private fun snapshotTree(root: Path): Map<String, EntrySnapshot> {
        val result = LinkedHashMap<String, EntrySnapshot>()
        fun visit(directory: Path) {
            val children = Files.newDirectoryStream(directory).use { stream ->
                stream.toList().sortedBy { it.fileName.toString() }
            }
            for (child in children) {
                val attrs = Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                val relative = root.relativize(child).toString().replace('\\', '/')
                result[relative] = EntrySnapshot(
                    relative = relative,
                    directory = attrs.isDirectory,
                    size = if (attrs.isDirectory) 0L else attrs.size(),
                    modified = attrs.lastModifiedTime(),
                    bytes = if (attrs.isRegularFile) {
                        // The held instance lock file is exclusive-locked and zero-length; compare it as empty bytes.
                        if (attrs.size() == 0L) emptyList() else Files.readAllBytes(child).toList()
                    } else {
                        null
                    },
                )
                if (attrs.isDirectory) visit(child)
            }
        }
        visit(root)
        return result
    }

    private fun withProfileProperty(value: String?, block: () -> Unit) {
        val previous = System.getProperty(DesktopProfile.PROFILE_DIR_PROPERTY)
        try {
            if (value == null) System.clearProperty(DesktopProfile.PROFILE_DIR_PROPERTY)
            else System.setProperty(DesktopProfile.PROFILE_DIR_PROPERTY, value)
            block()
        } finally {
            if (previous == null) System.clearProperty(DesktopProfile.PROFILE_DIR_PROPERTY)
            else System.setProperty(DesktopProfile.PROFILE_DIR_PROPERTY, previous)
        }
    }

    @Test
    fun smokeCannotMutateLockedNormalProfile() {
        val base = tempDir()
        val fixture = base.resolve("normal-profile")
        var normalLock: SingleInstanceLock? = null
        var graph: DesktopGraph? = null
        try {
            // Populate a normal profile including an active lock, valid DB, prefs, port, downloads index/part/unindexed
            // media and an index temp file that download recovery would normally clean up.
            Files.createDirectories(fixture.resolve("downloads"))
            Files.createDirectories(fixture.resolve("models").resolve("personalization"))
            Files.createDirectories(fixture.resolve("secrets"))
            DesktopPersonalizationStore(fixture.resolve(DesktopPersonalizationStore.DB_NAME)).use { store ->
                store.saveSession("fixture-session", 1_800_000_000_000L, "home")
            }
            Files.writeString(
                DesktopProfile.prefsFile(fixture),
                "{\"ui.theme\":\"dark\",\"ui.closeToTray\":\"0\"}",
                Charsets.UTF_8,
            )
            Files.writeString(
                fixture.resolve("downloads").resolve("index.json"),
                "{\"version\":1,\"smart\":false,\"maxBytes\":1073741824,\"saved\":{},\"groups\":{},\"plays\":{}}",
                Charsets.UTF_8,
            )
            Files.writeString(fixture.resolve("downloads").resolve("track.part"), "in-progress", Charsets.UTF_8)
            Files.writeString(fixture.resolve("downloads").resolve("unindexed.audio"), "orphan-media", Charsets.UTF_8)
            Files.writeString(fixture.resolve("downloads").resolve("index.json.123.tmp"), "index-temp", Charsets.UTF_8)
            Files.writeString(fixture.resolve("models").resolve("personalization").resolve("choice.json"), "{}", Charsets.UTF_8)
            Files.writeString(fixture.resolve("secrets").resolve("connect-fixture.v1.dpapi"), "secret", Charsets.UTF_8)

            val lock = SingleInstanceLock(fixture)
            normalLock = lock
            assertTrue(lock.tryAcquire(), "fixture normal profile lock must be held while smoke runs")
            assertTrue(Files.exists(fixture.resolve(SingleInstanceLock.PORT_FILE)))

            withProfileProperty(fixture.toString()) {
                val smokeProfile = DesktopRunProfile.open(smoke = true)
                assertEquals(true, smokeProfile.disposable)
                assertNotEquals(fixture.toAbsolutePath().normalize(), smokeProfile.dir)
                assertFalse(DesktopPathSafety.isSameOrDescendantPath(smokeProfile.dir, fixture))
                val smokeBeforeGraph = Files.list(smokeProfile.dir).use { it.toList() }
                assertTrue(smokeBeforeGraph.isEmpty(), "smoke profile must be empty: no copied prefs/secrets/downloads/lock")

                val before = snapshotTree(fixture)
                try {
                    val created = DesktopGraph.create(
                        profileDir = smokeProfile.dir,
                        audioEngineFactory = { UnavailableAudioEngine("smoke-test") },
                        connectConfig = DesktopConnectConfig.Disabled,
                        integrationFactory = { DesktopIntegration.noop() },
                        restoreResume = false,
                    )
                    graph = created
                    assertTrue(
                        Files.exists(smokeProfile.dir.resolve(DesktopPersonalizationStore.DB_NAME)),
                        "smoke graph must create its own disposable database",
                    )
                    assertEquals(before, snapshotTree(fixture), "running smoke graph must not mutate the locked normal profile")
                    created.shutdownBlocking()
                    graph = null
                } finally {
                    graph?.shutdownBlocking()
                    graph = null
                }
                assertEquals(before, snapshotTree(fixture), "smoke shutdown must not mutate the normal profile")
                assertTrue(smokeProfile.finish(shutdownComplete = true), "successful shutdown must remove disposable root")
                assertFalse(Files.exists(smokeProfile.dir), "disposable smoke directory must be removed")
                assertFalse(Files.exists(smokeProfile.dir.resolve(DesktopPersonalizationStore.DB_NAME)))
                assertEquals(before, snapshotTree(fixture), "normal profile must be byte-identical after smoke finish")
            }
        } finally {
            graph?.shutdownBlocking()
            runCatching { normalLock?.close() }
            deleteTree(base)
        }
    }

    @Test
    fun finishNeverDeletesProductionOrLiveSmokeRoot() {
        val base = tempDir()
        val productionDir = base.resolve("production-profile")
        Files.createDirectories(productionDir)
        Files.writeString(productionDir.resolve("prefs.json"), "{\"ui.theme\":\"light\"}", Charsets.UTF_8)
        val movedRoot = base.resolve("moved-smoke-root")
        var liveSmoke: Path? = null
        try {
            withProfileProperty(productionDir.toString()) {
                // Production: resolved once, never disposable, finish never deletes and always reports true.
                val production = DesktopRunProfile.open(smoke = false)
                assertFalse(production.disposable)
                assertEquals(productionDir.toAbsolutePath().normalize(), production.dir)
                assertTrue(production.finish(shutdownComplete = false))
                assertTrue(production.finish(shutdownComplete = true))
                assertTrue(Files.exists(productionDir.resolve("prefs.json")), "production finish must never delete anything")
                assertTrue(Files.exists(productionDir))

                // Smoke timeout: uncertain shutdown keeps the live root and reports false; later completion removes it.
                val smokeTimeout = DesktopRunProfile.open(smoke = true)
                assertTrue(smokeTimeout.disposable)
                val marker = smokeTimeout.dir.resolve("marker.txt")
                Files.writeString(marker, "keep", Charsets.UTF_8)
                assertFalse(smokeTimeout.finish(shutdownComplete = false), "uncertain shutdown must keep the smoke root")
                assertFalse(smokeTimeout.finish(shutdownComplete = false))
                assertTrue(Files.exists(marker), "live smoke root must remain after timeout finish")
                assertTrue(smokeTimeout.finish(shutdownComplete = true), "completed shutdown must delete the smoke root")
                assertFalse(Files.exists(smokeTimeout.dir))
                assertTrue(smokeTimeout.finish(shutdownComplete = true), "finish is idempotent after success")
                assertTrue(smokeTimeout.finish(shutdownComplete = false))

                // Smoke success: nested files/directories are deleted children first.
                val smokeSuccess = DesktopRunProfile.open(smoke = true)
                liveSmoke = smokeSuccess.dir
                Files.createDirectories(smokeSuccess.dir.resolve("downloads"))
                Files.writeString(smokeSuccess.dir.resolve("downloads").resolve("a.part"), "part", Charsets.UTF_8)
                Files.writeString(smokeSuccess.dir.resolve("prefs.json"), "{}", Charsets.UTF_8)
                assertTrue(smokeSuccess.finish(shutdownComplete = true))
                assertFalse(Files.exists(smokeSuccess.dir))
                assertTrue(smokeSuccess.finish(shutdownComplete = true))
                liveSmoke = null

                // Smoke failure: root replaced by a different directory at the same path -> changed ownership, leave both.
                val smokeChanged = DesktopRunProfile.open(smoke = true)
                Files.writeString(smokeChanged.dir.resolve("owned.txt"), "old", Charsets.UTF_8)
                Files.move(smokeChanged.dir, movedRoot)
                Thread.sleep(20)
                Files.createDirectories(smokeChanged.dir)
                Files.writeString(smokeChanged.dir.resolve("replacement.txt"), "new", Charsets.UTF_8)
                assertFalse(smokeChanged.finish(shutdownComplete = true), "changed root identity must not be deleted")
                assertFalse(smokeChanged.finish(shutdownComplete = true), "failed finish is idempotent")
                assertTrue(Files.exists(smokeChanged.dir.resolve("replacement.txt")))
                assertTrue(Files.exists(movedRoot.resolve("owned.txt")))
                deleteTree(smokeChanged.dir)
                deleteTree(movedRoot)
            }
        } finally {
            liveSmoke?.let { deleteTree(it) }
            deleteTree(movedRoot)
            deleteTree(base)
        }
    }
}
