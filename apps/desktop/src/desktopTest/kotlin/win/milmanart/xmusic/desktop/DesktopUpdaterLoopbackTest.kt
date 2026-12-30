package win.milmanart.xmusic.desktop

import com.sun.net.httpserver.HttpServer
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.desktop.update.DefaultUpdateTransport
import win.milmanart.xmusic.desktop.update.FeedLocation
import win.milmanart.xmusic.desktop.update.ResolvedUpdateFeed
import win.milmanart.xmusic.desktop.update.UpdateFeedClient
import win.milmanart.xmusic.desktop.update.UpdateInstalledTarget
import win.milmanart.xmusic.desktop.update.UpdateManifest
import win.milmanart.xmusic.desktop.update.UpdatePaths
import win.milmanart.xmusic.player.ResumePoint
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.update.State as UpdateState
import win.milmanart.xmusic.desktop.update.updateFailureMessage
import win.milmanart.xmusic.desktop.update.UpdateFailureKind
import java.net.InetSocketAddress
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopUpdaterLoopbackTest {
    private class RecordingRelaunch(
        private val onEvent: (String) -> Unit = {},
    ) : UpdateRelaunchPort {
        val events: MutableList<String> = CopyOnWriteArrayList()
        @Volatile var launchOk: Boolean = true
        @Volatile var savedPoint: ResumePoint? = null
        private fun record(event: String) {
            events.add(event)
            onEvent(event)
        }
        override suspend fun saveResume(kind: String): ResumePoint? {
            record("resume:$kind")
            return savedPoint
        }
        override fun launchAfterUpdate(): Boolean {
            record(if (launchOk) "launch:ok" else "launch:fail")
            return launchOk
        }
        override fun clearSavedResume() {
            record("clear")
        }
    }

    private class LocalFeed(val dir: Path, val key: TestSigningKey, val manifest: UpdateManifest, val zip: ByteArray)

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-updater-loopback-test-")

    private fun deleteTree(path: Path) {
        if (!Files.exists(path, LinkOption.NOFOLLOW_LINKS)) return
        if (UpdatePaths.isPlainRegularFile(path) || Files.isSymbolicLink(path)) {
            runCatching { Files.deleteIfExists(path) }
            return
        }
        runCatching {
            Files.newDirectoryStream(path).use { stream -> stream.toList() }
        }.getOrDefault(emptyList()).forEach { deleteTree(it) }
        runCatching { Files.deleteIfExists(path) }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(15)
        }
        return condition()
    }

    private fun localFeed(base: Path, version: String = "9.9.9", entries: List<TestZipEntry>? = null): LocalFeed {
        val key = TestSigningKey.generate()
        val zip = if (entries == null) TestZips.validUpdateZip(version) else TestZips.build(entries)
        val manifest = TestZips.manifestFor(version, zip)
        val dir = base.resolve("feed")
        TestZips.writeSignedFeed(dir, key, manifest, zip)
        return LocalFeed(dir, key, manifest, zip)
    }

    /** Small loopback HTTP server; files are read from the map on each request to allow swapping scenarios. */
    private class HttpFeedServer {
        val files: MutableMap<String, ByteArray> = Collections.synchronizedMap(LinkedHashMap())
        private val server: HttpServer = HttpServer.create(InetSocketAddress("127.0.0.1", 0), 0)
        val url: String
        var requests = 0

        init {
            server.createContext("/feed") { exchange ->
                val name = exchange.requestURI.path.removePrefix("/feed/")
                val bytes = synchronized(files) { files[name] }
                if (bytes == null) {
                    exchange.sendResponseHeaders(404, -1)
                    exchange.close()
                } else {
                    requests++
                    exchange.responseHeaders.add("Content-Type", "application/octet-stream")
                    exchange.sendResponseHeaders(200, bytes.size.toLong())
                    exchange.responseBody.use { it.write(bytes) }
                }
            }
            server.start()
            url = "http://127.0.0.1:${server.address.port}/feed"
        }

        fun put(name: String, bytes: ByteArray) {
            files[name] = bytes
        }

        fun stop() {
            server.stop(0)
        }
    }

    private fun updater(
        profileDir: Path,
        root: Path,
        version: String,
        feed: ResolvedUpdateFeed,
        relaunch: RecordingRelaunch,
        shutdown: () -> Boolean = { true },
        exitApp: () -> Unit = {},
        exitDispatcher: ((() -> Unit) -> Unit)? = null,
    ): DesktopUpdater = DesktopUpdater(
        profileDir = profileDir,
        prefs = UpdateMapPrefs(),
        currentVersion = "0.5.0-unified",
        installedTarget = UpdateInstalledTarget(root, version),
        autoDetectInstalled = false,
        feedConfig = feed,
        transport = DefaultUpdateTransport,
        relaunch = relaunch,
        shutdown = shutdown,
        exitApp = exitApp,
        exitDispatcher = exitDispatcher ?: { action -> action() },
        env = emptyMap(),
        smoke = false,
    )

    @Test
    fun loopbackFeedDownloadProgressAndFullInstallOrder() = runBlocking<Unit> {
        val dir = tempDir()
        val server = HttpFeedServer()
        try {
            val version = "0.5.0-unified"
            val root = TestZips.createInstalledRoot(dir, version = version)
            val key = TestSigningKey.generate()
            // Larger payload (~300 KiB) so the progress callback observes multiple chunks.
            val entries = TestZips.validUpdateEntries("9.9.9").toMutableList()
            val big = ByteArray(300 * 1024) { (it * 31 + 7).toByte() }
            entries.add(TestZipEntry("app/lib/extra.bin", big))
            val zip = TestZips.build(entries)
            val manifest = TestZips.manifestFor("9.9.9", zip)
            val raw = TestZips.encodeManifest(manifest)
            val sig = (key.sign(raw).joinToString("") { "%02x".format(it) } + "\n").toByteArray()
            server.put("latest.json", raw)
            server.put("latest.json.sig", sig)
            server.put(manifest.file, zip)
            val feed = ResolvedUpdateFeed(FeedLocation.Http(server.url), key.publicKeyHex, explicitOverride = true)

            // Direct client download: progress is monotonic, bounded and ends at 1.0; exact size/SHA verified.
            val progress = ArrayList<Float>()
            val downloaded = UpdateFeedClient.downloadArchive(
                feed,
                manifest,
                DefaultUpdateTransport,
                dir.resolve("direct-download.zip"),
                onProgress = { progress.add(it) },
            )
            assertTrue(Files.isRegularFile(downloaded))
            assertEquals(zip.size.toLong(), Files.size(downloaded))
            assertEquals(manifest.sha256, TestZips.sha256Hex(Files.readAllBytes(downloaded)))
            assertTrue(progress.isNotEmpty(), "progress callback must fire")
            assertTrue(progress.all { it in 0f..1f })
            assertEquals(progress.sorted(), progress, "progress must not go backwards")
            assertEquals(1f, progress.last())
            assertTrue(progress.size >= 2, "large archive should report intermediate progress: $progress")

            // Full updater install through the loopback feed.
            val events = CopyOnWriteArrayList<String>()
            val relaunch = RecordingRelaunch { events.add(it) }
            val exited = CountDownLatch(1)
            val updater = updater(
                profileDir = dir.resolve("profile"),
                root = root,
                version = version,
                feed = feed,
                relaunch = relaunch,
                shutdown = {
                    events.add("shutdown")
                    true
                },
                exitApp = {
                    events.add("exit")
                    exited.countDown()
                },
                exitDispatcher = { action -> action() },
            )
            updater.checkNow(true)
            assertTrue(awaitTrue { !updater.isChecking && updater.ui.value.state == UpdateState.AVAILABLE })
            assertEquals("9.9.9", updater.ui.value.version)
            assertEquals("Russian notes", updater.ui.value.notes)
            assertEquals("English notes", updater.ui.value.notesEn)

            updater.install()
            assertTrue(exited.await(5, TimeUnit.SECONDS), "install flow must call shutdown/exit callbacks")
            assertEquals(listOf("resume:update", "launch:ok"), relaunch.events)
            assertEquals(listOf("resume:update", "launch:ok", "shutdown", "exit"), events.toList())
            assertEquals(UpdateState.IDLE, updater.ui.value.state)
            assertEquals(tr("Обновление установлено", "Update installed"), updater.ui.value.checkMessage)

            val state = TestZips.readCurrent(root)
            assertEquals("9.9.9", state.version)
            assertEquals(version, state.previous)
            assertTrue(state.pending, "updater activation must leave pending=true for confirmStarted")
            assertEquals(0, state.tries)
            assertEquals(0L, state.startedAt)
            assertEquals("", state.rolledBackFrom)
            assertTrue(Files.isDirectory(root.resolve("versions").resolve("9.9.9").resolve("app")))
            assertTrue(Files.isRegularFile(root.resolve("versions").resolve("9.9.9").resolve("app").resolve("jvmArgs.txt")))
            assertFalse(Files.exists(root.resolve("versions").resolve(".9.9.9.tmp"), LinkOption.NOFOLLOW_LINKS))
            assertContentEquals("new-launcher-9.9.9".toByteArray(), Files.readAllBytes(root.resolve("xMusic.exe")))
            assertContentEquals("new-icon-9.9.9".toByteArray(), Files.readAllBytes(root.resolve("xmusic.ico")))
            assertContentEquals("new-uninstaller-9.9.9".toByteArray(), Files.readAllBytes(root.resolve("Uninstall xMusic.exe")))
            assertFalse(Files.exists(dir.resolve("profile").resolve("updates").resolve("${manifest.file}.part")))
            assertTrue(Files.isDirectory(root.resolve("versions").resolve(version)), "previous version preserved for rollback")

            // Existing W5a confirmation clears pending only after readiness; updater reflects success in UI.
            val installed = InstalledLaunch(root, "9.9.9", root.resolve("current.json"), state, null)
            val confirm = DesktopLauncherProtocol.confirmStarted(installed)
            assertTrue(confirm.ok, confirm.error)
            assertTrue(confirm.stateChanged)
            assertFalse(TestZips.readCurrent(root).pending)
            updater.onLauncherConfirmed(confirm)
            assertEquals(tr("Обновление установлено", "Update installed"), updater.ui.value.checkMessage)
            assertTrue(updater.closeAndJoin())
        } finally {
            server.stop()
            deleteTree(dir)
        }
    }

    @Test
    fun loopbackRejectsBrokenSignatureAndZipSafetyAttacksWithoutMutatingCurrent() = runBlocking<Unit> {
        val dir = tempDir()
        val server = HttpFeedServer()
        try {
            val version = "0.5.0-unified"
            val root = TestZips.createInstalledRoot(dir, version = version, rolledBackFrom = "0.4.0")
            val currentBefore = Files.readAllBytes(root.resolve("current.json"))
            val key = TestSigningKey.generate()
            val validZip = TestZips.validUpdateZip("9.9.9")
            val manifest = TestZips.manifestFor("9.9.9", validZip)
            val raw = TestZips.encodeManifest(manifest)
            val sig = (key.sign(raw).joinToString("") { "%02x".format(it) } + "\n").toByteArray()
            server.put("latest.json", raw)
            server.put("latest.json.sig", sig)
            server.put(manifest.file, validZip)
            val feed = ResolvedUpdateFeed(FeedLocation.Http(server.url), key.publicKeyHex, explicitOverride = true)
            val relaunch = RecordingRelaunch()
            val updater = updater(dir.resolve("profile"), root, version, feed, relaunch)

            // 1) Tampered signature refuses to offer an update.
            val tampered = raw.copyOf().also { it[it.size / 2] = (it[it.size / 2].toInt() xor 0x01).toByte() }
            server.put("latest.json", tampered)
            updater.checkNow(true)
            assertTrue(awaitTrue { !updater.isChecking && updater.ui.value.checkMessage != null })
            assertEquals(updateFailureMessage(UpdateFailureKind.BAD_SIGNATURE), updater.ui.value.checkMessage)
            assertFalse(updater.ui.value.state == UpdateState.AVAILABLE)
            assertContentEquals(currentBefore, Files.readAllBytes(root.resolve("current.json")))

            // 2) Each signed malicious archive is refused by bounded safe extraction; current stays intact.
            val attacks = linkedMapOf<String, List<TestZipEntry>>(
                "zip-slip" to (TestZips.validUpdateEntries("9.9.9") + TestZipEntry("../evil.txt", "evil".toByteArray())),
                "case-duplicate" to (
                    TestZips.validUpdateEntries("9.9.9") + TestZipEntry("app/lib/APP.jar", "dup".toByteArray())
                    ),
                "symlink" to (
                    TestZips.validUpdateEntries("9.9.9") + TestZipEntry(
                        "app/lib/link.jar",
                        "target".toByteArray(),
                        externalAttributes = 0xA000L shl 16,
                    )
                    ),
                "too-large-unpacked" to (
                    TestZips.validUpdateEntries("9.9.9") + TestZipEntry(
                        "app/lib/huge.bin",
                        ByteArray(16),
                        declaredUncompressedSize = 1_100_000_000L,
                        declaredCompressedSize = 16L,
                    )
                    ),
                "compression-ratio" to (
                    TestZips.validUpdateEntries("9.9.9") + TestZipEntry(
                        "app/lib/bomb.bin",
                        ByteArray(32),
                        declaredUncompressedSize = 20_000L,
                        declaredCompressedSize = 32L,
                    )
                    ),
                "too-many-entries" to (0 until 10_001).map { TestZipEntry("app/e$it.txt", ByteArray(0)) },
            )
            for ((label, entries) in attacks) {
                val attBytes = TestZips.build(entries)
                val attManifest = TestZips.manifestFor("9.9.9", attBytes)
                val attRaw = TestZips.encodeManifest(attManifest)
                val attSig = (key.sign(attRaw).joinToString("") { "%02x".format(it) } + "\n").toByteArray()
                server.put("latest.json", attRaw)
                server.put("latest.json.sig", attSig)
                server.put(attManifest.file, attBytes)
                updater.checkNow(true)
                assertTrue(
                    awaitTrue { !updater.isChecking && updater.ui.value.state == UpdateState.AVAILABLE },
                    "$label: valid signed manifest must be offered before install",
                )
                updater.install()
                assertTrue(
                    awaitTrue { updater.ui.value.state == UpdateState.ERROR },
                    "$label: unsafe archive must fail install",
                )
                assertNotNull(updater.ui.value.error, "$label: localized safe error required")
                assertContentEquals(currentBefore, Files.readAllBytes(root.resolve("current.json")), "$label: current.json untouched")
                assertFalse(Files.exists(root.resolve("versions").resolve("9.9.9"), LinkOption.NOFOLLOW_LINKS), "$label: no new version")
                assertFalse(Files.exists(root.resolve("versions").resolve(".9.9.9.tmp"), LinkOption.NOFOLLOW_LINKS), "$label: no staging")
                assertFalse(Files.exists(root.resolve("evil.txt"), LinkOption.NOFOLLOW_LINKS), "$label: no escape file")
                assertFalse(Files.exists(dir.resolve("evil.txt"), LinkOption.NOFOLLOW_LINKS), "$label: no parent escape file")
            }
            assertTrue(relaunch.events.none { it.startsWith("launch") || it.startsWith("resume") }, "unsafe archives must never launch")
            assertTrue(updater.closeAndJoin())
        } finally {
            server.stop()
            deleteTree(dir)
        }
    }

    @Test
    fun localFeedSizeAndShaFailuresAndOversizedManifestLeaveCurrentIntact() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val version = "0.5.0-unified"
            val root = TestZips.createInstalledRoot(dir, version = version, rolledBackFrom = "0.4.0")
            val currentBefore = Files.readAllBytes(root.resolve("current.json"))
            val feed = localFeed(dir)
            val feedConfig = TestZips.localFeedConfig(feed.dir, feed.key)
            val relaunch = RecordingRelaunch()
            val updater = updater(dir.resolve("profile"), root, version, feedConfig, relaunch)

            // Bad SHA (same size, one byte different): strict refusal, no mutation, no launch.
            val badBytes = feed.zip.copyOf()
            badBytes[badBytes.size / 2] = (badBytes[badBytes.size / 2].toInt() xor 0x01).toByte()
            Files.write(feed.dir.resolve(feed.manifest.file), badBytes)
            updater.checkNow(true)
            assertTrue(awaitTrue { !updater.isChecking && updater.ui.value.state == UpdateState.AVAILABLE })
            updater.install()
            assertTrue(awaitTrue { updater.ui.value.state == UpdateState.ERROR })
            assertEquals(updateFailureMessage(UpdateFailureKind.BAD_SHA), updater.ui.value.error)
            assertContentEquals(currentBefore, Files.readAllBytes(root.resolve("current.json")))
            assertFalse(Files.exists(root.resolve("versions").resolve("9.9.9"), LinkOption.NOFOLLOW_LINKS))
            assertTrue(relaunch.events.isEmpty())

            // Wrong exact size: manifest declares size+1; transport rejects before extraction.
            val shortManifest = feed.manifest.copy(size = feed.manifest.size + 1)
            val shortRaw = TestZips.encodeManifest(shortManifest)
            Files.write(feed.dir.resolve("latest.json"), shortRaw)
            Files.writeString(
                feed.dir.resolve("latest.json.sig"),
                feed.key.sign(shortRaw).joinToString("") { "%02x".format(it) },
                Charsets.UTF_8,
            )
            Files.write(feed.dir.resolve(feed.manifest.file), feed.zip)
            updater.checkNow(true)
            assertTrue(awaitTrue { !updater.isChecking && updater.ui.value.state == UpdateState.AVAILABLE })
            updater.install()
            assertTrue(awaitTrue { updater.ui.value.state == UpdateState.ERROR })
            assertEquals(updateFailureMessage(UpdateFailureKind.DAMAGED), updater.ui.value.error)
            assertContentEquals(currentBefore, Files.readAllBytes(root.resolve("current.json")))
            assertFalse(Files.exists(root.resolve("versions").resolve("9.9.9"), LinkOption.NOFOLLOW_LINKS))
            assertTrue(relaunch.events.isEmpty())

            // Oversized manifest document is rejected by the bounded reader.
            val huge = ByteArray(256 * 1024 + 1) { 'x'.code.toByte() }
            Files.write(feed.dir.resolve("latest.json"), huge)
            Files.writeString(feed.dir.resolve("latest.json.sig"), "00".repeat(64), Charsets.UTF_8)
            updater.checkNow(true)
            assertTrue(awaitTrue { !updater.isChecking && updater.ui.value.checkMessage != null })
            assertFalse(updater.ui.value.state == UpdateState.AVAILABLE)
            assertContentEquals(currentBefore, Files.readAllBytes(root.resolve("current.json")))
            assertTrue(updater.closeAndJoin())

            // Local feed progress callback works for exact archives.
            val progress = ArrayList<Float>()
            val dest = dir.resolve("local-download.zip")
            val downloaded = UpdateFeedClient.downloadArchive(
                feedConfig,
                feed.manifest,
                DefaultUpdateTransport,
                dest,
                onProgress = { progress.add(it) },
            )
            assertEquals(feed.manifest.sha256, TestZips.sha256Hex(Files.readAllBytes(downloaded)))
            assertTrue(progress.isNotEmpty())
            assertEquals(1f, progress.last())
        } finally {
            deleteTree(dir)
        }
    }

    @Test
    fun launchFailureRollsBackActivationAndSupportsRetry() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val version = "0.5.0-unified"
            val root = TestZips.createInstalledRoot(dir, version = version, rolledBackFrom = "0.4.0")
            val currentBefore = Files.readAllBytes(root.resolve("current.json"))
            val oldLauncher = Files.readAllBytes(root.resolve("xMusic.exe"))
            val oldIcon = Files.readAllBytes(root.resolve("xmusic.ico"))
            val feed = localFeed(dir)
            val feedConfig = TestZips.localFeedConfig(feed.dir, feed.key)
            val relaunch = RecordingRelaunch().apply { launchOk = false }
            val shutdownEvents = CopyOnWriteArrayList<String>()
            val updater = updater(
                profileDir = dir.resolve("profile"),
                root = root,
                version = version,
                feed = feedConfig,
                relaunch = relaunch,
                shutdown = {
                    shutdownEvents.add("shutdown")
                    true
                },
                exitApp = { shutdownEvents.add("exit") },
            )
            updater.checkNow(true)
            assertTrue(awaitTrue { !updater.isChecking && updater.ui.value.state == UpdateState.AVAILABLE })
            updater.install()
            assertTrue(awaitTrue { updater.ui.value.state == UpdateState.ERROR })
            assertEquals(updateFailureMessage(UpdateFailureKind.LAUNCH_FAILED), updater.ui.value.error)
            assertContentEquals(currentBefore, Files.readAllBytes(root.resolve("current.json")), "previous current.json active")
            assertContentEquals(oldLauncher, Files.readAllBytes(root.resolve("xMusic.exe")), "root launcher rolled back")
            assertContentEquals(oldIcon, Files.readAllBytes(root.resolve("xmusic.ico")), "root icon rolled back")
            assertContentEquals("old-uninstaller".toByteArray(), Files.readAllBytes(root.resolve("Uninstall xMusic.exe")))
            assertFalse(Files.exists(root.resolve("versions").resolve("9.9.9"), LinkOption.NOFOLLOW_LINKS))
            assertFalse(Files.exists(root.resolve("versions").resolve(".9.9.9.tmp"), LinkOption.NOFOLLOW_LINKS))
            assertTrue(shutdownEvents.isEmpty(), "failed launch must not shut down or exit")
            assertEquals(listOf("resume:update", "launch:fail", "clear"), relaunch.events)

            // Retry from ERROR succeeds using the retained verified manifest.
            relaunch.events.clear()
            relaunch.launchOk = true
            updater.install()
            assertTrue(awaitTrue { updater.ui.value.state == UpdateState.IDLE || shutdownEvents.isNotEmpty() })
            assertTrue(awaitTrue { shutdownEvents.isNotEmpty() })
            assertEquals(listOf("shutdown", "exit"), shutdownEvents.toList())
            assertEquals(listOf("resume:update", "launch:ok"), relaunch.events)
            val state = TestZips.readCurrent(root)
            assertEquals("9.9.9", state.version)
            assertEquals(version, state.previous)
            assertTrue(state.pending)
            assertEquals("0.4.0", state.rolledBackFrom, "rolledBackFrom semantics preserved")
            assertTrue(updater.closeAndJoin())
        } finally {
            deleteTree(dir)
        }
    }
}
