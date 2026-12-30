package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CompletableDeferred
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
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.FolderState
import win.milmanart.xmusic.player.FolderStatus
import java.awt.Component
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import javax.swing.JDialog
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

    private class FakeDialog : FolderPickerDialogHandle {
        @Volatile var onResult: ((Path?) -> Unit)? = null
        val dismissals = AtomicInteger()
        val shows = AtomicInteger()

        override fun show(onResult: (Path?) -> Unit) {
            shows.incrementAndGet()
            this.onResult = onResult
        }

        override fun dismiss() {
            dismissals.incrementAndGet()
        }

        fun complete(path: Path?) {
            onResult?.invoke(path)
        }
    }

    @Test
    fun pickerConfiguresDirectoriesOnlyAndHandlesHeadlessAndDuplicateRequests() {
        val chooser = MusicFolderChooser()
        configureMusicFolderChooser(chooser, "Choose music folder")
        assertEquals(
            JDialog::class.java,
            MusicFolderChooser::class.java.getMethod("createDialog", Component::class.java).returnType,
            "createDialog must be publicly callable without protected API access",
        )
        assertEquals(JFileChooser.DIRECTORIES_ONLY, chooser.fileSelectionMode)
        assertFalse(chooser.isMultiSelectionEnabled)
        assertFalse(chooser.isAcceptAllFileFilterUsed)
        assertEquals("Choose music folder", chooser.dialogTitle)

        val root = tempDir("xmusic-picker-")
        try {
            var dialogCalls = 0
            val headless = SwingDesktopFolderPicker(
                headless = { true },
                onEdt = { it() },
                dialogFactory = {
                    dialogCalls++
                    FakeDialog()
                },
            )
            assertNull(headless.open("Headless") { })
            assertEquals(0, dialogCalls)

            val dialog = FakeDialog()
            val picker = SwingDesktopFolderPicker(
                headless = { false },
                onEdt = { it() },
                dialogFactory = { dialog },
            )
            val results = mutableListOf<Path?>()
            val first = assertNotNull(picker.open("Choose") { results.add(it) })
            assertTrue(first.isActive)
            assertEquals(1, dialog.shows.get())
            assertNull(picker.open("Duplicate") { results.add(it) }, "duplicate dialogs must be rejected")
            assertEquals(1, dialog.shows.get())

            dialog.complete(root)
            assertFalse(first.isActive)
            assertEquals(listOf<Path?>(root), results)

            val failing = SwingDesktopFolderPicker(
                headless = { false },
                onEdt = { it() },
                dialogFactory = { object : FolderPickerDialogHandle {
                    override fun show(onResult: (Path?) -> Unit): Unit = throw IllegalStateException("dialog failed")
                    override fun dismiss() = Unit
                } },
            )
            val failResults = mutableListOf<Path?>()
            val failed = assertNotNull(failing.open("Fails") { failResults.add(it) })
            assertFalse(failed.isActive)
            assertEquals(listOf<Path?>(null), failResults)

            // Failure before the dialog exists still completes the owned request exactly once.
            val chooserFailResults = mutableListOf<Path?>()
            SwingFolderPickerDialog(
                title = "Chooser fails",
                chooserFactory = { throw IllegalStateException("chooser failed") },
            ).show { path -> chooserFailResults.add(path) }
            assertEquals(listOf<Path?>(null), chooserFailResults)
        } finally {
            deleteRecursively(root)
        }
    }

    @Test
    fun pickerCancelDismissesOnceIgnoresLateCompletionAndReleasesGuard() {
        val root = tempDir("xmusic-picker-cancel-")
        try {
            val dialogs = mutableListOf<FakeDialog>()
            val picker = SwingDesktopFolderPicker(
                headless = { false },
                onEdt = { it() },
                dialogFactory = {
                    FakeDialog().also { dialogs.add(it) }
                },
            )
            val results = mutableListOf<Path?>()
            val request = assertNotNull(picker.open("Cancel") { results.add(it) })
            val dialog = assertNotNull(dialogs.lastOrNull())
            assertTrue(request.isActive)
            request.cancel()
            request.cancel()
            assertFalse(request.isActive)
            assertEquals(1, dialog.dismissals.get(), "cancel must dismiss the owned dialog exactly once")
            assertEquals(listOf<Path?>(null), results)
            // A late approval from the dismissed dialog must not deliver a second result or reopen the guard.
            dialog.complete(root)
            assertEquals(listOf<Path?>(null), results)

            // Guard was released only after dismissal; a new request can open a fresh dialog.
            val nextResults = mutableListOf<Path?>()
            val next = assertNotNull(picker.open("Again") { nextResults.add(it) })
            assertEquals(2, dialogs.size)
            dialogs.last().complete(root)
            assertFalse(next.isActive)
            assertEquals(listOf<Path?>(root), nextResults)
        } finally {
            deleteRecursively(root)
        }
    }

    @Test
    fun shutdownStartCallbackRunsBeforeCleanupFinishesAndRequestsCanBeInvalidated() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-shutdown-profile-")
        val graph = createGraph(profile)
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        graph.beforePersonalizationClose = {
            entered.complete(Unit)
            release.await()
        }
        var invalidations = 0
        graph.onShutdownStart = { invalidations++ }
        try {
            assertTrue(graph.shutdownInProgress.not())
            val job = launch { graph.shutdown() }
            entered.await()
            assertTrue(graph.shutdownInProgress, "shutdown must be observable as in-progress before completion")
            assertFalse(graph.isShutdownFinished)
            assertEquals(1, invalidations, "shutdown start callback fires before cleanup finishes")
            release.complete(Unit)
            job.join()
            assertTrue(graph.isShutdownFinished)
        } finally {
            release.complete(Unit)
            runCatching { graph.shutdownBlocking() }
            deleteRecursively(profile)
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
                assertEquals(FolderStatus.NONE, graph1.folderSnapshot.value.folder.status)
                assertNull(graph1.folderSnapshot.value.folder.name)
                assertFalse(graph1.folderSessionOnly)
                assertNull(graph1.folderNotice)

                graph1.selectMusicFolder(root)
                assertTrue(awaitTrue { graph1.folderSnapshot.value.folder.status == FolderStatus.READY })
                val state = graph1.folderSnapshot.value.folder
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

                graph1.setFolderNetworkFallback(true)
                assertTrue(awaitTrue { graph1.folderSnapshot.value.folder.networkFallback })
                assertEquals("1", FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_NETWORK))

                graph1.rescanMusicFolder()
                assertTrue(awaitTrue { graph1.folderSnapshot.value.folder.status == FolderStatus.READY })

                // Choosing a different folder starts hybrid fallback off again.
                graph1.selectMusicFolder(root2)
                assertTrue(awaitTrue {
                    val folder = graph1.folderSnapshot.value.folder
                    folder.status == FolderStatus.READY && folder.name == root2Display
                })
                assertFalse(graph1.folderSnapshot.value.folder.networkFallback)
                assertEquals("0", FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_NETWORK))
                graph1.setFolderNetworkFallback(true)
                assertTrue(awaitTrue { graph1.folderSnapshot.value.folder.networkFallback })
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
                assertTrue(awaitTrue {
                    val folder = graph2.folderSnapshot.value.folder
                    folder.status == FolderStatus.READY && folder.name == root2Display
                })
                val restored = graph2.folderSnapshot.value.folder
                assertTrue(restored.networkFallback)
                assertFalse(graph2.folderSessionOnly)
                assertFalse(restored.toString().contains(root2Canonical.toString()))

                // Keep a folder-backed cached copy to verify capability degradation preserves local playback.
                graph2.downloads.save(listOf(Song("track-two", "Track Two")))
                graph2.downloads.awaitIdle()
                val cached = assertNotNull(graph2.downloads.state.value.saved.singleOrNull())
                assertEquals("folder", cached.source)
                val cachedBytes = Files.readAllBytes(root2.resolve("track-two.webm"))

                deleteRecursively(root2)
                graph2.rescanMusicFolder()
                assertTrue(awaitTrue {
                    val snapshot = graph2.folderSnapshot.value
                    snapshot.folder.status == FolderStatus.UNAVAILABLE && snapshot.folder.name == root2Display
                })
                val unavailable = graph2.folderSnapshot.value
                assertNotNull(unavailable.folder.issue)
                assertFalse(unavailable.folder.toString().contains(root2Canonical.toString()))
                assertTrue(awaitTrue {
                    val state = graph2.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS)
                    state is FeatureState.Degraded && state.reasonCode == ReasonCode.IO_ERROR
                }, "inaccessible folder must degrade OFFLINE_DOWNLOADS: ${graph2.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS)}")
                val degraded = graph2.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) as FeatureState.Degraded
                assertTrue(degraded.fallbackDetail.contains("Local WebM/Opus"))
                val cachedHandle = assertNotNull(graph2.downloads.open("track-two"), "cached playback stays available")
                try {
                    val read = ByteArray(cachedBytes.size)
                    cachedHandle.read(0, read, cachedBytes.size)
                    assertTrue(read.contentEquals(cachedBytes))
                } finally {
                    cachedHandle.close()
                }

                // Disabling hybrid consent while the root is unplugged must still persist "0" after restart.
                graph2.setFolderNetworkFallback(false)
                assertFalse(graph2.folderSnapshot.value.folder.networkFallback)
                assertEquals("0", FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_NETWORK))
                assertNull(graph2.folderSnapshot.value.notice, "withdrawn consent must not leave a stale save failure")
                assertTrue(graph2.folderSnapshot.value.folder.status == FolderStatus.UNAVAILABLE)

                Files.createDirectories(root2)
                Files.write(root2.resolve("track-two.webm"), webmBytes("two"))
                graph2.rescanMusicFolder()
                assertTrue(awaitTrue {
                    val folder = graph2.folderSnapshot.value.folder
                    folder.status == FolderStatus.READY && folder.name == root2Display
                })
                assertFalse(graph2.folderSnapshot.value.folder.networkFallback)
                assertTrue(awaitTrue {
                    graph2.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Ready
                }, "rescan recovery must restore OFFLINE_DOWNLOADS: ${graph2.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS)}")

                graph2.clearMusicFolder()
                assertTrue(awaitTrue { graph2.folderSnapshot.value.folder.status == FolderStatus.NONE })
                assertNull(graph2.folderSnapshot.value.folder.name)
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
                assertEquals(FolderStatus.NONE, graph3.folderSnapshot.value.folder.status)
                assertNull(graph3.folderSnapshot.value.folder.name)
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
                graph.selectMusicFolder(root)
                assertTrue(awaitTrue { graph.folderSnapshot.value.folder.status == FolderStatus.READY })
                assertEquals(displayName, graph.folderSnapshot.value.folder.name)
                assertTrue(graph.folderSessionOnly)
                val notice = graph.folderNotice
                assertNotNull(notice)
                assertFalse(notice.contains(canonical.toString()))
                assertFalse(graph.folderSnapshot.value.folder.toString().contains(canonical.toString()))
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
    fun failedFallbackWriteRevertsOptimisticStateSurfacesNoticeAndRestoresOnRestart() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-fail-profile-")
        val root = tempDir("xmusic-folder-fail-root-")
        try {
            Files.write(root.resolve("keep.webm"), webmBytes("keep"))
            val protector = FakeProtector()
            val graph = createGraph(profile, protector = protector)
            try {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.selectMusicFolder(root)
                assertTrue(awaitTrue { graph.folderSnapshot.value.folder.status == FolderStatus.READY })
                protector.failProtect.set(true)
                graph.setFolderNetworkFallback(true)
                val failed = graph.folderSnapshot.value
                assertFalse(failed.folder.networkFallback, "failed persistence must not keep optimistic fallback on")
                assertNotNull(failed.notice, "failed persistence must surface a notice")
                assertEquals("0", FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_NETWORK))
            } finally {
                assertTrue(graph.shutdown())
            }
            protector.failProtect.set(false)
            val restarted = createGraph(profile, protector = protector)
            try {
                assertEquals(DownloadsInitState.READY, restarted.downloads.awaitInitialized())
                restarted.downloads.awaitIdle()
                assertTrue(awaitTrue {
                    val folder = restarted.folderSnapshot.value.folder
                    folder.status == FolderStatus.READY && !folder.networkFallback
                })
                assertFalse(restarted.folderSnapshot.value.sessionOnly)
                assertNull(restarted.folderSnapshot.value.notice)
            } finally {
                assertTrue(restarted.shutdown())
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
                assertEquals(FolderStatus.NONE, graph.folderSnapshot.value.folder.status)
                assertNull(graph.folderSnapshot.value.folder.name)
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
