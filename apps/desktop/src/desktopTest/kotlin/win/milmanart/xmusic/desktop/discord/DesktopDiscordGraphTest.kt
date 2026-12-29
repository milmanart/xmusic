package win.milmanart.xmusic.desktop.discord

import kotlinx.coroutines.Dispatchers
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
        val calls = Collections.synchronizedList(ArrayList<String>())
        @Volatile var lastSample: DiscordPlaybackSample? = null
        @Volatile var shutDown = false
        @Volatile var nextWake: Long? = null

        override fun setOptIn(enabled: Boolean) {
            calls += "setOptIn:$enabled"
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

        override fun onPlayback(sample: DiscordPlaybackSample?) {
            calls += "onPlayback"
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
            ioDispatcher = Dispatchers.Unconfined,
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
                    assertEquals(bad, prefs2.get(DesktopDiscordService.KEY_CLIENT_ID))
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
                    assertEquals("-1", st.clientIdInput)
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
            assertTrue(pub.calls.contains("onPlayback"), "enabling must replay the latest eligible sample")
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
            assertEquals(1, pub.calls.count { it == "onPlayback" })

            // Real seeks sample a fresh position.
            service.onPlaybackState(playingSnapshot(Progress(positionMs = 60_000L, durationMs = 200_000L, seekRevision = 2L)))
            assertEquals(2, pub.calls.count { it == "onPlayback" })
            assertEquals(60_000L, assertNotNull(pub.lastSample).positionMs)

            // Remote takeover clears.
            service.onPlaybackState(playing.copy(remoteActive = true))
            assertEquals("onRemoteTakeover", pub.calls.last())
            // Local playback resumes and replays.
            service.onPlaybackState(playing)
            assertEquals("onPlayback", pub.calls.last())
            // Paused clears; resuming publishes again.
            service.onPlaybackState(playing.copy(ui = playing.ui.copy(playing = false), progress = playing.progress))
            assertEquals("onPause", pub.calls.last())
            service.onPlaybackState(playing)
            assertEquals("onPlayback", pub.calls.last())
            // Stopped (no current track) clears.
            service.onPlaybackState(DiscordPlaybackSnapshot(ui = PlayerUi(load = Load.Idle), progress = Progress()))
            assertEquals("onStop", pub.calls.last())

            // Suspend clears, ignores snapshots while suspended, resume re-arms and replays.
            service.onPlaybackState(playing)
            service.onSuspend()
            assertEquals("onSuspend", pub.calls.last())
            val callsAfterSuspend = pub.calls.size
            service.onPlaybackState(playing.copy(ui = playing.ui.copy(playing = false)))
            assertEquals(callsAfterSuspend, pub.calls.size, "suspended publisher ignores playback updates")
            service.onResume()
            assertTrue(pub.calls.contains("onResume"))
            assertEquals("onResume", pub.calls.last(), "resume does not republish the paused snapshot")
            service.onPlaybackState(playing)
            assertEquals("onPlayback", pub.calls.last())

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
                service.onPlaybackState(playingSnapshot(Progress(positionMs = 2_000L, seekRevision = 2L)))
                assertTrue(pub.calls.contains("onPlayback"))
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
                assertTrue(created[1].calls.contains("onPlayback"))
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
}
