package win.milmanart.xmusic.desktop

import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.collectAsState
import androidx.compose.ui.Modifier
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.platform.UriHandler
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.runDesktopComposeUiTest
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Quality
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.FolderState
import win.milmanart.xmusic.player.FolderStatus
import win.milmanart.xmusic.player.SaveIssue
import win.milmanart.xmusic.ui.ChromeState
import win.milmanart.xmusic.ui.DesktopAccountUi
import win.milmanart.xmusic.ui.DesktopAudioUi
import win.milmanart.xmusic.ui.DesktopFolderActions
import win.milmanart.xmusic.ui.DesktopUiBindings
import win.milmanart.xmusic.ui.LocalChrome
import win.milmanart.xmusic.ui.LocalWindowLayout
import win.milmanart.xmusic.ui.SettingsPage
import win.milmanart.xmusic.ui.SettingsTab
import win.milmanart.xmusic.ui.WindowLayout
import win.milmanart.xmusic.ui.XTheme
import java.awt.Component
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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
        @Volatile var unprotectHook: (() -> Unit)? = null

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
            unprotectHook?.invoke()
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
        scanner: DesktopMusicFolderScanner? = null,
        fileSystem: MusicFileSystem? = null,
        revocation: FolderRevocationPersistence = MemoryFolderRevocationPersistence(),
    ): DesktopGraph {
        val effectiveFs = fileSystem ?: WindowsMusicFileAccess()
        val effectiveScanner = scanner ?: fileSystem?.let {
            DesktopMusicFolderScanner(
                fs = it,
                forbiddenRoots = { emptyList() },
                freeSpace = { Long.MAX_VALUE },
            )
        }
        return DesktopGraph.create(
            profileDir = profile,
            audioEngineFactory = { FakeEngine() },
            connectConfig = DesktopConnectConfig.Disabled,
            solverFactory = { DesktopJsSolver(denoPath = null) },
            youtubeSecretsFactory = { FakeSecretStore() },
            innerTubeFactory = { http, prefs, solver -> InnerTube(http, prefs, solver) },
            folderSecretProtector = protector,
            folderScanner = effectiveScanner,
            folderFileSystem = effectiveFs,
            folderRevocationPersistence = revocation,
            smoke = smoke,
        )
    }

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
    fun pickerCancellationWinsAgainstQueuedApprovalAndRejectsBeforeDialogCreation() {
        val root = tempDir("xmusic-picker-queued-")
        try {
            val tasks = ArrayDeque<() -> Unit>()
            val dialogs = mutableListOf<FakeDialog>()
            val picker = SwingDesktopFolderPicker(
                headless = { false },
                onEdt = { task -> tasks.addLast(task) },
                dialogFactory = { FakeDialog().also { dialogs.add(it) } },
            )

            // Cancellation before the queued creation task runs prevents the dialog from ever being created.
            val firstResults = mutableListOf<Path?>()
            val first = assertNotNull(picker.open("First") { firstResults.add(it) })
            assertTrue(first.isActive)
            first.cancel()
            first.cancel()
            assertFalse(first.isActive)
            assertEquals(0, dialogs.size)
            while (tasks.isNotEmpty()) tasks.removeFirst().invoke()
            assertEquals(0, dialogs.size)
            assertEquals(listOf<Path?>(null), firstResults)

            // Queued approval after cancel must not deliver a path; the guard is released only after dismissal.
            val secondResults = mutableListOf<Path?>()
            val second = assertNotNull(picker.open("Second") { secondResults.add(it) })
            assertTrue(tasks.isNotEmpty())
            tasks.removeFirst().invoke()
            val dialog = dialogs.single()
            assertEquals(1, dialog.shows.get())
            second.cancel()
            assertFalse(second.isActive)
            dialog.complete(root)
            assertEquals(emptyList(), secondResults, "approval after cancel must not deliver a path")
            assertNull(picker.open("Duplicate") { }, "guard stays held until queued dismissal finishes")
            while (tasks.isNotEmpty()) tasks.removeFirst().invoke()
            assertEquals(1, dialog.dismissals.get(), "cancellation dismisses the owned dialog exactly once")
            assertEquals(listOf<Path?>(null), secondResults)

            // Guard is released after dismissal; a fresh request completes normally.
            val thirdResults = mutableListOf<Path?>()
            val third = assertNotNull(picker.open("Third") { thirdResults.add(it) })
            tasks.removeFirst().invoke()
            dialogs.last().complete(root)
            assertFalse(third.isActive)
            assertEquals(listOf<Path?>(root), thirdResults)
        } finally {
            deleteRecursively(root)
        }
    }

    @Test
    fun pickerConcurrentCancelAndCompletionDeliverExactlyOneTerminalResult() {
        val root = tempDir("xmusic-picker-race-")
        try {
            val dialogs = mutableListOf<FakeDialog>()
            val picker = SwingDesktopFolderPicker(
                headless = { false },
                onEdt = { it() },
                dialogFactory = { FakeDialog().also { dialogs.add(it) } },
            )
            repeat(50) {
                val results = CopyOnWriteArrayList<Path?>()
                val request = assertNotNull(picker.open("Race") { results.add(it) })
                val dialog = dialogs.last()
                val start = CountDownLatch(1)
                val cancelThread = Thread {
                    start.await(5, TimeUnit.SECONDS)
                    request.cancel()
                }
                val completeThread = Thread {
                    start.await(5, TimeUnit.SECONDS)
                    dialog.complete(root)
                }
                cancelThread.start()
                completeThread.start()
                start.countDown()
                cancelThread.join(5_000)
                completeThread.join(5_000)
                assertFalse(request.isActive)
                assertEquals(1, results.size, "cancel/complete race must invoke the callback exactly once: $results")
                // Let any queued cancellation dismissal finish before the next iteration.
                assertNotNull(picker.open("Probe") { })
                dialogs.last().complete(null)
            }
        } finally {
            deleteRecursively(root)
        }
    }

    @Test
    fun slowReplacePublishesTransitionalRootRejectsStaleCommandsAndRevokesWithoutWaitingForTransfers() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-transition-profile-")
        val rootA = tempDir("xmusic-folder-transition-a-")
        val rootB = tempDir("xmusic-folder-transition-b-")
        val listEntered = CompletableDeferred<Unit>()
        val listRelease = CountDownLatch(1)
        val copyEntered = CompletableDeferred<Unit>()
        var copyGate: CountDownLatch? = null
        var blockListB = true
        val baseFs = WindowsMusicFileAccess()
        val scanner = DesktopMusicFolderScanner(
            fs = object : MusicFileSystem by baseFs {
                override fun listDirectory(directory: Path): List<String>? {
                    if (blockListB && FolderPathPolicy.samePath(directory, rootB.toRealPath())) {
                        listEntered.complete(Unit)
                        listRelease.await(10, TimeUnit.SECONDS)
                    }
                    return baseFs.listDirectory(directory)
                }

                override fun copyVerified(
                    validatedRoot: ValidatedRoot,
                    directoryStamps: Map<String, FileStamp>,
                    sourcePath: Path,
                    expectedFileStamp: FileStamp,
                    part: Path,
                    limit: Long,
                    freeSpace: (Path) -> Long,
                    stillCurrent: () -> Boolean,
                    checkCancelled: () -> Unit,
                ): Long {
                    copyEntered.complete(Unit)
                    copyGate?.await(10, TimeUnit.SECONDS)
                    return baseFs.copyVerified(
                        validatedRoot, directoryStamps, sourcePath, expectedFileStamp, part, limit, freeSpace,
                        stillCurrent, checkCancelled,
                    )
                }
            },
            forbiddenRoots = { emptyList() },
        )
        val graph = createGraph(profile, protector = FakeProtector(), scanner = scanner)
        try {
            Files.write(rootA.resolve("a.webm"), webmBytes("a"))
            Files.write(rootB.resolve("b.webm"), webmBytes("b"))
            val nameA = rootA.toRealPath().fileName.toString()
            val nameB = rootB.toRealPath().fileName.toString()
            assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
            graph.selectMusicFolder(rootA)
            assertTrue(awaitTrue {
                val f = graph.folderSnapshot.value.folder
                f.status == FolderStatus.READY && f.name == nameA
            })
            val genA = graph.folderSnapshot.value.generation
            assertTrue(genA > 0L)

            val selecting = launch(Dispatchers.Default) { graph.selectMusicFolder(rootB) }
            listEntered.await()
            assertTrue(
                awaitTrue {
                    val f = graph.folderSnapshot.value.folder
                    f.status == FolderStatus.SCANNING && f.name == nameB
                },
                "transitional root B must be published immediately, not hidden behind root A",
            )
            val transitional = graph.folderSnapshot.value
            assertTrue(transitional.generation > genA)

            // A grant bound to the previously displayed root A generation is rejected.
            graph.setFolderNetworkFallback(true, expectedGeneration = genA)
            assertFalse(graph.folderSnapshot.value.folder.networkFallback)

            // A command bound to the displayed root B generation applies to B during the slow scan.
            graph.setFolderNetworkFallback(true, expectedGeneration = transitional.generation)
            assertTrue(awaitTrue { graph.folderSnapshot.value.folder.networkFallback })

            blockListB = false
            listRelease.countDown()
            selecting.join()
            assertTrue(awaitTrue {
                val f = graph.folderSnapshot.value.folder
                f.status == FolderStatus.READY && f.name == nameB
            })
            assertTrue(graph.folderSnapshot.value.folder.networkFallback)
            val genB = graph.folderSnapshot.value.generation

            // A blocked transfer must not delay withdrawal: effective revocation and durable "0" apply immediately.
            val copyRelease = CountDownLatch(1)
            copyGate = copyRelease
            graph.downloads.save(listOf(Song("b", "B")))
            copyEntered.await()
            withTimeout(3_000L) {
                graph.setFolderNetworkFallback(false, expectedGeneration = genB)
            }
            assertFalse(graph.folderSnapshot.value.folder.networkFallback)
            assertEquals("0", FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_NETWORK))
            copyRelease.countDown()
            graph.downloads.awaitIdle()
        } finally {
            listRelease.countDown()
            copyGate?.countDown()
            runCatching { graph.shutdownBlocking() }
            deleteRecursively(profile)
            deleteRecursively(rootA)
            deleteRecursively(rootB)
        }
    }

    @Test
    fun transitionalSnapshotPublishesImmediatelyWhileReplacementSettingsWriteIsHeld() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-snapshot-write-profile-")
        val rootA = tempDir("xmusic-folder-snapshot-write-a-")
        val rootB = tempDir("xmusic-folder-snapshot-write-b-")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockFirst = AtomicBoolean(true)
        try {
            Files.write(rootA.resolve("a.webm"), webmBytes("a"))
            Files.write(rootB.resolve("b.webm"), webmBytes("b"))
            val nameB = rootB.toRealPath().fileName.toString()
            val graph = createGraph(profile)
            try {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.selectMusicFolder(rootA)
                assertTrue(awaitTrue { graph.folderSnapshot.value.folder.status == FolderStatus.READY })
                val prefs = filePrefsOf(graph)
                prefs.beforeWriteSnapshotForTest = {
                    if (blockFirst.compareAndSet(true, false)) {
                        entered.countDown()
                        release.await(10, TimeUnit.SECONDS)
                    }
                }
                val selecting = launch(Dispatchers.Default) { graph.selectMusicFolder(rootB) }
                assertTrue(entered.await(10, TimeUnit.SECONDS), "replacement settings write should be in progress")
                val transitionalPublished = awaitTrue(1_500L) {
                    val f = graph.folderSnapshot.value.folder
                    f.status == FolderStatus.SCANNING && f.name == nameB
                }
                release.countDown()
                selecting.join()
                assertTrue(
                    transitionalPublished,
                    "transitional snapshot must publish without waiting for the blocked settings write",
                )
                assertTrue(awaitTrue {
                    val f = graph.folderSnapshot.value.folder
                    f.status == FolderStatus.READY && f.name == nameB
                })
            } finally {
                release.countDown()
                runCatching { graph.shutdown() }
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(rootA)
            deleteRecursively(rootB)
        }
    }

    @Test
    fun staleOrClosedFolderSelectionNeverCommits() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-selection-token-")
        val root = tempDir("xmusic-folder-selection-root-")
        try {
            Files.write(root.resolve("keep.webm"), webmBytes("keep"))
            val graph = createGraph(profile)
            var snapshotBeforeClose: DesktopFolderSnapshot? = null
            try {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.downloads.awaitIdle()
                val token = graph.folderSelectionToken()
                // Disconnect/close invalidates the picker epoch before the delayed IO selection runs.
                graph.invalidateFolderSelection()
                graph.selectMusicFolder(root, selectionToken = token)
                val ignored = graph.folderSnapshot.value
                assertEquals(FolderStatus.NONE, ignored.folder.status)
                assertNull(ignored.folder.name)
                assertNull(graph.downloads.state.value.folder.name)

                val liveToken = graph.folderSelectionToken()
                val existing = graph.folderSnapshot.value.generation
                graph.selectMusicFolder(root, expectedGeneration = existing, selectionToken = liveToken)
                assertTrue(awaitTrue { graph.folderSnapshot.value.folder.status == FolderStatus.READY })
                snapshotBeforeClose = graph.folderSnapshot.value
            } finally {
                assertTrue(graph.shutdown())
            }
            graph.selectMusicFolder(root)
            assertEquals(snapshotBeforeClose, graph.folderSnapshot.value, "selection after shutdown must be ignored")
        } finally {
            deleteRecursively(profile)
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

    private fun filePrefsOf(graph: DesktopGraph): FilePrefs {
        val field = DesktopGraph::class.java.getDeclaredField("prefs")
        field.isAccessible = true
        return field.get(graph) as FilePrefs
    }

    @Test
    fun unpluggedRootWithFreshIndexDegradesOfflineDownloadsBeforeAnyHybridFallback() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-unplug-profile-")
        val root = tempDir("xmusic-folder-unplug-root-")
        try {
            Files.write(root.resolve("keep.webm"), webmBytes("keep"))
            val graph = createGraph(profile)
            try {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.selectMusicFolder(root)
                assertTrue(awaitTrue { graph.folderSnapshot.value.folder.status == FolderStatus.READY })
                graph.setFolderNetworkFallback(true)
                assertTrue(awaitTrue { graph.folderSnapshot.value.folder.networkFallback })
                assertTrue(awaitTrue { graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS) is FeatureState.Ready })

                // Remove the source without rescanning: the cached index is fresh but the root is gone.
                deleteRecursively(root)
                graph.downloads.save(listOf(Song("missing", "Missing")))
                graph.downloads.awaitIdle()
                assertTrue(graph.downloads.state.value.saved.isEmpty(), "unplugged root must not fall back")
                assertTrue(awaitTrue {
                    graph.folderSnapshot.value.folder.status == FolderStatus.UNAVAILABLE
                }, "availability loss must be reflected in the snapshot")
                assertEquals(SaveIssue.IO, graph.folderSnapshot.value.folder.issue)
                assertTrue(awaitTrue {
                    val cap = graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS)
                    cap is FeatureState.Degraded && cap.reasonCode == ReasonCode.IO_ERROR
                }, "unplugged folder must degrade OFFLINE_DOWNLOADS: ${graph.capabilities.get(FeatureKey.OFFLINE_DOWNLOADS)}")
            } finally {
                assertTrue(graph.shutdown())
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }

    @Test
    fun actualWriteFailuresForGrantAndWithdrawalNeverResurrectConsentAcrossFlushAndRestart() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-tx-graph-profile-")
        val root = tempDir("xmusic-folder-tx-graph-root-")
        try {
            Files.write(root.resolve("keep.webm"), webmBytes("keep"))
            val protector = FakeProtector()
            val graph = createGraph(profile, protector = protector)
            try {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.selectMusicFolder(root)
                assertTrue(awaitTrue { graph.folderSnapshot.value.folder.status == FolderStatus.READY })
                val prefs = filePrefsOf(graph)

                // Failed grant: effective consent reverts, durable "0" stays untouched and a later flush keeps it.
                prefs.writeFailureForTest = { true }
                graph.setFolderNetworkFallback(true)
                val failedGrant = graph.folderSnapshot.value
                assertFalse(failedGrant.folder.networkFallback)
                assertNotNull(failedGrant.notice)
                assertEquals("0", prefs.get(DesktopFolderSettings.KEY_NETWORK))
                assertEquals("0", FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_NETWORK))
                prefs.writeFailureForTest = null
                assertTrue(prefs.flush())
                assertEquals("0", FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_NETWORK))

                // Successful grant, then failed withdrawal: effective consent fails closed immediately even though
                // the durable value still reads "1" until the queued fail-closed revocation is flushed.
                graph.setFolderNetworkFallback(true)
                assertTrue(graph.folderSnapshot.value.folder.networkFallback)
                assertEquals("1", FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_NETWORK))
                prefs.writeFailureForTest = { true }
                graph.setFolderNetworkFallback(false)
                val failedWithdrawal = graph.folderSnapshot.value
                assertFalse(failedWithdrawal.folder.networkFallback, "withdrawal must fail closed")
                assertNotNull(failedWithdrawal.notice)
                assertEquals("1", prefs.get(DesktopFolderSettings.KEY_NETWORK), "durable view stays old until flush")
                assertEquals("1", FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_NETWORK))
                assertTrue(prefs.hasPendingFailClosed(DesktopFolderSettings.KEY_NETWORK))
                prefs.writeFailureForTest = null
                assertTrue(prefs.flush())
                assertEquals("0", FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_NETWORK))
            } finally {
                assertTrue(graph.shutdown())
            }

            val restarted = createGraph(profile, protector = protector)
            try {
                assertEquals(DownloadsInitState.READY, restarted.downloads.awaitInitialized())
                restarted.downloads.awaitIdle()
                assertTrue(awaitTrue {
                    val folder = restarted.folderSnapshot.value.folder
                    folder.status == FolderStatus.READY && !folder.networkFallback
                })
                assertFalse(restarted.folderSnapshot.value.folder.networkFallback)
                assertNull(restarted.folderSnapshot.value.notice)
                assertFalse(restarted.folderSessionOnly)
            } finally {
                assertTrue(restarted.shutdown())
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }

    @Test
    fun pickerRegistrationRevalidatesAfterRegistrationAndCancelsHandleOnCloseBetweenChecks() {
        val gate = DesktopFolderPickerRegistration()
        val attempt = gate.beginAttempt()
        var shutdownChecks = 0
        var shuttingDown = false
        var cancels = 0
        var active = true
        val request = object : DesktopFolderPickerRequest {
            override val isActive: Boolean get() = active
            override fun cancel() {
                cancels++
                active = false
            }
        }
        // First validation (before registration) sees running; second validation (after active is set) sees shutdown.
        val accepted = gate.register(request, attempt) {
            shutdownChecks++
            if (shutdownChecks == 2) shuttingDown = true
            shuttingDown
        }
        assertFalse(accepted, "close-between-check-and-registration must reject the handle")
        assertTrue(shutdownChecks >= 2, "validations must repeat after registration")
        assertEquals(1, cancels, "rejected handle must be cancelled exactly once")
        assertFalse(gate.hasActive())
        assertFalse(gate.isRegistered(request))

        // Serialized invalidation cancels an already registered handle and invalidates its callback generation.
        val liveAttempt = gate.beginAttempt()
        var liveActive = true
        var liveCancels = 0
        val live = object : DesktopFolderPickerRequest {
            override val isActive: Boolean get() = liveActive
            override fun cancel() {
                liveCancels++
                liveActive = false
            }
        }
        assertTrue(gate.register(live, liveAttempt) { false })
        assertTrue(gate.isRegistered(live))
        assertTrue(gate.isCurrent(liveAttempt))
        gate.invalidate()
        assertFalse(gate.isRegistered(live))
        assertFalse(gate.isCurrent(liveAttempt))
        assertEquals(1, liveCancels)
    }

    @Test
    fun orderedSubmitAcceptsWithdrawalAgainstPendingGrant() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-submit-order-profile-")
        val root = tempDir("xmusic-folder-submit-order-root-")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockFirst = AtomicBoolean(true)
        val releaseReturnedTrue = AtomicBoolean(false)
        val observedDiskNetwork = CopyOnWriteArrayList<String?>()
        val prefsFile = profile.resolve("prefs.json")
        try {
            Files.write(root.resolve("keep.webm"), webmBytes("keep"))
            val graph = createGraph(profile, fileSystem = LocalTestMusicFileSystem())
            try {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.selectMusicFolder(root)
                assertTrue(awaitTrue { graph.folderSnapshot.value.folder.status == FolderStatus.READY })
                val gen = graph.folderSnapshot.value.generation
                val prefs = filePrefsOf(graph)
                prefs.beforeWriteSnapshotForTest = {
                    observedDiskNetwork.add(FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
                    if (blockFirst.compareAndSet(true, false)) {
                        entered.countDown()
                        if (release.await(10, TimeUnit.SECONDS)) releaseReturnedTrue.set(true)
                    }
                }
                graph.submitSetFolderNetworkFallback(true, expectedGeneration = gen)
                assertTrue(entered.await(10, TimeUnit.SECONDS))
                assertTrue(graph.folderSnapshot.value.folder.networkFallbackRequested)
                assertFalse(graph.folderSnapshot.value.folder.networkFallback)

                // Withdrawal is submitted synchronously in order while the On persistence write gate is still held.
                val submitStartedNs = System.nanoTime()
                graph.submitSetFolderNetworkFallback(false, expectedGeneration = gen)
                val submitElapsedMs = (System.nanoTime() - submitStartedNs) / 1_000_000L
                assertTrue(
                    submitElapsedMs < 1_000L,
                    "withdrawal submit must not block on held settings write (took ${submitElapsedMs}ms)",
                )
                assertFalse(graph.folderSnapshot.value.folder.networkFallbackRequested)
                assertFalse(graph.folderSnapshot.value.folder.networkFallback)
                assertEquals(
                    "0",
                    FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK),
                    "withdrawal while the On write is held must leave durable consent at 0",
                )

                release.countDown()
                withTimeout(5_000L) { graph.downloads.awaitIdle() }
                assertTrue(
                    releaseReturnedTrue.get(),
                    "On write gate must have been released by release.countDown(), not a 10s timeout",
                )
                assertTrue(
                    observedDiskNetwork.none { it == "1" },
                    "stale grant '1' must never reach disk: observed $observedDiskNetwork",
                )
                assertTrue(awaitTrue {
                    FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK) == "0" &&
                        !graph.folderSnapshot.value.folder.networkFallbackRequested
                })
                assertFalse(graph.folderSnapshot.value.folder.networkFallback)
            } finally {
                release.countDown()
                runCatching { graph.shutdown() }
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun composeFolderOffDuringHeldGrantNeverBlocksUiAndLeavesConsentOff() {
        val previousLang = Lang.current
        Lang.set("ru")
        val profile = tempDir("xmusic-folder-compose-profile-")
        val root = tempDir("xmusic-folder-compose-root-")
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        val blockFirst = AtomicBoolean(true)
        val releaseReturnedTrue = AtomicBoolean(false)
        val offSubmitReturned = AtomicBoolean(false)
        val offSubmitElapsedMs = java.util.concurrent.atomic.AtomicLong(-1L)
        val observedDiskNetwork = CopyOnWriteArrayList<String?>()
        val prefsFile = profile.resolve("prefs.json")
        val graph = createGraph(profile, fileSystem = LocalTestMusicFileSystem())
        try {
            Files.write(root.resolve("keep.webm"), webmBytes("keep"))
            runBlocking {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.selectMusicFolder(root)
                assertTrue(awaitTrue { graph.folderSnapshot.value.folder.status == FolderStatus.READY })
            }
            val prefs = filePrefsOf(graph)
            prefs.beforeWriteSnapshotForTest = {
                observedDiskNetwork.add(FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
                if (blockFirst.compareAndSet(true, false)) {
                    entered.countDown()
                    if (release.await(10, TimeUnit.SECONDS)) releaseReturnedTrue.set(true)
                }
            }
            runDesktopComposeUiTest(width = 900, height = 1800) {
                setContent {
                    XTheme("dark") {
                        CompositionLocalProvider(
                            LocalChrome provides ChromeState(),
                            LocalWindowLayout provides WindowLayout.EXPANDED,
                            LocalUriHandler provides object : UriHandler {
                                override fun openUri(uri: String) = Unit
                            },
                        ) {
                            val snapshotState = graph.folderSnapshot.collectAsState()
                            val snapshot = snapshotState.value
                            Box(Modifier.fillMaxSize()) {
                                SettingsPage(
                                    theme = "dark",
                                    onTheme = {},
                                    quality = Quality.AUTO,
                                    onQuality = {},
                                    version = "test",
                                    developerMode = false,
                                    onDeveloperMode = {},
                                    tab = SettingsTab.DOWNLOADS,
                                    onTab = {},
                                    downloads = graph.downloads,
                                    desktop = DesktopUiBindings(
                                        audio = DesktopAudioUi(),
                                        account = DesktopAccountUi(),
                                        hotkeys = null,
                                        quality = Quality.AUTO,
                                        onQualityChange = {},
                                        onOpenExternalLink = {},
                                        onThemeChanged = {},
                                        folder = DesktopFolderActions(
                                            choose = {},
                                            clear = {},
                                            rescan = {},
                                            setNetworkFallback = { enabled ->
                                                val submitStartedNs = System.nanoTime()
                                                graph.submitSetFolderNetworkFallback(
                                                    enabled,
                                                    expectedGeneration = snapshot.generation,
                                                )
                                                if (!enabled) {
                                                    offSubmitElapsedMs.set(
                                                        (System.nanoTime() - submitStartedNs) / 1_000_000L,
                                                    )
                                                    offSubmitReturned.set(true)
                                                }
                                            },
                                            name = snapshot.folder.name,
                                            status = snapshot.folder.status,
                                            networkFallback = snapshot.folder.networkFallback,
                                            networkFallbackRequested = snapshot.folder.networkFallbackRequested,
                                            issue = snapshot.folder.issue,
                                            sessionOnly = snapshot.sessionOnly,
                                            notice = snapshot.notice,
                                            generation = snapshot.generation,
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                }
                waitForIdle()
                onNodeWithText("Вкл").performClick()
                waitUntil(timeoutMillis = 5_000L) { entered.getCount() == 0L }
                assertTrue(graph.folderSnapshot.value.folder.networkFallbackRequested)
                assertFalse(graph.folderSnapshot.value.folder.networkFallback)

                onNodeWithText("Выкл").performClick()
                waitUntil(timeoutMillis = 5_000L) { offSubmitReturned.get() }
                val clickElapsedMs = offSubmitElapsedMs.get()
                assertTrue(
                    clickElapsedMs in 0L..999L,
                    "Compose Off UI-thread submit blocked for ${clickElapsedMs}ms on held grant persistence",
                )
                assertFalse(graph.folderSnapshot.value.folder.networkFallbackRequested)
                assertFalse(graph.folderSnapshot.value.folder.networkFallback)
                assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))

                release.countDown()
                runBlocking { withTimeout(5_000L) { graph.downloads.awaitIdle() } }
                waitUntil(timeoutMillis = 5_000L) { releaseReturnedTrue.get() }
                assertTrue(
                    observedDiskNetwork.none { it == "1" },
                    "stale Compose grant '1' must never reach disk: observed $observedDiskNetwork",
                )
                assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
                assertFalse(graph.folderSnapshot.value.folder.networkFallbackRequested)
                assertFalse(graph.folderSnapshot.value.folder.networkFallback)
            }
        } finally {
            release.countDown()
            runBlocking { runCatching { graph.shutdown() } }
            deleteRecursively(profile)
            deleteRecursively(root)
            Lang.set(previousLang)
        }
    }

    @OptIn(ExperimentalTestApi::class)
    @Test
    fun productionQueueForwardsRapidOnThenOffFromSameComposition() {
        val previousLang = Lang.current
        Lang.set("ru")
        val profile = tempDir("xmusic-folder-queue-profile-")
        val root = tempDir("xmusic-folder-queue-root-")
        val prefsFile = profile.resolve("prefs.json")
        val graph = createGraph(profile, fileSystem = LocalTestMusicFileSystem())
        val consumerPaused = CompletableDeferred<Unit>()
        val consumerGate = CompletableDeferred<Unit>()
        val commandTrace = CopyOnWriteArrayList<Pair<Boolean, Boolean>>()
        try {
            Files.write(root.resolve("keep.webm"), webmBytes("keep"))
            runBlocking {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.selectMusicFolder(root)
                assertTrue(awaitTrue { graph.folderSnapshot.value.folder.status == FolderStatus.READY })
            }
            graph.folderCommandConsumerPauseForTest = {
                consumerPaused.complete(Unit)
                consumerGate.await()
            }
            runDesktopComposeUiTest(width = 900, height = 1800) {
                setContent {
                    XTheme("dark") {
                        CompositionLocalProvider(
                            LocalChrome provides ChromeState(),
                            LocalWindowLayout provides WindowLayout.EXPANDED,
                            LocalUriHandler provides object : UriHandler {
                                override fun openUri(uri: String) = Unit
                            },
                        ) {
                            val snapshotState = graph.folderSnapshot.collectAsState()
                            val snapshot = snapshotState.value
                            Box(Modifier.fillMaxSize()) {
                                SettingsPage(
                                    theme = "dark",
                                    onTheme = {},
                                    quality = Quality.AUTO,
                                    onQuality = {},
                                    version = "test",
                                    developerMode = false,
                                    onDeveloperMode = {},
                                    tab = SettingsTab.DOWNLOADS,
                                    onTab = {},
                                    downloads = graph.downloads,
                                    desktop = DesktopUiBindings(
                                        audio = DesktopAudioUi(),
                                        account = DesktopAccountUi(),
                                        hotkeys = null,
                                        quality = Quality.AUTO,
                                        onQualityChange = {},
                                        onOpenExternalLink = {},
                                        onThemeChanged = {},
                                        folder = DesktopFolderActions(
                                            choose = {},
                                            clear = {},
                                            rescan = {},
                                            setNetworkFallback = { enabled ->
                                                graph.enqueueFolderCommand {
                                                    graph.submitSetFolderNetworkFallback(
                                                        enabled,
                                                        expectedGeneration = snapshot.generation,
                                                    )
                                                    commandTrace.add(
                                                        enabled to graph.folderSnapshot.value.folder.networkFallbackRequested,
                                                    )
                                                }
                                            },
                                            name = snapshot.folder.name,
                                            status = snapshot.folder.status,
                                            networkFallback = snapshot.folder.networkFallback,
                                            networkFallbackRequested = snapshot.folder.networkFallbackRequested,
                                            issue = snapshot.folder.issue,
                                            sessionOnly = snapshot.sessionOnly,
                                            notice = snapshot.notice,
                                            generation = snapshot.generation,
                                        ),
                                    ),
                                )
                            }
                        }
                    }
                }
                waitForIdle()
                // Hold the graph-owned consumer: both clicks happen against the same false/off composition.
                onNodeWithText("Вкл").performClick()
                waitUntil(timeoutMillis = 5_000L) { consumerPaused.isCompleted }
                onNodeWithText("Выкл").performClick()
                assertFalse(graph.folderSnapshot.value.folder.networkFallbackRequested)
                assertFalse(graph.folderSnapshot.value.folder.networkFallback)

                consumerGate.complete(Unit)
                waitUntil(timeoutMillis = 10_000L) {
                    commandTrace.size >= 2 &&
                        commandTrace[0] == (true to true) &&
                        commandTrace[1] == (false to false) &&
                        FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK) == "0" &&
                        !graph.downloads.folderPublication.value.folder.networkFallback &&
                        !graph.downloads.folderPublication.value.folder.networkFallbackRequested
                }
                val downloadsFolder = graph.downloads.folderPublication.value.folder
                assertFalse(
                    downloadsFolder.networkFallback,
                    "queued On then Off must leave effective consent disabled",
                )
                assertFalse(downloadsFolder.networkFallbackRequested)
                assertEquals(
                    listOf(true to true, false to false),
                    commandTrace.toList(),
                    "both ordered commands must execute with the intermediate On request observable",
                )
                assertEquals("0", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))
            }
        } finally {
            consumerGate.complete(Unit)
            graph.folderCommandConsumerPauseForTest = null
            runBlocking { runCatching { graph.shutdown() } }
            deleteRecursively(profile)
            deleteRecursively(root)
            Lang.set(previousLang)
        }
    }

    @Test
    fun shutdownDrainsAcceptedOffQueuedBehindSuspendedConsumerAndReconstructsRevoked() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-h5-profile-")
        val root = tempDir("xmusic-folder-h5-root-")
        val prefsFile = profile.resolve("prefs.json")
        val fs = LocalTestMusicFileSystem()
        val independent = MemoryFolderRevocationPersistence()
        val graph = createGraph(profile, fileSystem = fs, revocation = independent)
        val consumerPaused = CompletableDeferred<Unit>()
        val consumerGate = CompletableDeferred<Unit>()
        try {
            Files.write(root.resolve("keep.webm"), webmBytes("keep"))
            assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
            graph.selectMusicFolder(root)
            assertTrue(awaitTrue { graph.folderSnapshot.value.folder.status == FolderStatus.READY })
            val gen = graph.folderSnapshot.value.generation
            graph.setFolderNetworkFallback(true, expectedGeneration = gen)
            withTimeout(5_000L) { graph.downloads.awaitIdle() }
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))

            graph.folderCommandConsumerPauseForTest = {
                consumerPaused.complete(Unit)
                consumerGate.await()
            }
            assertTrue(
                graph.enqueueFolderCommand {
                    graph.submitSetFolderNetworkFallback(false, expectedGeneration = gen)
                },
            )
            withTimeout(5_000L) { consumerPaused.await() }
            // Consumer is suspended; shutdown must drain the accepted command itself before rejecting submissions.
            assertTrue(withTimeout(8_000L) { graph.shutdown() }, "shutdown should drain accepted Off and succeed")

            val reconstructed = DesktopFolderSettings(
                FilePrefs(prefsFile),
                FakeProtector(),
                independent,
                access = fs,
            ).load()
            assertEquals(root.toRealPath(), reconstructed.root)
            assertFalse(reconstructed.allowNetwork, "queued Off must survive direct reconstruction after shutdown")
            assertFalse(reconstructed.blocked)
        } finally {
            consumerGate.complete(Unit)
            graph.folderCommandConsumerPauseForTest = null
            runBlocking { runCatching { graph.shutdown() } }
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }

    @Test
    fun shutdownSurfacesUnfinishedWithdrawalWhenDecryptionExceedsBudgetAndEarlyRecoveryApplies() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-h5-decrypt-profile-")
        val root = tempDir("xmusic-folder-h5-decrypt-root-")
        val prefsFile = profile.resolve("prefs.json")
        val fs = LocalTestMusicFileSystem()
        val independent = MemoryFolderRevocationPersistence()
        val protector = FakeProtector()
        val graph = createGraph(profile, protector = protector, fileSystem = fs, revocation = independent)
        val decryptEntered = CountDownLatch(1)
        val releaseDecrypt = CountDownLatch(1)
        val decryptReleased = AtomicBoolean(false)
        try {
            Files.write(root.resolve("keep.webm"), webmBytes("keep"))
            assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
            graph.selectMusicFolder(root)
            assertTrue(awaitTrue { graph.folderSnapshot.value.folder.status == FolderStatus.READY })
            val gen = graph.folderSnapshot.value.generation
            graph.setFolderNetworkFallback(true, expectedGeneration = gen)
            withTimeout(5_000L) { graph.downloads.awaitIdle() }
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))

            protector.unprotectHook = {
                decryptEntered.countDown()
                if (releaseDecrypt.await(10, TimeUnit.SECONDS)) decryptReleased.set(true)
            }
            assertTrue(
                graph.enqueueFolderCommand {
                    graph.submitSetFolderNetworkFallback(false, expectedGeneration = gen)
                },
            )
            assertTrue(decryptEntered.await(10, TimeUnit.SECONDS), "withdrawal should block inside persisted decrypt")
            val marker = profile.resolve(DesktopFolderSettings.REVOCATION_MARKER_FILE)
            assertTrue(Files.exists(marker), "durable revocation recovery must be written before slow decrypt")

            // Shutdown budget expires while decrypt is still blocked; it must report failure to the owner.
            assertFalse(
                withTimeout(10_000L) { graph.shutdown(6_000L) },
                "unfinished revocation must surface as shutdown failure",
            )

            // Direct reconstruction without joining the surviving withdrawal job must still fail closed.
            val reconstructed = DesktopFolderSettings(
                FilePrefs(prefsFile),
                FakeProtector(),
                independent,
                access = fs,
            ).load()
            assertFalse(reconstructed.allowNetwork, "early durable recovery must survive blocked decrypt + shutdown")
            assertFalse(reconstructed.blocked)
        } finally {
            protector.unprotectHook = null
            releaseDecrypt.countDown()
            if (decryptEntered.count == 0L) {
                assertTrue(awaitTrue(2_000L) { decryptReleased.get() }, "decrypt gate must be released by countDown")
            }
            runBlocking { runCatching { withTimeout(5_000L) { graph.downloads.awaitIdle() } } }
            runBlocking { runCatching { graph.shutdown() } }
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }

    @Test
    fun blockedMarkerRecoveryStillCompletesIndependentRevocationBeforeShutdownBudgetExpires() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-h5-marker-block-profile-")
        val root = tempDir("xmusic-folder-h5-marker-block-root-")
        val prefsFile = profile.resolve("prefs.json")
        val fs = LocalTestMusicFileSystem()
        val independent = MemoryFolderRevocationPersistence()
        val graph = createGraph(profile, fileSystem = fs, revocation = independent)
        val markerEntered = CountDownLatch(1)
        val releaseMarker = CountDownLatch(1)
        val markerReleased = AtomicBoolean(false)
        try {
            Files.write(root.resolve("keep.webm"), webmBytes("keep"))
            assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
            graph.selectMusicFolder(root)
            assertTrue(awaitTrue { graph.folderSnapshot.value.folder.status == FolderStatus.READY })
            val gen = graph.folderSnapshot.value.generation
            graph.setFolderNetworkFallback(true, expectedGeneration = gen)
            withTimeout(5_000L) { graph.downloads.awaitIdle() }
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))

            val settings = assertNotNull(graph.folderSettingsForTest)
            settings.revocationMarkerWriteHookForTest = {
                markerEntered.countDown()
                if (releaseMarker.await(10, TimeUnit.SECONDS)) markerReleased.set(true)
            }
            assertTrue(
                graph.enqueueFolderCommand {
                    graph.submitSetFolderNetworkFallback(false, expectedGeneration = gen)
                },
            )
            assertTrue(markerEntered.await(10, TimeUnit.SECONDS), "marker write should block before first persistent change")
            assertTrue(awaitTrue(2_000L) { independent.keys().size == 1 }, "independent revocation must progress past blocked marker")

            assertFalse(
                withTimeout(10_000L) { graph.shutdown(6_000L) },
                "blocked revocation must surface as shutdown failure",
            )

            DesktopFolderSettings.clearSessionRevocationsForTest(prefsFile)
            val reconstructed = DesktopFolderSettings(
                FilePrefs(prefsFile),
                FakeProtector(),
                independent,
                access = fs,
            ).load()
            assertFalse(reconstructed.allowNetwork, "independent revocation must survive with process-local state cleared")
        } finally {
            graph.folderSettingsForTest?.revocationMarkerWriteHookForTest = null
            releaseMarker.countDown()
            if (markerEntered.count == 0L) {
                assertTrue(awaitTrue(2_000L) { markerReleased.get() }, "marker gate must be released by countDown")
            }
            runBlocking { runCatching { withTimeout(5_000L) { graph.downloads.awaitIdle() } } }
            runBlocking { runCatching { graph.shutdown() } }
            DesktopFolderSettings.clearSessionRevocationsForTest(prefsFile)
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }

    @Test
    fun blockedIndependentStoreRecoveryStillPersistsMarkerBeforeShutdownBudgetExpires() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-h5-independent-block-profile-")
        val root = tempDir("xmusic-folder-h5-independent-block-root-")
        val prefsFile = profile.resolve("prefs.json")
        val fs = LocalTestMusicFileSystem()
        val blockEntered = CountDownLatch(1)
        val releaseBlock = CountDownLatch(1)
        val blockReleased = AtomicBoolean(false)
        val blockingIndependent = object : FolderRevocationPersistence {
            override fun read(profileKey: String): FolderRevocationState = FolderRevocationState.NOT_REVOKED
            override fun markRevoked(profileKey: String): Boolean {
                blockEntered.countDown()
                if (releaseBlock.await(10, TimeUnit.SECONDS)) blockReleased.set(true)
                return false
            }
            override fun clearRevoked(profileKey: String): Boolean = true
        }
        val graph = createGraph(profile, fileSystem = fs, revocation = blockingIndependent)
        try {
            Files.write(root.resolve("keep.webm"), webmBytes("keep"))
            assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
            graph.selectMusicFolder(root)
            assertTrue(awaitTrue { graph.folderSnapshot.value.folder.status == FolderStatus.READY })
            val gen = graph.folderSnapshot.value.generation
            graph.setFolderNetworkFallback(true, expectedGeneration = gen)
            withTimeout(5_000L) { graph.downloads.awaitIdle() }
            assertEquals("1", FilePrefs(prefsFile).get(DesktopFolderSettings.KEY_NETWORK))

            assertTrue(
                graph.enqueueFolderCommand {
                    graph.submitSetFolderNetworkFallback(false, expectedGeneration = gen)
                },
            )
            assertTrue(blockEntered.await(10, TimeUnit.SECONDS), "independent revocation should block")
            val marker = profile.resolve(DesktopFolderSettings.REVOCATION_MARKER_FILE)
            assertTrue(awaitTrue(2_000L) { Files.exists(marker) }, "marker must be written past blocked independent store")

            assertFalse(
                withTimeout(10_000L) { graph.shutdown(6_000L) },
                "blocked independent store must surface as shutdown failure",
            )
            DesktopFolderSettings.clearSessionRevocationsForTest(prefsFile)
            val reconstructed = DesktopFolderSettings(
                FilePrefs(prefsFile),
                FakeProtector(),
                MemoryFolderRevocationPersistence(),
                access = fs,
            ).load()
            assertFalse(reconstructed.allowNetwork, "marker/prefs recovery must survive blocked independent store")
        } finally {
            releaseBlock.countDown()
            if (blockEntered.count == 0L) {
                assertTrue(awaitTrue(2_000L) { blockReleased.get() }, "independent gate must be released by countDown")
            }
            runBlocking { runCatching { withTimeout(5_000L) { graph.downloads.awaitIdle() } } }
            runBlocking { runCatching { graph.shutdown() } }
            DesktopFolderSettings.clearSessionRevocationsForTest(prefsFile)
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }

    @Test
    fun delayedTransitionalSnapshotCannotOverwriteCompletedSessionOnlyNotice() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-snapshot-race-profile-")
        val root = tempDir("xmusic-folder-snapshot-race-root-")
        val transitionEntered = CountDownLatch(1)
        val transitionRelease = CountDownLatch(1)
        val transitionReleased = AtomicBoolean(false)
        val staleEntered = CountDownLatch(1)
        val staleRelease = CountDownLatch(1)
        val staleReleased = AtomicBoolean(false)
        val computeCalls = AtomicInteger()
        val staleGateUsed = AtomicBoolean(false)
        val protector = FakeProtector()
        protector.failProtect.set(true)
        try {
            Files.write(root.resolve("keep.webm"), webmBytes("keep"))
            val graph = createGraph(
                profile,
                protector = protector,
                fileSystem = LocalTestMusicFileSystem(),
            )
            graph.beforeFolderTransitionClearForTest = {
                transitionEntered.countDown()
                if (transitionRelease.await(10, TimeUnit.SECONDS)) transitionReleased.set(true)
            }
            graph.afterFolderSnapshotComputeForTest = { snapshot ->
                computeCalls.incrementAndGet()
                if (snapshot.generation > 0L &&
                    snapshot.folder.status == FolderStatus.READY &&
                    !snapshot.sessionOnly &&
                    snapshot.notice == null &&
                    staleGateUsed.compareAndSet(false, true)
                ) {
                    staleEntered.countDown()
                    if (staleRelease.await(10, TimeUnit.SECONDS)) staleReleased.set(true)
                }
            }
            try {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.submitSelectMusicFolder(root)
                assertTrue(
                    transitionEntered.await(10, TimeUnit.SECONDS),
                    "selection completion should reach transition-clear gate",
                )
                assertTrue(
                    staleEntered.await(10, TimeUnit.SECONDS),
                    "folder observer should compute a transitional READY snapshot",
                )

                transitionRelease.countDown()
                assertTrue(
                    awaitTrue(2_000L) {
                        graph.folderSnapshot.value.sessionOnly && graph.folderSnapshot.value.notice != null
                    },
                    "completed session-only notice must publish",
                )
                val callsBeforeRelease = computeCalls.get()
                staleRelease.countDown()
                assertTrue(
                    awaitTrue(2_000L) {
                        computeCalls.get() > callsBeforeRelease ||
                            !graph.folderSnapshot.value.sessionOnly ||
                            graph.folderSnapshot.value.notice == null
                    },
                    "stale computation should either be rejected/retried or publish",
                )
                assertTrue(transitionReleased.get(), "transition-clear gate must be released by countDown")
                assertTrue(staleReleased.get(), "stale snapshot gate must be released by countDown")
                assertTrue(
                    graph.folderSnapshot.value.sessionOnly,
                    "delayed transitional snapshot must not overwrite completed session-only state",
                )
                assertNotNull(
                    graph.folderSnapshot.value.notice,
                    "completed same-generation session-only notice must stay published",
                )
                assertEquals(FolderStatus.READY, graph.folderSnapshot.value.folder.status)
            } finally {
                transitionRelease.countDown()
                staleRelease.countDown()
                graph.beforeFolderTransitionClearForTest = null
                graph.afterFolderSnapshotComputeForTest = null
                runCatching { graph.shutdown() }
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }

    @Test
    fun newerTransitionMarkerSurvivesOlderCompletionClear() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-transition-owner-profile-")
        val rootA = tempDir("xmusic-folder-transition-owner-a-")
        val rootB = tempDir("xmusic-folder-transition-owner-b-")
        val baseFs = LocalTestMusicFileSystem()
        val rootBReal = rootB.toRealPath()
        val bListEntered = CountDownLatch(1)
        val bListRelease = CountDownLatch(1)
        val bListReleased = AtomicBoolean(false)
        val gatedFs = object : MusicFileSystem by baseFs {
            override fun listDirectory(directory: Path): List<String>? {
                if (FolderPathPolicy.samePath(directory, rootBReal)) {
                    bListEntered.countDown()
                    if (bListRelease.await(10, TimeUnit.SECONDS)) bListReleased.set(true)
                }
                return baseFs.listDirectory(directory)
            }
        }
        val oldEntered = CountDownLatch(1)
        val oldRelease = CountDownLatch(1)
        val oldReleased = AtomicBoolean(false)
        val oldHookUsed = AtomicBoolean(false)
        try {
            Files.write(rootA.resolve("a.webm"), webmBytes("a"))
            Files.write(rootB.resolve("b.webm"), webmBytes("b"))
            val graph = createGraph(profile, fileSystem = gatedFs)
            graph.beforeFolderTransitionClearForTest = {
                if (oldHookUsed.compareAndSet(false, true)) {
                    oldEntered.countDown()
                    if (oldRelease.await(10, TimeUnit.SECONDS)) oldReleased.set(true)
                }
            }
            try {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                val oldSelect = launch(Dispatchers.Default) { graph.selectMusicFolder(rootA) }
                assertTrue(oldEntered.await(10, TimeUnit.SECONDS), "old completion should reach clear gate")
                val oldMarker = assertNotNull(graph.folderTransitionMarkerForTest)
                val newSelect = launch(Dispatchers.Default) { graph.selectMusicFolder(rootB) }
                assertTrue(bListEntered.await(10, TimeUnit.SECONDS), "new selection scan should hold marker")
                val newMarker = graph.folderTransitionMarkerForTest
                assertNotNull(newMarker)
                assertTrue(newMarker != oldMarker, "newer selection must install its own marker")

                oldRelease.countDown()
                withTimeout(5_000L) { oldSelect.join() }
                assertTrue(oldReleased.get(), "old transition gate must be released by countDown")
                assertEquals(
                    newMarker,
                    graph.folderTransitionMarkerForTest,
                    "older completion must not clear a newer transition marker",
                )

                bListRelease.countDown()
                withTimeout(5_000L) { newSelect.join() }
                assertTrue(bListReleased.get(), "new scan gate must be released by countDown")
                assertTrue(awaitTrue { graph.folderTransitionMarkerForTest == null })
            } finally {
                oldRelease.countDown()
                bListRelease.countDown()
                graph.beforeFolderTransitionClearForTest = null
                runCatching { graph.shutdown() }
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(rootA)
            deleteRecursively(rootB)
        }
    }

    @Test
    fun failedReplacementDoesNotReactivatePreviousSessionOnlyFolder() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-session-replace-profile-")
        val rootA = tempDir("xmusic-folder-session-replace-a-")
        try {
            Files.write(rootA.resolve("a.webm"), webmBytes("a"))
            val protector = FakeProtector()
            protector.failProtect.set(true)
            val graph = createGraph(profile, protector = protector)
            try {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.selectMusicFolder(rootA)
                assertTrue(awaitTrue {
                    val f = graph.folderSnapshot.value.folder
                    f.status == FolderStatus.READY && f.name == rootA.toRealPath().fileName.toString()
                })
                assertTrue(graph.folderSessionOnly)
                val nameA = graph.folderSnapshot.value.folder.name

                val missingB = profile.resolve("missing-replacement-root")
                graph.selectMusicFolder(missingB)
                val failed = graph.folderSnapshot.value.folder
                assertEquals(FolderStatus.UNAVAILABLE, failed.status)
                assertEquals(missingB.fileName.toString(), failed.name)
                assertEquals(SaveIssue.INVALID, failed.issue)
                assertTrue(failed.name != nameA, "session-only A must not be reactivated under B's generation")
                assertFalse(failed.networkFallback)
                assertFalse(failed.networkFallbackRequested)

                // Pending/subsequent grants for the failed replacement are rejected.
                graph.setFolderNetworkFallback(true)
                assertFalse(graph.folderSnapshot.value.folder.networkFallback)
                assertFalse(graph.folderSnapshot.value.folder.networkFallbackRequested)
            } finally {
                assertTrue(graph.shutdown())
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(rootA)
        }
    }

    @Test
    fun failedWithdrawalStaysRevokedAcrossRestartWithoutAnySuccessfulPrefsFlush() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-revoke-restart-")
        val root = tempDir("xmusic-folder-revoke-restart-root-")
        try {
            Files.write(root.resolve("keep.webm"), webmBytes("keep"))
            val protector = FakeProtector()
            val graph = createGraph(profile, protector = protector)
            try {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.selectMusicFolder(root)
                assertTrue(awaitTrue { graph.folderSnapshot.value.folder.status == FolderStatus.READY })
                val gen = graph.folderSnapshot.value.generation
                graph.setFolderNetworkFallback(true, expectedGeneration = gen)
                assertTrue(graph.folderSnapshot.value.folder.networkFallback)
                assertEquals("1", FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_NETWORK))

                val prefs = filePrefsOf(graph)
                prefs.writeFailureForTest = { true }
                graph.setFolderNetworkFallback(false, expectedGeneration = gen)
                assertFalse(graph.folderSnapshot.value.folder.networkFallback)
                assertTrue(prefs.hasPendingFailClosed(DesktopFolderSettings.KEY_NETWORK))
                // Shutdown's prefs flush also fails: no successful flush ever happens before restart.
            } finally {
                // Deliberately failing prefs flush makes shutdown report false; the disk still keeps "1".
                graph.shutdown()
            }
            assertEquals("1", FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_NETWORK))
            val restarted = createGraph(profile, protector = protector)
            try {
                assertEquals(DownloadsInitState.READY, restarted.downloads.awaitInitialized())
                restarted.downloads.awaitIdle()
                assertTrue(awaitTrue {
                    val folder = restarted.folderSnapshot.value.folder
                    folder.status == FolderStatus.READY && !folder.networkFallback
                })
                assertFalse(restarted.folderSnapshot.value.folder.networkFallback)
                assertFalse(restarted.folderSnapshot.value.sessionOnly)
            } finally {
                assertTrue(restarted.shutdown())
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(root)
        }
    }

    @Test
    fun staleClearGenerationIsRejectedAndDoesNotDisconnectCurrentFolder() = runBlocking<Unit> {
        val profile = tempDir("xmusic-folder-stale-clear-profile-")
        val rootA = tempDir("xmusic-folder-stale-clear-a-")
        val rootB = tempDir("xmusic-folder-stale-clear-b-")
        try {
            Files.write(rootA.resolve("a.webm"), webmBytes("a"))
            Files.write(rootB.resolve("b.webm"), webmBytes("b"))
            val nameB = rootB.toRealPath().fileName.toString()
            val protector = FakeProtector()
            val graph = createGraph(profile, protector = protector)
            try {
                assertEquals(DownloadsInitState.READY, graph.downloads.awaitInitialized())
                graph.selectMusicFolder(rootA)
                assertTrue(awaitTrue { graph.folderSnapshot.value.folder.status == FolderStatus.READY })
                val genA = graph.folderSnapshot.value.generation
                graph.selectMusicFolder(rootB)
                assertTrue(awaitTrue {
                    val f = graph.folderSnapshot.value.folder
                    f.status == FolderStatus.READY && f.name == nameB
                })
                val genB = graph.folderSnapshot.value.generation
                assertTrue(genB > genA)
                // Every stale-generation mutation is rejected before touching state/settings.
                graph.selectMusicFolder(rootA, expectedGeneration = genA)
                graph.rescanMusicFolder(expectedGeneration = genA)
                graph.setFolderNetworkFallback(true, expectedGeneration = genA)
                graph.clearMusicFolder(expectedGeneration = genA)
                val now = graph.folderSnapshot.value
                assertEquals(genB, now.generation)
                assertEquals(FolderStatus.READY, now.folder.status)
                assertEquals(nameB, now.folder.name)
                assertFalse(now.folder.networkFallback)
                assertNotNull(FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_FOLDER))
                assertEquals("0", FilePrefs(profile.resolve("prefs.json")).get(DesktopFolderSettings.KEY_NETWORK))
            } finally {
                assertTrue(graph.shutdown())
            }
            val restarted = createGraph(profile, protector = protector)
            try {
                assertEquals(DownloadsInitState.READY, restarted.downloads.awaitInitialized())
                restarted.downloads.awaitIdle()
                assertTrue(awaitTrue {
                    val f = restarted.folderSnapshot.value.folder
                    f.status == FolderStatus.READY && f.name == nameB
                })
            } finally {
                assertTrue(restarted.shutdown())
            }
        } finally {
            deleteRecursively(profile)
            deleteRecursively(rootA)
            deleteRecursively(rootB)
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
                DesktopFolderSettings(prefs, FakeProtector(), MemoryFolderRevocationPersistence()).save(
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
