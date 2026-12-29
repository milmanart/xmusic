package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.player.FolderState
import win.milmanart.xmusic.player.FolderStatus
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JFileChooser
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopMusicFolderGraphTest {
    private fun tempDir(prefix: String): Path = Files.createTempDirectory(prefix)

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        runCatching {
            Files.walk(dir).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
            }
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 5_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(15)
        }
        return condition()
    }

    private fun webmBytes(tag: String): ByteArray =
        byteArrayOf(0x1A, 0x45, 0xDF.toByte(), 0xA3.toByte()) +
            "A_OPUS".toByteArray(Charsets.US_ASCII) +
            tag.toByteArray(Charsets.US_ASCII) +
            ByteArray(64) { (it * 3).toByte() }

    private class FakeEngine : AudioEngine {
        override val version: String = "folder-graph-test"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no audio")
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status() = EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0)
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
    }

    private class FakeSecretStore : DesktopSecretStore {
        @Volatile var stored: String? = null
        override val isPersistent: Boolean = true
        override fun get(): String? = stored
        override fun put(json: String) { stored = json }
        override fun clear() { stored = null }
        override fun close() { stored = null }
    }

    private class FakeProtector : SecretProtector {
        val failProtect = AtomicBoolean(false)

        override fun protect(plain: ByteArray, entropy: ByteArray, description: String): ByteArray {
            if (failProtect.get()) throw IllegalStateException("simulated protector failure")
            val key = MessageDigest.getInstance("SHA-256").digest(entropy)
            val out = ByteArray(5 + plain.size + 4)
            "FAKE1".toByteArray(Charsets.US_ASCII).copyInto(out)
            for (i in plain.indices) out[5 + i] = (plain[i].toInt() xor key[i % key.size].toInt()).toByte()
            val tag = plain.fold(0x1F123BB5) { acc, b -> (acc * 31) xor (b.toInt() and 0xFF) }
            for (i in 0 until 4) out[5 + plain.size + i] = (tag shr (8 * i)).toByte()
            return out
        }

        override fun unprotect(blob: ByteArray, entropy: ByteArray): ByteArray {
            if (blob.size < 9 || !blob.copyOfRange(0, 5).contentEquals("FAKE1".toByteArray(Charsets.US_ASCII))) {
                throw IllegalArgumentException("bad blob")
            }
            val key = MessageDigest.getInstance("SHA-256").digest(entropy)
            val size = blob.size - 9
            val body = blob.copyOfRange(5, 5 + size)
            for (i in body.indices) body[i] = (body[i].toInt() xor key[i % key.size].toInt()).toByte()
            val expected = body.fold(0x1F123BB5) { acc, b -> (acc * 31) xor (b.toInt() and 0xFF) }
            var actual = 0
            for (i in 0 until 4) actual = actual or ((blob[5 + size + i].toInt() and 0xFF) shl (8 * i))
            if (actual != expected) throw IllegalArgumentException("bad tag")
            return body
        }
    }

    private fun createGraph(
        profile: Path,
        protector: SecretProtector? = FakeProtector(),
        smoke: Boolean = false,
    ): DesktopGraph = DesktopGraph.create(
        profileDir = profile,
        audioEngineFactory = { FakeEngine() },
        connectConfig = DesktopConnectConfig.Disabled,
        solverFactory = { DesktopJsSolver(denoPath = null) },
        youtubeSecretsFactory = { FakeSecretStore() },
        innerTubeFactory = { http, prefs, solver -> InnerTube(http, prefs, solver) },
        folderSecretProtector = protector,
        smoke = smoke,
    )

    @Test
    fun pickerUsesDirectoriesOnlyRunsOnInjectedEdtAndHandlesCancelHeadlessAndErrors() {
        val root = tempDir("xmusic-picker-")
        try {
            var edtRuns = 0
            var mode = -1
            var multi = true
            val picker = SwingDesktopFolderPicker(
                headless = { false },
                onEdt = { runnable ->
                    edtRuns++
                    runnable.run()
                },
                showDialog = { chooser ->
                    mode = chooser.fileSelectionMode
                    multi = chooser.isMultiSelectionEnabled
                    chooser.selectedFile = root.toFile()
                    JFileChooser.APPROVE_OPTION
                },
            )
            assertEquals(root, picker.choose("Choose music folder"))
            assertEquals(JFileChooser.DIRECTORIES_ONLY, mode)
            assertFalse(multi)
            assertEquals(1, edtRuns)

            val cancel = SwingDesktopFolderPicker(
                headless = { false },
                onEdt = { it.run() },
                showDialog = { JFileChooser.CANCEL_OPTION },
            )
            assertNull(cancel.choose("Cancel"))
            assertNull(cancel.choose("Cancel"))

            var dialogCalls = 0
            val headless = SwingDesktopFolderPicker(
                headless = { true },
                onEdt = { it.run() },
                showDialog = {
                    dialogCalls++
                    JFileChooser.APPROVE_OPTION
                },
            )
            assertNull(headless.choose("Headless"))
            assertEquals(0, dialogCalls)

            val failing = SwingDesktopFolderPicker(
                headless = { false },
                onEdt = { it.run() },
                showDialog = { throw IllegalStateException("dialog failed") },
            )
            assertNull(failing.choose("Fails"))
        } finally {
            deleteRecursively(root)
        }
    }

    @Test
    fun folderActionsPersistAcrossRestartExposeSafeStateAndClear() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-graph-profile-")
        val root = tempDir("xmusic-folder-graph-root-")
        val root2 = tempDir("xmusic-folder-graph-root2-")
        val root2Canonical = root2.toRealPath()
        val root2Display = root2Canonical.fileName.toString()
        try {
            Files.write(root.resolve("track-one.webm"), webmBytes("one"))
            Files.write(root2.resolve("track-two.webm"), webmBytes("two"))
            val canonical = root.toRealPath()
            val displayName = canonical.fileName.toString()
            val protector = FakeProtector()
            val seenStates = CopyOnWriteArrayList<FolderState>()
            val collectorScope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val graph1 = createGraph(profile, protector = protector)
            val collector = collectorScope.launch { graph1.folderState.collect { seenStates.add(it) } }
            try {
                assertEquals(DownloadsInitState.READY, graph1.downloads.awaitInitialized())
                graph1.downloads.awaitIdle()
                assertEquals(FolderStatus.NONE, graph1.folderState.value.status)
                assertNull(graph1.folderState.value.name)
                assertFalse(graph1.folderSessionOnly)
                assertNull(graph1.folderNotice)

                graph1.downloads.selectMusicFolder(root)
                graph1.downloads.awaitIdle()
                assertTrue(awaitTrue { graph1.folderState.value.status == FolderStatus.READY })
                val state = graph1.folderState.value
                assertEquals(displayName, state.name, "only the sanitized basename is exposed")
                assertNull(state.issue)
                assertFalse(state.networkFallback)
                assertEquals(state, graph1.downloads.state.value.folder)
                assertTrue(awaitTrue { seenStates.any { it.status == FolderStatus.READY } })
                assertTrue(seenStates.none { it.toString().contains(canonical.toString()) })
                assertFalse(graph1.folderSessionOnly)

                val rawPrefs = Files.readString(profile.resolve("prefs.json"))
                assertFalse(rawPrefs.contains(canonical.toString()), "folder path is never stored in plaintext")
                assertFalse(rawPrefs.contains(displayName), "raw folder name is not stored")
                assertNotNull(FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_FOLDER))

                graph1.downloads.setFolderNetworkFallback(true)
                graph1.downloads.awaitIdle()
                assertTrue(awaitTrue { graph1.folderState.value.networkFallback })
                assertEquals("1", FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_NETWORK))

                graph1.downloads.rescanMusicFolder()
                graph1.downloads.awaitIdle()
                assertTrue(awaitTrue { graph1.folderState.value.status == FolderStatus.READY })

                // Choosing a different folder starts hybrid fallback off again.
                graph1.downloads.selectMusicFolder(root2)
                graph1.downloads.awaitIdle()
                assertTrue(awaitTrue { graph1.folderState.value.status == FolderStatus.READY })
                assertEquals(root2Display, graph1.folderState.value.name)
                assertFalse(graph1.folderState.value.networkFallback)
                assertEquals("0", FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_NETWORK))
                graph1.downloads.setFolderNetworkFallback(true)
                graph1.downloads.awaitIdle()
                assertTrue(awaitTrue { graph1.folderState.value.networkFallback })
            } finally {
                collector.cancel()
                collectorScope.cancel()
                assertTrue(graph1.shutdown())
            }

            // Restart: protected root and fallback restore; rescan after unplugging reports UNAVAILABLE.
            val graph2 = createGraph(profile, protector = protector)
            try {
                assertEquals(DownloadsInitState.READY, graph2.downloads.awaitInitialized())
                graph2.downloads.awaitIdle()
                assertTrue(awaitTrue { graph2.folderState.value.status == FolderStatus.READY })
                val restored = graph2.folderState.value
                assertEquals(root2Display, restored.name)
                assertTrue(restored.networkFallback)
                assertFalse(graph2.folderSessionOnly)
                assertFalse(restored.toString().contains(root2Canonical.toString()))

                deleteRecursively(root2)
                graph2.downloads.rescanMusicFolder()
                graph2.downloads.awaitIdle()
                assertTrue(awaitTrue { graph2.folderState.value.status == FolderStatus.UNAVAILABLE })
                assertEquals(root2Display, graph2.folderState.value.name)
                assertNotNull(graph2.folderState.value.issue)
                assertFalse(graph2.folderState.value.toString().contains(root2Canonical.toString()))

                graph2.downloads.clearMusicFolder()
                graph2.downloads.awaitIdle()
                assertTrue(awaitTrue { graph2.folderState.value.status == FolderStatus.NONE })
                assertNull(graph2.folderState.value.name)
                val clearedPrefs = FilePrefs(profile.resolve("prefs.json"))
                assertNull(clearedPrefs.get(DesktopFolderSettings.KEY_FOLDER))
                assertNull(clearedPrefs.get(DesktopFolderSettings.KEY_NETWORK))
            } finally {
                assertTrue(graph2.shutdown())
            }

            val graph3 = createGraph(profile, protector = protector)
            try {
                assertEquals(DownloadsInitState.READY, graph3.downloads.awaitInitialized())
                graph3.downloads.awaitIdle()
                assertEquals(FolderStatus.NONE, graph3.folderState.value.status)
                assertNull(graph3.folderState.value.name)
            } finally {
                assertTrue(graph3.shutdown())
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(root)
            deleteRecursively(root2)
        }
    }

    @Test
    fun failingOrMissingProtectorKeepsSessionOnlyFolderWithoutPlaintextPath() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-session-profile-")
        val root = tempDir("xmusic-folder-session-root-")
        try {
            Files.write(root.resolve("session.webm"), webmBytes("session"))
            val canonical = root.toRealPath()
            val displayName = canonical.fileName.toString()

            val protector = FakeProtector()
            protector.failProtect.set(true)
            val graph = createGraph(profile, protector = protector)
            try {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.downloads.selectMusicFolder(root)
                graph.downloads.awaitIdle()
                assertTrue(awaitTrue { graph.folderState.value.status == FolderStatus.READY })
                assertEquals(displayName, graph.folderState.value.name)
                assertTrue(graph.folderSessionOnly)
                val notice = graph.folderNotice
                assertNotNull(notice)
                assertFalse(notice.contains(canonical.toString()))
                assertFalse(graph.folderState.value.toString().contains(canonical.toString()))
                val prefsFile = profile.resolve("prefs.json")
                if (Files.exists(prefsFile)) {
                    val rawPrefs = Files.readString(prefsFile)
                    assertFalse(rawPrefs.contains(canonical.toString()))
                }
                assertNull(FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_FOLDER))
            } finally {
                assertTrue(graph.shutdown())
            }

        } finally {
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }

    @Test
    fun smokeNeverConstructsFolderSettingsOrTouchesDpapiOrPrefs() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-smoke-profile-")
        val root = tempDir("xmusic-folder-smoke-root-")
        try {
            Files.createDirectories(profile)
            Files.write(root.resolve("saved.webm"), webmBytes("saved"))
            val canonical = root.toRealPath()
            val prefs = FilePrefs(profile.resolve("prefs.json"))
            assertTrue(
                DesktopFolderSettings(prefs, FakeProtector()).save(
                    FolderConfig(root = canonical, allowNetwork = true),
                ),
            )
            val protectorCalls = AtomicInteger()
            val graph = createGraph(
                profile = profile,
                protector = object : SecretProtector {
                    override fun protect(plain: ByteArray, entropy: ByteArray, description: String): ByteArray {
                        protectorCalls.incrementAndGet()
                        throw AssertionError("smoke must not touch DPAPI/OS secrets")
                    }
                    override fun unprotect(blob: ByteArray, entropy: ByteArray): ByteArray {
                        protectorCalls.incrementAndGet()
                        throw AssertionError("smoke must not touch DPAPI/OS secrets")
                    }
                },
                smoke = true,
            )
            try {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.downloads.awaitIdle()
                assertEquals(0, protectorCalls.get())
                // Even a persisted folder setting is ignored by smoke: no restoration, no enumeration, no DPAPI.
                assertEquals(FolderStatus.NONE, graph.folderState.value.status)
                assertNull(graph.folderState.value.name)
                assertFalse(graph.folderSessionOnly)
                assertNull(graph.folderNotice)
                assertFalse(graph.folderBlocked)
                val prefsFile = profile.resolve("prefs.json")
                val raw = Files.readString(prefsFile)
                assertFalse(raw.contains(canonical.toString()), "smoke never writes a plaintext path")
                assertNotNull(FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_FOLDER))
            } finally {
                assertTrue(graph.shutdown())
            }
            assertEquals(0, protectorCalls.get())
        } finally {
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }
}
