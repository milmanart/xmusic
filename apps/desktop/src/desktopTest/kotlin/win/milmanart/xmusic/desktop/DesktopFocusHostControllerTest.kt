package win.milmanart.xmusic.desktop

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.connect.HostInfo
import win.milmanart.xmusic.offload.IceCand
import win.milmanart.xmusic.offload.LinkState
import win.milmanart.xmusic.offload.RtcAnswerer
import win.milmanart.xmusic.offload.XaFrame
import win.milmanart.xmusic.offload.host.FocusHostCore
import win.milmanart.xmusic.offload.host.HostLink
import win.milmanart.xmusic.offload.host.HostSeparator
import win.milmanart.xmusic.offload.host.HostSource
import win.milmanart.xmusic.offload.host.HostSourceFactory
import win.milmanart.xmusic.offload.host.HostTiming
import win.milmanart.xmusic.ml.WindowsMdxGrid
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopFocusHostControllerTest {
    private class FakeHostBackend(
        override var hostModelReady: Boolean = true,
        initialCapability: FeatureState = FeatureState.Ready("CPU (ONNX Runtime)"),
    ) : DesktopFocusHostBackend {
        override val capabilityStates = MutableStateFlow<Map<FeatureKey, FeatureState>>(
            mapOf(FeatureKey.FOCUS_LOCAL to initialCapability),
        )
        override val hostModelId: String = "focus-mdx"
        override val hostModelVersion: String = "1.0.0"
        override val hostBackendLabel: String = "CPU (ONNX Runtime)"
        @Volatile var separateResult: Boolean = true
        var separateCalls: Int = 0

        override suspend fun refreshCapability() = Unit

        override suspend fun separateForHost(window: ShortArray, out: ShortArray, ahead: () -> Long): Boolean {
            separateCalls++
            if (!separateResult) return false
            for (i in out.indices) out[i] = (i % 7).toShort()
            return true
        }
    }

    private class TestHostSource(
        override val durationSamples: Long,
    ) : HostSource {
        override var headerReady: Boolean = true
        override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Boolean = true
        override fun decode(from: Long, to: Long): Long = to
        override fun read(first: Long, dst: ShortArray, frames: Int): Boolean {
            for (i in 0 until frames * 2) dst[i] = 3
            return true
        }
        override fun evict(keepFrom: Long, keepTo: Long) = Unit
        override fun close() = Unit
    }

    private class TestHostLink : HostLink {
        private val xaFlow = MutableSharedFlow<ByteArray>(extraBufferCapacity = 64)
        private val xcFlow = MutableSharedFlow<String>(extraBufferCapacity = 64)
        override val xaIn: Flow<ByteArray> = xaFlow
        override val xcIn: Flow<String> = xcFlow
        private val stateFlow = MutableStateFlow(LinkState.OPEN)
        override val state: StateFlow<LinkState> get() = stateFlow
        val frames = CopyOnWriteArrayList<XaFrame>()
        val ctrl = CopyOnWriteArrayList<JsonObject>()
        @Volatile var buffered: Long = 0L
        @Volatile var closed = false

        override fun sendXa(bytes: ByteArray): Boolean {
            if (closed) return false
            frames.add(XaFrame.unpack(bytes))
            return true
        }

        override fun sendXc(text: String): Boolean {
            if (closed) return false
            val obj = Json.parseToJsonElement(text) as? JsonObject ?: return false
            ctrl.add(obj)
            return true
        }

        override val xaBuffered: Long get() = buffered
        override fun close() {
            closed = true
            stateFlow.value = LinkState.CLOSED
        }

        fun pushXa(frame: XaFrame) {
            xaFlow.tryEmit(frame.pack())
        }

        fun pushCtrl(message: JsonObject) {
            xcFlow.tryEmit(message.toString())
        }
    }

    private class TestAnswerer(
        private val acceptEntered: CompletableDeferred<Unit>? = null,
        private val releaseAccept: CompletableDeferred<Unit>? = null,
    ) : RtcAnswerer {
        val closed = AtomicBoolean(false)
        override suspend fun accept(offerSdp: String): String {
            acceptEntered?.complete(Unit)
            releaseAccept?.await()
            return "v=0 answer"
        }

        override fun addRemoteIce(candidate: String, sdpMid: String?, sdpMLineIndex: Int) = Unit
        override val localIce: Flow<IceCand?> = emptyFlow()
        override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.CONNECTING)
        override fun sendXa(bytes: ByteArray): Boolean = false
        override fun sendXc(text: String): Boolean = false
        override val xaBuffered: Long = 0L
        override val xaIn: Flow<ByteArray> = emptyFlow()
        override val xcIn: Flow<String> = emptyFlow()
        override fun close() {
            closed.set(true)
        }
    }

    private class GatedAnswerer : RtcAnswerer {
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        val closed = AtomicBoolean(false)
        val remoteIce = CopyOnWriteArrayList<IceCand>()
        val iceFlow = MutableSharedFlow<IceCand?>(replay = 1, extraBufferCapacity = 16)

        override suspend fun accept(offerSdp: String): String {
            entered.complete(Unit)
            release.await()
            return "v=0 answer:$offerSdp"
        }

        override fun addRemoteIce(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
            remoteIce += IceCand(candidate, sdpMid, sdpMLineIndex)
        }

        override val localIce: Flow<IceCand?> = iceFlow
        override val state: StateFlow<LinkState> = MutableStateFlow(LinkState.CONNECTING)
        override fun sendXa(bytes: ByteArray): Boolean = false
        override fun sendXc(text: String): Boolean = false
        override val xaBuffered: Long = 0L
        override val xaIn: Flow<ByteArray> = emptyFlow()
        override val xcIn: Flow<String> = emptyFlow()
        override fun close() {
            closed.set(true)
        }
    }

    private class MessageBarriers {
        private val lock = Any()
        private val deferreds = HashMap<String, CompletableDeferred<Unit>>()

        fun record(t: String, sid: String) {
            val d = synchronized(lock) { deferreds.getOrPut("$t|$sid") { CompletableDeferred() } }
            d.complete(Unit)
        }

        suspend fun await(t: String, sid: String, timeoutMs: Long = 5_000L) {
            val d = synchronized(lock) { deferreds.getOrPut("$t|$sid") { CompletableDeferred() } }
            withTimeout(timeoutMs) { d.await() }
        }
    }

    private fun offerMessage(from: String, sid: String, sdp: String): JsonObject = buildJsonObject {
        put("t", "rtc.offer")
        put("from", from)
        put("sid", sid)
        put("sdp", sdp)
    }

    private suspend fun connectedClient(
        broker: DesktopTestBroker,
        http: HttpClient,
        deviceId: String,
    ): ConnectClient {
        broker.nextIdentity("a1", deviceId)
        val client = ConnectClient(
            http = http,
            secrets = InMemorySecretStore(),
            prefs = FocusTestPrefs(),
            device = { DeviceInfo(deviceId, "windows", "model", "1.0") },
            urlProvider = { broker.url() },
            userAgent = "xMusic/test",
        )
        assertTrue(client.pair("123456").isSuccess)
        assertTrue(awaitTrue(5_000) { client.ui.value.ready && client.ui.value.deviceId == deviceId })
        return client
    }

    private fun scope() = CoroutineScope(SupervisorJob() + Dispatchers.Default)

    private suspend fun awaitTrue(timeoutMs: Long = 3_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(10L)
        }
        return condition()
    }

    /** Round-trip barrier: the broker records every frame sent earlier on this socket before replying. */
    private suspend fun brokerBarrier(client: ConnectClient) {
        val session = client.syncSession.value ?: error("client must have a current session")
        client.getPrefs(session)
    }

    /** Awaits the host core's synchronous attach state plus its OPEN state collector, after all collectors start. */
    private suspend fun awaitHostAttached(link: TestHostLink) {
        assertTrue(
            awaitTrue(3_000) { link.ctrl.count { it["t"]?.toString() == "\"host.state\"" } >= 2 },
            "host link collectors must be subscribed before control frames",
        )
    }

    @Test
    fun hostWorksWithoutLocalPlaybackAndRoleTakeoverDisablesAndUpdatesCaps() {
        val sc = scope()
        val backend = FakeHostBackend()
        val capsEvents = ArrayList<Boolean>()
        val prefs = FocusTestPrefs()
        val controller = DesktopFocusHostController(
            scope = sc,
            prefs = prefs,
            backend = backend,
            playerProvider = { null },
            clock = { 1_000L },
            capsUpdater = { capsEvents.add(it) },
            runLoops = false,
        )
        try {
            controller.playbackAvailable = { false }
            controller.start()
            assertFalse(controller.isEnabled)
            assertEquals(ReasonCode.DISABLED_BY_USER, assertIs<FeatureState.Unavailable>(controller.capabilityState.value).reasonCode)
            assertFalse(controller.capsJson()["gpu_host"]!!.toString().toBoolean())

            controller.enable(byUser = true)
            assertTrue(controller.isEnabled)
            assertTrue(controller.ui.value.enabled)
            assertTrue(controller.ui.value.supported)
            assertIs<FeatureState.Ready>(controller.capabilityState.value)
            val caps = controller.capsJson()
            assertEquals("true", caps["gpu_host"].toString())
            assertEquals("true", caps["host_available"].toString())
            assertEquals("false", caps["playback"].toString())
            assertEquals("0.0", caps["host_load"].toString())
            assertEquals("false", caps["npu"].toString())
            assertTrue(capsEvents.last())
            assertEquals("1", prefs.get(DesktopFocusHostController.PREF_HOST))

            controller.handleRoleRelease(HostInfo(deviceId = "phone", name = "Phone", platform = "android", online = true))
            assertFalse(controller.isEnabled)
            assertFalse(controller.ui.value.enabled)
            assertNull(prefs.get(DesktopFocusHostController.PREF_HOST))
            assertFalse(capsEvents.last(), "role takeover publishes host_takeover=false/disabled caps")
            assertEquals("false", controller.capsJson()["host_available"].toString())
            assertEquals("false", controller.capsJson()["gpu_host"].toString())
            assertEquals(ReasonCode.DISABLED_BY_USER, assertIs<FeatureState.Unavailable>(controller.capabilityState.value).reasonCode)
            // Diagnostics stay path-free.
            val lines = controller.diagnostics.value.lines().joinToString("\n")
            assertTrue(lines.contains("Focus host:"))
            assertFalse(lines.contains("/"))
            assertFalse(lines.contains("\\"))
        } finally {
            controller.close()
            sc.cancel()
        }
    }

    @Test
    fun hostCapabilityIsHonestForNeedsConsentMissingModelAndWorkerFailure() {
        val sc = scope()
        val backend = FakeHostBackend(
            hostModelReady = false,
            initialCapability = FeatureState.NeedsConsent("Download 8 B (focus-mdx 1.0.0)"),
        )
        val controller = DesktopFocusHostController(
            scope = sc,
            prefs = FocusTestPrefs(),
            backend = backend,
            capsUpdater = {},
            runLoops = false,
        )
        try {
            controller.start()
            controller.enable(byUser = true)
            val consent = assertIs<FeatureState.NeedsConsent>(controller.capabilityState.value)
            assertTrue(consent.summary.contains("focus-mdx"))
            assertEquals("false", controller.capsJson()["host_available"].toString())

            backend.capabilityStates.value = mapOf(
                FeatureKey.FOCUS_LOCAL to FeatureState.Unavailable(ReasonCode.MODEL_MISSING, "No verified Focus model"),
            )
            controller.refreshAvailability()
            val missing = assertIs<FeatureState.Unavailable>(controller.capabilityState.value)
            assertEquals(ReasonCode.MODEL_MISSING, missing.reasonCode)

            // Worker/runtime failure after being ready: readiness flips false and capability degrades honestly.
            backend.hostModelReady = true
            backend.capabilityStates.value = mapOf(FeatureKey.FOCUS_LOCAL to FeatureState.Ready("CPU (ONNX Runtime)"))
            controller.refreshAvailability()
            assertIs<FeatureState.Ready>(controller.capabilityState.value)
            assertTrue(controller.capsState.value.available)

            backend.hostModelReady = false
            backend.capabilityStates.value = mapOf(
                FeatureKey.FOCUS_LOCAL to FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING, "worker failed"),
            )
            controller.refreshAvailability()
            val failed = assertIs<FeatureState.Unavailable>(controller.capabilityState.value)
            assertFalse(failed.isUsable)
            assertFalse(controller.capsState.value.available)
            assertFalse(controller.capsState.value.modelReady)
            assertFalse(controller.capsJson()["host_available"].toString().toBoolean())
        } finally {
            controller.close()
            sc.cancel()
        }
    }

    @Test
    fun busyLoadThresholdAndRoundingAreHonest() {
        assertFalse(
            DesktopFocusHostCapsPolicy.available(enabled = true, modelReady = true, rtcReady = true, load = 0.9),
        )
        assertFalse(
            DesktopFocusHostCapsPolicy.available(enabled = true, modelReady = true, rtcReady = true, load = 0.95),
        )
        assertTrue(
            DesktopFocusHostCapsPolicy.available(enabled = true, modelReady = true, rtcReady = true, load = 0.89),
        )
        assertFalse(
            DesktopFocusHostCapsPolicy.available(enabled = false, modelReady = true, rtcReady = true, load = 0.0),
        )
        assertFalse(
            DesktopFocusHostCapsPolicy.available(enabled = true, modelReady = false, rtcReady = true, load = 0.0),
        )
        assertFalse(
            DesktopFocusHostCapsPolicy.available(enabled = true, modelReady = true, rtcReady = false, load = 0.0),
        )
        assertEquals(0.0, DesktopFocusHostCapsPolicy.roundLoad(-1.0))
        assertEquals(1.0, DesktopFocusHostCapsPolicy.roundLoad(2.0))
        assertEquals(0.95, DesktopFocusHostCapsPolicy.roundLoad(0.96))
    }

    @Test
    fun rebindingInvalidatesPendingOfferAcceptAndStaleHostReleaseAcrossAToBToA() = runBlocking {
        val sc = scope()
        val backend = FakeHostBackend()
        val acceptEntered = CompletableDeferred<Unit>()
        val releaseAccept = CompletableDeferred<Unit>()
        val answerers = CopyOnWriteArrayList<TestAnswerer>()
        val factoryCalls = AtomicInteger()
        val callbacks = Channel<String>(Channel.UNLIMITED)
        val controller = DesktopFocusHostController(
            scope = sc,
            prefs = FocusTestPrefs(),
            backend = backend,
            capsUpdater = {},
            runLoops = false,
            answererFactory = {
                factoryCalls.incrementAndGet()
                TestAnswerer(acceptEntered, releaseAccept).also { answerers += it }
            },
        )
        controller.onBindingCallbackFinishedForTest = { callbacks.trySend(it) }
        DesktopTestBroker().use { brokerA ->
            DesktopTestBroker().use { brokerB ->
                val httpA = HttpClient { install(WebSockets) }
                val httpB = HttpClient { install(WebSockets) }
                val clientA = connectedClient(brokerA, httpA, "pcA")
                val clientB = connectedClient(brokerB, httpB, "pcB")
                try {
                    controller.start()
                    controller.enable(byUser = true)
                    controller.attachConnect(clientA)
                    val oldRtcHandler = clientA.onRtcHost
                    val oldReleaseHandler = clientA.onHostRelease
                    brokerA.pushRaw(offerMessage("phone1", "sid-a", "v=0 offer-a"))
                    withTimeout(3_000) { acceptEntered.await() }
                    val oldAnswerer = answerers.single()

                    // A -> B -> A while A's accept is still suspended: the old offer and answerer are invalidated.
                    controller.attachConnect(clientB)
                    controller.attachConnect(clientA)
                    assertTrue(awaitTrue { oldAnswerer.closed.get() }, "rebinding must close the pending answerer")
                    releaseAccept.complete(Unit)
                    assertEquals("rtc", withTimeout(3_000) { callbacks.receive() }, "stale offer callback must settle")
                    brokerBarrier(clientA)
                    brokerBarrier(clientB)
                    assertTrue(brokerA.receivedMessages("rtc.answer").isEmpty(), "stale A answer must not be sent")
                    assertTrue(brokerB.receivedMessages("rtc.answer").isEmpty(), "stale answer must not be routed through B")
                    assertEquals(1, factoryCalls.get(), "stale callback must not create a new answerer")

                    // Captured callbacks from the first A binding must be rejected even after A is bound again.
                    oldRtcHandler?.invoke(offerMessage("phone1", "sid-old-callback", "v=0 stale"))
                    oldReleaseHandler?.invoke(HostInfo(deviceId = "phone", name = "Phone", platform = "android", online = true))
                    val settledKinds = List(2) { withTimeout(3_000) { callbacks.receive() } }.toSet()
                    assertEquals(setOf("rtc", "release"), settledKinds, "stale binding callbacks must settle")
                    brokerBarrier(clientA)
                    brokerBarrier(clientB)
                    assertTrue(controller.isEnabled, "stale host.release must not disable the rebound host")
                    assertEquals(1, factoryCalls.get())
                    assertTrue(brokerA.receivedMessages("rtc.answer").isEmpty())

                    // The current A binding still owns role release.
                    clientA.onHostRelease?.invoke(HostInfo(deviceId = "phone", name = "Phone", platform = "android", online = true))
                    assertEquals("release", withTimeout(3_000) { callbacks.receive() })
                    assertFalse(controller.isEnabled, "current host.release must still disable the host")
                } finally {
                    controller.close()
                    runCatching { clientA.close() }
                    runCatching { clientB.close() }
                    runCatching { httpA.close() }
                    runCatching { httpB.close() }
                }
            }
        }
        sc.cancel()
    }

    @Test
    fun hostCoreSeparatesThroughControllerAndHandlesSeekEpochs() = runBlocking {
        val sc = scope()
        val backend = FakeHostBackend()
        val controller = DesktopFocusHostController(
            scope = sc,
            prefs = FocusTestPrefs(),
            backend = backend,
            sourceFactory = HostSourceFactory { _, _ -> TestHostSource(2L * WindowsMdxGrid.STEP_48) },
            timing = HostTiming(
                jobWaitMs = 20L,
                bufferPollMs = 5L,
                needIdleMs = 10L,
                needRepeatMs = 20L,
                earlyHoldMs = 100L,
                idleGcMs = 60_000L,
                idleCloseMs = 60_000L,
                jobStallMs = 5_000L,
                sendBackpressureMs = 50L,
            ),
            capsUpdater = {},
            runLoops = false,
        )
        try {
            controller.start()
            controller.enable(byUser = true)
            val link = TestHostLink()
            controller.attachHostLink("peer", "sid1", link)
            awaitHostAttached(link)
            link.pushCtrl(
                buildJsonObject {
                    put("t", "job.open")
                    put("job", 1)
                    put("epoch", 1)
                    put("track_id", "t1")
                    put("itag", "251")
                    put("codec", "opus")
                    put("container", "webm")
                    put("sr", 48_000)
                    put("channels", 2)
                    put("duration_samples", 2L * WindowsMdxGrid.STEP_48)
                    put("content_length", 1_000)
                    put("init_size", 0)
                    put("from", 0)
                    put("until", 2L * WindowsMdxGrid.STEP_48)
                },
            )
            assertTrue(awaitTrue { link.frames.any { it.kind == XaFrame.KIND_INST_PCM && it.epoch == 1 } })
            link.pushCtrl(
                buildJsonObject {
                    put("t", "job.seek")
                    put("job", 1)
                    put("epoch", 2)
                    put("from", WindowsMdxGrid.STEP_48)
                    put("until", 2L * WindowsMdxGrid.STEP_48)
                },
            )
            assertTrue(awaitTrue { link.frames.any { it.kind == XaFrame.KIND_INST_PCM && it.epoch == 2 } })
            assertTrue(link.ctrl.any { it["t"]?.toString() == "\"job.ack\"" })
        } finally {
            controller.close()
            sc.cancel()
        }
    }

    @Test
    fun workerFailureProducesJobErrorAndDryFallbackWithoutCrashingHost() = runBlocking {
        val sc = scope()
        val backend = FakeHostBackend()
        backend.separateResult = false
        val controller = DesktopFocusHostController(
            scope = sc,
            prefs = FocusTestPrefs(),
            backend = backend,
            sourceFactory = HostSourceFactory { _, _ -> TestHostSource(WindowsMdxGrid.STEP_48.toLong()) },
            timing = HostTiming(
                jobWaitMs = 10L,
                bufferPollMs = 5L,
                needIdleMs = 10L,
                needRepeatMs = 20L,
                earlyHoldMs = 100L,
                idleGcMs = 60_000L,
                idleCloseMs = 60_000L,
                jobStallMs = 5_000L,
                sendBackpressureMs = 50L,
            ),
            capsUpdater = {},
            runLoops = false,
        )
        try {
            controller.start()
            controller.enable(byUser = true)
            val link = TestHostLink()
            controller.attachHostLink("peer", "sid2", link)
            awaitHostAttached(link)
            link.pushCtrl(
                buildJsonObject {
                    put("t", "job.open")
                    put("job", 1)
                    put("epoch", 1)
                    put("track_id", "t1")
                    put("itag", "251")
                    put("codec", "opus")
                    put("container", "webm")
                    put("sr", 48_000)
                    put("channels", 2)
                    put("duration_samples", WindowsMdxGrid.STEP_48.toLong())
                    put("content_length", 1_000)
                    put("init_size", 0)
                    put("from", 0)
                    put("until", WindowsMdxGrid.STEP_48.toLong())
                },
            )
            assertTrue(
                awaitTrue {
                    link.ctrl.any { it["t"]?.toString() == "\"job.error\"" && it["code"]?.toString() == "\"model\"" }
                },
                "failed separator must surface a model job.error: ${link.ctrl}",
            )
            assertTrue(link.frames.isEmpty())
            assertTrue(backend.separateCalls >= 3)
            controller.refreshAvailability()
            assertTrue(controller.isEnabled)
        } finally {
            controller.close()
            sc.cancel()
        }
    }

    @Test
    fun sendBackpressureTimeoutSurfacesJobError() = runBlocking {
        val sc = scope()
        val backend = FakeHostBackend()
        var clock = 0L
        val controller = DesktopFocusHostController(
            scope = sc,
            prefs = FocusTestPrefs(),
            backend = backend,
            clock = { clock += 10L; clock },
            sourceFactory = HostSourceFactory { _, _ -> TestHostSource(WindowsMdxGrid.STEP_48.toLong()) },
            timing = HostTiming(
                jobWaitMs = 10L,
                bufferPollMs = 2L,
                needIdleMs = 10L,
                needRepeatMs = 20L,
                earlyHoldMs = 100L,
                idleGcMs = 60_000L,
                idleCloseMs = 60_000L,
                jobStallMs = 5_000L,
                sendBackpressureMs = 20L,
            ),
            capsUpdater = {},
            runLoops = false,
        )
        try {
            controller.start()
            controller.enable(byUser = true)
            val link = TestHostLink()
            link.buffered = 4L * 1024L * 1024L
            controller.attachHostLink("peer", "sid3", link)
            awaitHostAttached(link)
            link.pushCtrl(
                buildJsonObject {
                    put("t", "job.open")
                    put("job", 1)
                    put("epoch", 1)
                    put("track_id", "t1")
                    put("itag", "251")
                    put("codec", "opus")
                    put("container", "webm")
                    put("sr", 48_000)
                    put("channels", 2)
                    put("duration_samples", WindowsMdxGrid.STEP_48.toLong())
                    put("content_length", 1_000)
                    put("init_size", 0)
                    put("from", 0)
                    put("until", WindowsMdxGrid.STEP_48.toLong())
                },
            )
            assertTrue(
                awaitTrue {
                    link.ctrl.any { it["t"]?.toString() == "\"job.error\"" && it["code"]?.toString() == "\"timeout\"" }
                },
                "stalled send buffer must close the job with timeout: ${link.ctrl}",
            )
        } finally {
            controller.close()
            sc.cancel()
        }
    }

    @Test
    fun concurrentDistinctOffersSettleWithoutPhantomPendingSlots() = runBlocking {
        val sc = scope()
        val answerers = CopyOnWriteArrayList<GatedAnswerer>()
        val callbacks = Channel<String>(Channel.UNLIMITED)
        val controller = DesktopFocusHostController(
            scope = sc,
            prefs = FocusTestPrefs(),
            backend = FakeHostBackend(),
            capsUpdater = {},
            runLoops = false,
            answererFactory = { GatedAnswerer().also { answerers += it } },
        )
        controller.onBindingCallbackFinishedForTest = { callbacks.trySend(it) }
        DesktopTestBroker().use { broker ->
            val http = HttpClient { install(WebSockets) }
            val client = connectedClient(broker, http, "pc1")
            try {
                controller.start()
                controller.enable(byUser = true)
                controller.attachConnect(client)
                broker.pushRaw(offerMessage("phone1", "sid-1", "v=0 offer-1"))
                broker.pushRaw(offerMessage("phone2", "sid-2", "v=0 offer-2"))
                assertTrue(
                    awaitTrue(3_000) { answerers.size == 2 && answerers.all { it.entered.isCompleted } },
                    "both offers must be suspended in accept concurrently",
                )
                answerers.forEach { it.release.complete(Unit) }
                repeat(2) { assertEquals("rtc", withTimeout(3_000) { callbacks.receive() }) }
                brokerBarrier(client)
                assertEquals(2, broker.receivedMessages("rtc.answer").size, "both concurrent offers must settle with answers")
                assertTrue(answerers.none { it.closed.get() }, "both concurrent offers must remain active")
                for (i in 3..4) {
                    broker.pushRaw(offerMessage("phone$i", "sid-$i", "v=0 offer-$i"))
                    assertTrue(awaitTrue(3_000) { answerers.size == i }, "offer $i must reach answerer factory")
                    answerers[i - 1].release.complete(Unit)
                    assertEquals("rtc", withTimeout(3_000) { callbacks.receive() })
                }
                brokerBarrier(client)
                assertEquals(4, answerers.size)
                assertEquals(4, broker.receivedMessages("rtc.answer").size)
                assertTrue(answerers.none { it.closed.get() }, "all four peers must stay active without phantom pending slots")
            } finally {
                controller.close()
                runCatching { client.close() }
                runCatching { http.close() }
            }
        }
        sc.cancel()
    }

    @Test
    fun staleAnswerIsRejectedAfterReconnectBeforeReplacementSocketSend() = runBlocking {
        val sc = scope()
        val answerer = GatedAnswerer().also { it.release.complete(Unit) }
        val callbacks = Channel<String>(Channel.UNLIMITED)
        val answerReady = CompletableDeferred<Unit>()
        val releaseAnswer = CompletableDeferred<Unit>()
        val answerSettled = CompletableDeferred<Boolean>()
        val gated = AtomicBoolean(false)
        val controller = DesktopFocusHostController(
            scope = sc,
            prefs = FocusTestPrefs(),
            backend = FakeHostBackend(),
            capsUpdater = {},
            runLoops = false,
            answererFactory = { answerer },
        )
        controller.onBindingCallbackFinishedForTest = { callbacks.trySend(it) }
        controller.beforeRtcSendAdmissionForTest = { t, _ ->
            if (t == "rtc.answer" && gated.compareAndSet(false, true)) {
                answerReady.complete(Unit)
                releaseAnswer.await()
            }
        }
        controller.afterRtcSendSettledForTest = { t, _, sent ->
            if (t == "rtc.answer") answerSettled.complete(sent)
        }
        DesktopTestBroker().use { broker ->
            val http = HttpClient { install(WebSockets) }
            val client = connectedClient(broker, http, "pc1")
            try {
                controller.start()
                controller.enable(byUser = true)
                controller.attachConnect(client)
                val oldTicket = client.syncSession.value ?: error("client must publish a session ticket")
                broker.pushRaw(offerMessage("phone1", "sid-answer", "v=0 offer-answer"))
                withTimeout(3_000) { answerReady.await() }
                broker.disconnectAll()
                assertTrue(
                    awaitTrue(8_000) {
                        val cur = client.syncSession.value
                        cur != null && cur !== oldTicket && client.isCurrent(cur) && client.ui.value.ready
                    },
                    "client must reconnect with a replacement ticket",
                )
                releaseAnswer.complete(Unit)
                assertFalse(withTimeout(3_000) { answerSettled.await() }, "stale answer ticket must be rejected")
                assertEquals("rtc", withTimeout(3_000) { callbacks.receive() }, "stale answer callback must settle")
                brokerBarrier(client)
                assertTrue(broker.receivedMessages("rtc.answer").isEmpty(), "stale answer must not be sent through the replacement socket")
                assertTrue(answerer.closed.get(), "rejected answer must close its answerer")
            } finally {
                controller.close()
                runCatching { client.close() }
                runCatching { http.close() }
            }
        }
        sc.cancel()
    }

    @Test
    fun staleIceIsRejectedAfterReconnectBeforeReplacementSocketSend() = runBlocking {
        val sc = scope()
        val answerer = GatedAnswerer().also { it.release.complete(Unit) }
        val callbacks = Channel<String>(Channel.UNLIMITED)
        val iceReady = CompletableDeferred<Unit>()
        val releaseIce = CompletableDeferred<Unit>()
        val iceSettled = CompletableDeferred<Boolean>()
        val gated = AtomicBoolean(false)
        val controller = DesktopFocusHostController(
            scope = sc,
            prefs = FocusTestPrefs(),
            backend = FakeHostBackend(),
            capsUpdater = {},
            runLoops = false,
            answererFactory = { answerer },
        )
        controller.onBindingCallbackFinishedForTest = { callbacks.trySend(it) }
        controller.beforeRtcSendAdmissionForTest = { t, _ ->
            if (t == "rtc.ice" && gated.compareAndSet(false, true)) {
                iceReady.complete(Unit)
                releaseIce.await()
            }
        }
        controller.afterRtcSendSettledForTest = { t, _, sent ->
            if (t == "rtc.ice") iceSettled.complete(sent)
        }
        DesktopTestBroker().use { broker ->
            val http = HttpClient { install(WebSockets) }
            val client = connectedClient(broker, http, "pc1")
            try {
                controller.start()
                controller.enable(byUser = true)
                controller.attachConnect(client)
                val oldTicket = client.syncSession.value ?: error("client must publish a session ticket")
                broker.pushRaw(offerMessage("phone1", "sid-ice", "v=0 offer-ice"))
                assertEquals("rtc", withTimeout(5_000) { callbacks.receive() }, "answer must settle before ICE")
                brokerBarrier(client)
                assertEquals(1, broker.receivedMessages("rtc.answer").size)
                answerer.iceFlow.tryEmit(
                    IceCand("candidate:1 1 udp 2130706431 192.168.1.5 50000 typ host", "0", 0),
                )
                withTimeout(3_000) { iceReady.await() }
                broker.disconnectAll()
                assertTrue(
                    awaitTrue(8_000) {
                        val cur = client.syncSession.value
                        cur != null && cur !== oldTicket && client.isCurrent(cur) && client.ui.value.ready
                    },
                    "client must reconnect with a replacement ticket",
                )
                releaseIce.complete(Unit)
                assertFalse(withTimeout(3_000) { iceSettled.await() }, "stale ICE ticket must be rejected")
                brokerBarrier(client)
                assertTrue(broker.receivedMessages("rtc.ice").isEmpty(), "stale ICE must not be sent through the replacement socket")
                assertEquals(1, broker.receivedMessages("rtc.answer").size)
            } finally {
                controller.close()
                runCatching { client.close() }
                runCatching { http.close() }
            }
        }
        sc.cancel()
    }

    @Test
    fun corePeerDataChannelStopsWhenOriginalAuthorizationIsLost() = runBlocking {
        val sc = scope()
        val authorized = AtomicBoolean(true)
        val link = TestHostLink()
        val core = FocusHostCore(
            scope = sc,
            sourceFactory = HostSourceFactory { _, _ -> TestHostSource(WindowsMdxGrid.STEP_48.toLong()) },
            separator = object : HostSeparator {
                override val model: String = "test"
                override val device: String = "test"
                override suspend fun separate(window: ShortArray, out: ShortArray, ahead: () -> Long): Boolean {
                    for (i in out.indices) out[i] = 1
                    return true
                }
            },
            clock = { 1_000L },
            timing = HostTiming(
                jobWaitMs = 10L,
                bufferPollMs = 5L,
                needIdleMs = 10L,
                needRepeatMs = 20L,
                earlyHoldMs = 100L,
                idleGcMs = 60_000L,
                idleCloseMs = 60_000L,
                jobStallMs = 5_000L,
                sendBackpressureMs = 50L,
            ),
        )
        try {
            core.attach("phone1", "sid-auth", link, isAuthorized = { authorized.get() })
            assertTrue(awaitTrue { link.ctrl.any { it["t"]?.toString() == "\"host.state\"" } })
            link.pushCtrl(
                buildJsonObject {
                    put("t", "job.open")
                    put("job", 1)
                    put("epoch", 1)
                    put("track_id", "t1")
                    put("itag", "251")
                    put("codec", "opus")
                    put("container", "webm")
                    put("sr", 48_000)
                    put("channels", 2)
                    put("duration_samples", WindowsMdxGrid.STEP_48.toLong())
                    put("content_length", 1_000)
                    put("init_size", 0)
                    put("from", 0)
                    put("until", WindowsMdxGrid.STEP_48.toLong())
                },
            )
            assertTrue(awaitTrue { link.frames.any { it.kind == XaFrame.KIND_INST_PCM } })

            // Losing the peer's originating authorization must stop data-channel work and close the peer.
            authorized.set(false)
            link.pushCtrl(
                buildJsonObject {
                    put("t", "job.seek")
                    put("job", 1)
                    put("epoch", 2)
                    put("from", 0)
                    put("until", WindowsMdxGrid.STEP_48.toLong())
                },
            )
            assertTrue(awaitTrue { link.closed }, "lost origin authorization must close the data-channel peer")
            val framesAfterClose = link.frames.size
            link.pushCtrl(
                buildJsonObject {
                    put("t", "job.open")
                    put("job", 2)
                    put("epoch", 1)
                },
            )
            delay(100)
            assertEquals(framesAfterClose, link.frames.size, "closed unauthorized peer must not serve new jobs")
        } finally {
            core.closeAll()
            sc.cancel()
        }
    }

    @Test
    fun sameClientAccountReplacementClosesEstablishedPeersAndRejectsStaleSignalling() = runBlocking {
        val sc = scope()
        val answerers = CopyOnWriteArrayList<GatedAnswerer>()
        val callbacks = Channel<String>(Channel.UNLIMITED)
        val controller = DesktopFocusHostController(
            scope = sc,
            prefs = FocusTestPrefs(),
            backend = FakeHostBackend(),
            capsUpdater = {},
            runLoops = false,
            answererFactory = { GatedAnswerer().also { it.release.complete(Unit); answerers += it } },
        )
        controller.onBindingCallbackFinishedForTest = { callbacks.trySend(it) }
        DesktopTestBroker().use { broker ->
            val http = HttpClient { install(WebSockets) }
            val client = connectedClient(broker, http, "pc1")
            try {
                controller.start()
                controller.enable(byUser = true)
                controller.attachConnect(client)
                broker.pushRaw(offerMessage("phone1", "sid-a", "v=0 offer-a"))
                assertEquals("rtc", withTimeout(5_000) { callbacks.receive() }, "A offer must settle")
                val peerA = answerers.single()
                assertFalse(peerA.closed.get())
                brokerBarrier(client)
                assertEquals(1, broker.receivedMessages("rtc.answer").size)

                // Sign out on the same client: the established A peer and its data channel must close/invalidate.
                withTimeout(15_000) { client.signOut() }
                assertTrue(awaitTrue { peerA.closed.get() }, "sign-out must close established Focus peers")
                assertTrue(awaitTrue { client.syncSession.value == null })

                // Authenticate B on the same client; stale signalling for A's sid must not reach or revive A's peer.
                broker.nextIdentity("b2", "pc1", "tok-b")
                val loginB = withTimeout(60_000) { client.pair("123456") }
                assertTrue(loginB.isSuccess, "B login on the same client should succeed: $loginB")
                assertTrue(
                    awaitTrue(10_000) {
                        val cur = client.syncSession.value
                        cur != null && client.isCurrent(cur) && client.ui.value.ready
                    },
                    "B must publish a live session ticket",
                )
                val ticketB = client.syncSession.value ?: error("missing B ticket")
                assertEquals("b2", ticketB.accountId)
                broker.pushRaw(
                    buildJsonObject {
                        put("t", "rtc.close")
                        put("from", "phone1")
                        put("sid", "sid-a")
                    },
                )
                broker.pushRaw(
                    buildJsonObject {
                        put("t", "rtc.ice")
                        put("from", "phone1")
                        put("sid", "sid-a")
                        put("candidate", "candidate:1 1 udp 2122260223 192.168.1.2 54400 typ host")
                        put("sdp_mid", "0")
                        put("sdp_mline_index", 0)
                    },
                )
                brokerBarrier(client)
                assertTrue(peerA.closed.get(), "A peer must stay closed after B authentication")
                assertTrue(peerA.remoteIce.isEmpty(), "stale signalling must not reach A's closed peer")
                assertTrue(broker.receivedMessages("rtc.ice").isEmpty(), "host must not emit ICE for stale A peer")

                // A fresh B offer is answered on B's ticket; A's peer is not resurrected.
                broker.pushRaw(offerMessage("laptop", "sid-b", "v=0 offer-b"))
                assertTrue(awaitTrue(5_000) { answerers.size == 2 }, "B offer must reach the answerer factory")
                val peerB = answerers.last()
                assertTrue(
                    awaitTrue(5_000) { broker.receivedMessages("rtc.answer").size == 2 },
                    "B offer must be answered on B's ticket",
                )
                assertFalse(peerB.closed.get())
                brokerBarrier(client)
                assertEquals(2, broker.receivedMessages("rtc.answer").size)
                assertTrue(peerA.closed.get())
            } finally {
                controller.close()
                runCatching { client.close() }
                runCatching { http.close() }
            }
        }
        sc.cancel()
    }

    @Test
    fun staleTicketCollectorObservationCannotInvalidateReplacementPeer() = runBlocking {
        val sc = scope()
        val answerers = CopyOnWriteArrayList<GatedAnswerer>()
        val messages = MessageBarriers()
        val staleEntered = CompletableDeferred<Unit>()
        val releaseStale = CompletableDeferred<Unit>()
        val staleObservationFinished = CompletableDeferred<Unit>()
        val staleGate = AtomicBoolean(false)
        val controller = DesktopFocusHostController(
            scope = sc,
            prefs = FocusTestPrefs(),
            backend = FakeHostBackend(),
            capsUpdater = {},
            runLoops = false,
            answererFactory = { GatedAnswerer().also { it.release.complete(Unit); answerers += it } },
        )
        controller.onRtcMessageFinishedForTest = { t, sid -> messages.record(t, sid) }
        controller.beforeBindingTicketObservationForTest = { ticket ->
            if (ticket == null && staleGate.compareAndSet(false, true)) {
                staleEntered.complete(Unit)
                releaseStale.await()
            }
        }
        controller.afterBindingTicketObservationForTest = { ticket ->
            if (ticket == null) staleObservationFinished.complete(Unit)
        }
        DesktopTestBroker().use { broker ->
            val http = HttpClient { install(WebSockets) }
            val client = connectedClient(broker, http, "pc1")
            try {
                controller.start()
                controller.enable(byUser = true)
                controller.attachConnect(client)

                // Sign out: the collector observes null but is gated before applying its observation.
                withTimeout(15_000) { client.signOut() }
                withTimeout(3_000) { staleEntered.await() }

                // B authenticates on the same client and establishes a live offer while the stale null is gated.
                broker.nextIdentity("b2", "pc1", "tok-b")
                val loginB = withTimeout(60_000) { client.pair("123456") }
                assertTrue(loginB.isSuccess, "B login on the same client should succeed: $loginB")
                assertTrue(
                    awaitTrue(10_000) {
                        val cur = client.syncSession.value
                        cur != null && cur.accountId == "b2" && client.isCurrent(cur) && client.ui.value.ready
                    },
                    "B must publish a live session ticket",
                )
                broker.pushRaw(offerMessage("laptop", "sid-b", "v=0 offer-b"))
                messages.await("rtc.offer", "sid-b")
                val bAnswerer = answerers.single()
                brokerBarrier(client)
                assertEquals(1, broker.receivedMessages("rtc.answer").size, "B offer must be answered")
                assertFalse(bAnswerer.closed.get())

                // Releasing the stale null observation must not invalidate B's fresh peer.
                releaseStale.complete(Unit)
                withTimeout(3_000) { staleObservationFinished.await() }
                brokerBarrier(client)
                assertFalse(bAnswerer.closed.get(), "stale collector observation must not close B's peer")
                assertEquals(1, broker.receivedMessages("rtc.answer").size, "B answer must stay established")
            } finally {
                releaseStale.complete(Unit)
                controller.close()
                runCatching { client.close() }
                runCatching { http.close() }
            }
        }
        sc.cancel()
    }

    @Test
    fun rtcCloseCancelsAnswerSuspendedAtSendAdmissionWithoutLateAnswer() = runBlocking {
        val sc = scope()
        val answerers = CopyOnWriteArrayList<GatedAnswerer>()
        val messages = MessageBarriers()
        val sendEntered = CompletableDeferred<Unit>()
        val releaseSend = CompletableDeferred<Unit>()
        val sendSettled = CompletableDeferred<Boolean>()
        val controller = DesktopFocusHostController(
            scope = sc,
            prefs = FocusTestPrefs(),
            backend = FakeHostBackend(),
            capsUpdater = {},
            runLoops = false,
            answererFactory = { GatedAnswerer().also { it.release.complete(Unit); answerers += it } },
        )
        controller.onRtcMessageFinishedForTest = { t, sid -> messages.record(t, sid) }
        controller.beforeRtcSendAdmissionForTest = { t, sid ->
            if (t == "rtc.answer" && sid == "sid-cancel") {
                sendEntered.complete(Unit)
                withContext(NonCancellable) { releaseSend.await() }
            }
        }
        controller.afterRtcSendSettledForTest = { t, sid, sent ->
            if (t == "rtc.answer" && sid == "sid-cancel") sendSettled.complete(sent)
        }
        DesktopTestBroker().use { broker ->
            val http = HttpClient { install(WebSockets) }
            val client = connectedClient(broker, http, "pc1")
            try {
                controller.start()
                controller.enable(byUser = true)
                controller.attachConnect(client)
                broker.pushRaw(offerMessage("phone1", "sid-cancel", "v=0 offer-cancel"))
                withTimeout(3_000) { sendEntered.await() }
                val answerer = answerers.single()
                assertFalse(answerer.closed.get())

                broker.pushRaw(
                    buildJsonObject {
                        put("t", "rtc.close")
                        put("from", "phone1")
                        put("sid", "sid-cancel")
                    },
                )
                messages.await("rtc.close", "sid-cancel")
                assertTrue(answerer.closed.get(), "rtc.close must close the suspended answerer immediately")
                assertEquals(0, controller.pendingOffersForTest(), "closed offer must release its reservation")

                // The admission gate does not observe cancellation; final authorization must still reject the send.
                releaseSend.complete(Unit)
                messages.await("rtc.offer", "sid-cancel")
                assertFalse(withTimeout(3_000) { sendSettled.await() }, "cancelled offer must not send an answer")
                brokerBarrier(client)
                assertTrue(
                    broker.receivedMessages("rtc.answer").none { it["sid"]?.toString()?.contains("sid-cancel") == true },
                    "closed offer must not send a late answer",
                )
            } finally {
                releaseSend.complete(Unit)
                controller.close()
                runCatching { client.close() }
                runCatching { http.close() }
            }
        }
        sc.cancel()
    }

    @Test
    fun brokerErrorCancelsSuspendedPendingOfferWithoutLateAnswer() = runBlocking {
        val sc = scope()
        val answerers = CopyOnWriteArrayList<GatedAnswerer>()
        val messages = MessageBarriers()
        val sendEntered = CompletableDeferred<Unit>()
        val releaseSend = CompletableDeferred<Unit>()
        val controller = DesktopFocusHostController(
            scope = sc,
            prefs = FocusTestPrefs(),
            backend = FakeHostBackend(),
            capsUpdater = {},
            runLoops = false,
            answererFactory = { GatedAnswerer().also { it.release.complete(Unit); answerers += it } },
        )
        controller.onRtcMessageFinishedForTest = { t, sid -> messages.record(t, sid) }
        controller.beforeRtcSendAdmissionForTest = { t, sid ->
            if (t == "rtc.answer" && sid == "sid-error") {
                sendEntered.complete(Unit)
                releaseSend.await()
            }
        }
        DesktopTestBroker().use { broker ->
            val http = HttpClient { install(WebSockets) }
            val client = connectedClient(broker, http, "pc1")
            try {
                controller.start()
                controller.enable(byUser = true)
                controller.attachConnect(client)
                broker.pushRaw(offerMessage("phone1", "sid-error", "v=0 offer-error"))
                withTimeout(3_000) { sendEntered.await() }
                val answerer = answerers.single()
                broker.pushRaw(
                    buildJsonObject {
                        put("t", "error")
                        put("sid", "sid-error")
                        put("code", "bad_offer")
                    },
                )
                messages.await("error", "sid-error")
                messages.await("rtc.offer", "sid-error")
                assertTrue(answerer.closed.get(), "broker error must close the pending answerer")
                assertEquals(0, controller.pendingOffersForTest(), "broker error must release the offer reservation")
                releaseSend.complete(Unit)
                brokerBarrier(client)
                assertTrue(
                    broker.receivedMessages("rtc.answer").none { it["sid"]?.toString()?.contains("sid-error") == true },
                    "errored offer must not send a late answer",
                )
            } finally {
                releaseSend.complete(Unit)
                controller.close()
                runCatching { client.close() }
                runCatching { http.close() }
            }
        }
        sc.cancel()
    }

    @Test
    fun suspendedAnswerDeliveryRetainsReservationQueuesIceAndClosesOnRtcClose() = runBlocking {
        val sc = scope()
        val answerers = CopyOnWriteArrayList<GatedAnswerer>()
        val messages = MessageBarriers()
        val answerEntered = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val answerRelease = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val controller = DesktopFocusHostController(
            scope = sc,
            prefs = FocusTestPrefs(),
            backend = FakeHostBackend(),
            capsUpdater = {},
            runLoops = false,
            answererFactory = { GatedAnswerer().also { it.release.complete(Unit); answerers += it } },
        )
        controller.onRtcMessageFinishedForTest = { t, sid -> messages.record(t, sid) }
        controller.beforeRtcSendAdmissionForTest = { t, sid ->
            if (t == "rtc.answer") {
                val entered = answerEntered.computeIfAbsent(sid) { CompletableDeferred() }
                val release = answerRelease.computeIfAbsent(sid) { CompletableDeferred() }
                entered.complete(Unit)
                release.await()
            }
        }
        DesktopTestBroker().use { broker ->
            val http = HttpClient { install(WebSockets) }
            val client = connectedClient(broker, http, "pc1")
            try {
                controller.start()
                controller.enable(byUser = true)
                controller.attachConnect(client)

                // ICE during suspended answer delivery must be queued and applied once the peer registers.
                broker.pushRaw(offerMessage("phone1", "sid-ice", "v=0 offer-ice"))
                val iceEntered = answerEntered.computeIfAbsent("sid-ice") { CompletableDeferred() }
                withTimeout(3_000) { iceEntered.await() }
                val iceAnswerer = answerers.single()
                val candidate = "candidate:1 1 udp 2122260223 192.168.1.2 54400 typ host"
                broker.pushRaw(
                    buildJsonObject {
                        put("t", "rtc.ice")
                        put("from", "phone1")
                        put("sid", "sid-ice")
                        put("candidate", candidate)
                        put("sdp_mid", "0")
                        put("sdp_mline_index", 0)
                    },
                )
                messages.await("rtc.ice", "sid-ice")
                assertTrue(iceAnswerer.remoteIce.isEmpty(), "ICE must wait for registration during suspended send")
                answerRelease.computeIfAbsent("sid-ice") { CompletableDeferred() }.complete(Unit)
                messages.await("rtc.offer", "sid-ice")
                assertTrue(
                    iceAnswerer.remoteIce.any { it.candidate == candidate },
                    "queued ICE must reach the answerer",
                )
                assertFalse(iceAnswerer.closed.get())
                brokerBarrier(client)
                assertEquals(1, broker.receivedMessages("rtc.answer").size)

                // rtc.close during suspended answer delivery must close the answerer immediately and not register.
                broker.pushRaw(offerMessage("phone1", "sid-close", "v=0 offer-close"))
                val closeEntered = answerEntered.computeIfAbsent("sid-close") { CompletableDeferred() }
                withTimeout(3_000) { closeEntered.await() }
                val closeAnswerer = answerers.last()
                assertFalse(closeAnswerer.closed.get())
                broker.pushRaw(
                    buildJsonObject {
                        put("t", "rtc.close")
                        put("from", "phone1")
                        put("sid", "sid-close")
                    },
                )
                messages.await("rtc.close", "sid-close")
                messages.await("rtc.offer", "sid-close")
                assertTrue(closeAnswerer.closed.get(), "rtc.close must close suspended answerer immediately")
                answerRelease.computeIfAbsent("sid-close") { CompletableDeferred() }.complete(Unit)
                brokerBarrier(client)
                assertTrue(closeAnswerer.closed.get(), "cancelled offer must not register")
                assertTrue(
                    broker.receivedMessages("rtc.answer").none { it["sid"]?.toString()?.contains("sid-close") == true },
                    "closed offer must not send an answer after cancellation",
                )
            } finally {
                controller.close()
                runCatching { client.close() }
                runCatching { http.close() }
            }
        }
        sc.cancel()
    }

    @Test
    fun suspendedAnswerDeliveryReservationCountsAgainstMaxPeers() = runBlocking {
        val sc = scope()
        val answerers = CopyOnWriteArrayList<GatedAnswerer>()
        val messages = MessageBarriers()
        val answerEntered = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val answerRelease = java.util.concurrent.ConcurrentHashMap<String, CompletableDeferred<Unit>>()
        val controller = DesktopFocusHostController(
            scope = sc,
            prefs = FocusTestPrefs(),
            backend = FakeHostBackend(),
            capsUpdater = {},
            runLoops = false,
            answererFactory = { GatedAnswerer().also { it.release.complete(Unit); answerers += it } },
        )
        controller.onRtcMessageFinishedForTest = { t, sid -> messages.record(t, sid) }
        controller.beforeRtcSendAdmissionForTest = { t, sid ->
            if (t == "rtc.answer") {
                val entered = answerEntered.computeIfAbsent(sid) { CompletableDeferred() }
                val release = answerRelease.computeIfAbsent(sid) { CompletableDeferred() }
                entered.complete(Unit)
                release.await()
            }
        }
        DesktopTestBroker().use { broker ->
            val http = HttpClient { install(WebSockets) }
            val client = connectedClient(broker, http, "pc1")
            try {
                controller.start()
                controller.enable(byUser = true)
                controller.attachConnect(client)
                for (i in 1..4) {
                    broker.pushRaw(offerMessage("phone$i", "sid-$i", "v=0 offer-$i"))
                    val entered = answerEntered.computeIfAbsent("sid-$i") { CompletableDeferred() }
                    withTimeout(3_000) { entered.await() }
                }
                assertEquals(4, answerers.size)
                assertEquals(4, controller.pendingOffersForTest(), "at most four offers may be reserved")
                assertTrue(answerers.none { it.closed.get() })

                broker.pushRaw(offerMessage("phone5", "sid-5", "v=0 offer-5"))
                val fifth = answerEntered.computeIfAbsent("sid-5") { CompletableDeferred() }
                withTimeout(3_000) { fifth.await() }
                messages.await("rtc.offer", "sid-1")
                assertTrue(answerers.first().closed.get(), "fifth offer must evict/close oldest reservation")
                assertEquals(5, answerers.size)
                assertEquals(4, controller.pendingOffersForTest(), "evicted reservation must not raise reservations past four")
                assertEquals(4, answerers.count { !it.closed.get() }, "at most four reservations may stay live")

                for (release in answerRelease.values) release.complete(Unit)
                for (i in 2..5) messages.await("rtc.offer", "sid-$i")
                brokerBarrier(client)
                val answers = broker.receivedMessages("rtc.answer")
                assertEquals(4, answers.size, "only four surviving offers may answer")
                assertTrue(answers.none { it["sid"]?.toString()?.contains("sid-1") == true }, "evicted offer must not answer late")
                assertEquals(4, answerers.count { !it.closed.get() }, "four surviving offers register")
                assertEquals(0, controller.pendingOffersForTest(), "all offers must settle")
            } finally {
                controller.close()
                runCatching { client.close() }
                runCatching { http.close() }
            }
        }
        sc.cancel()
    }
}
