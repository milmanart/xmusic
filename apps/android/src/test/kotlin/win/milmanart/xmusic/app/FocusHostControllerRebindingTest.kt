package win.milmanart.xmusic.app

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.connect.HostInfo
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.offload.IceCand
import win.milmanart.xmusic.offload.LinkState
import win.milmanart.xmusic.offload.RtcAnswerer

class FocusHostControllerRebindingTest {
    private class MapPrefs : Prefs {
        private val map = LinkedHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private class FakeLocalFocus : FocusHostLocalBridge {
        override val npuAvailableFlow: StateFlow<Boolean?> = MutableStateFlow(true)
        override val runtime: StateFlow<FocusRuntime> = MutableStateFlow(FocusRuntime())
        override val moduleChoice: StateFlow<String?> = MutableStateFlow("1")
        override val focusHostMock: Boolean get() = true
        override val moduleEnabledForHost: Boolean get() = true
        override val hostModelReady: Boolean get() = true
        override val npuAvailable: Boolean get() = true
        override val hostDevice: String get() = "Mock"
        override fun probeNpu() = Unit
        override fun setHostEnabled(on: Boolean) = Unit
        override suspend fun separateForHost(window: ShortArray, out: ShortArray, ahead: () -> Long): Boolean = false
    }

    private data class RtcSend(val ticket: Any, val t: String, val to: String, val sid: String, val extra: JsonObject)

    private class FakeEndpoint : FocusHostEndpoint {
        override val identity: Any = Any()
        private val uiState = MutableStateFlow(ConnectUi(linked = true, ready = true, deviceId = "me"))
        override val ui: StateFlow<ConnectUi> get() = uiState
        @Volatile var currentTicket: Any? = null
        @Volatile var current: Boolean = true
        override val ticket: Any? get() = currentTicket
        override fun isCurrent(ticket: Any?): Boolean = current && ticket != null && ticket === currentTicket
        val capsUpdates = CopyOnWriteArrayList<Boolean>()
        override fun updateCaps(hostTakeover: Boolean) {
            capsUpdates.add(hostTakeover)
        }
        val sends = CopyOnWriteArrayList<RtcSend>()
        override suspend fun sendRtcScoped(ticket: Any, t: String, to: String, sid: String, extra: JsonObject) {
            sends.add(RtcSend(ticket, t, to, sid, extra))
        }
        @Volatile var capsHandler: (() -> JsonObject)? = null
        @Volatile var releaseHandler: ((HostInfo?) -> Unit)? = null
        @Volatile var rtcHandler: ((JsonObject) -> Unit)? = null
        override fun installCallbacks(
            caps: () -> JsonObject,
            release: (HostInfo?) -> Unit,
            rtc: (JsonObject) -> Unit,
        ) {
            capsHandler = caps
            releaseHandler = release
            rtcHandler = rtc
        }
        override fun detachCallbacks(
            caps: () -> JsonObject,
            release: (HostInfo?) -> Unit,
            rtc: (JsonObject) -> Unit,
        ) {
            if (capsHandler === caps) capsHandler = null
            if (releaseHandler === release) releaseHandler = null
            if (rtcHandler === rtc) rtcHandler = null
        }
    }

    private class TestAnswerer(
        private val acceptEntered: CompletableDeferred<Unit>? = null,
        private val releaseAccept: CompletableDeferred<Unit>? = null,
    ) : RtcAnswerer {
        val closed = AtomicBoolean(false)
        private val localIceFlow = MutableSharedFlow<IceCand?>(replay = 1, extraBufferCapacity = 8)
        private val stateFlow = MutableStateFlow(LinkState.CONNECTING)
        override suspend fun accept(offerSdp: String): String {
            acceptEntered?.complete(Unit)
            releaseAccept?.await()
            return "v=0 answer"
        }
        override fun addRemoteIce(candidate: String, sdpMid: String?, sdpMLineIndex: Int) = Unit
        override val localIce: Flow<IceCand?> get() = localIceFlow
        override val state: StateFlow<LinkState> get() = stateFlow
        override fun sendXa(bytes: ByteArray): Boolean = false
        override fun sendXc(text: String): Boolean = false
        override val xaBuffered: Long = 0L
        override val xaIn: Flow<ByteArray> = emptyFlow()
        override val xcIn: Flow<String> = emptyFlow()
        override fun close() {
            closed.set(true)
        }
        fun emitIce(candidate: IceCand?) {
            localIceFlow.tryEmit(candidate)
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 3_000L, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(10L)
        }
        return condition()
    }

    private fun offer(from: String, sid: String, sdp: String): JsonObject = buildJsonObject {
        put("t", "rtc.offer")
        put("from", from)
        put("sid", sid)
        put("sdp", sdp)
    }

    @Test
    fun rebindingGatesPendingAcceptAndStaleHostReleaseAcrossAToBToA() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val prefs = MapPrefs()
        val local = FakeLocalFocus()
        val acceptEntered = CompletableDeferred<Unit>()
        val releaseAccept = CompletableDeferred<Unit>()
        val answerers = CopyOnWriteArrayList<TestAnswerer>()
        val factoryCalls = AtomicInteger()
        val endpointA = FakeEndpoint().apply { currentTicket = "ticket-a" }
        val endpointB = FakeEndpoint().apply { currentTicket = "ticket-b" }
        var provider: FocusHostEndpoint? = endpointA
        val controller = FocusHostController(
            scope = scope,
            prefs = prefs,
            localFocus = local,
            endpointProvider = { provider },
            answererFactory = {
                factoryCalls.incrementAndGet()
                TestAnswerer(acceptEntered, releaseAccept).also { answerers.add(it) }
            },
            log = {},
        )
        try {
            controller.rebindEndpoint(endpointA)
            controller.enable(byUser = true)
            assertTrue(awaitTrue { controller.isEnabled }, "host should enable")
            val firstRtc = assertNotNull(endpointA.rtcHandler)
            val firstRelease = assertNotNull(endpointA.releaseHandler)

            val offerFinished = CompletableDeferred<Unit>()
            controller.onRtcFinishedForTest = { offerFinished.complete(Unit) }
            firstRtc.invoke(offer("laptop", "sid-a", "v=0 offer"))
            withTimeout(3_000) { acceptEntered.await() }
            val oldAnswerer = answerers.single()
            assertFalse(oldAnswerer.closed.get())

            // A -> B -> A while A's accept is still suspended: old offer/answerer must be invalidated.
            provider = endpointB
            controller.rebindEndpoint(endpointB)
            provider = endpointA
            controller.rebindEndpoint(endpointA)
            assertTrue(awaitTrue { oldAnswerer.closed.get() }, "rebinding must close pending answerer")
            releaseAccept.complete(Unit)
            withTimeout(3_000) { offerFinished.await() }
            assertTrue(endpointA.sends.isEmpty(), "stale A answer must not be sent")
            assertTrue(endpointB.sends.isEmpty(), "stale A answer must not be routed through B")
            assertEquals(1, factoryCalls.get(), "stale accept must not create another answerer")

            // Captured callbacks from the first A binding must stay rejected even after A is bound again.
            val staleRtcFinished = CompletableDeferred<Unit>()
            controller.onRtcFinishedForTest = { staleRtcFinished.complete(Unit) }
            firstRtc.invoke(offer("laptop", "sid-old-callback", "v=0 stale"))
            withTimeout(3_000) { staleRtcFinished.await() }
            assertEquals(1, factoryCalls.get(), "stale callback must not create an answerer")
            assertTrue(endpointA.sends.isEmpty())

            val staleReleaseFinished = CompletableDeferred<Unit>()
            controller.onReleaseFinishedForTest = { staleReleaseFinished.complete(Unit) }
            firstRelease.invoke(HostInfo(deviceId = "other", name = "Other", platform = "windows", online = true))
            withTimeout(3_000) { staleReleaseFinished.await() }
            assertTrue(controller.isEnabled, "stale host.release must not disable the rebound host")
            assertEquals("1", prefs.get("focus.host"))

            val currentReleaseFinished = CompletableDeferred<Unit>()
            controller.onReleaseFinishedForTest = { currentReleaseFinished.complete(Unit) }
            assertNotNull(endpointA.releaseHandler).invoke(
                HostInfo(deviceId = "other", name = "Other", platform = "windows", online = true),
            )
            withTimeout(3_000) { currentReleaseFinished.await() }
            assertFalse(controller.isEnabled, "current host.release must still disable the host")
            assertNull(prefs.get("focus.host"))
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun acceptDoesNotSendWhenConnectProviderChangesBeforeResume() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val acceptEntered = CompletableDeferred<Unit>()
        val releaseAccept = CompletableDeferred<Unit>()
        val answerers = CopyOnWriteArrayList<TestAnswerer>()
        val endpointA = FakeEndpoint().apply { currentTicket = "ticket-a" }
        val endpointB = FakeEndpoint().apply { currentTicket = "ticket-b" }
        var provider: FocusHostEndpoint? = endpointA
        val controller = FocusHostController(
            scope = scope,
            prefs = MapPrefs(),
            localFocus = FakeLocalFocus(),
            endpointProvider = { provider },
            answererFactory = { TestAnswerer(acceptEntered, releaseAccept).also { answerers.add(it) } },
            log = {},
        )
        try {
            controller.rebindEndpoint(endpointA)
            controller.enable(byUser = true)
            assertTrue(awaitTrue { controller.isEnabled })
            val rtcHandler = assertNotNull(endpointA.rtcHandler)
            val finished = CompletableDeferred<Unit>()
            controller.onRtcFinishedForTest = { finished.complete(Unit) }
            rtcHandler.invoke(offer("laptop", "sid-provider", "v=0 offer"))
            withTimeout(3_000) { acceptEntered.await() }
            val answerer = answerers.single()

            // The provider has already moved to B even before the rebind callback ran.
            provider = endpointB
            releaseAccept.complete(Unit)
            withTimeout(3_000) { finished.await() }
            assertTrue(endpointA.sends.isEmpty(), "answer must not use the retired provider")
            assertTrue(endpointB.sends.isEmpty(), "answer must not be routed through B")
            assertTrue(answerer.closed.get(), "mismatched provider must close the answerer")
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun answerAndIceUseCapturedSessionTicketScopedSends() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val answerers = CopyOnWriteArrayList<TestAnswerer>()
        val endpoint = FakeEndpoint().apply { currentTicket = "ticket-a" }
        val controller = FocusHostController(
            scope = scope,
            prefs = MapPrefs(),
            localFocus = FakeLocalFocus(),
            endpointProvider = { endpoint },
            answererFactory = { TestAnswerer().also { answerers.add(it) } },
            log = {},
        )
        try {
            controller.rebindEndpoint(endpoint)
            controller.enable(byUser = true)
            assertTrue(awaitTrue { controller.isEnabled })
            val rtcHandler = assertNotNull(endpoint.rtcHandler)
            rtcHandler.invoke(offer("laptop", "sid-live", "v=0 offer"))
            assertTrue(
                awaitTrue { endpoint.sends.any { it.t == "rtc.answer" } },
                "answer should be sent with the captured ticket",
            )
            val answerSend = endpoint.sends.first { it.t == "rtc.answer" }
            assertEquals("ticket-a", answerSend.ticket)
            assertEquals("laptop", answerSend.to)
            assertEquals("sid-live", answerSend.sid)

            val answerer = answerers.single()
            answerer.emitIce(IceCand("candidate:1 1 udp 2122260223 192.168.1.2 54400 typ host", "0", 0))
            assertTrue(
                awaitTrue { endpoint.sends.any { it.t == "rtc.ice" } },
                "ICE should be sent with the captured ticket",
            )
            val iceSend = endpoint.sends.first { it.t == "rtc.ice" }
            assertEquals("ticket-a", iceSend.ticket)
            assertEquals("laptop", iceSend.to)
            assertEquals("sid-live", iceSend.sid)
        } finally {
            scope.cancel()
        }
    }
}
