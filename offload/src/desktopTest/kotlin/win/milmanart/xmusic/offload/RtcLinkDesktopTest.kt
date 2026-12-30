package win.milmanart.xmusic.offload

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.flow.take
import kotlinx.coroutines.flow.toList
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertContentEquals
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class RtcLinkDesktopTest {
    private fun fastConfig(attempts: Int = 2) = RtcWorkerConfig(
        handshakeTimeoutMs = 500,
        sdpTimeoutMs = 500,
        closeTimeoutMs = 100,
        maxLaunchAttempts = attempts,
    )

    @Test
    fun offererFullFlowIceChannelDataAndClose() = runBlocking {
        val launcher = FakeRtcLauncher()
        val logs = ArrayList<String>()
        val link = DesktopRtcLink(launcher, fastConfig(), { logs.add(it) }, { null })
        assertEquals(LinkState.NEW, link.state.value)
        assertEquals(0, launcher.launchCalls)

        val offer = withTimeout(2_000) { link.offer() }
        val worker = launcher.processes.single()
        assertEquals(RtcRole.OFFERER, worker.role)
        assertEquals(1, launcher.launchCalls)
        val hello = worker.sent.filterIsInstance<RtcFrame.Hello>().single()
        assertEquals(RTC_PROTOCOL_MAJOR, hello.major)
        assertEquals(RtcRole.OFFERER, hello.role)
        assertEquals(RTC_REQUIRED_FEATURES, hello.features)
        assertEquals(32, hello.nonce.length)
        assertTrue(worker.sent[1] is RtcFrame.Offer)
        assertTrue(offer.contains("typ host"))
        assertFalse(offer.contains("srflx"))
        assertFalse(offer.contains("relay"))
        assertTrue(offer.endsWith("\r\n"))
        assertEquals(LinkState.CONNECTING, link.state.value)

        val ice = withTimeout(1_000) { link.localIce.take(2).toList() }
        assertEquals(2, ice.size)
        assertEquals("candidate:1 1 udp 2130706431 192.168.1.5 50000 typ host", ice[0]?.candidate)
        assertEquals("0", ice[0]?.sdpMid)
        assertEquals(null, ice[1])

        // Data channels are closed while CONNECTING.
        assertFalse(link.sendXa(byteArrayOf(1, 2, 3)))
        assertFalse(link.sendXc("early"))

        worker.emit(RtcFrame.State(LinkState.OPEN))
        assertEquals(LinkState.OPEN, link.state.value)

        // Remote candidate filtering: blank and non-host are ignored; host is forwarded.
        link.addRemoteIce("", "0", 0)
        link.addRemoteIce("candidate:2 1 udp 1 203.0.113.5 50001 typ srflx", "0", 0)
        link.addRemoteIce("candidate:3 1 udp 1 198.51.100.7 50002 typ relay", "0", 0)
        link.addRemoteIce("candidate:4 1 udp 1 8.8.8.8 50003 typ host", "0", 0)
        assertEquals(0, worker.sent.count { it is RtcFrame.AddRemoteIce })
        link.addRemoteIce("candidate:1 1 udp 1 192.168.1.5 50000 typ host", "0", 0)
        val remoteIce = worker.sent.filterIsInstance<RtcFrame.AddRemoteIce>().single()
        assertTrue(remoteIce.candidate.contains("192.168.1.5"))

        // Remote answer is filtered before the worker sees it.
        val answer = "v=0\r\n" +
            "a=candidate:1 1 udp 1 192.168.1.5 51000 typ host\r\n" +
            "a=candidate:2 1 udp 1 198.51.100.7 51001 typ relay\r\n"
        link.answer(answer)
        val applied = worker.sent.filterIsInstance<RtcFrame.ApplyAnswer>().single()
        assertTrue(applied.sdp.contains("typ host"))
        assertFalse(applied.sdp.contains("relay"))
        assertFailsWith<IllegalStateException> { link.answer(answer) }

        // Data channel send caps and round-trip.
        assertFalse(link.sendXa(ByteArray(0)))
        assertFalse(link.sendXa(ByteArray(RTC_MAX_XA_FRAME_BYTES + 1)))
        assertTrue(link.sendXa(byteArrayOf(5, 6, 7)))
        val xaSent = worker.sent.filterIsInstance<RtcFrame.XaData>().single()
        assertContentEquals(byteArrayOf(5, 6, 7), xaSent.bytes)
        assertEquals(0L, link.xaBuffered)
        assertFalse(link.sendXc("a".repeat(RTC_MAX_XC_BYTES + 1)))
        assertFalse(link.sendXc("bad\u0000text"))
        assertTrue(link.sendXc("host.state"))
        assertEquals("host.state", worker.sent.filterIsInstance<RtcFrame.XcText>().single().text)

        worker.emit(RtcFrame.XaData(byteArrayOf(9, 8, 7)))
        assertContentEquals(byteArrayOf(9, 8, 7), withTimeout(1_000) { link.xaIn.first() })
        worker.emit(RtcFrame.XcText("job.ready"))
        assertEquals("job.ready", withTimeout(1_000) { link.xcIn.first() })

        link.close()
        assertEquals(LinkState.CLOSED, link.state.value)
        assertEquals(1, worker.closeCount)
        link.close()
        assertEquals(1, worker.closeCount)
        assertFalse(link.sendXa(byteArrayOf(1)))
        assertFailsWith<IllegalStateException> { link.offer() }
        assertTrue(logs.none { it.contains("192.168.1.5") || it.contains("typ host") })
    }

    @Test
    fun offererFiltersLocalCandidatesAgainstLocalSubnets() = runBlocking {
        val launcher = FakeRtcLauncher()
        val link = DesktopRtcLink(launcher, fastConfig(), {}, { listOf("10.0.0.5") })
        val offer = withTimeout(2_000) { link.offer() }
        // 192.168.1.5 is not on a local 10.0.0.0/24 interface, so the host candidate line is dropped.
        // (The SDP origin line may still carry the worker-reported address; only candidate lines are filtered.)
        assertFalse(offer.lines().any { it.startsWith("a=candidate:") && it.contains("192.168.1.5") })
        val worker = launcher.processes.single()
        // Local ICE host candidate from the worker is dropped for the same reason; gathering end still flows.
        val ice = withTimeout(1_000) { link.localIce.first() }
        assertEquals(null, ice)
        link.close()
        assertEquals(1, worker.closeCount)
    }

    @Test
    fun answererFlowAndSdpFiltering() = runBlocking {
        val launcher = FakeRtcLauncher()
        val answerer = DesktopRtcAnswerer(launcher, fastConfig(), {}, { null })
        assertEquals(LinkState.NEW, answerer.state.value)
        val incoming = sdpWithCandidates("incoming")
        val answer = withTimeout(2_000) { answerer.accept(incoming) }
        val worker = launcher.processes.single()
        assertEquals(RtcRole.ANSWERER, worker.role)
        val accept = worker.sent.filterIsInstance<RtcFrame.AcceptOffer>().single()
        assertTrue(accept.sdp.contains("typ host"))
        assertTrue(accept.sdp.contains("s=incoming"))
        assertFalse(accept.sdp.contains("srflx"))
        assertFalse(accept.sdp.contains("relay"))
        assertTrue(answer.contains("typ host"))
        assertFalse(answer.contains("srflx"))
        assertFalse(answer.contains("relay"))
        assertEquals(LinkState.CONNECTING, answerer.state.value)

        val ice = withTimeout(1_000) { answerer.localIce.take(2).toList() }
        assertEquals(2, ice.size)
        assertTrue(ice[0]!!.candidate.contains("typ host"))
        assertEquals(null, ice[1])

        assertFailsWith<IllegalArgumentException> { answerer.accept("") }
        assertFailsWith<IllegalArgumentException> { answerer.accept("v=0\r\n" + "a".repeat(RTC_MAX_SDP_BYTES)) }

        worker.emit(RtcFrame.State(LinkState.OPEN))
        assertEquals(LinkState.OPEN, answerer.state.value)
        answerer.addRemoteIce("candidate:1 1 udp 1 10.1.2.3 5000 typ host", "0", 0)
        answerer.addRemoteIce("candidate:2 1 udp 1 198.51.100.7 5001 typ relay", "0", 0)
        val remote = worker.sent.filterIsInstance<RtcFrame.AddRemoteIce>().single()
        assertTrue(remote.candidate.contains("10.1.2.3"))
        assertTrue(answerer.sendXa(byteArrayOf(1)))
        assertTrue(answerer.sendXc("{}"))
        answerer.close()
        assertEquals(1, worker.closeCount)
        answerer.close()
        assertEquals(1, worker.closeCount)
    }

    @Test
    fun unavailableWorkerIsHonestAndCleanupIsIdempotent() = runBlocking {
        val launcher = FakeRtcLauncher(available = false)
        val link = DesktopRtcLink(launcher, fastConfig(), {}, { null })
        assertEquals(LinkState.FAILED, link.state.value)
        assertFailsWith<IllegalStateException> { link.offer() }
        assertEquals(0, launcher.launchCalls)
        link.close()
        link.close()
        assertEquals(LinkState.FAILED, link.state.value)
        assertEquals(0, launcher.launchCalls)

        val launcher2 = FakeRtcLauncher()
        launcher2.onLaunch = { _, _, _ -> null }
        val link2 = DesktopRtcLink(launcher2, fastConfig(), {}, { null })
        assertEquals(LinkState.NEW, link2.state.value)
        assertFailsWith<IllegalStateException> { link2.offer() }
        assertEquals(1, launcher2.launchCalls)
        assertEquals(LinkState.FAILED, link2.state.value)
        link2.close()
        assertEquals(LinkState.FAILED, link2.state.value)
    }

    @Test
    fun workerRejectionsMalformedFramesAndUnexpectedFramesFailSafely() = runBlocking {
        val logs = ArrayList<String>()
        val reject = FakeRtcLauncher()
        reject.behavior = { p, f ->
            if (f is RtcFrame.Hello) p.emit(RtcFrame.Rejected(5, "limit invalid")) else defaultFakeBehavior(p, f)
        }
        val link1 = DesktopRtcLink(reject, fastConfig(), { logs.add(it) }, { null })
        assertFailsWith<IllegalStateException> { link1.offer() }
        assertEquals(LinkState.FAILED, link1.state.value)
        assertEquals(1, reject.processes.single().closeCount)
        assertTrue(logs.none { it.contains("limit invalid") })

        val malformed = FakeRtcLauncher()
        malformed.behavior = { p, f -> if (f is RtcFrame.Hello) p.protocolError("malformed worker frame") }
        val link2 = DesktopRtcLink(malformed, fastConfig(), { logs.add(it) }, { null })
        assertFailsWith<IllegalStateException> { link2.offer() }
        assertEquals(LinkState.FAILED, link2.state.value)
        assertEquals(1, malformed.processes.single().closeCount)

        val wrongSdp = FakeRtcLauncher()
        wrongSdp.behavior = { p, f ->
            if (f is RtcFrame.Offer) p.emit(RtcFrame.SdpAnswer(sdpWithCandidates("wrong"))) else defaultFakeBehavior(p, f)
        }
        val link3 = DesktopRtcLink(wrongSdp, fastConfig(), {}, { null })
        assertFailsWith<IllegalStateException> { link3.offer() }
        assertEquals(LinkState.FAILED, link3.state.value)
        assertEquals(1, wrongSdp.processes.single().closeCount)

        run {
            val launcher = FakeRtcLauncher()
            launcher.behavior = { p, f ->
                if (f is RtcFrame.Hello) p.emit(acceptedFrame(f, nonce = "wrong-nonce")) else defaultFakeBehavior(p, f)
            }
            val link = DesktopRtcLink(launcher, fastConfig(), {}, { null })
            assertFailsWith<IllegalStateException> { link.offer() }
            assertEquals(LinkState.FAILED, link.state.value)
        }
        run {
            val launcher = FakeRtcLauncher()
            launcher.behavior = { p, f ->
                if (f is RtcFrame.Hello) p.emit(acceptedFrame(f, features = listOf("rtc")))
                else defaultFakeBehavior(p, f)
            }
            val link = DesktopRtcLink(launcher, fastConfig(), {}, { null })
            assertFailsWith<IllegalStateException> { link.offer() }
            assertEquals(LinkState.FAILED, link.state.value)
        }
        run {
            val launcher = FakeRtcLauncher()
            launcher.behavior = { p, f ->
                if (f is RtcFrame.Hello) p.emit(acceptedFrame(f, limits = RtcLimits(maxFrameBytes = 0)))
                else defaultFakeBehavior(p, f)
            }
            val link = DesktopRtcLink(launcher, fastConfig(), {}, { null })
            assertFailsWith<IllegalStateException> { link.offer() }
            assertEquals(LinkState.FAILED, link.state.value)
        }
        run {
            // Error frame during an open session fails the link.
            val launcher = FakeRtcLauncher()
            val link = DesktopRtcLink(launcher, fastConfig(), {}, { null })
            withTimeout(2_000) { link.offer() }
            val worker = launcher.processes.single()
            worker.emit(RtcFrame.State(LinkState.OPEN))
            worker.emit(RtcFrame.Error(13, "internal"))
            assertEquals(LinkState.FAILED, link.state.value)
            assertEquals(1, worker.closeCount)
        }
    }

    @Test
    fun sdpAndCandidatesAreNeverLogged() = runBlocking {
        val logs = ArrayList<String>()
        val launcher = FakeRtcLauncher()
        launcher.behavior = { p, f ->
            if (f is RtcFrame.Offer) {
                p.emit(RtcFrame.SdpOffer(sdpWithCandidates("SECRET_SDP_MARKER")))
                p.emit(RtcFrame.LocalIce("candidate:1 1 udp 1 192.168.1.5 5000 typ host", "0", 0))
                p.emit(RtcFrame.LocalIceEnd)
            } else {
                defaultFakeBehavior(p, f)
            }
        }
        val link = DesktopRtcLink(launcher, fastConfig(), { logs.add(it) }, { null })
        val offer = withTimeout(2_000) { link.offer() }
        assertTrue(offer.contains("SECRET_SDP_MARKER"))
        link.answer("SECRET_ANSWER_SDP\r\n")
        assertFailsWith<IllegalArgumentException> { link.answer("") }
        link.close()
        assertTrue(logs.none { it.contains("SECRET_SDP_MARKER") || it.contains("SECRET_ANSWER_SDP") })
        assertTrue(logs.none { it.contains("192.168.1.5") || it.contains("typ host") })
    }

    @Test
    fun xaBackpressureCapAndWorkerReports() = runBlocking {
        val launcher = FakeRtcLauncher()
        val link = DesktopRtcLink(launcher, fastConfig(), {}, { null })
        withTimeout(2_000) { link.offer() }
        val worker = launcher.processes.single()
        // Defer XA results to exercise the in-flight 1 MiB cap.
        worker.onFrame = { _, _ -> }
        worker.emit(RtcFrame.State(LinkState.OPEN))

        val frame = ByteArray(RTC_MAX_XA_FRAME_BYTES) { 7 }
        var accepted = 0
        while (accepted < 100 && link.sendXa(frame)) accepted++
        assertEquals(31, accepted)
        assertFalse(link.sendXa(frame))
        assertEquals(accepted.toLong() * RTC_MAX_XA_FRAME_BYTES, link.xaBuffered)
        assertTrue(link.xaBuffered <= RTC_MAX_XA_BUFFERED_BYTES)

        repeat(accepted) { worker.emit(RtcFrame.XaResult(accepted = true, buffered = 0)) }
        assertEquals(0L, link.xaBuffered)
        assertTrue(link.sendXa(byteArrayOf(1, 2, 3)))
        worker.emit(RtcFrame.XaResult(accepted = true, buffered = RTC_MAX_XA_BUFFERED_BYTES + 1))
        assertTrue(link.xaBuffered > RTC_MAX_XA_BUFFERED_BYTES)
        assertFalse(link.sendXa(byteArrayOf(4)))
        worker.emit(RtcFrame.XaBuffered(0))
        assertEquals(0L, link.xaBuffered)
        assertTrue(link.sendXa(byteArrayOf(4)))
        worker.emit(RtcFrame.XaResult(accepted = true, buffered = 0))

        // A result with no in-flight frame is a protocol violation and fails closed.
        worker.emit(RtcFrame.XaResult(accepted = true, buffered = 0))
        assertEquals(LinkState.FAILED, link.state.value)
        assertEquals(1, worker.closeCount)
    }

    @Test
    fun inboundQueueOverflowFailsClosed() = runBlocking {
        val launcher = FakeRtcLauncher()
        val link = DesktopRtcLink(launcher, fastConfig(), {}, { null })
        withTimeout(2_000) { link.offer() }
        val worker = launcher.processes.single()
        worker.emit(RtcFrame.State(LinkState.OPEN))
        repeat(RTC_XA_CAP + 1) { worker.emit(RtcFrame.XaData(byteArrayOf(it.toByte()))) }
        assertEquals(LinkState.FAILED, link.state.value)
        assertEquals(1, worker.closeCount)

        val launcher2 = FakeRtcLauncher()
        val link2 = DesktopRtcLink(launcher2, fastConfig(), {}, { null })
        withTimeout(2_000) { link2.offer() }
        val worker2 = launcher2.processes.single()
        worker2.emit(RtcFrame.State(LinkState.OPEN))
        repeat(RTC_XC_CAP + 1) { worker2.emit(RtcFrame.XcText("m$it")) }
        assertEquals(LinkState.FAILED, link2.state.value)
        assertEquals(1, worker2.closeCount)
    }

    @Test
    fun workerExitDuringHandshakeRetriesBoundedAndAlwaysExitStops() = runBlocking {
        val launcher = FakeRtcLauncher()
        launcher.behavior = { p, f ->
            if (f is RtcFrame.Hello) {
                if (launcher.processes.size == 1) p.exit() else defaultFakeBehavior(p, f)
            } else {
                defaultFakeBehavior(p, f)
            }
        }
        val link = DesktopRtcLink(launcher, fastConfig(attempts = 2), {}, { null })
        val offer = withTimeout(2_000) { link.offer() }
        assertTrue(offer.contains("typ host"))
        assertEquals(2, launcher.launchCalls)
        assertEquals(1, launcher.processes[0].closeCount)
        assertEquals(0, launcher.processes[1].closeCount)
        link.close()
        assertEquals(1, launcher.processes[1].closeCount)

        val always = FakeRtcLauncher()
        always.behavior = { p, f -> if (f is RtcFrame.Hello) p.exit() else defaultFakeBehavior(p, f) }
        val link2 = DesktopRtcLink(always, fastConfig(attempts = 3), {}, { null })
        assertFailsWith<IllegalStateException> { link2.offer() }
        assertEquals(3, always.launchCalls)
        assertEquals(3, always.processes.size)
        assertTrue(always.processes.all { it.closeCount == 1 })
        assertEquals(LinkState.FAILED, link2.state.value)
    }

    @Test
    fun workerExitAfterOpenFailsLink() = runBlocking {
        val launcher = FakeRtcLauncher()
        val link = DesktopRtcLink(launcher, fastConfig(), {}, { null })
        withTimeout(2_000) { link.offer() }
        val worker = launcher.processes.single()
        worker.emit(RtcFrame.State(LinkState.OPEN))
        worker.exit()
        assertEquals(LinkState.FAILED, link.state.value)
        assertEquals(1, worker.closeCount)
        assertFalse(link.sendXa(byteArrayOf(1)))
    }

    @Test
    fun timeoutAndCancellationCleanupAreBounded() = runBlocking {
        val timeoutLauncher = FakeRtcLauncher(behavior = { _, _ -> })
        val timeoutLink = DesktopRtcLink(timeoutLauncher, fastConfig(), {}, { null })
        assertFailsWith<IllegalStateException> { withTimeout(2_000) { timeoutLink.offer() } }
        assertEquals(LinkState.FAILED, timeoutLink.state.value)
        assertEquals(1, timeoutLauncher.launchCalls)
        assertEquals(1, timeoutLauncher.processes.single().closeCount)

        val cancelLauncher = FakeRtcLauncher(behavior = { _, _ -> })
        val cancelLink = DesktopRtcLink(
            cancelLauncher,
            RtcWorkerConfig(handshakeTimeoutMs = 5_000, sdpTimeoutMs = 5_000, closeTimeoutMs = 100),
            {},
            { null },
        )
        var cancelled = false
        val job = launch {
            try {
                cancelLink.offer()
            } catch (e: CancellationException) {
                cancelled = true
                throw e
            }
        }
        withTimeout(2_000) { while (cancelLauncher.launchCalls == 0) delay(5) }
        job.cancel()
        withTimeout(2_000) { while (cancelLink.state.value != LinkState.CLOSED) delay(5) }
        assertTrue(cancelled)
        assertEquals(LinkState.CLOSED, cancelLink.state.value)
        assertEquals(1, cancelLauncher.processes.single().closeCount)
        cancelLink.close()
        assertEquals(1, cancelLauncher.processes.single().closeCount)
        assertEquals(1, cancelLauncher.launchCalls)
    }

    @Test
    fun closeDuringNegotiationReleasesWorkerOnce() = runBlocking {
        val launcher = FakeRtcLauncher(behavior = { _, _ -> })
        val link = DesktopRtcLink(
            launcher,
            RtcWorkerConfig(handshakeTimeoutMs = 5_000, sdpTimeoutMs = 5_000, closeTimeoutMs = 100),
            {},
            { null },
        )
        var failure: Throwable? = null
        val job = launch {
            try {
                link.offer()
            } catch (e: CancellationException) {
                throw e
            } catch (t: Throwable) {
                failure = t
            }
        }
        withTimeout(2_000) { while (launcher.launchCalls == 0) delay(5) }
        link.close()
        withTimeout(2_000) { job.join() }
        assertEquals(LinkState.CLOSED, link.state.value)
        assertTrue(failure is IllegalStateException)
        assertEquals(1, launcher.processes.single().closeCount)
        link.close()
        assertEquals(1, launcher.processes.single().closeCount)
    }

    @Test
    fun answererUnavailableIsHonest() = runBlocking {
        val launcher = FakeRtcLauncher(available = false)
        val answerer = DesktopRtcAnswerer(launcher, fastConfig(), {}, { null })
        assertEquals(LinkState.FAILED, answerer.state.value)
        assertFailsWith<IllegalStateException> { answerer.accept("v=0\r\n") }
        assertEquals(0, launcher.launchCalls)
    }
}
