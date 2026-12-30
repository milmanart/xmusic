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
import kotlin.test.assertNotNull
import kotlin.test.assertNull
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

    private fun writeFile(path: Path, text: String) {
        path.parent?.let { Files.createDirectories(it) }
        Files.writeString(path, text, Charsets.UTF_8)
    }

    private fun makeInstalledLayout(root: Path, version: String, extra: (Path) -> Unit = {}) {
        Files.createDirectories(root.resolve("runtime").resolve("bin"))
        writeFile(root.resolve("runtime").resolve("bin").resolve("javaw.exe"), "MZ")
        writeFile(root.resolve("xmusic-install.json"), DesktopLauncherProtocol.INSTALL_MARKER_CONTENT)
        Files.createDirectories(root.resolve("versions").resolve(version).resolve("app").resolve("lib"))
        writeFile(root.resolve("versions").resolve(version).resolve("app").resolve("jvmArgs.txt"), "-cp\nlib\nMainKt\n")
        extra(root)
    }

    private fun makeVersionDir(root: Path, version: String, args: String = "-cp\nlib\nMainKt\n") {
        Files.createDirectories(root.resolve("versions").resolve(version).resolve("app").resolve("lib"))
        writeFile(root.resolve("versions").resolve(version).resolve("app").resolve("jvmArgs.txt"), args)
    }

    @Test
    fun installedLaunchDetectionConfirmAndSafePrune() {
        val base = tempDir()
        try {
            val root = base.resolve("install root")
            val version = "1.0.0"
            makeInstalledLayout(root, version) { r ->
                makeVersionDir(r, "0.9.0")
                Files.createDirectories(r.resolve("versions").resolve(".1.0.1.tmp"))
                writeFile(r.resolve("versions").resolve(".1.0.1.tmp").resolve("partial"), "x")
                Files.createDirectories(r.resolve("versions").resolve("unrelated-dir"))
                writeFile(r.resolve("versions").resolve("notes.txt"), "keep")
                writeFile(
                    r.resolve("current.json"),
                    "{\"version\":\"1.0.0\",\"previous\":\"\",\"pending\":true,\"tries\":2," +
                        "\"started_at\":123,\"rolledBackFrom\":\"\"}\n",
                )
            }
            val cwd = root.resolve("versions").resolve(version).resolve("app")
            val installed = assertNotNull(
                DesktopLauncherProtocol.detectInstalledLaunch(
                    cwd = cwd,
                    javaHome = null,
                    overrideRoot = null,
                    os = DesktopOs.OTHER,
                ),
            )
            assertEquals(root, installed.root)
            assertEquals(version, installed.runningVersion)
            assertNull(installed.stateError)
            assertEquals(true, installed.state?.pending)
            assertEquals(2, installed.state?.tries)

            val outcome = DesktopLauncherProtocol.confirmStarted(installed)
            assertTrue(outcome.ok, "confirm should succeed: ${outcome.error}")
            assertTrue(outcome.stateChanged)
            assertTrue(outcome.removedVersions.contains("0.9.0"))
            assertTrue(outcome.removedStaging.contains(".1.0.1.tmp"))
            assertTrue(outcome.keptVersions.contains("1.0.0"))
            val (newState, parseError) = DesktopLauncherProtocol.parseCurrentJson(
                Files.readString(root.resolve("current.json"), Charsets.UTF_8),
            )
            assertNull(parseError)
            assertEquals(version, newState?.version)
            assertEquals(false, newState?.pending)
            assertEquals(0, newState?.tries)
            assertEquals(123L, newState?.startedAt)
            assertFalse(Files.exists(root.resolve("versions").resolve("0.9.0")))
            assertFalse(Files.exists(root.resolve("versions").resolve(".1.0.1.tmp")))
            assertTrue(Files.exists(root.resolve("versions").resolve("1.0.0")))
            assertTrue(Files.exists(root.resolve("versions").resolve("unrelated-dir")))
            assertTrue(Files.exists(root.resolve("versions").resolve("notes.txt")))
            assertFalse(Files.exists(root.resolve("current.json.tmp")))

            // Second confirmation is idempotent and does not rewrite current.json.
            val before = Files.readAllBytes(root.resolve("current.json")).toList()
            val again = DesktopLauncherProtocol.confirmStarted(installed)
            assertTrue(again.ok)
            assertFalse(again.stateChanged)
            assertEquals(before, Files.readAllBytes(root.resolve("current.json")).toList())

            // Java-home detection requires launcher-provided identity; current.json self-reference is never used.
            assertNull(
                DesktopLauncherProtocol.detectInstalledLaunch(
                    cwd = base.resolve("elsewhere"),
                    javaHome = root.resolve("runtime"),
                    overrideRoot = null,
                    os = DesktopOs.OTHER,
                    launcherVersion = null,
                    launcherRoot = null,
                ),
            )
            assertNull(
                DesktopLauncherProtocol.detectInstalledLaunch(
                    cwd = base.resolve("elsewhere"),
                    javaHome = null,
                    overrideRoot = root.toString(),
                    os = DesktopOs.OTHER,
                    launcherVersion = null,
                    launcherRoot = null,
                ),
            )
            val viaJava = assertNotNull(
                DesktopLauncherProtocol.detectInstalledLaunch(
                    cwd = base.resolve("elsewhere"),
                    javaHome = root.resolve("runtime"),
                    overrideRoot = null,
                    os = DesktopOs.OTHER,
                    launcherVersion = version,
                    launcherRoot = root.toString(),
                ),
            )
            assertEquals(root, viaJava.root)
            assertEquals(version, viaJava.runningVersion)
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun previousVersionKeptAndLinksNeverFollowed() {
        val base = tempDir()
        try {
            val root = base.resolve("install")
            makeInstalledLayout(root, "2.0.0") { r ->
                makeVersionDir(r, "1.0.0")
                makeVersionDir(r, "0.5.0")
                writeFile(
                    r.resolve("current.json"),
                    "{\"version\":\"2.0.0\",\"previous\":\"1.0.0\",\"pending\":true,\"tries\":1," +
                        "\"started_at\":0,\"rolledBackFrom\":\"\"}\n",
                )
            }
            val outside = base.resolve("outside.txt")
            writeFile(outside, "precious")
            val link = root.resolve("versions").resolve("0.5.0").resolve("outside-link")
            val linked = runCatching { Files.createSymbolicLink(link, outside) }.isSuccess
            val installed = assertNotNull(
                DesktopLauncherProtocol.detectInstalledLaunch(
                    cwd = root.resolve("versions").resolve("2.0.0").resolve("app"),
                    javaHome = null,
                    overrideRoot = null,
                    os = DesktopOs.OTHER,
                ),
            )
            val outcome = DesktopLauncherProtocol.confirmStarted(installed)
            assertTrue(outcome.ok)
            // previous 1.0.0 is kept; old 0.5.0 is pruned unless it contains a link (then whole tree is preserved).
            assertTrue(Files.exists(root.resolve("versions").resolve("1.0.0")))
            if (linked) {
                assertTrue(Files.exists(link))
                assertTrue(Files.exists(outside))
                assertFalse(outcome.removedVersions.contains("0.5.0"))
                assertEquals("precious", Files.readString(outside, Charsets.UTF_8))
            } else {
                assertFalse(Files.exists(root.resolve("versions").resolve("0.5.0")))
            }
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun missingCorruptOrMismatchedCurrentJsonIsHonestAndPassive() {
        val base = tempDir()
        try {
            val root = base.resolve("install")
            makeInstalledLayout(root, "1.0.0")
            val cwd = root.resolve("versions").resolve("1.0.0").resolve("app")

            // Missing current.json: detector reports the layout but state is unavailable; confirm changes nothing.
            val missing = assertNotNull(DesktopLauncherProtocol.detectInstalledLaunch(cwd, null, null, DesktopOs.OTHER))
            assertEquals("current.json is missing", missing.stateError)
            val missingOutcome = DesktopLauncherProtocol.confirmStarted(missing)
            assertFalse(missingOutcome.ok)
            assertNotNull(missingOutcome.error)
            assertFalse(Files.exists(root.resolve("current.json")))

            // Corrupt current.json: byte-identical after a refused confirm.
            writeFile(root.resolve("current.json"), "{corrupt")
            val corrupt = assertNotNull(DesktopLauncherProtocol.detectInstalledLaunch(cwd, null, null, DesktopOs.OTHER))
            assertNull(corrupt.state)
            assertNotNull(corrupt.stateError)
            val corruptOutcome = DesktopLauncherProtocol.confirmStarted(corrupt)
            assertFalse(corruptOutcome.ok)
            assertEquals("{corrupt", Files.readString(root.resolve("current.json")))

            // Mismatched version: current.json selects another complete version; confirm refuses without rewrite.
            makeInstalledLayout(root, "2.0.0")
            val mismatchText =
                "{\"version\":\"2.0.0\",\"previous\":\"\",\"pending\":true,\"tries\":1," +
                    "\"started_at\":5,\"rolledBackFrom\":\"\"}\n"
            writeFile(root.resolve("current.json"), mismatchText)
            val mismatch = assertNotNull(DesktopLauncherProtocol.detectInstalledLaunch(cwd, null, null, DesktopOs.OTHER))
            assertEquals("1.0.0", mismatch.runningVersion)
            val mismatchOutcome = DesktopLauncherProtocol.confirmStarted(mismatch)
            assertFalse(mismatchOutcome.ok)
            assertTrue(mismatchOutcome.error.orEmpty().contains("different version"))
            assertEquals(mismatchText, Files.readString(root.resolve("current.json")))

            // Portable/dev checkout without launcher layout is tolerated (null, nothing created).
            val dev = DesktopLauncherProtocol.detectInstalledLaunch(
                cwd = base.resolve("apps").resolve("desktop"),
                javaHome = base.resolve("jdk-21"),
                overrideRoot = null,
                os = DesktopOs.OTHER,
            )
            assertNull(dev)
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun currentJsonParserMatchesLauncherSchema() {
        val (valid, validError) = DesktopLauncherProtocol.parseCurrentJson(
            "\uFEFF { \"unknown\": [1,2], \"rolledBackFrom\": null, \"started_at\": 12.9, " +
                "\"tries\": 0, \"pending\": true, \"previous\": null, \"version\": \"1.0.0\" } ",
        )
        assertNull(validError)
        assertEquals("1.0.0", valid?.version)
        assertEquals("", valid?.previous)
        assertEquals(true, valid?.pending)
        assertEquals(0, valid?.tries)
        assertEquals(12L, valid?.startedAt)
        assertEquals("", valid?.rolledBackFrom)
        val serialized = DesktopLauncherProtocol.serializeCurrentJson(valid!!)
        val (roundTrip, roundTripError) = DesktopLauncherProtocol.parseCurrentJson(serialized)
        assertNull(roundTripError)
        assertEquals(valid, roundTrip)

        assertNotNull(DesktopLauncherProtocol.parseCurrentJson("{}").second)
        assertNotNull(DesktopLauncherProtocol.parseCurrentJson("{\"version\":\"../evil\"}").second)
        assertNotNull(DesktopLauncherProtocol.parseCurrentJson("{\"version\":\"CON\"}").second)
        assertNotNull(DesktopLauncherProtocol.parseCurrentJson("{\"version\":\"1.0.0.tmp\"}").second)
        assertNotNull(DesktopLauncherProtocol.parseCurrentJson("{\"version\":\"1.0.0\",\"tries\":-1}").second)
        assertNotNull(DesktopLauncherProtocol.parseCurrentJson("{\"version\":\"1.0.0\",\"tries\":1001}").second)
        assertNotNull(DesktopLauncherProtocol.parseCurrentJson("{\"version\":\"1.0.0\",\"tries\":1.5}").second)
        assertNotNull(DesktopLauncherProtocol.parseCurrentJson("{\"version\":\"1.0.0\",\"pending\":\"yes\"}").second)
        assertNotNull(DesktopLauncherProtocol.parseCurrentJson("{\"version\":1}").second)
        assertNotNull(DesktopLauncherProtocol.parseCurrentJson("{\"version\":\"1.0.0\",\"started_at\":-1}").second)
        assertNotNull(DesktopLauncherProtocol.parseCurrentJson("{\"version\":\"1.0.0\"} trailing").second)
        assertNotNull(DesktopLauncherProtocol.parseCurrentJson("{" + " ".repeat(70 * 1024) + "}").second)
        assertFalse(DesktopLauncherProtocol.isSafeVersionName("..\u0000"))
        assertFalse(DesktopLauncherProtocol.isSafeVersionName("1.0.0."))
        assertFalse(DesktopLauncherProtocol.isSafeVersionName("LPT1"))
        assertTrue(DesktopLauncherProtocol.isSafeVersionName("0.5.0-unified"))
    }

    @Test
    fun confirmationRequiresOwnershipCompletenessAndOnlyPrunesOwnedStaging() {
        val base = tempDir()
        try {
            val root = base.resolve("install")
            makeInstalledLayout(root, "1.0.0") { r ->
                makeVersionDir(r, "0.9.0")
                Files.createDirectories(r.resolve("versions").resolve(".1.0.1.tmp"))
                writeFile(r.resolve("versions").resolve(".1.0.1.tmp").resolve("partial"), "x")
                Files.createDirectories(r.resolve("versions").resolve(".notes"))
                writeFile(r.resolve("versions").resolve(".notes").resolve("private"), "keep")
                Files.createDirectories(r.resolve("versions").resolve("notes.tmp"))
                writeFile(r.resolve("versions").resolve("notes.tmp").resolve("private"), "keep2")
                Files.createDirectories(r.resolve("versions").resolve(".cache.tmp"))
                writeFile(r.resolve("versions").resolve(".cache.tmp").resolve("private"), "keep3")
                writeFile(
                    r.resolve("current.json"),
                    "{\"version\":\"1.0.0\",\"previous\":\"\",\"pending\":true,\"tries\":2," +
                        "\"started_at\":123,\"rolledBackFrom\":\"\"}\n",
                )
            }
            val cwd = root.resolve("versions").resolve("1.0.0").resolve("app")
            val installed = assertNotNull(
                DesktopLauncherProtocol.detectInstalledLaunch(cwd, null, null, DesktopOs.OTHER, null, null),
            )
            val outcome = DesktopLauncherProtocol.confirmStarted(installed)
            assertTrue(outcome.ok, outcome.error)
            assertTrue(outcome.removedVersions.contains("0.9.0"))
            assertTrue(outcome.removedStaging.contains(".1.0.1.tmp"))
            assertTrue(Files.exists(root.resolve("versions").resolve(".notes").resolve("private")))
            assertTrue(Files.exists(root.resolve("versions").resolve("notes.tmp").resolve("private")))
            assertTrue(Files.exists(root.resolve("versions").resolve(".cache.tmp").resolve("private")))
            assertFalse(Files.exists(root.resolve("versions").resolve("0.9.0")))
            assertFalse(Files.exists(root.resolve("versions").resolve(".1.0.1.tmp")))
            assertTrue(Files.isRegularFile(root.resolve(DesktopLauncherProtocol.INSTALL_LOCK_NAME)))
            Files.list(root).use { entries ->
                assertTrue(entries.noneMatch { it.fileName.toString().endsWith(".tmp") })
            }

            // Missing/corrupt marker refuses confirmation and leaves everything untouched.
            Files.writeString(root.resolve(DesktopLauncherProtocol.INSTALL_MARKER_NAME), "{}", Charsets.UTF_8)
            // Detection rejects unmarked roots outright.
            assertNull(DesktopLauncherProtocol.detectInstalledLaunch(cwd, null, null, DesktopOs.OTHER, null, null))
            val directConfirm = DesktopLauncherProtocol.confirmStarted(installed.copy(runningVersion = "1.0.0"))
            assertFalse(directConfirm.ok)
            assertTrue(Files.exists(root.resolve("versions").resolve("1.0.0")))

            // Missing referenced jar makes the version incomplete for detection/confirmation.
            Files.writeString(root.resolve(DesktopLauncherProtocol.INSTALL_MARKER_NAME), DesktopLauncherProtocol.INSTALL_MARKER_CONTENT, Charsets.UTF_8)
            Files.writeString(root.resolve("versions").resolve("1.0.0").resolve("app").resolve("jvmArgs.txt"), "-cp\nlib/a.jar\nMainKt\n", Charsets.UTF_8)
            assertNull(DesktopLauncherProtocol.detectInstalledLaunch(cwd, null, null, DesktopOs.OTHER, null, null))
            Files.createDirectories(root.resolve("versions").resolve("1.0.0").resolve("app").resolve("lib"))
            writeFile(root.resolve("versions").resolve("1.0.0").resolve("app").resolve("lib").resolve("a.jar"), "jar")
            assertNotNull(DesktopLauncherProtocol.detectInstalledLaunch(cwd, null, null, DesktopOs.OTHER, null, null))

            // Windows case-insensitive version identity helper.
            assertEquals(
                DesktopLauncherProtocol.versionIdentity("1.0.0-RC", DesktopOs.WINDOWS),
                DesktopLauncherProtocol.versionIdentity("1.0.0-rc", DesktopOs.WINDOWS),
            )
            assertNotEquals(
                DesktopLauncherProtocol.versionIdentity("1.0.0-RC", DesktopOs.OTHER),
                DesktopLauncherProtocol.versionIdentity("1.0.0-rc", DesktopOs.OTHER),
            )
        } finally {
            deleteTree(base)
        }
    }

    @Test
    fun smokeProfileIgnoresInstalledLauncherState() {
        val base = tempDir()
        val fixture = base.resolve("normal-profile")
        val root = base.resolve("install")
        try {
            Files.createDirectories(fixture)
            makeInstalledLayout(root, "1.0.0") { r ->
                writeFile(
                    r.resolve("current.json"),
                    "{\"version\":\"1.0.0\",\"previous\":\"\",\"pending\":true,\"tries\":1," +
                        "\"started_at\":1,\"rolledBackFrom\":\"\"}\n",
                )
            }
            withProfileProperty(fixture.toString()) {
                val profile = DesktopRunProfile.open(smoke = true)
                assertTrue(profile.disposable)
                assertNull(profile.installedLaunch)
                val before = Files.readString(root.resolve("current.json"))
                assertTrue(profile.finish(shutdownComplete = true))
                assertEquals(before, Files.readString(root.resolve("current.json")))
            }
        } finally {
            deleteTree(base)
        }
    }
}
