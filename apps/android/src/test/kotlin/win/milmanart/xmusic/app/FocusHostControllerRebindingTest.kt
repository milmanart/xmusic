package win.milmanart.xmusic.app

import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableSharedFlow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.emptyFlow
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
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
        private val ticketState = MutableStateFlow<Any?>(null)
        @Volatile var current: Boolean = true
        var currentTicket: Any?
            get() = ticketState.value
            set(value) {
                ticketState.value = value
            }
        override val ticket: Any? get() = ticketState.value
        override val sessionFlow: StateFlow<Any?> get() = ticketState
        override fun isCurrent(ticket: Any?): Boolean = current && ticket != null && ticket === ticketState.value
        val capsUpdates = CopyOnWriteArrayList<Boolean>()
        override fun updateCaps(hostTakeover: Boolean) {
            capsUpdates.add(hostTakeover)
        }
        @Volatile var beforeSend: (suspend (t: String, sid: String) -> Unit)? = null
        val sends = CopyOnWriteArrayList<RtcSend>()
        override suspend fun sendRtcScoped(ticket: Any, t: String, to: String, sid: String, extra: JsonObject) {
            beforeSend?.invoke(t, sid)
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
        val remoteIce = CopyOnWriteArrayList<IceCand>()
        private val localIceFlow = MutableSharedFlow<IceCand?>(replay = 1, extraBufferCapacity = 8)
        private val stateFlow = MutableStateFlow(LinkState.CONNECTING)
        override suspend fun accept(offerSdp: String): String {
            acceptEntered?.complete(Unit)
            releaseAccept?.await()
            return "v=0 answer"
        }
        override fun addRemoteIce(candidate: String, sdpMid: String?, sdpMLineIndex: Int) {
            remoteIce.add(IceCand(candidate, sdpMid, sdpMLineIndex))
        }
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

    private fun offer(from: String, sid: String, sdp: String): JsonObject = buildJsonObject {
        put("t", "rtc.offer")
        put("from", from)
        put("sid", sid)
        put("sdp", sdp)
    }

    private fun ice(from: String, sid: String, candidate: String): JsonObject = buildJsonObject {
        put("t", "rtc.ice")
        put("from", from)
        put("sid", sid)
        put("candidate", candidate)
        put("sdp_mid", "0")
        put("sdp_mline_index", 0)
    }

    private fun close(from: String, sid: String): JsonObject = buildJsonObject {
        put("t", "rtc.close")
        put("from", from)
        put("sid", sid)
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

    @Test
    fun sameClientAccountReplacementClosesEstablishedPeersAndRejectsStaleSignalling() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val answerers = CopyOnWriteArrayList<TestAnswerer>()
        val messages = MessageBarriers()
        val endpoint = FakeEndpoint().apply { currentTicket = "ticket-a" }
        var provider: FocusHostEndpoint? = endpoint
        val controller = FocusHostController(
            scope = scope,
            prefs = MapPrefs(),
            localFocus = FakeLocalFocus(),
            endpointProvider = { provider },
            answererFactory = { TestAnswerer().also { answerers.add(it) } },
            log = {},
        )
        controller.onRtcMessageFinishedForTest = { t, sid -> messages.record(t, sid) }
        try {
            controller.rebindEndpoint(endpoint)
            controller.enable(byUser = true)
            assertTrue(awaitTrue { controller.isEnabled })
            val rtcHandler = assertNotNull(endpoint.rtcHandler)
            rtcHandler.invoke(offer("laptop", "sid-a", "v=0 offer-a"))
            assertTrue(awaitTrue { endpoint.sends.any { it.t == "rtc.answer" && it.sid == "sid-a" } })
            val peerAnswerer = answerers.single()
            assertFalse(peerAnswerer.closed.get())

            // Sign out on the same client: established A peer must be closed/invalidated immediately.
            endpoint.currentTicket = null
            assertTrue(awaitTrue { peerAnswerer.closed.get() }, "sign-out must close established Focus peers")
            assertTrue(
                awaitTrue {
                    endpoint.ticket == null
                },
            )

            // Authenticate B on the same client; a stale A signalling message must not revive or address A's peer.
            endpoint.currentTicket = "ticket-b"
            rtcHandler.invoke(close("laptop", "sid-a"))
            rtcHandler.invoke(ice("laptop", "sid-a", "candidate:1 1 udp 2122260223 192.168.1.2 54400 typ host"))
            messages.await("rtc.close", "sid-a")
            messages.await("rtc.ice", "sid-a")
            assertTrue(peerAnswerer.closed.get(), "A peer must stay closed after B authentication")
            assertTrue(endpoint.sends.none { it.t == "rtc.ice" && it.sid == "sid-a" })

            // A fresh B offer can still be answered with B's ticket; stale A ticket is never reused.
            val before = answerers.size
            rtcHandler.invoke(offer("laptop", "sid-b", "v=0 offer-b"))
            assertTrue(awaitTrue { answerers.size > before })
            val bAnswerer = answerers.last()
            assertTrue(awaitTrue { endpoint.sends.any { it.t == "rtc.answer" && it.sid == "sid-b" } })
            val bAnswer = endpoint.sends.last { it.t == "rtc.answer" && it.sid == "sid-b" }
            assertEquals("ticket-b", bAnswer.ticket)
            assertFalse(bAnswerer.closed.get())
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun staleTicketCollectorObservationCannotInvalidateReplacementPeer() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val answerers = CopyOnWriteArrayList<TestAnswerer>()
        val messages = MessageBarriers()
        val endpoint = FakeEndpoint().apply { currentTicket = "ticket-a" }
        val staleEntered = CompletableDeferred<Unit>()
        val releaseStale = CompletableDeferred<Unit>()
        val staleObservationFinished = CompletableDeferred<Unit>()
        val bObservationFinished = CompletableDeferred<Unit>()
        val staleGate = AtomicBoolean(false)
        val controller = FocusHostController(
            scope = scope,
            prefs = MapPrefs(),
            localFocus = FakeLocalFocus(),
            endpointProvider = { endpoint },
            answererFactory = { TestAnswerer().also { answerers.add(it) } },
            log = {},
        )
        controller.onRtcMessageFinishedForTest = { t, sid -> messages.record(t, sid) }
        controller.beforeTicketObservationForTest = { ticket ->
            if (ticket == null && staleGate.compareAndSet(false, true)) {
                staleEntered.complete(Unit)
                releaseStale.await()
            }
        }
        controller.afterTicketObservationForTest = { ticket ->
            if (ticket == null) staleObservationFinished.complete(Unit)
            if (ticket == "ticket-b") bObservationFinished.complete(Unit)
        }
        try {
            controller.rebindEndpoint(endpoint)
            controller.enable(byUser = true)
            assertTrue(awaitTrue { controller.isEnabled })
            val rtcHandler = assertNotNull(endpoint.rtcHandler)

            // Sign out: the collector observes null but is gated before applying its observation.
            endpoint.currentTicket = null
            withTimeout(3_000) { staleEntered.await() }

            // B authenticates and establishes a fresh offer while the stale null observation is gated.
            endpoint.currentTicket = "ticket-b"
            rtcHandler.invoke(offer("laptop", "sid-b", "v=0 offer-b"))
            messages.await("rtc.offer", "sid-b")
            val bAnswerer = answerers.single()
            assertTrue(endpoint.sends.any { it.t == "rtc.answer" && it.sid == "sid-b" && it.ticket == "ticket-b" })
            assertFalse(bAnswerer.closed.get())

            // Releasing the stale null observation must not invalidate B's fresh peer.
            releaseStale.complete(Unit)
            withTimeout(3_000) { staleObservationFinished.await() }
            withTimeout(3_000) { bObservationFinished.await() }
            assertFalse(bAnswerer.closed.get(), "stale collector observation must not close B's peer")
            assertEquals(1, endpoint.sends.count { it.t == "rtc.answer" && it.sid == "sid-b" })
        } finally {
            releaseStale.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun suspendedAnswerDeliveryRetainsReservationQueuesIceAndClosesOnRtcClose() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val answerers = CopyOnWriteArrayList<TestAnswerer>()
        val messages = MessageBarriers()
        val endpoint = FakeEndpoint().apply { currentTicket = "ticket-a" }
        val releaseSends = HashMap<String, CompletableDeferred<Unit>>()
        val sendEntered = HashMap<String, CompletableDeferred<Unit>>()
        endpoint.beforeSend = { t, sid ->
            if (t == "rtc.answer") {
                val entered = synchronized(releaseSends) { sendEntered.getOrPut(sid) { CompletableDeferred() } }
                val release = synchronized(releaseSends) { releaseSends.getOrPut(sid) { CompletableDeferred() } }
                entered.complete(Unit)
                release.await()
            }
        }
        val controller = FocusHostController(
            scope = scope,
            prefs = MapPrefs(),
            localFocus = FakeLocalFocus(),
            endpointProvider = { endpoint },
            answererFactory = { TestAnswerer().also { answerers.add(it) } },
            log = {},
        )
        controller.onRtcMessageFinishedForTest = { t, sid -> messages.record(t, sid) }
        try {
            controller.rebindEndpoint(endpoint)
            controller.enable(byUser = true)
            assertTrue(awaitTrue { controller.isEnabled })
            val rtcHandler = assertNotNull(endpoint.rtcHandler)

            // Offer whose answer delivery is suspended: ICE during the gap must be queued and delivered on resume.
            rtcHandler.invoke(offer("laptop", "sid-ice", "v=0 offer-ice"))
            val iceEntered = synchronized(releaseSends) { sendEntered.getOrPut("sid-ice") { CompletableDeferred() } }
            withTimeout(3_000) { iceEntered.await() }
            val iceAnswerer = answerers.single()
            val candidate = "candidate:1 1 udp 2122260223 192.168.1.2 54400 typ host"
            rtcHandler.invoke(ice("laptop", "sid-ice", candidate))
            messages.await("rtc.ice", "sid-ice")
            assertTrue(iceAnswerer.remoteIce.isEmpty(), "ICE must wait for registration during suspended send")
            synchronized(releaseSends) { releaseSends.getValue("sid-ice") }.complete(Unit)
            messages.await("rtc.offer", "sid-ice")
            assertTrue(iceAnswerer.remoteIce.any { it.candidate == candidate }, "queued ICE must reach answerer")
            assertFalse(iceAnswerer.closed.get())
            assertEquals(1, endpoint.sends.count { it.t == "rtc.answer" && it.sid == "sid-ice" })

            // Offer whose answer delivery is suspended: rtc.close during the gap closes it immediately and it never registers.
            rtcHandler.invoke(offer("laptop", "sid-close", "v=0 offer-close"))
            val closeEntered = synchronized(releaseSends) { sendEntered.getOrPut("sid-close") { CompletableDeferred() } }
            withTimeout(3_000) { closeEntered.await() }
            val closeAnswerer = answerers.last()
            assertFalse(closeAnswerer.closed.get())
            rtcHandler.invoke(close("laptop", "sid-close"))
            messages.await("rtc.close", "sid-close")
            messages.await("rtc.offer", "sid-close")
            assertTrue(closeAnswerer.closed.get(), "rtc.close must close a suspended answerer immediately")
            synchronized(releaseSends) { releaseSends.getValue("sid-close") }.complete(Unit)
            assertTrue(closeAnswerer.closed.get(), "cancelled suspended offer must not register")
            assertEquals(1, endpoint.sends.count { it.t == "rtc.answer" }, "only the surviving offer may send an answer")
            assertTrue(endpoint.sends.none { it.t == "rtc.answer" && it.sid == "sid-close" })
        } finally {
            scope.cancel()
        }
    }

    @Test
    fun rtcCloseCancelsAnswerSuspendedAtSendAdmissionWithoutLateAnswer() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val answerers = CopyOnWriteArrayList<TestAnswerer>()
        val messages = MessageBarriers()
        val endpoint = FakeEndpoint().apply { currentTicket = "ticket-a" }
        val sendEntered = CompletableDeferred<Unit>()
        val releaseSend = CompletableDeferred<Unit>()
        val controller = FocusHostController(
            scope = scope,
            prefs = MapPrefs(),
            localFocus = FakeLocalFocus(),
            endpointProvider = { endpoint },
            answererFactory = { TestAnswerer().also { answerers.add(it) } },
            log = {},
        )
        controller.onRtcMessageFinishedForTest = { t, sid -> messages.record(t, sid) }
        controller.beforeRtcSendAdmissionForTest = { t, sid ->
            if (t == "rtc.answer" && sid == "sid-cancel") {
                sendEntered.complete(Unit)
                withContext(NonCancellable) { releaseSend.await() }
            }
        }
        try {
            controller.rebindEndpoint(endpoint)
            controller.enable(byUser = true)
            assertTrue(awaitTrue { controller.isEnabled })
            val rtcHandler = assertNotNull(endpoint.rtcHandler)
            rtcHandler.invoke(offer("phone1", "sid-cancel", "v=0 offer-cancel"))
            withTimeout(3_000) { sendEntered.await() }
            val answerer = answerers.single()
            assertFalse(answerer.closed.get())

            rtcHandler.invoke(close("phone1", "sid-cancel"))
            messages.await("rtc.close", "sid-cancel")
            assertTrue(answerer.closed.get(), "rtc.close must close the suspended answerer immediately")
            assertEquals(0, controller.pendingOffersForTest(), "closed offer must release its reservation")

            // The admission gate does not observe cancellation; final authorization must still reject the send.
            releaseSend.complete(Unit)
            messages.await("rtc.offer", "sid-cancel")
            assertTrue(endpoint.sends.none { it.t == "rtc.answer" && it.sid == "sid-cancel" })
        } finally {
            releaseSend.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun sendAdmissionDoesNotInvokeEndpointProviderUnderControllerLock() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val answerers = CopyOnWriteArrayList<TestAnswerer>()
        val messages = MessageBarriers()
        val endpointA = FakeEndpoint().apply { currentTicket = "ticket-a" }
        val endpointB = FakeEndpoint().apply { currentTicket = "ticket-b" }
        val bindingMonitor = Any()
        val currentProvider = AtomicReference<FocusHostEndpoint?>(endpointA)
        val watchProvider = AtomicBoolean(false)
        val providerAttempted = CountDownLatch(1)
        val sendEntered = CompletableDeferred<Unit>()
        val releaseSend = CompletableDeferred<Unit>()
        val controller = FocusHostController(
            scope = scope,
            prefs = MapPrefs(),
            localFocus = FakeLocalFocus(),
            endpointProvider = {
                if (watchProvider.get()) providerAttempted.countDown()
                synchronized(bindingMonitor) { currentProvider.get() }
            },
            answererFactory = { TestAnswerer().also { answerers.add(it) } },
            log = {},
        )
        controller.onRtcMessageFinishedForTest = { t, sid -> messages.record(t, sid) }
        controller.beforeRtcSendAdmissionForTest = { t, sid ->
            if (t == "rtc.answer" && sid == "sid-deadlock") {
                watchProvider.set(true)
                sendEntered.complete(Unit)
                releaseSend.await()
            }
        }
        val monitorHeld = CountDownLatch(1)
        val rebindDone = CountDownLatch(1)
        val rebindFailure = AtomicReference<Throwable?>()
        try {
            controller.rebindEndpoint(endpointA)
            controller.enable(byUser = true)
            assertTrue(awaitTrue { controller.isEnabled })
            val rtcHandler = assertNotNull(endpointA.rtcHandler)
            rtcHandler.invoke(offer("laptop", "sid-deadlock", "v=0 offer-deadlock"))
            withTimeout(3_000) { sendEntered.await() }
            val answerer = answerers.single()

            // Hold the shared binding monitor on another thread, then call rebindEndpoint while it is held.
            val rebindThread = Thread({
                try {
                    synchronized(bindingMonitor) {
                        monitorHeld.countDown()
                        assertTrue(
                            providerAttempted.await(3, TimeUnit.SECONDS),
                            "send admission must reach endpointProvider",
                        )
                        currentProvider.set(endpointB)
                        controller.rebindEndpoint(endpointB)
                    }
                } catch (t: Throwable) {
                    rebindFailure.set(t)
                } finally {
                    rebindDone.countDown()
                }
            }, "focus-rebind-deadlock-regression").apply {
                isDaemon = true
                start()
            }

            assertTrue(monitorHeld.await(3, TimeUnit.SECONDS), "binding monitor must be held")
            releaseSend.complete(Unit)
            messages.await("rtc.offer", "sid-deadlock", timeoutMs = 4_000L)
            assertTrue(rebindDone.await(3, TimeUnit.SECONDS), "rebindEndpoint must complete without deadlock")
            assertNull(rebindFailure.get(), "rebindEndpoint must not fail: ${rebindFailure.get()}")
            assertFalse(rebindThread.isAlive, "rebind thread must finish")
            assertTrue(answerer.closed.get(), "stale admission must be rejected and closed")
            assertTrue(endpointA.sends.none { it.t == "rtc.answer" && it.sid == "sid-deadlock" })
            assertTrue(endpointB.sends.none { it.t == "rtc.answer" && it.sid == "sid-deadlock" })
        } finally {
            releaseSend.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun brokerErrorCancelsSuspendedPendingOfferWithoutLateAnswer() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val answerers = CopyOnWriteArrayList<TestAnswerer>()
        val messages = MessageBarriers()
        val endpoint = FakeEndpoint().apply { currentTicket = "ticket-a" }
        val sendEntered = CompletableDeferred<Unit>()
        val releaseSend = CompletableDeferred<Unit>()
        val controller = FocusHostController(
            scope = scope,
            prefs = MapPrefs(),
            localFocus = FakeLocalFocus(),
            endpointProvider = { endpoint },
            answererFactory = { TestAnswerer().also { answerers.add(it) } },
            log = {},
        )
        controller.onRtcMessageFinishedForTest = { t, sid -> messages.record(t, sid) }
        controller.beforeRtcSendAdmissionForTest = { t, sid ->
            if (t == "rtc.answer" && sid == "sid-error") {
                sendEntered.complete(Unit)
                releaseSend.await()
            }
        }
        try {
            controller.rebindEndpoint(endpoint)
            controller.enable(byUser = true)
            assertTrue(awaitTrue { controller.isEnabled })
            val rtcHandler = assertNotNull(endpoint.rtcHandler)
            rtcHandler.invoke(offer("phone1", "sid-error", "v=0 offer-error"))
            withTimeout(3_000) { sendEntered.await() }
            val answerer = answerers.single()
            rtcHandler.invoke(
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
            assertTrue(endpoint.sends.none { it.t == "rtc.answer" && it.sid == "sid-error" })
        } finally {
            releaseSend.complete(Unit)
            scope.cancel()
        }
    }

    @Test
    fun suspendedAnswerDeliveryReservationCountsAgainstMaxPeers() = runBlocking {
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val answerers = CopyOnWriteArrayList<TestAnswerer>()
        val messages = MessageBarriers()
        val endpoint = FakeEndpoint().apply { currentTicket = "ticket-a" }
        val entered = HashMap<String, CompletableDeferred<Unit>>()
        val releases = HashMap<String, CompletableDeferred<Unit>>()
        endpoint.beforeSend = { t, sid ->
            if (t == "rtc.answer") {
                val (e, r) = synchronized(releases) {
                    entered.getOrPut(sid) { CompletableDeferred() } to releases.getOrPut(sid) { CompletableDeferred() }
                }
                e.complete(Unit)
                r.await()
            }
        }
        val controller = FocusHostController(
            scope = scope,
            prefs = MapPrefs(),
            localFocus = FakeLocalFocus(),
            endpointProvider = { endpoint },
            answererFactory = { TestAnswerer().also { answerers.add(it) } },
            log = {},
        )
        controller.onRtcMessageFinishedForTest = { t, sid -> messages.record(t, sid) }
        try {
            controller.rebindEndpoint(endpoint)
            controller.enable(byUser = true)
            assertTrue(awaitTrue { controller.isEnabled })
            val rtcHandler = assertNotNull(endpoint.rtcHandler)

            for (i in 1..4) {
                rtcHandler.invoke(offer("phone$i", "sid-$i", "v=0 offer-$i"))
                val e = synchronized(releases) { entered.getOrPut("sid-$i") { CompletableDeferred() } }
                withTimeout(3_000) { e.await() }
            }
            assertEquals(4, answerers.size)
            assertEquals(4, controller.pendingOffersForTest(), "at most four offers may be reserved")
            assertTrue(answerers.none { it.closed.get() })

            // Fifth distinct offer while four answers are suspended: oldest reservation makes room, never five live.
            rtcHandler.invoke(offer("phone5", "sid-5", "v=0 offer-5"))
            val e5 = synchronized(releases) { entered.getOrPut("sid-5") { CompletableDeferred() } }
            withTimeout(3_000) { e5.await() }
            messages.await("rtc.offer", "sid-1")
            assertTrue(answerers.first().closed.get(), "fifth offer must evict/close the oldest reservation")
            assertEquals(5, answerers.size)
            assertEquals(4, controller.pendingOffersForTest(), "evicted reservation must not raise reservations past four")
            assertEquals(4, answerers.count { !it.closed.get() }, "at most four reservations may stay live")

            synchronized(releases) {
                for (r in releases.values) r.complete(Unit)
            }
            for (i in 2..5) messages.await("rtc.offer", "sid-$i")
            val answers = endpoint.sends.filter { it.t == "rtc.answer" }
            assertEquals(4, answers.size, "only the four surviving offers may send answers")
            assertTrue(answers.none { it.sid == "sid-1" }, "evicted offer must not send a late answer")
            assertEquals(4, answerers.count { !it.closed.get() }, "four surviving offers register")
            assertEquals(0, controller.pendingOffersForTest(), "all offers must settle")
        } finally {
            scope.cancel()
        }
    }
}
