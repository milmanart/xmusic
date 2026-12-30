package win.milmanart.xmusic.desktop.discord

import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.desktop.DesktopConnectConfig
import win.milmanart.xmusic.desktop.DesktopFolderPicker
import win.milmanart.xmusic.desktop.DesktopFolderPickerRequest
import win.milmanart.xmusic.desktop.DesktopGraph
import win.milmanart.xmusic.desktop.DesktopIntegration
import win.milmanart.xmusic.desktop.DesktopJsSolver
import win.milmanart.xmusic.desktop.DesktopOs
import win.milmanart.xmusic.desktop.DesktopProfile
import win.milmanart.xmusic.desktop.FilePrefs
import win.milmanart.xmusic.desktop.InMemorySecretStore
import win.milmanart.xmusic.desktop.PowerEventMonitor
import win.milmanart.xmusic.desktop.SecretProtector
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.Load
import win.milmanart.xmusic.player.PlayerUi
import win.milmanart.xmusic.player.Progress
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopDiscordGraphTest {
    private class FixedClock(
        override val utcMs: Long = 1_700_000_000_000L,
        override val monoMs: Long = 100_000L,
    ) : DiscordClock

    private class FakeProtector : SecretProtector {
        val failProtect = AtomicBoolean(false)
        val protectCalls = AtomicInteger()
        val unprotectCalls = AtomicInteger()
        @Volatile var lastEntropy: ByteArray? = null
        @Volatile var lastDescription: String? = null

        override fun protect(plain: ByteArray, entropy: ByteArray, description: String): ByteArray {
            protectCalls.incrementAndGet()
            lastEntropy = entropy.copyOf()
            lastDescription = description
            if (failProtect.get()) throw IllegalStateException("simulated protector failure")
            val key = MessageDigest.getInstance("SHA-256").digest(entropy)
            val out = ByteArray(MAGIC.size + plain.size + TAG)
            MAGIC.copyInto(out)
            for (i in plain.indices) {
                out[MAGIC.size + i] = (plain[i].toInt() xor key[i % key.size].toInt()).toByte()
            }
            val tag = plain.fold(0x1F123BB5) { acc, b -> (acc * 31) xor (b.toInt() and 0xFF) }
            for (i in 0 until TAG) out[MAGIC.size + plain.size + i] = (tag shr (8 * i)).toByte()
            return out
        }

        override fun unprotect(blob: ByteArray, entropy: ByteArray): ByteArray {
            unprotectCalls.incrementAndGet()
            if (blob.size < MAGIC.size + TAG || !blob.copyOfRange(0, MAGIC.size).contentEquals(MAGIC)) {
                throw IllegalArgumentException("bad blob")
            }
            val key = MessageDigest.getInstance("SHA-256").digest(entropy)
            val size = blob.size - MAGIC.size - TAG
            val body = blob.copyOfRange(MAGIC.size, MAGIC.size + size)
            for (i in body.indices) body[i] = (body[i].toInt() xor key[i % key.size].toInt()).toByte()
            val expected = body.fold(0x1F123BB5) { acc, b -> (acc * 31) xor (b.toInt() and 0xFF) }
            var actual = 0
            for (i in 0 until TAG) actual = actual or ((blob[MAGIC.size + size + i].toInt() and 0xFF) shl (8 * i))
            if (actual != expected) throw IllegalArgumentException("bad tag")
            return body
        }

        companion object {
            private val MAGIC = "FAKE1".toByteArray(Charsets.US_ASCII)
            private const val TAG = 4
        }
    }

    private class FakePublisher : DiscordRpcPublisherPort {
        private val _state = MutableStateFlow(DiscordRpcPublisherState())
        override val state: StateFlow<DiscordRpcPublisherState> = _state
        val calls = java.util.concurrent.CopyOnWriteArrayList<String>()
        @Volatile var lastSample: DiscordPlaybackSample? = null
        @Volatile var shutDown = false
        @Volatile var nextWake: Long? = null
        @Volatile var playbackEntered: CountDownLatch? = null
        @Volatile var blockPlayback: CountDownLatch? = null
        @Volatile var blockSuspend: CountDownLatch? = null
        @Volatile var throwOnOptOut: Boolean = false
        @Volatile var selectedPipe: Int? = null
        @Volatile var automaticRoutingConfirmed: Boolean = false

        override fun setOptIn(enabled: Boolean) {
            calls += "setOptIn:$enabled"
            if (!enabled && throwOnOptOut) throw IllegalStateException("opt-out-boom")
            _state.value = _state.value.copy(
                status = if (enabled) DiscordRpcStatus.CLEARED else DiscordRpcStatus.OFF,
                pipeIndex = if (enabled) _state.value.pipeIndex else null,
            )
        }

        override fun setClientId(raw: String?) {
            calls += "setClientId:${raw.orEmpty()}"
            val validation = DiscordPolicy.validatePrefAppId(raw)
            _state.value = _state.value.copy(
                effectiveClientId = if (validation.ok) validation.id else null,
            )
        }

        override fun setFocusBadgeRequested(enabled: Boolean) {
            calls += "setFocusBadgeRequested:$enabled"
        }

        override fun setPipeSelection(selectedPipeIndex: Int?, automaticRoutingConfirmed: Boolean) {
            calls += "setPipeSelection:${selectedPipeIndex ?: "auto"}:$automaticRoutingConfirmed"
            selectedPipe = selectedPipeIndex
            this.automaticRoutingConfirmed = automaticRoutingConfirmed
        }

        override fun setSelectedHostInstallPath(path: String?) {
            calls += "setSelectedHostInstallPath:${path ?: "null"}"
        }

        override fun onPlayback(sample: DiscordPlaybackSample?) {
            calls += "onPlayback"
            playbackEntered?.countDown()
            blockPlayback?.await(10, TimeUnit.SECONDS)
            lastSample = sample
            _state.value = _state.value.copy(status = DiscordRpcStatus.SENT, pipeIndex = 0)
        }

        override fun onPause() {
            calls += "onPause"
            _state.value = _state.value.copy(status = DiscordRpcStatus.CLEARED)
        }

        override fun onStop() {
            calls += "onStop"
            _state.value = _state.value.copy(status = DiscordRpcStatus.CLEARED)
        }

        override fun onRemoteTakeover() {
            calls += "onRemoteTakeover"
            _state.value = _state.value.copy(status = DiscordRpcStatus.CLEARED)
        }

        override fun onSuspend() {
            calls += "onSuspend"
            blockSuspend?.await(10, TimeUnit.SECONDS)
            _state.value = _state.value.copy(status = DiscordRpcStatus.CLEARED)
        }

        override fun onResume() {
            calls += "onResume"
            _state.value = _state.value.copy(status = DiscordRpcStatus.CLEARED)
        }

        override fun retry() {
            calls += "retry"
        }

        override fun pump() {
            calls += "pump"
        }

        override fun nextWakeDelayMs(): Long? = nextWake

        override fun shutdown() {
            calls += "shutdown"
            shutDown = true
            _state.value = DiscordRpcPublisherState(
                status = DiscordRpcStatus.OFF,
                pipeIndex = null,
                effectiveClientId = _state.value.effectiveClientId,
            )
        }
    }

    private class FakeController : DesktopDiscordController {
        private val _state = MutableStateFlow(
            DesktopDiscordState(
                availability = DesktopDiscordAvailability.AVAILABLE,
                rpcEffectiveClientId = DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            ),
        )
        override val state: StateFlow<DesktopDiscordState> = _state
        val events = Collections.synchronizedList(ArrayList<String>())
        val playbackCalls = AtomicInteger()
        val refreshCalls = AtomicInteger()
        val suspends = AtomicInteger()
        val resumes = AtomicInteger()
        val closes = AtomicInteger()
        val fences = AtomicInteger()

        override suspend fun refresh(): DiscordInventory? {
            refreshCalls.incrementAndGet()
            return null
        }

        override fun onPlaybackState(snapshot: DiscordPlaybackSnapshot) {
            playbackCalls.incrementAndGet()
            events += "playback"
        }

        override fun onSuspend() {
            suspends.incrementAndGet()
            events += "suspend"
        }

        override fun onResume() {
            resumes.incrementAndGet()
            events += "resume"
        }

        override fun retryRpc() {
            events += "retry"
        }
        override fun fenceShutdown() {
            fences.incrementAndGet()
            events += "fence"
        }

        override fun setEnabled(enabled: Boolean) = Unit
        override fun setClientId(raw: String) = Unit
        override fun setShowInstrumental(enabled: Boolean) = Unit
        override fun setKeepCustomStatus(enabled: Boolean) = Unit
        override fun setVencordFilterDesired(enabled: Boolean) = Unit
        override fun setPhoecordFilterDesired(enabled: Boolean) = Unit
        override fun chooseVencordCheckout() = Unit
        override fun clearVencordCheckout() = Unit

        override suspend fun close() {
            closes.incrementAndGet()
            events += "close"
        }
    }

    private class FakeFolderPickerRequest : DesktopFolderPickerRequest {
        @Volatile var active = true
        @Volatile var cancelled = false
        val cancelCalls = AtomicInteger()
        override val isActive: Boolean get() = active
        override fun cancel() {
            cancelCalls.incrementAndGet()
            cancelled = true
            active = false
        }
    }

    private class FakeFolderPicker : DesktopFolderPicker {
        val requests = Collections.synchronizedList(ArrayList<FakeFolderPickerRequest>())
        @Volatile var callback: ((Path?) -> Unit)? = null
        @Volatile var beforeReturn: (() -> Unit)? = null
        override fun open(title: String, onResult: (Path?) -> Unit): DesktopFolderPickerRequest? {
            callback = onResult
            val request = FakeFolderPickerRequest()
            requests.add(request)
            beforeReturn?.invoke()
            return request
        }
    }

    private class FakeEngine : AudioEngine {
        override val version: String = "discord-test-engine"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no audio")
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus =
            EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0, -1)
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
    }

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-discord-graph-")

    private fun deleteRecursively(root: Path) {
        if (!Files.exists(root)) return
        runCatching {
            Files.walk(root).use { stream ->
                stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
            }
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 4_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(20)
        }
        return condition()
    }

    private suspend fun awaitCall(pub: FakePublisher, call: String, count: Int = 1, timeoutMs: Long = 4_000L) {
        assertTrue(
            awaitTrue(timeoutMs) { pub.calls.count { it == call } >= count },
            "expected $call x$count, got ${pub.calls}",
        )
    }

    private suspend fun awaitLast(pub: FakePublisher, call: String, timeoutMs: Long = 4_000L) {
        assertTrue(
            awaitTrue(timeoutMs) { pub.calls.lastOrNull() == call },
            "expected last $call, got ${pub.calls}",
        )
    }

    private fun emptyInventory(revision: Long): DiscordInventory = DiscordInventory(
        revision = revision,
        checkedAtUtcMs = 1_700_000_000_000L,
        durationMs = 0L,
        completeness = DiscordCompleteness.COMPLETE,
    )

    private fun newService(
        profileDir: Path,
        prefs: FilePrefs,
        protector: SecretProtector = FakeProtector(),
        picker: (String) -> Path? = { null },
        publisherFactory: (DiscordPublisherConfig) -> DiscordRpcPublisherPort = { FakePublisher() },
        scanner: (Long) -> DiscordInventory = { revision -> emptyInventory(revision) },
        scannerCheckouts: MutableList<Path?>? = null,
        clock: DiscordClock = FixedClock(),
        ioDispatcher: CoroutineDispatcher = Dispatchers.Unconfined,
        folderPicker: DesktopFolderPicker? = null,
    ): DesktopDiscordService {
        val fs = RealDiscordFileSystem()
        val roots = DiscordRoots(
            localAppData = profileDir.resolve("Local"),
            roamingAppData = profileDir.resolve("Roaming"),
            profileDir = profileDir,
        )
        val mutex = InMemoryDiscordMutex()
        return DesktopDiscordService(
            profileDir = profileDir,
            prefs = prefs,
            roots = roots,
            scannerProvider = { checkout ->
                scannerCheckouts?.add(checkout)
                DiscordScannerPort { revision -> scanner(revision) }
            },
            vencordManager = DiscordVencordManager(roots, fs, mutex, clock),
            phoecordManager = DiscordPhoeCordManager(roots, fs, mutex, clock),
            protector = protector,
            picker = picker,
            publisherFactory = publisherFactory,
            clock = clock,
            fs = fs,
            runtimeAvailable = true,
            externalScope = null,
            ioDispatcher = ioDispatcher,
            folderPicker = folderPicker,
        )
    }

    private fun createCheckout(base: Path, name: String = "vencord-checkout"): Path {
        val co = base.resolve(name)
        Files.createDirectories(co.resolve("src").resolve("plugins"))
        Files.createDirectories(co.resolve("scripts").resolve("build"))
        Files.writeString(co.resolve("package.json"), """{"name":"vencord","version":"1.0.0"}""")
        Files.writeString(co.resolve("pnpm-lock.yaml"), "lockfileVersion: '9.0'\n")
        return co
    }

    private fun testSong(): Song = Song(
        videoId = "dQw4w9WgXcQ",
        title = "Test Track",
        artists = listOf("Test Artist"),
        artistIds = listOf("UC" + "a".repeat(22)),
        durationMs = 200_000L,
        thumb = "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
        album = "Test Album",
        albumId = "MPREb_abcdef",
    )

    private fun playingSnapshot(progress: Progress = Progress(positionMs = 1_000L, durationMs = 200_000L, seekRevision = 1L)) =
        DiscordPlaybackSnapshot(
            ui = PlayerUi(
                queue = listOf(testSong()),
                index = 0,
                playing = true,
                wantPlay = true,
                load = Load.Idle,
            ),
            progress = progress,
            remoteActive = false,
        )

    @Test
    fun smokeGraphUsesNoopDiscordWithZeroDiscordProbesOrSecretAccess() = runBlocking<Unit> {
        val dir = tempDir()
        val protectorCalls = AtomicInteger()
        val factoryCalls = AtomicInteger()
        val pickerCalls = AtomicInteger()
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(dir))
            prefs.put(DesktopDiscordService.KEY_ENABLED, "1")
            prefs.put(DesktopDiscordService.KEY_VENCORD_CHECKOUT, "!!!not-a-valid-blob!!!")
            val throwingProtector = object : SecretProtector {
                override fun protect(plain: ByteArray, entropy: ByteArray, description: String): ByteArray {
                    protectorCalls.incrementAndGet()
                    throw AssertionError("smoke must not touch OS secrets")
                }

                override fun unprotect(blob: ByteArray, entropy: ByteArray): ByteArray {
                    protectorCalls.incrementAndGet()
                    throw AssertionError("smoke must not touch OS secrets")
                }
            }
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                smoke = true,
                discordOs = DesktopOs.WINDOWS,
                discordSecretProtector = throwingProtector,
                discordFolderPicker = {
                    pickerCalls.incrementAndGet()
                    error("smoke must not open the Discord checkout picker")
                },
                discordServiceFactory = {
                    factoryCalls.incrementAndGet()
                    error("smoke must not construct the Windows Discord service")
                },
            )
            try {
                assertFalse(graph.discord.runtimeAvailable)
                assertEquals(DesktopDiscordAvailability.SMOKE, graph.discord.state.value.availability)
                assertNull(graph.discord.refresh())
                graph.discord.onPlaybackState(playingSnapshot())
                graph.discord.setEnabled(true)
                graph.discord.setClientId("123456789")
                graph.discord.setShowInstrumental(false)
                graph.discord.setKeepCustomStatus(false)
                graph.discord.setVencordFilterDesired(true)
                graph.discord.setPhoecordFilterDesired(true)
                graph.discord.retryRpc()
                graph.discord.onSuspend()
                graph.discord.onResume()
                graph.discord.chooseVencordCheckout()
                graph.discord.clearVencordCheckout()
            } finally {
                assertTrue(graph.shutdown())
            }
            assertEquals(0, protectorCalls.get())
            assertEquals(0, factoryCalls.get())
            assertEquals(0, pickerCalls.get())
            val after = FilePrefs(DesktopProfile.prefsFile(dir))
            assertEquals("1", after.get(DesktopDiscordService.KEY_ENABLED))
            assertEquals("!!!not-a-valid-blob!!!", after.get(DesktopDiscordService.KEY_VENCORD_CHECKOUT))
            assertNull(after.get(DesktopDiscordService.KEY_CLIENT_ID))
            assertNull(after.get(DesktopDiscordService.KEY_FILTER_VENCORD))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun nonWindowsGraphUsesNoopDiscordAndWritesNoPrefs() = runBlocking<Unit> {
        val dir = tempDir()
        val protectorCalls = AtomicInteger()
        val factoryCalls = AtomicInteger()
        val pickerCalls = AtomicInteger()
        try {
            val throwingProtector = object : SecretProtector {
                override fun protect(plain: ByteArray, entropy: ByteArray, description: String): ByteArray {
                    protectorCalls.incrementAndGet()
                    throw AssertionError("non-Windows must not touch OS secrets")
                }

                override fun unprotect(blob: ByteArray, entropy: ByteArray): ByteArray {
                    protectorCalls.incrementAndGet()
                    throw AssertionError("non-Windows must not touch OS secrets")
                }
            }
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { InMemorySecretStore() },
                smoke = false,
                discordOs = DesktopOs.OTHER,
                discordSecretProtector = throwingProtector,
                discordFolderPicker = {
                    pickerCalls.incrementAndGet()
                    error("non-Windows must not open the Discord checkout picker")
                },
                discordServiceFactory = {
                    factoryCalls.incrementAndGet()
                    error("non-Windows must not construct the Discord service")
                },
            )
            try {
                assertFalse(graph.discord.runtimeAvailable)
                assertEquals(
                    DesktopDiscordAvailability.UNSUPPORTED_PLATFORM,
                    graph.discord.state.value.availability,
                )
                assertNull(graph.discord.refresh())
                graph.discord.setEnabled(true)
                graph.discord.chooseVencordCheckout()
                graph.discord.onPlaybackState(playingSnapshot())
            } finally {
                assertTrue(graph.shutdown())
            }
            assertEquals(0, protectorCalls.get())
            assertEquals(0, factoryCalls.get())
            assertEquals(0, pickerCalls.get())
            val after = FilePrefs(DesktopProfile.prefsFile(dir))
            assertNull(after.get(DesktopDiscordService.KEY_ENABLED))
            assertNull(after.get(DesktopDiscordService.KEY_VENCORD_CHECKOUT))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun graphWiresDiscordObserverSuspendResumeAndShutdownCleanup() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val controller = FakeController()
            var onSuspend: (() -> Unit)? = null
            var onResume: (() -> Unit)? = null
            val monitor = object : PowerEventMonitor {
                @Volatile private var running = false
                override val isSupported: Boolean get() = running
                override fun start(onSuspendCb: () -> Unit, onResumeCb: () -> Unit): Boolean {
                    onSuspend = onSuspendCb
                    onResume = onResumeCb
                    running = true
                    return true
                }

                override fun stop() {
                    running = false
                }
            }
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { InMemorySecretStore() },
                integrationFactory = { DesktopIntegration(powerEvents = monitor) },
                discordOs = DesktopOs.WINDOWS,
                discordSecretProtector = FakeProtector(),
                discordServiceFactory = { controller },
            )
            try {
                assertTrue(graph.discord === controller)
                assertTrue(awaitTrue { controller.playbackCalls.get() >= 1 }, "graph must feed playback snapshots")
                val suspendCb = assertNotNull(onSuspend)
                val resumeCb = assertNotNull(onResume)
                suspendCb.invoke()
                assertEquals(1, controller.suspends.get())
                resumeCb.invoke()
                assertEquals(1, controller.resumes.get())
                suspendCb.invoke()
                assertEquals(2, controller.suspends.get())
            } finally {
                assertTrue(graph.shutdown())
            }
            assertEquals(1, controller.closes.get())
            assertTrue(controller.fences.get() >= 1, "graph shutdown must fence Discord at the start")
            assertEquals(0, controller.refreshCalls.get())
            assertTrue(graph.shutdownBlocking())
            assertEquals(1, controller.closes.get(), "discord close must be idempotent")
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun createFailureUnwindsDiscordServiceExactlyOnce() {
        val dir = tempDir()
        try {
            val controller = FakeController()
            val boom = assertFailsWith<IllegalStateException> {
                DesktopGraph.create(
                    profileDir = dir,
                    audioEngineFactory = { FakeEngine() },
                    connectConfig = DesktopConnectConfig.Disabled,
                    solverFactory = { DesktopJsSolver(denoPath = null) },
                    youtubeSecretsFactory = { InMemorySecretStore() },
                    discordOs = DesktopOs.WINDOWS,
                    discordSecretProtector = FakeProtector(),
                    discordServiceFactory = { controller },
                    innerTubeFactory = { _, _, _ -> throw IllegalStateException("inner-tube-boom") },
                )
            }
            assertEquals("inner-tube-boom", boom.message)
            assertEquals(1, controller.closes.get())
            assertTrue(controller.events.contains("close"))
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun preferencesDefaultsPersistAcrossRestartAndInvalidClientIdFailsClosed() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val scannerCalls = AtomicInteger()
            val publisherCreations = AtomicInteger()
            val protector = FakeProtector()
            val service = newService(
                profile,
                prefs,
                protector,
                publisherFactory = {
                    publisherCreations.incrementAndGet()
                    FakePublisher()
                },
                scanner = { revision ->
                    scannerCalls.incrementAndGet()
                    emptyInventory(revision)
                },
            )
            val initial = service.state.value
            assertFalse(initial.enabled)
            assertEquals("", initial.clientIdInput)
            assertTrue(initial.clientIdValid)
            assertEquals(DiscordPolicy.BUNDLED_XMUSIC_APP_ID, initial.effectiveClientId)
            assertTrue(initial.showInstrumental)
            assertTrue(initial.keepCustomStatus)
            assertFalse(initial.vencordFilterDesired)
            assertFalse(initial.phoecordFilterDesired)
            assertEquals(DiscordRpcStatus.OFF, initial.rpcStatus)
            assertNull(initial.inventory)
            assertEquals(0, scannerCalls.get())
            assertEquals(0, publisherCreations.get())
            assertEquals(0, protector.unprotectCalls.get())

            service.setShowInstrumental(false)
            service.setKeepCustomStatus(false)
            service.setVencordFilterDesired(true)
            service.setPhoecordFilterDesired(true)
            service.setClientId("  1234567890123456789  ")
            assertEquals("0", prefs.get(DesktopDiscordService.KEY_SHOW_INSTRUMENTAL))
            assertEquals("0", prefs.get(DesktopDiscordService.KEY_KEEP_CUSTOM_STATUS))
            assertEquals("1", prefs.get(DesktopDiscordService.KEY_FILTER_VENCORD))
            assertEquals("1", prefs.get(DesktopDiscordService.KEY_FILTER_PHOECORD))
            assertEquals("1234567890123456789", prefs.get(DesktopDiscordService.KEY_CLIENT_ID))
            assertEquals("1234567890123456789", service.state.value.effectiveClientId)
            service.close()

            val prefs2 = FilePrefs(DesktopProfile.prefsFile(profile))
            val service2 = newService(
                profile,
                prefs2,
                protector,
                publisherFactory = {
                    publisherCreations.incrementAndGet()
                    FakePublisher()
                },
            )
            try {
                val restored = service2.state.value
                assertFalse(restored.showInstrumental)
                assertFalse(restored.keepCustomStatus)
                assertTrue(restored.vencordFilterDesired)
                assertTrue(restored.phoecordFilterDesired)
                assertEquals("1234567890123456789", restored.clientIdInput)
                assertEquals("1234567890123456789", restored.effectiveClientId)
                assertTrue(restored.clientIdValid)
                assertFalse(restored.enabled)
                assertEquals(0, publisherCreations.get(), "disabled default never creates a publisher")

                service2.setEnabled(true)
                assertEquals(1, publisherCreations.get())
                assertEquals("1", prefs2.get(DesktopDiscordService.KEY_ENABLED))
                assertTrue(service2.state.value.enabled)

                // Invalid overrides persist fail-closed, never switch to a new ID and clear/close any publisher.
                val beforeInvalid = service2.state.value
                for (bad in listOf("0", "01", "١٢٣", "1576693200893120772x", "18446744073709551616", "-1")) {
                    service2.setClientId(bad)
                    val st = service2.state.value
                    assertFalse(st.clientIdValid, "must reject '$bad'")
                    assertNull(st.effectiveClientId)
                    assertNull(st.rpcEffectiveClientId)
                    assertEquals(DiscordRpcStatus.INVALID_ID, st.rpcStatus)
                    assertEquals(DesktopDiscordService.INVALID_CLIENT_ID_MARKER, prefs2.get(DesktopDiscordService.KEY_CLIENT_ID))
                    assertEquals(DesktopDiscordService.INVALID_CLIENT_ID_MARKER, st.clientIdInput)
                }
                assertEquals(1, publisherCreations.get())
                assertEquals(DiscordRpcStatus.INVALID_ID, service2.state.value.rpcStatus)
                // The invalid override remains fail-closed across a restart (no publisher under the stale valid ID).
                val invalidRestartCreations = AtomicInteger()
                val invalidRestart = newService(
                    profile,
                    FilePrefs(DesktopProfile.prefsFile(profile)),
                    protector,
                    publisherFactory = {
                        invalidRestartCreations.incrementAndGet()
                        FakePublisher()
                    },
                )
                try {
                    val st = invalidRestart.state.value
                    assertTrue(st.enabled)
                    assertFalse(st.clientIdValid)
                    assertNull(st.effectiveClientId)
                    assertEquals(DiscordRpcStatus.INVALID_ID, st.rpcStatus)
                    assertEquals(DesktopDiscordService.INVALID_CLIENT_ID_MARKER, st.clientIdInput)
                    assertEquals(0, invalidRestartCreations.get())
                } finally {
                    invalidRestart.close()
                }

                // Valid overrides persist and recreate the opted-in publisher.
                service2.setClientId(DiscordPolicy.MAX_UINT64_STR)
                assertTrue(service2.state.value.clientIdValid)
                assertEquals(DiscordPolicy.MAX_UINT64_STR, prefs2.get(DesktopDiscordService.KEY_CLIENT_ID))
                assertEquals(DiscordPolicy.MAX_UINT64_STR, service2.state.value.effectiveClientId)
                assertEquals(2, publisherCreations.get())
                assertEquals(beforeInvalid.enabled, service2.state.value.enabled)

                // Blank resolves to the bundled ID and stores the empty default preference.
                service2.setClientId("   ")
                assertTrue(service2.state.value.clientIdValid)
                assertEquals("", prefs2.get(DesktopDiscordService.KEY_CLIENT_ID))
                assertEquals(DiscordPolicy.BUNDLED_XMUSIC_APP_ID, service2.state.value.effectiveClientId)
                assertEquals(2, publisherCreations.get(), "valid ID changes reuse the recreated opted-in publisher")
            } finally {
                service2.close()
            }

            // A malformed persisted override is fail-closed at startup: no publisher is created.
            val badPrefs = FilePrefs(profile.resolve("bad-prefs.json"))
            badPrefs.put(DesktopDiscordService.KEY_ENABLED, "1")
            badPrefs.put(DesktopDiscordService.KEY_CLIENT_ID, "01")
            val badCreations = AtomicInteger()
            val badService = newService(
                profile,
                badPrefs,
                protector,
                publisherFactory = {
                    badCreations.incrementAndGet()
                    FakePublisher()
                },
            )
            try {
                val state = badService.state.value
                assertFalse(state.clientIdValid)
                assertNull(state.effectiveClientId)
                assertTrue(state.enabled)
                assertEquals(DiscordRpcStatus.INVALID_ID, state.rpcStatus)
                assertEquals(0, badCreations.get())
                assertEquals("01", badPrefs.get(DesktopDiscordService.KEY_CLIENT_ID))
            } finally {
                badService.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun disabledRpcNeverConstructsPublisherOrRecordsCalls() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val creations = AtomicInteger()
            val service = newService(
                profile,
                prefs,
                publisherFactory = {
                    creations.incrementAndGet()
                    FakePublisher()
                },
            )
            try {
                service.onPlaybackState(playingSnapshot())
                service.onSuspend()
                service.onResume()
                service.retryRpc()
                assertEquals(0, creations.get())
                assertEquals(DiscordRpcStatus.OFF, service.state.value.rpcStatus)
                val inventory = service.refresh()
                assertNotNull(inventory)
                assertEquals(inventory, service.state.value.inventory)
                assertFalse(service.state.value.scanning)
                assertEquals(0, creations.get())
            } finally {
                service.close()
            }
            assertEquals(0, creations.get())
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun optedInRpcFeedsPlaybackPauseStopRemoteSuspendAndShutdownInOrder() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val created = ArrayList<FakePublisher>()
            val configs = ArrayList<DiscordPublisherConfig>()
            val protector = FakeProtector()
            val service = newService(
                profile,
                prefs,
                protector,
                publisherFactory = { config ->
                    configs += config
                    FakePublisher().also { created += it }
                },
            )
            val playing = playingSnapshot()
            service.onPlaybackState(playing)
            assertEquals(0, created.size, "disabled service must not call publisher")

            service.setEnabled(true)
            assertEquals(1, created.size)
            val pub = created[0]
            assertEquals("", configs[0].clientIdPreference)
            assertEquals(DiscordPolicy.BUNDLED_XMUSIC_APP_ID, configs[0].effectiveClientId)
            assertTrue(pub.calls.contains("setClientId:"))
            assertTrue(pub.calls.contains("setOptIn:true"))
            awaitCall(pub, "onPlayback")
            val firstSample = assertNotNull(pub.lastSample)
            assertEquals("Test Track", firstSample.track.title)
            assertEquals(listOf("Test Artist"), firstSample.track.artists)
            assertEquals("dQw4w9WgXcQ", firstSample.track.videoId)
            assertEquals("Test Album", firstSample.track.album)
            assertEquals(1_000L, firstSample.positionMs)
            assertEquals(200_000L, firstSample.durationMs)
            assertEquals(1L, firstSample.seekRevision)
            assertEquals("dQw4w9WgXcQ", firstSample.playbackKey)
            assertFalse(firstSample.focusActive)
            assertEquals(1, pub.calls.count { it == "onPlayback" })

            // Progress ticks with unchanged identity/seek/buffer do not spam the publisher.
            service.onPlaybackState(playingSnapshot(Progress(positionMs = 1_500L, durationMs = 200_000L, seekRevision = 1L)))
            delay(50)
            assertEquals(1, pub.calls.count { it == "onPlayback" })

            // Real seeks sample a fresh position.
            service.onPlaybackState(playingSnapshot(Progress(positionMs = 60_000L, durationMs = 200_000L, seekRevision = 2L)))
            awaitCall(pub, "onPlayback", 2)
            assertTrue(awaitTrue { pub.lastSample?.positionMs == 60_000L })
            assertEquals(60_000L, assertNotNull(pub.lastSample).positionMs)

            // Remote takeover clears.
            service.onPlaybackState(playing.copy(remoteActive = true))
            awaitLast(pub, "onRemoteTakeover")
            // Local playback resumes and replays.
            service.onPlaybackState(playing)
            awaitLast(pub, "onPlayback")
            // Paused clears; resuming publishes again.
            service.onPlaybackState(playing.copy(ui = playing.ui.copy(playing = false), progress = playing.progress))
            awaitLast(pub, "onPause")
            service.onPlaybackState(playing)
            awaitLast(pub, "onPlayback")
            // Stopped (no current track) clears.
            service.onPlaybackState(DiscordPlaybackSnapshot(ui = PlayerUi(load = Load.Idle), progress = Progress()))
            awaitLast(pub, "onStop")

            // Suspend clears, ignores snapshots while suspended, resume re-arms and does not replay stale state.
            service.onPlaybackState(playing)
            awaitLast(pub, "onPlayback")
            service.onSuspend()
            awaitLast(pub, "onSuspend")
            val callsAfterSuspend = pub.calls.size
            service.onPlaybackState(playing.copy(ui = playing.ui.copy(playing = false)))
            delay(50)
            assertEquals(callsAfterSuspend, pub.calls.size, "suspended publisher ignores playback updates")
            service.onResume()
            assertTrue(pub.calls.contains("onResume"))
            assertTrue(awaitTrue { pub.calls.lastOrNull() == "onResume" }, "resume does not republish the stale playing snapshot")
            delay(50)
            assertEquals(callsAfterSuspend + 1, pub.calls.size, "resume must require a fresh eligible observation")
            service.onPlaybackState(playing)
            awaitLast(pub, "onPlayback")

            val order = pub.calls.toList()
            fun indexOf(call: String, from: Int = 0): Int {
                for (i in from until order.size) if (order[i] == call) return i
                return -1
            }
            val firstPlayback = indexOf("onPlayback")
            val pauseIdx = indexOf("onPause", firstPlayback)
            val stopIdx = indexOf("onStop", pauseIdx)
            val remoteIdx = indexOf("onRemoteTakeover", firstPlayback)
            val suspendIdx = indexOf("onSuspend")
            assertTrue(firstPlayback >= 0 && pauseIdx > firstPlayback)
            assertTrue(remoteIdx > firstPlayback)
            assertTrue(stopIdx > pauseIdx)
            assertTrue(suspendIdx > stopIdx)

            // Shutdown clears/closes the publisher once; later calls are isolated no-ops.
            val beforeClose = pub.calls.size
            service.close()
            assertEquals("shutdown", pub.calls.last())
            assertTrue(pub.shutDown)
            val afterClose = pub.calls.size
            assertTrue(afterClose > beforeClose)
            service.onPlaybackState(playing)
            service.onSuspend()
            service.onResume()
            service.setEnabled(true)
            service.retryRpc()
            assertEquals(afterClose, pub.calls.size, "closed service must not call the publisher again")
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun optOutClearsThenShutsDownPublisherAndStopsPublishing() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val created = ArrayList<FakePublisher>()
            val service = newService(
                profile,
                prefs,
                publisherFactory = { FakePublisher().also { created += it } },
            )
            try {
                val playing = playingSnapshot()
                service.onPlaybackState(playing)
                service.setEnabled(true)
                val pub = created.single()
                awaitCall(pub, "onPlayback")
                service.onPlaybackState(playingSnapshot(Progress(positionMs = 2_000L, seekRevision = 2L)))
                awaitCall(pub, "onPlayback", 2)
                service.setEnabled(false)
                assertEquals("0", prefs.get(DesktopDiscordService.KEY_ENABLED))
                assertEquals(DiscordRpcStatus.OFF, service.state.value.rpcStatus)
                assertTrue(pub.shutDown)
                val tail = pub.calls.takeLast(2)
                assertEquals(listOf("setOptIn:false", "shutdown"), tail)
                val callsAfter = pub.calls.size
                service.onPlaybackState(playingSnapshot(Progress(positionMs = 3_000L, seekRevision = 3L)))
                service.retryRpc()
                assertEquals(callsAfter, pub.calls.size)
                // Re-enabling builds a fresh publisher and replays the latest observation.
                service.setEnabled(true)
                assertEquals(2, created.size)
                awaitCall(created[1], "onPlayback")
            } finally {
                service.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun vencordCheckoutPersistsEncryptedBlocksUnreadableAndFallsBackSessionOnly() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val checkout = createCheckout(base)
            val canonical = checkout.toRealPath()
            val display = canonical.fileName.toString()
            val protector = FakeProtector()
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val seenCheckouts = ArrayList<Path?>()
            var picked: Path? = canonical
            val service = newService(
                profile,
                prefs,
                protector,
                picker = { picked },
                scannerCheckouts = seenCheckouts,
                scanner = { revision ->
                    emptyInventory(revision).copy(
                        hosts = listOf(
                            DiscordHost(
                                id = "electron:stable:1.2.3",
                                generation = DiscordGeneration.ELECTRON,
                                channel = DiscordChannel.STABLE,
                                build = "1.2.3",
                                installPath = base.resolve("secret-discord-install").toString(),
                                running = DiscordFact.YES,
                                evidence = "layout+exe+app.asar",
                            ),
                        ),
                        bindings = listOf(
                            DiscordBinding(
                                hostId = "electron:stable:1.2.3",
                                loaderId = "vencord:source",
                                targetId = canonical.toString(),
                                compatibility = "SOURCE_BUILD_STAGED",
                                plugin = DiscordPluginState.SOURCE_STAGED,
                                enabled = DiscordFact.UNKNOWN,
                                loaded = DiscordFact.UNKNOWN,
                                coverage = DiscordFilterCoverage.UNVERIFIED,
                                reason = "HOOK_UNVERIFIED",
                            ),
                        ),
                    )
                },
            )
            try {
                assertNull(service.state.value.checkoutDisplayName)
                service.chooseVencordCheckout()
                val chosen = service.state.value
                assertEquals(display, chosen.checkoutDisplayName)
                assertFalse(chosen.checkoutBlocked)
                assertFalse(chosen.checkoutSessionOnly)
                assertNull(chosen.checkoutError)
                assertTrue(protector.protectCalls.get() >= 1)
                assertEquals(
                    DesktopDiscordService.CHECKOUT_ENTROPY_TEXT,
                    String(assertNotNull(protector.lastEntropy), Charsets.UTF_8),
                )
                assertEquals(DesktopDiscordService.CHECKOUT_DESCRIPTION, protector.lastDescription)
                val encoded = assertNotNull(prefs.get(DesktopDiscordService.KEY_VENCORD_CHECKOUT))
                assertFalse(encoded.contains(canonical.toString()))
                val rawPrefs = Files.readString(DesktopProfile.prefsFile(profile))
                assertFalse(rawPrefs.contains(canonical.toString()), "prefs must never hold the raw path")
                assertFalse(rawPrefs.contains(display), "prefs must not hold the checkout display name")
                val decoded = Base64.getDecoder().decode(encoded)
                val plain = protector.unprotect(decoded, DesktopDiscordService.CHECKOUT_ENTROPY)
                assertEquals(canonical.toString(), String(plain, Charsets.UTF_8))
                assertFalse(service.state.value.toString().contains(canonical.toString()))
                assertNotNull(service.state.value.vencordStatus)

                // Invalid chosen directories are rejected without replacing the persisted checkout.
                val invalid = base.resolve("not-a-vencord-checkout")
                Files.createDirectories(invalid)
                picked = invalid
                service.chooseVencordCheckout()
                assertEquals(display, service.state.value.checkoutDisplayName)
                assertNotNull(service.state.value.checkoutInvalidReason)
                assertEquals(encoded, prefs.get(DesktopDiscordService.KEY_VENCORD_CHECKOUT))
                assertFalse(prefs.get(DesktopDiscordService.KEY_VENCORD_CHECKOUT).orEmpty().contains(invalid.toString()))

                // Cancellation is a no-op.
                picked = null
                val beforeCancel = service.state.value
                service.chooseVencordCheckout()
                assertEquals(beforeCancel, service.state.value)

                // Explicit Refresh feeds the checkout to the inventory scanner and keeps raw paths out of prefs.
                val inventory = assertNotNull(service.refresh())
                assertEquals(canonical, seenCheckouts.last())
                assertEquals(inventory, service.state.value.inventory)
                assertFalse(service.state.value.scanning)
                assertFalse(service.state.value.toString().contains(canonical.toString()))
                assertFalse(service.state.value.toString().contains("secret-discord-install"))
            } finally {
                service.close()
            }

            // Restart restores the protected checkout and scanner receives the canonical path on refresh.
            val seenRestart = ArrayList<Path?>()
            val restarted = newService(
                profile,
                FilePrefs(DesktopProfile.prefsFile(profile)),
                protector,
                scannerCheckouts = seenRestart,
            )
            try {
                assertEquals(display, restarted.state.value.checkoutDisplayName)
                assertFalse(restarted.state.value.checkoutBlocked)
                restarted.refresh()
                assertEquals(canonical, seenRestart.last())
            } finally {
                restarted.close()
            }

            // Corrupt/unreadable blobs are BLOCKED and never silently unset.
            val blockedPrefs = FilePrefs(profile.resolve("blocked-prefs.json"))
            blockedPrefs.put(DesktopDiscordService.KEY_VENCORD_CHECKOUT, "!!!not-base64!!!")
            val unprotectBefore = protector.unprotectCalls.get()
            val blocked = newService(profile, blockedPrefs, protector)
            try {
                val st = blocked.state.value
                assertTrue(st.checkoutBlocked)
                assertNull(st.checkoutDisplayName)
                assertEquals(DiscordCheckoutError.SAVED_BLOB_UNREADABLE, st.checkoutError)
                assertEquals("!!!not-base64!!!", blockedPrefs.get(DesktopDiscordService.KEY_VENCORD_CHECKOUT))
                assertEquals(unprotectBefore, protector.unprotectCalls.get())
                // Explicit clear is the only way to unblock.
                blocked.clearVencordCheckout()
                assertFalse(blocked.state.value.checkoutBlocked)
                assertNull(blocked.state.value.checkoutDisplayName)
                assertNull(blockedPrefs.get(DesktopDiscordService.KEY_VENCORD_CHECKOUT))
            } finally {
                blocked.close()
            }

            val tamperedPrefs = FilePrefs(profile.resolve("tampered-prefs.json"))
            tamperedPrefs.put(
                DesktopDiscordService.KEY_VENCORD_CHECKOUT,
                Base64.getEncoder().encodeToString(byteArrayOf(1, 2, 3, 4)),
            )
            val tampered = newService(profile, tamperedPrefs, protector)
            try {
                assertTrue(tampered.state.value.checkoutBlocked)
                assertNull(tampered.state.value.checkoutDisplayName)
                assertEquals(DiscordCheckoutError.SAVED_BLOB_UNREADABLE, tampered.state.value.checkoutError)
                assertNotNull(tamperedPrefs.get(DesktopDiscordService.KEY_VENCORD_CHECKOUT))
            } finally {
                tampered.close()
            }

            // Protector failure keeps the chosen checkout usable for this session only and stores nothing.
            val sessionProfile = base.resolve("profile-session")
            Files.createDirectories(sessionProfile)
            val failingProtector = FakeProtector().also { it.failProtect.set(true) }
            val sessionPrefs = FilePrefs(DesktopProfile.prefsFile(sessionProfile))
            val sessionSeen = ArrayList<Path?>()
            var sessionPick: Path? = canonical
            val session = newService(
                sessionProfile,
                sessionPrefs,
                failingProtector,
                picker = { sessionPick },
                scannerCheckouts = sessionSeen,
            )
            try {
                session.chooseVencordCheckout()
                val st = session.state.value
                assertEquals(display, st.checkoutDisplayName)
                assertTrue(st.checkoutSessionOnly)
                assertFalse(st.checkoutBlocked)
                assertEquals(DiscordCheckoutError.PROTECT_FAILED, st.checkoutError)
                assertNull(sessionPrefs.get(DesktopDiscordService.KEY_VENCORD_CHECKOUT))
                if (Files.exists(DesktopProfile.prefsFile(sessionProfile))) {
                    assertFalse(
                        Files.readString(DesktopProfile.prefsFile(sessionProfile)).contains(canonical.toString()),
                        "protector failure must never fall back to plaintext path",
                    )
                }
                session.refresh()
                assertEquals(canonical, sessionSeen.last())
                // Failure persists until another explicit choose/clear; user can choose again after recovery.
                failingProtector.failProtect.set(false)
                session.chooseVencordCheckout()
                assertFalse(session.state.value.checkoutSessionOnly)
                assertNotNull(sessionPrefs.get(DesktopDiscordService.KEY_VENCORD_CHECKOUT))
            } finally {
                session.close()
            }

            // Persistence failure is also session-only (never plaintext, never silently claiming saved).
            val writeProfile = base.resolve("profile-write")
            Files.createDirectories(writeProfile)
            val writePrefs = FilePrefs(DesktopProfile.prefsFile(writeProfile))
            Files.createDirectories(DesktopProfile.prefsFile(writeProfile))
            // Non-empty directory at the prefs path guarantees the atomic file replace fails on Windows too.
            Files.writeString(DesktopProfile.prefsFile(writeProfile).resolve("blocker"), "x")
            val writeService = newService(
                writeProfile,
                writePrefs,
                FakeProtector(),
                picker = { canonical },
            )
            try {
                writeService.chooseVencordCheckout()
                val st = writeService.state.value
                assertEquals(display, st.checkoutDisplayName)
                assertTrue(st.checkoutSessionOnly)
                assertEquals(DiscordCheckoutError.WRITE_FAILED, st.checkoutError)
                assertNull(writePrefs.get(DesktopDiscordService.KEY_VENCORD_CHECKOUT))
                // An unrelated successful preference write must never flush the rejected session-only path.
                deleteRecursively(DesktopProfile.prefsFile(writeProfile))
                writeService.setShowInstrumental(false)
                assertNull(writePrefs.get(DesktopDiscordService.KEY_VENCORD_CHECKOUT))
                assertFalse(
                    Files.readString(DesktopProfile.prefsFile(writeProfile)).contains(canonical.toString()),
                )
            } finally {
                writeService.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun refreshCoalescesAndKeepsManagerFailuresIsolated() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val scans = AtomicInteger()
            val service = newService(
                profile,
                prefs,
                scanner = { revision ->
                    scans.incrementAndGet()
                    if (revision == 1L) throw IllegalStateException("scan failed with secret path")
                    emptyInventory(revision)
                },
            )
            try {
                assertNull(service.refresh())
                assertEquals(1, scans.get())
                assertFalse(service.state.value.scanning)
                assertEquals("SCAN_FAILED", service.state.value.lastError)
                assertFalse(service.state.value.lastError.orEmpty().contains("secret path"))
                val inventory = assertNotNull(service.refresh())
                assertEquals(2L, inventory.revision)
                assertNull(service.state.value.lastError)
                assertEquals(inventory, service.state.value.inventory)
            } finally {
                service.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun blockedPublicationDoesNotHoldServiceMonitorOrDelayLifecycle() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        val gate = CountDownLatch(1)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val created = ArrayList<FakePublisher>()
            val service = newService(
                profile,
                prefs,
                publisherFactory = { FakePublisher().also { created += it } },
            )
            try {
                service.setEnabled(true)
                val pub = created.single()
                assertTrue(pub.calls.contains("setOptIn:true"))
                val entered = CountDownLatch(1)
                pub.playbackEntered = entered
                pub.blockPlayback = gate
                val startNs = System.nanoTime()
                service.onPlaybackState(playingSnapshot())
                assertTrue((System.nanoTime() - startNs) / 1_000_000L < 1_000L, "publication must not block caller")
                assertTrue(entered.await(2, TimeUnit.SECONDS), "blocked publication did not start")

                val suspendDone = CountDownLatch(1)
                val suspendThread = Thread({
                    service.onSuspend()
                    suspendDone.countDown()
                }, "xmusic-test-service-suspend")
                suspendThread.isDaemon = true
                suspendThread.start()
                assertTrue(suspendDone.await(1, TimeUnit.SECONDS), "suspend must reach publisher while playback blocked")
                assertTrue(pub.calls.contains("onSuspend"))

                val optOutDone = CountDownLatch(1)
                val optOutThread = Thread({
                    service.setEnabled(false)
                    optOutDone.countDown()
                }, "xmusic-test-service-optout")
                optOutThread.isDaemon = true
                optOutThread.start()
                assertTrue(optOutDone.await(1, TimeUnit.SECONDS), "opt-out must not wait for blocked playback")
                assertTrue(pub.shutDown)
                assertFalse(service.state.value.enabled)
                assertEquals("0", prefs.get(DesktopDiscordService.KEY_ENABLED))
            } finally {
                gate.countDown()
                service.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun playbackEligibilityRequiresConfirmedLocalLoadAndFreshObservationAfterResume() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val created = ArrayList<FakePublisher>()
            val service = newService(
                profile,
                prefs,
                publisherFactory = { FakePublisher().also { created += it } },
            )
            try {
                service.setEnabled(true)
                val pub = created.single()
                val playing = playingSnapshot()
                service.onPlaybackState(playing)
                awaitLast(pub, "onPlayback")
                val songB = testSong().copy(videoId = "bbbbbbbbbbb", title = "Track B")
                val resolving = DiscordPlaybackSnapshot(
                    ui = playing.ui.copy(
                        queue = playing.ui.queue + songB,
                        index = 1,
                        playing = true,
                        wantPlay = true,
                        load = Load.Resolving,
                    ),
                    progress = Progress(positionMs = 0L, durationMs = 200_000L, seekRevision = 2L),
                )
                service.onPlaybackState(resolving)
                awaitLast(pub, "onPause")
                val countAfterResolve = pub.calls.size
                delay(80)
                assertEquals(countAfterResolve, pub.calls.size, "resolving track must not be published")
                assertEquals("Test Track", pub.lastSample?.track?.title)
                // B fails: still nothing may be published for B.
                service.onPlaybackState(resolving.copy(ui = resolving.ui.copy(load = Load.Error("failed"))))
                delay(80)
                assertEquals(countAfterResolve, pub.calls.size, "failed load must not be published")
                assertEquals("Test Track", pub.lastSample?.track?.title)

                // Waiting and remote-device states are excluded too.
                service.onPlaybackState(playing)
                awaitLast(pub, "onPlayback")
                service.onPlaybackState(playing.copy(ui = playing.ui.copy(load = Load.Waiting)))
                awaitLast(pub, "onPause")
                service.onPlaybackState(playing)
                awaitLast(pub, "onPlayback")
                service.onPlaybackState(playing.copy(ui = playing.ui.copy(remoteDevice = "Phone")))
                awaitLast(pub, "onRemoteTakeover")

                // Suspend -> resume without an intervening paused observation must not republish the stale snapshot.
                service.onPlaybackState(playing)
                awaitLast(pub, "onPlayback")
                service.onSuspend()
                awaitLast(pub, "onSuspend")
                val callsAfterSuspend = pub.calls.size
                service.onResume()
                awaitLast(pub, "onResume")
                delay(100)
                assertEquals(callsAfterSuspend + 1, pub.calls.size, "resume must wait for a fresh eligible observation")
                service.onPlaybackState(playing)
                awaitLast(pub, "onPlayback")
            } finally {
                service.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun savedInstrumentalPreferenceConfiguresPublisherAndUsesRealReadiness() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val configs = ArrayList<DiscordPublisherConfig>()
            val created = ArrayList<FakePublisher>()
            val service = newService(
                profile,
                prefs,
                publisherFactory = { config ->
                    configs += config
                    FakePublisher().also { created += it }
                },
            )
            try {
                service.setShowInstrumental(false)
                service.setEnabled(true)
                val pub = created.single()
                assertFalse(configs.single().focusBadgeRequested)
                assertTrue(pub.calls.contains("setFocusBadgeRequested:false"))
                val playing = playingSnapshot()
                val focusNotReady = playing.copy(
                    ui = playing.ui.copy(vocalOff = true, vocalReady = false, focusBadge = "NPU"),
                )
                service.onPlaybackState(focusNotReady)
                awaitLast(pub, "onPlayback")
                assertFalse(assertNotNull(pub.lastSample).focusActive, "generic focusBadge is not instrumental readiness")
                service.setShowInstrumental(true)
                assertTrue(awaitTrue { pub.calls.contains("setFocusBadgeRequested:true") })
                delay(80)
                assertFalse(assertNotNull(pub.lastSample).focusActive)
                service.onPlaybackState(focusNotReady.copy(ui = focusNotReady.ui.copy(vocalReady = true, focusBadge = null)))
                awaitCall(pub, "onPlayback", 2)
                assertTrue(assertNotNull(pub.lastSample).focusActive)
                service.setShowInstrumental(false)
                awaitCall(pub, "onPlayback", 3)
                assertFalse(assertNotNull(pub.lastSample).focusActive)
            } finally {
                service.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun metadataFingerprintCoversNonProgressPayloadFields() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val created = ArrayList<FakePublisher>()
            val service = newService(
                profile,
                prefs,
                publisherFactory = { FakePublisher().also { created += it } },
            )
            try {
                service.setEnabled(true)
                val pub = created.single()
                val baseSnap = playingSnapshot()
                service.onPlaybackState(baseSnap)
                awaitCall(pub, "onPlayback")
                service.onPlaybackState(baseSnap.copy(progress = baseSnap.progress.copy(positionMs = 2_000L)))
                delay(80)
                assertEquals(1, pub.calls.count { it == "onPlayback" })
                val baseSong = assertNotNull(baseSnap.ui.current)
                val changedArtistIds = baseSnap.copy(
                    ui = baseSnap.ui.copy(queue = listOf(baseSong.copy(artistIds = listOf("UC" + "b".repeat(22))))),
                )
                service.onPlaybackState(changedArtistIds)
                awaitCall(pub, "onPlayback", 2)
                val changedAlbumId = baseSnap.copy(
                    ui = baseSnap.ui.copy(queue = listOf(baseSong.copy(albumId = "MPREb_changed01"))),
                )
                service.onPlaybackState(changedAlbumId)
                awaitCall(pub, "onPlayback", 3)
                val changedArtwork = baseSnap.copy(
                    ui = baseSnap.ui.copy(
                        queue = listOf(baseSong.copy(thumb = "https://i.ytimg.com/vi/dQw4w9WgXcQ/maxresdefault.jpg")),
                    ),
                )
                service.onPlaybackState(changedArtwork)
                awaitCall(pub, "onPlayback", 4)
            } finally {
                service.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun validIdChangeDoesNotReplayAndPumpWakeIsGenerationGuarded() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val created = ArrayList<FakePublisher>()
            val service = newService(
                profile,
                prefs,
                publisherFactory = { FakePublisher().also { created += it } },
            )
            try {
                service.setEnabled(true)
                val pub = created.single()
                pub.nextWake = 1_000L
                service.onPlaybackState(playingSnapshot())
                awaitCall(pub, "onPlayback")
                val playbackCount = pub.calls.count { it == "onPlayback" }
                pub.nextWake = null
                service.setClientId("1234567890123456789")
                assertTrue(awaitTrue { pub.calls.contains("setClientId:1234567890123456789") })
                service.setClientId("1234567890123456790")
                assertTrue(awaitTrue { pub.calls.contains("setClientId:1234567890123456790") })
                delay(1_100)
                assertEquals(playbackCount, pub.calls.count { it == "onPlayback" }, "ID change must not replay the sample")
                assertEquals(0, pub.calls.count { it == "pump" }, "stale cancelled wake must not pump")
                // A due timer wakes the publisher and reschedules based on the next wake delay.
                pub.nextWake = 20L
                service.retryRpc()
                awaitCall(pub, "pump")
                pub.nextWake = null
                delay(60)
            } finally {
                service.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun explicitPipeSelectionIsSessionOnlyAndResetsToAutomatic() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val created = ArrayList<FakePublisher>()
            val service = newService(
                profile,
                prefs,
                publisherFactory = { FakePublisher().also { created += it } },
                scanner = { revision ->
                    emptyInventory(revision).copy(pipes = listOf(DiscordPipe(0), DiscordPipe(2)))
                },
            )
            try {
                val inventory = assertNotNull(service.refresh())
                assertEquals(listOf(0, 2), inventory.pipes.map { it.index })
                service.setEnabled(true)
                val pub = created.single()
                service.selectRpcPipe(2)
                assertEquals(2, pub.selectedPipe)
                assertEquals(2, service.state.value.selectedRpcPipeIndex)
                assertFalse(pub.automaticRoutingConfirmed)
                assertTrue(pub.calls.contains("setPipeSelection:2:false"))
                service.clearRpcPipeSelection()
                assertNull(pub.selectedPipe)
                assertNull(service.state.value.selectedRpcPipeIndex)
                assertTrue(pub.calls.contains("setPipeSelection:auto:false"))
                assertNull(prefs.get("discord.rpc.pipe"))
            } finally {
                service.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun serviceStateRedactsScanPathsPartialIssuesAndInvalidCheckout() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val secret = "C:\\S3CR3T-PROFILE\\Vencord\\checkout"
            var picked: Path? = null
            val service = newService(
                profile,
                prefs,
                picker = { picked },
                scanner = { revision ->
                    DiscordInventory(
                        revision = revision,
                        checkedAtUtcMs = 1_700_000_000_000L,
                        durationMs = 1L,
                        completeness = DiscordCompleteness.PARTIAL,
                        hosts = listOf(
                            DiscordHost(
                                id = "electron:stable:1.2.3",
                                generation = DiscordGeneration.ELECTRON,
                                channel = DiscordChannel.STABLE,
                                build = "1.2.3",
                                installPath = secret,
                                running = DiscordFact.YES,
                                evidence = "layout+exe+app.asar",
                                verified = true,
                            ),
                        ),
                        loaders = listOf(
                            DiscordLoader(
                                id = "vencord:data",
                                kind = "VENCORD",
                                build = "installed-data",
                                footprint = secret,
                                dataId = "vencord",
                                active = DiscordFact.UNKNOWN,
                            ),
                        ),
                        bindings = listOf(
                            DiscordBinding(
                                hostId = "electron:stable:1.2.3",
                                loaderId = "vencord:data",
                                targetId = secret,
                                compatibility = "SOURCE_BUILD_REQUIRED",
                                plugin = DiscordPluginState.INSTALLED,
                                enabled = DiscordFact.YES,
                                loaded = DiscordFact.UNKNOWN,
                                coverage = DiscordFilterCoverage.UNSUPPORTED,
                                reason = "VENCORD_SOURCE_BUILD_REQUIRED",
                            ),
                        ),
                        issues = listOf(DiscordIssue("CONFIG_INVALID", targetId = secret)),
                    )
                },
            )
            try {
                val inventory = assertNotNull(service.refresh())
                val state = service.state.value
                assertEquals(inventory, state.inventory)
                assertFalse(state.toString().contains("S3CR3T-PROFILE"))
                assertFalse(inventory.toString().contains("S3CR3T-PROFILE"))
                assertFalse(inventory.hosts.single().installPath.contains("S3CR3T-PROFILE"))
                assertFalse(inventory.loaders.single().footprint.contains("S3CR3T-PROFILE"))
                assertFalse(inventory.bindings.single().targetId.contains("S3CR3T-PROFILE"))
                assertFalse(inventory.issues.single().targetId.orEmpty().contains("S3CR3T-PROFILE"))

                picked = base.resolve("invalid-secret-checkout-dir")
                Files.createDirectories(picked)
                service.chooseVencordCheckout()
                val invalidState = service.state.value
                assertFalse(invalidState.toString().contains("invalid-secret-checkout-dir"))
                assertNotNull(invalidState.checkoutInvalidReason)
            } finally {
                service.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun optOutPersistenceFailureIsReportedRetryableAndPersistedByLaterWrite() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefsFile = DesktopProfile.prefsFile(profile)
            val prefs = FilePrefs(prefsFile)
            prefs.put(DesktopDiscordService.KEY_ENABLED, "1")
            val created = ArrayList<FakePublisher>()
            val service = newService(
                profile,
                prefs,
                publisherFactory = { FakePublisher().also { created += it } },
            )
            try {
                assertTrue(service.state.value.enabled)
                assertTrue(created.isNotEmpty())
                val realFile = prefsFile
                Files.delete(realFile)
                Files.createDirectories(realFile.resolve("blocker"))
                Files.writeString(realFile.resolve("blocker").resolve("x"), "x")
                service.setEnabled(false)
                val st = service.state.value
                assertFalse(st.enabled)
                assertTrue(st.enabledPersistFailed)
                assertEquals("DISCORD_ENABLED_NOT_SAVED", st.lastError)
                assertTrue(created.first().shutDown)
                assertEquals("0", prefs.get(DesktopDiscordService.KEY_ENABLED))

                // A failed unrelated write keeps the warning; recovery via a later unrelated write persists the opt-out.
                service.setShowInstrumental(false)
                assertTrue(service.state.value.enabledPersistFailed)
                deleteRecursively(realFile)
                service.setShowInstrumental(true)
                assertFalse(service.state.value.enabledPersistFailed)
                assertEquals("0", FilePrefs(realFile).get(DesktopDiscordService.KEY_ENABLED))
                val restartCreations = AtomicInteger()
                val restarted = newService(
                    profile,
                    FilePrefs(realFile),
                    publisherFactory = {
                        restartCreations.incrementAndGet()
                        FakePublisher()
                    },
                )
                try {
                    assertFalse(restarted.state.value.enabled)
                    assertEquals(0, restartCreations.get())
                } finally {
                    restarted.close()
                }
            } finally {
                service.close()
            }

            // Explicit Retry path after disk recovery.
            val retryProfile = base.resolve("retry-profile")
            Files.createDirectories(retryProfile)
            val retryFile = DesktopProfile.prefsFile(retryProfile)
            val retryPrefs = FilePrefs(retryFile)
            retryPrefs.put(DesktopDiscordService.KEY_ENABLED, "1")
            val retryService = newService(retryProfile, retryPrefs)
            try {
                Files.delete(retryFile)
                Files.createDirectories(retryFile.resolve("blocker"))
                Files.writeString(retryFile.resolve("blocker").resolve("x"), "x")
                retryService.setEnabled(false)
                assertTrue(retryService.state.value.enabledPersistFailed)
                deleteRecursively(retryFile)
                retryService.retryPersist()
                assertFalse(retryService.state.value.enabledPersistFailed)
                assertEquals("0", FilePrefs(retryFile).get(DesktopDiscordService.KEY_ENABLED))
            } finally {
                retryService.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun refreshCoalescesConcurrentCallersAndWaiterCancellationDoesNotDetachScan() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        val started = CountDownLatch(1)
        val release = CountDownLatch(1)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val scans = AtomicInteger()
            val service = newService(
                profile,
                prefs,
                scanner = { revision ->
                    val n = scans.incrementAndGet()
                    if (n == 1) {
                        started.countDown()
                        release.await(5, TimeUnit.SECONDS)
                    }
                    emptyInventory(revision)
                },
                ioDispatcher = Dispatchers.Default,
            )
            try {
                val first = async(Dispatchers.Default) { service.refresh() }
                assertTrue(started.await(2, TimeUnit.SECONDS), "scan did not start")
                val second = async(Dispatchers.Default) { service.refresh() }
                assertTrue(awaitTrue { service.state.value.scanning })
                delay(100)
                first.cancelAndJoin()
                release.countDown()
                val inv = assertNotNull(second.await())
                assertEquals(1, scans.get(), "concurrent refresh callers share one service-owned scan")
                assertEquals(1L, inv.revision)
                assertFalse(service.state.value.scanning)
                val third = assertNotNull(service.refresh())
                assertEquals(2, scans.get(), "shared deferred is cleared only after scan completion")
                assertEquals(2L, third.revision)
            } finally {
                release.countDown()
                service.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun checkoutChangeOrClearMidScanDiscardsObsoleteInventory() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val checkoutA = createCheckout(base, "checkout-a").toRealPath()
            val checkoutB = createCheckout(base, "checkout-b").toRealPath()
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val scans = AtomicInteger()
            val started1 = CountDownLatch(1)
            val release1 = CountDownLatch(1)
            val started2 = CountDownLatch(1)
            val release2 = CountDownLatch(1)
            val seen = ArrayList<Path?>()
            var picked: Path? = checkoutA
            val serviceWithPicker = newService(
                    profile,
                    prefs,
                    picker = { picked },
                    scannerCheckouts = seen,
                    scanner = { revision ->
                        when (scans.incrementAndGet()) {
                            1 -> {
                                started1.countDown()
                                release1.await(5, TimeUnit.SECONDS)
                            }
                            3 -> {
                                started2.countDown()
                                release2.await(5, TimeUnit.SECONDS)
                            }
                        }
                        emptyInventory(revision)
                    },
                    ioDispatcher = Dispatchers.Default,
                )
            try {
                    serviceWithPicker.chooseVencordCheckout()
                    assertEquals(checkoutA.fileName.toString(), serviceWithPicker.state.value.checkoutDisplayName)
                    val first = async(Dispatchers.Default) { serviceWithPicker.refresh() }
                    assertTrue(started1.await(2, TimeUnit.SECONDS))
                    assertEquals(checkoutA, seen.last())
                    picked = checkoutB
                    serviceWithPicker.chooseVencordCheckout()
                    assertEquals(checkoutB.fileName.toString(), serviceWithPicker.state.value.checkoutDisplayName)
                    release1.countDown()
                    assertNull(first.await(), "obsolete scan result must be discarded after checkout change")
                    assertNull(serviceWithPicker.state.value.inventory)
                    assertFalse(serviceWithPicker.state.value.scanning)

                    // Refresh for B succeeds; then clear checkout mid-scan and discard the obsolete completion.
                    val immediate = assertNotNull(serviceWithPicker.refresh())
                    assertEquals(2, scans.get())
                    assertEquals(2L, immediate.revision)
                    assertNotNull(serviceWithPicker.state.value.inventory)
                    val third = async(Dispatchers.Default) { serviceWithPicker.refresh() }
                    assertTrue(started2.await(2, TimeUnit.SECONDS))
                    serviceWithPicker.clearVencordCheckout()
                    assertNull(serviceWithPicker.state.value.inventory)
                    release2.countDown()
                    assertNull(third.await(), "obsolete scan result must be discarded after checkout clear")
                    assertNull(serviceWithPicker.state.value.inventory)
                    assertNull(serviceWithPicker.state.value.checkoutDisplayName)
                    assertFalse(serviceWithPicker.state.value.scanning)
            } finally {
                release1.countDown()
                release2.countDown()
                serviceWithPicker.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun asyncCheckoutPickerClearRejectsDelayedSelection() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val checkout = createCheckout(base, "checkout-delayed-clear").toRealPath()
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val picker = FakeFolderPicker()
            val service = newService(profile, prefs, folderPicker = picker)
            try {
                service.chooseVencordCheckout()
                val request = picker.requests.single()
                assertTrue(request.isActive)
                service.clearVencordCheckout()
                assertNull(service.state.value.checkoutDisplayName)
                picker.callback?.invoke(checkout)
                assertNull(
                    service.state.value.checkoutDisplayName,
                    "delayed picker selection after checkout clear must be ignored",
                )
                assertNull(prefs.get(DesktopDiscordService.KEY_VENCORD_CHECKOUT))
            } finally {
                service.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun asyncCheckoutPickerCloseCancelsRequestAndRejectsLateSelection() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val checkout = createCheckout(base, "checkout-late-close").toRealPath()
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val picker = FakeFolderPicker()
            val service = newService(profile, prefs, folderPicker = picker)
            try {
                service.chooseVencordCheckout()
                val request = picker.requests.single()
                assertFalse(request.cancelled)
                service.close()
                assertTrue(request.cancelled, "close must cancel the active checkout picker request")
                picker.callback?.invoke(checkout)
                assertNull(service.state.value.checkoutDisplayName)
                assertNull(prefs.get(DesktopDiscordService.KEY_VENCORD_CHECKOUT))
            } finally {
                service.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun asyncCheckoutPickerCloseDuringOpenCancelsUnregisteredRequest() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val picker = FakeFolderPicker().apply {
                beforeReturn = {
                    entered.countDown()
                    release.await(5, TimeUnit.SECONDS)
                    Unit
                }
            }
            val service = newService(profile, prefs, folderPicker = picker)
            try {
                val chooser = Thread { service.chooseVencordCheckout() }
                chooser.start()
                assertTrue(entered.await(2, TimeUnit.SECONDS))
                val closer = Thread { runBlocking { service.close() } }
                closer.start()
                release.countDown()
                chooser.join(5_000)
                closer.join(5_000)
                val request = picker.requests.single()
                assertTrue(request.cancelled, "close must cancel a picker request rejected before registration")
                assertFalse(request.isActive)
                assertNull(service.state.value.checkoutDisplayName)
                assertNull(prefs.get(DesktopDiscordService.KEY_VENCORD_CHECKOUT))
            } finally {
                release.countDown()
                service.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun invalidClientIdPersistsBoundedMarkerThatCannotBecomeValidOnRestart() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val service = newService(profile, prefs)
            try {
                service.setEnabled(true)
                val tricky = "42" + " ".repeat(254) + "x"
                service.setClientId(tricky)
                val stored = assertNotNull(prefs.get(DesktopDiscordService.KEY_CLIENT_ID))
                assertEquals(DesktopDiscordService.INVALID_CLIENT_ID_MARKER, stored)
                assertFalse(DiscordPolicy.validatePrefAppId(stored).ok)
                assertFalse(service.state.value.toString().contains(tricky))
                val huge = "1".repeat(100_000)
                service.setClientId(huge)
                assertFalse(service.state.value.toString().contains(huge))
                assertEquals(DesktopDiscordService.INVALID_CLIENT_ID_MARKER, prefs.get(DesktopDiscordService.KEY_CLIENT_ID))
            } finally {
                service.close()
            }
            val creations = AtomicInteger()
            val restarted = newService(
                profile,
                FilePrefs(DesktopProfile.prefsFile(profile)),
                publisherFactory = {
                    creations.incrementAndGet()
                    FakePublisher()
                },
            )
            try {
                assertFalse(restarted.state.value.clientIdValid)
                assertNull(restarted.state.value.effectiveClientId)
                assertEquals(DiscordRpcStatus.INVALID_ID, restarted.state.value.rpcStatus)
                assertEquals(0, creations.get())
            } finally {
                restarted.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun incompatibleVencordIdGatesRpcUntilBothIdsMatch() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val settings = profile.resolve("Roaming").resolve("Vencord").resolve("settings").resolve("settings.json")
            Files.createDirectories(settings.parent)
            Files.writeString(
                settings,
                """{"plugins":{"XMusicOnlyPresence":{"enabled":true,"allowedAppId":"42","keepCustomStatus":true}}}""",
            )
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val created = ArrayList<FakePublisher>()
            val service = newService(
                profile,
                prefs,
                publisherFactory = { FakePublisher().also { created += it } },
            )
            try {
                assertNotNull(service.refresh())
                val vencord = assertNotNull(service.state.value.vencordStatus)
                assertEquals(DiscordPluginState.INSTALLED, vencord.state)
                assertEquals("42", vencord.allowedAppId)
                service.setEnabled(true)
                assertNull(service.state.value.vencordStatus?.allowedAppId?.takeIf { it != "42" })
                assertTrue(service.state.value.rpcIdPolicyBlocked)
                assertEquals(0, created.size, "known incompatible Vencord ID must gate publisher creation")
                service.setClientId("43")
                assertEquals(0, created.size)
                assertTrue(service.state.value.rpcIdPolicyBlocked)
                assertEquals("VENCORD_ID_MISMATCH", service.state.value.lastError)
                service.setClientId("42")
                assertEquals(1, created.size, "matching IDs allow publisher creation")
                assertFalse(service.state.value.rpcIdPolicyBlocked)
                assertTrue(awaitTrue { created[0].calls.contains("setClientId:42") })
            } finally {
                service.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun pendingOptOutMarkerPreventsStaleEnabledPreferenceRestoringOnRestart() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefsFile = DesktopProfile.prefsFile(profile)
            val prefs = FilePrefs(prefsFile)
            prefs.put(DesktopDiscordService.KEY_ENABLED, "1")
            Files.writeString(profile.resolve(DesktopDiscordService.OPT_OUT_PENDING_FILE), "1")
            val creations = AtomicInteger()
            val restarted = newService(
                profile,
                FilePrefs(prefsFile),
                publisherFactory = {
                    creations.incrementAndGet()
                    FakePublisher()
                },
            )
            try {
                assertFalse(restarted.state.value.enabled, "stale enabled=1 must not resume RPC after failed opt-out")
                assertTrue(restarted.state.value.enabledPersistFailed)
                assertEquals(0, creations.get())
                restarted.setEnabled(false)
                assertEquals("0", FilePrefs(prefsFile).get(DesktopDiscordService.KEY_ENABLED))
                assertFalse(Files.exists(profile.resolve(DesktopDiscordService.OPT_OUT_PENDING_FILE)))
                assertFalse(restarted.state.value.enabledPersistFailed)
            } finally {
                restarted.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun optOutExceptionStillGuaranteesPublisherShutdown() = runBlocking<Unit> {
        val base = tempDir()
        val profile = base.resolve("profile")
        Files.createDirectories(profile)
        try {
            val prefs = FilePrefs(DesktopProfile.prefsFile(profile))
            val created = ArrayList<FakePublisher>()
            val service = newService(
                profile,
                prefs,
                publisherFactory = { FakePublisher().also { created += it } },
            )
            try {
                service.setEnabled(true)
                val pub = created.single()
                pub.throwOnOptOut = true
                service.setEnabled(false)
                assertTrue(pub.shutDown, "shutdown must run even when opt-out throws")
                assertEquals("shutdown", pub.calls.last())
                assertFalse(service.state.value.enabled)
            } finally {
                service.close()
            }
        } finally {
            deleteRecursively(base)
        }
    }

    @Test
    fun graphShutdownFencesBeforeBlockedDiscordClose() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val controller = object : DesktopDiscordController {
                private val _state = MutableStateFlow(
                    DesktopDiscordState(
                        availability = DesktopDiscordAvailability.AVAILABLE,
                        rpcEffectiveClientId = DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
                    ),
                )
                override val state: StateFlow<DesktopDiscordState> = _state
                val events = Collections.synchronizedList(ArrayList<String>())
                val release = CountDownLatch(1)
                override suspend fun refresh(): DiscordInventory? = null
                override fun onPlaybackState(snapshot: DiscordPlaybackSnapshot) = Unit
                override fun onSuspend() { events += "suspend" }
                override fun onResume() = Unit
                override fun retryRpc() = Unit
                override fun setEnabled(enabled: Boolean) = Unit
                override fun setClientId(raw: String) = Unit
                override fun setShowInstrumental(enabled: Boolean) = Unit
                override fun setKeepCustomStatus(enabled: Boolean) = Unit
                override fun setVencordFilterDesired(enabled: Boolean) = Unit
                override fun setPhoecordFilterDesired(enabled: Boolean) = Unit
                override fun chooseVencordCheckout() = Unit
                override fun clearVencordCheckout() = Unit
                override fun fenceShutdown() {
                    events += "fence"
                }
                override suspend fun close() {
                    events += "close-start"
                    release.await(5, TimeUnit.SECONDS)
                    events += "close-end"
                }
            }
            val graph = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                solverFactory = { DesktopJsSolver(denoPath = null) },
                youtubeSecretsFactory = { InMemorySecretStore() },
                discordOs = DesktopOs.WINDOWS,
                discordSecretProtector = FakeProtector(),
                discordServiceFactory = { controller },
            )
            try {
                val started = System.nanoTime()
                val result = graph.shutdown(timeoutMs = 3_000L)
                val elapsed = (System.nanoTime() - started) / 1_000_000L
                assertFalse(result, "blocked close must exceed budget rather than hang")
                assertTrue(elapsed < 6_000L, "shutdown must not wait for blocked JVM close")
                assertTrue(controller.events.contains("fence"))
                assertTrue(controller.events.indexOf("fence") < controller.events.indexOf("close-start"))
            } finally {
                controller.release.countDown()
                runCatching { graph.shutdownBlocking(5_000L) }
            }
        } finally {
            deleteRecursively(dir)
        }
    }
}
