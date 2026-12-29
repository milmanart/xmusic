package win.milmanart.xmusic.desktop.discord

import com.sun.jna.Memory
import com.sun.jna.Native
import com.sun.jna.Pointer
import com.sun.jna.WString
import com.sun.jna.ptr.IntByReference
import com.sun.jna.win32.StdCallLibrary
import com.sun.jna.win32.W32APIOptions
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.charset.StandardCharsets
import java.util.ArrayDeque
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private class FakeClock(
    var mono: Long = 100_000L,
    var utc: Long = 1_700_000_000_000L,
) : DiscordClock {
    override val utcMs: Long get() = utc
    override val monoMs: Long get() = mono
}

private class FakePipeSource(var current: List<String> = listOf("discord-ipc-0")) : DiscordPipeSource {
    override fun names(): List<String> = current
}

private class FakePeerSource(
    var session: Int? = 7,
    val identities: MutableMap<Long, DiscordPeerIdentity> = mutableMapOf(
        4242L to DiscordPeerIdentity(
            pid = 4242L,
            executablePath = "C:\\Users\\tester\\AppData\\Local\\Discord\\app-1.0.0\\Discord.exe",
            sessionId = 7,
            startEpochMs = 1_700_000_000_000L,
        ),
    ),
) : DiscordPeerSource {
    override fun currentSessionId(): Int? = session
    override fun lookup(pid: Long): DiscordPeerIdentity? = identities[pid]
}

private class FakeConnection(
    override val pipeIndex: Int,
    var serverPid: Long? = 4242L,
) : DiscordRpcConnection {
    enum class AckMode { OK, WRONG_NONCE, ERROR, SUCCESS_FALSE, TIMEOUT, IO }
    enum class EmptyRead { TIMEOUT, IO }

    val written = ArrayList<DiscordRpcFrame>()
    private val decoder = DiscordRpcFrameAccumulator()
    private val inbox = ArrayDeque<Byte>()
    var closed = false
        private set
    var closeCalls = 0
        private set
    var failWrites = false
    var autoReady = true
    var handshakeError = false
    var ackMode = AckMode.OK
    var emptyRead = EmptyRead.TIMEOUT
    var pingBeforeReady: ByteArray? = null
    var pingBeforeAck: ByteArray? = null

    private fun enqueue(opcode: Int, payload: ByteArray) {
        val wire = DiscordRpcProtocol.encodeFrame(opcode, payload)
        for (byte in wire) inbox.addLast(byte)
    }

    private fun onHandshake() {
        val ping = pingBeforeReady
        if (ping != null) {
            pingBeforeReady = null
            enqueue(DiscordRpcProtocol.OP_PING, ping)
        }
        if (!autoReady) return
        val json = if (handshakeError) {
            """{"cmd":"DISPATCH","evt":"ERROR","data":{"message":"denied"},"nonce":null}"""
        } else {
            """{"cmd":"DISPATCH","evt":"READY","data":{"user":{"id":"secret-user","username":"secret"},"nonce":"nested"},"nonce":null,"s":1}"""
        }
        enqueue(DiscordRpcProtocol.OP_FRAME, json.toByteArray(StandardCharsets.UTF_8))
    }

    private fun onRequest(payload: ByteArray) {
        val json = Json.parseToJsonElement(String(payload, StandardCharsets.UTF_8)).jsonObject
        val cmd = json["cmd"]!!.jsonPrimitive.content
        val nonce = json["nonce"]!!.jsonPrimitive.content
        val ping = pingBeforeAck
        if (ping != null) {
            pingBeforeAck = null
            enqueue(DiscordRpcProtocol.OP_PING, ping)
        }
        when (ackMode) {
            AckMode.OK -> enqueue(
                DiscordRpcProtocol.OP_FRAME,
                """{"cmd":"$cmd","data":null,"evt":null,"nonce":"$nonce"}""".toByteArray(StandardCharsets.UTF_8),
            )
            AckMode.WRONG_NONCE -> enqueue(
                DiscordRpcProtocol.OP_FRAME,
                """{"cmd":"$cmd","data":null,"evt":null,"nonce":"wrong"}""".toByteArray(StandardCharsets.UTF_8),
            )
            AckMode.ERROR -> enqueue(
                DiscordRpcProtocol.OP_FRAME,
                """{"cmd":"$cmd","data":null,"evt":null,"nonce":"$nonce","error":{"code":4000,"message":"bad"}}"""
                    .toByteArray(StandardCharsets.UTF_8),
            )
            AckMode.SUCCESS_FALSE -> enqueue(
                DiscordRpcProtocol.OP_FRAME,
                """{"cmd":"$cmd","data":null,"evt":null,"nonce":"$nonce","success":false}"""
                    .toByteArray(StandardCharsets.UTF_8),
            )
            AckMode.TIMEOUT, AckMode.IO -> { }
        }
    }

    override fun serverProcessId(): Long? = if (closed) null else serverPid

    override fun writeAll(data: ByteArray, timeoutMs: Int) {
        if (closed || failWrites) throw DiscordRpcIoException("write")
        val frames = decoder.feed(data)
        for (frame in frames) {
            written += frame
            when (frame.opcode) {
                DiscordRpcProtocol.OP_HANDSHAKE -> onHandshake()
                DiscordRpcProtocol.OP_FRAME -> onRequest(frame.payload)
                else -> { }
            }
        }
    }

    override fun readExact(count: Int, timeoutMs: Int): ByteArray {
        if (closed) throw DiscordRpcIoException("closed")
        if (count == 0) return ByteArray(0)
        if (inbox.size < count) {
            if (emptyRead == EmptyRead.IO || ackMode == AckMode.IO) throw DiscordRpcIoException("read")
            throw DiscordRpcTimeoutException()
        }
        val out = ByteArray(count)
        for (i in 0 until count) out[i] = inbox.removeFirst()
        return out
    }

    override fun close() {
        closed = true
        closeCalls++
    }
}

private class FakeTransport : DiscordRpcTransport {
    val openedIndices = ArrayList<Int>()
    val connections = ArrayList<FakeConnection>()
    var failOpen: ((Int) -> Throwable?)? = null
    var serverPid: Long? = 4242L
    var configure: ((FakeConnection) -> Unit)? = null

    override fun open(pipeIndex: Int): DiscordRpcConnection {
        openedIndices += pipeIndex
        failOpen?.invoke(pipeIndex)?.let { throw it }
        val connection = FakeConnection(pipeIndex, serverPid)
        configure?.invoke(connection)
        connections += connection
        return connection
    }
}

private fun sample(
    title: String = "Track",
    videoId: String = "dQw4w9WgXcQ",
    sampledAtUtcMs: Long = 1_700_000_000_000L,
    positionMs: Long = 1_000L,
    durationMs: Long? = 200_000L,
    focusActive: Boolean = false,
    seekRevision: Long = 0L,
    playbackKey: String? = null,
) = DiscordPlaybackSample(
    track = DiscordTrackMetadata(
        title = title,
        artists = listOf("Artist"),
        artistIds = listOf("UC12345678"),
        album = "Album",
        albumId = "OLAK5uy_kAlbum",
        videoId = videoId,
        artworkUrl = "https://i.ytimg.com/vi/$videoId/hqdefault.jpg",
    ),
    sampledAtUtcMs = sampledAtUtcMs,
    positionMs = positionMs,
    durationMs = durationMs,
    focusActive = focusActive,
    seekRevision = seekRevision,
    playbackKey = playbackKey,
)

private fun FakeConnection.requests(): List<JsonObject> = written
    .filter { it.opcode == DiscordRpcProtocol.OP_FRAME }
    .map { Json.parseToJsonElement(String(it.payload, StandardCharsets.UTF_8)).jsonObject }

private fun FakeConnection.activityRequests(): List<JsonObject> = requests()
    .filter { (it["args"] as? JsonObject)?.containsKey("activity") == true }

private fun FakeConnection.clearRequests(): List<JsonObject> = requests()
    .filter { (it["args"] as? JsonObject)?.containsKey("activity") == false }

private fun FakeConnection.handshakeRequests(): List<JsonObject> = written
    .filter { it.opcode == DiscordRpcProtocol.OP_HANDSHAKE }
    .map { Json.parseToJsonElement(String(it.payload, StandardCharsets.UTF_8)).jsonObject }

private fun FakeConnection.closeFrames(): List<DiscordRpcFrame> =
    written.filter { it.opcode == DiscordRpcProtocol.OP_CLOSE }

private fun activityOf(request: JsonObject): JsonObject =
    request["args"]!!.jsonObject["activity"]!!.jsonObject

class WindowsDiscordRpcTest {
    private fun publisher(
        clock: FakeClock,
        pipes: FakePipeSource,
        transport: FakeTransport,
        peers: FakePeerSource = FakePeerSource(),
    ): DiscordRpcPublisher = DiscordRpcPublisher(
        clock = clock,
        pipeSource = pipes,
        transport = transport,
        peerSource = peers,
        selfPid = 9999L,
        focusBadgeRequested = true,
    )

    @Test
    fun transportOpensOnlyAnchoredDiscordIpcIndices() {
        assertFailsWith<DiscordRpcIoException> { WindowsNamedPipeTransport().open(-1) }
        assertFailsWith<DiscordRpcIoException> { WindowsNamedPipeTransport().open(1000) }
        if (!WindowsDiscordProbes.isWindows) {
            assertFailsWith<DiscordRpcIoException> { WindowsNamedPipeTransport().open(0) }
        }
    }

    @Test
    fun pipeSelectionRequiresExplicitChoiceForMultipleClients() {
        assertEquals(DiscordRpcPipeSelection.None, DiscordRpcPipeSelector.select(emptyList(), null, true))
        assertEquals(DiscordRpcPipeSelection.Selected(2), DiscordRpcPipeSelector.select(listOf(10, 2), null, true))
        assertEquals(DiscordRpcPipeSelection.Choose, DiscordRpcPipeSelector.select(listOf(0, 2), null, false))
        assertEquals(DiscordRpcPipeSelection.Selected(2), DiscordRpcPipeSelector.select(listOf(0, 2, 10), 2, false))
        assertEquals(DiscordRpcPipeSelection.None, DiscordRpcPipeSelector.select(listOf(0, 2), 5, true))
        assertEquals(DiscordRpcPipeSelection.None, DiscordRpcPipeSelector.select(listOf(0), 1000, true))
        assertEquals(DiscordRpcPipeSelection.None, DiscordRpcPipeSelector.select(listOf(0), -1, true))

        val clock = FakeClock()
        val pipes = FakePipeSource(listOf("discord-ipc-10", "discord-ipc-2"))
        val transport = FakeTransport()
        val pub = publisher(clock, pipes, transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.CHOOSE_PIPE, pub.state.value.status)
        assertTrue(transport.openedIndices.isEmpty())
        assertNull(pub.nextWakeDelayMs())
        pub.setPipeSelection(2, automaticRoutingConfirmed = false)
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertEquals(listOf(2), transport.openedIndices)

        val automaticTransport = FakeTransport()
        val automatic = publisher(FakeClock(), FakePipeSource(listOf("discord-ipc-10", "discord-ipc-2")), automaticTransport)
        automatic.setPipeSelection(null, automaticRoutingConfirmed = true)
        automatic.setOptIn(true)
        automatic.onPlayback(sample())
        assertEquals(listOf(2), automaticTransport.openedIndices)
        assertEquals(DiscordRpcStatus.SENT, automatic.state.value.status)
    }

    @Test
    fun peerPolicyVerifiesImageSessionIncarnationHostAndSelf() {
        val base = DiscordPeerIdentity(
            pid = 4242L,
            executablePath = "C:\\Users\\t\\AppData\\Local\\Discord\\app-1.0.0\\Discord.exe",
            sessionId = 7,
            startEpochMs = 123456L,
        )
        assertIs<DiscordPeerVerification.Approved>(DiscordPeerPolicy.verify(base, 7, null, 9999L))
        assertIs<DiscordPeerVerification.Approved>(
            DiscordPeerPolicy.verify(
                base.copy(executablePath = "c:/users/t/appdata/local/discord/app-1.0.0/discord.exe"),
                7,
                null,
                9999L,
            ),
        )
        assertEquals(
            DiscordPeerRejection.IMAGE,
            (DiscordPeerPolicy.verify(base.copy(executablePath = "C:\\Temp\\notdiscord.exe"), 7, null, 9999L)
                as DiscordPeerVerification.Rejected).reason,
        )
        assertEquals(
            DiscordPeerRejection.IMAGE,
            (DiscordPeerPolicy.verify(base.copy(executablePath = "Discord.exe"), 7, null, 9999L)
                as DiscordPeerVerification.Rejected).reason,
        )
        assertEquals(
            DiscordPeerRejection.SESSION,
            (DiscordPeerPolicy.verify(base, 8, null, 9999L) as DiscordPeerVerification.Rejected).reason,
        )
        assertEquals(
            DiscordPeerRejection.SESSION,
            (DiscordPeerPolicy.verify(base, null, null, 9999L) as DiscordPeerVerification.Rejected).reason,
        )
        assertEquals(
            DiscordPeerRejection.SESSION,
            (DiscordPeerPolicy.verify(base.copy(sessionId = null), 7, null, 9999L)
                as DiscordPeerVerification.Rejected).reason,
        )
        assertEquals(
            DiscordPeerRejection.INCARNATION,
            (DiscordPeerPolicy.verify(base.copy(startEpochMs = null), 7, null, 9999L)
                as DiscordPeerVerification.Rejected).reason,
        )
        assertEquals(
            DiscordPeerRejection.HOST,
            (DiscordPeerPolicy.verify(base, 7, "C:\\Users\\t\\AppData\\Local\\Discord\\app-2.0.0", 9999L)
                as DiscordPeerVerification.Rejected).reason,
        )
        assertIs<DiscordPeerVerification.Approved>(
            DiscordPeerPolicy.verify(base, 7, "C:\\Users\\t\\AppData\\Local\\Discord\\app-1.0.0", 9999L),
        )
        assertEquals(
            DiscordPeerRejection.SELF,
            (DiscordPeerPolicy.verify(base, 7, null, 4242L) as DiscordPeerVerification.Rejected).reason,
        )
        assertEquals(
            DiscordPeerRejection.UNKNOWN,
            (DiscordPeerPolicy.verify(null, 7, null, 9999L) as DiscordPeerVerification.Rejected).reason,
        )
        assertTrue(DiscordPeerPolicy.sameIncarnation(base, base.copy(executablePath = base.executablePath!!.lowercase())))
        assertFalse(DiscordPeerPolicy.sameIncarnation(base, base.copy(startEpochMs = 123457L)))
        assertFalse(DiscordPeerPolicy.sameIncarnation(base, base.copy(pid = 4243L)))
        assertFalse(DiscordPeerPolicy.sameIncarnation(base, base.copy(executablePath = null)))
    }

    @Test
    fun happyPathVerifiesPeerHandshakesAndSendsListeningActivity() {
        val clock = FakeClock()
        val pipes = FakePipeSource(listOf("discord-ipc-0"))
        val transport = FakeTransport()
        val pub = publisher(clock, pipes, transport)
        pub.setOptIn(true)
        assertEquals(DiscordRpcStatus.CLEARED, pub.state.value.status)
        pub.onPlayback(sample())

        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertEquals(0, pub.state.value.pipeIndex)
        assertEquals(DiscordPolicy.BUNDLED_XMUSIC_APP_ID, pub.state.value.effectiveClientId)
        assertNull(pub.nextWakeDelayMs())
        assertEquals(listOf(0), transport.openedIndices)
        val conn = transport.connections.single()
        assertFalse(conn.closed)
        assertEquals(1, conn.handshakeRequests().size)
        val handshake = conn.handshakeRequests().single()
        assertEquals("1", handshake["v"]!!.jsonPrimitive.content)
        assertEquals(DiscordPolicy.BUNDLED_XMUSIC_APP_ID, handshake["client_id"]!!.jsonPrimitive.content)
        val request = conn.activityRequests().single()
        assertEquals("SET_ACTIVITY", request["cmd"]!!.jsonPrimitive.content)
        val args = request["args"]!!.jsonObject
        assertEquals("9999", args["pid"]!!.jsonPrimitive.content)
        val activity = args["activity"]!!.jsonObject
        assertEquals(2, activity["type"]!!.jsonPrimitive.intOrNull)
        assertEquals(1, activity["status_display_type"]!!.jsonPrimitive.intOrNull)
        assertEquals("Track", activity["details"]!!.jsonPrimitive.content)
        assertEquals("Artist", activity["state"]!!.jsonPrimitive.content)
        val timestamps = activity["timestamps"]!!.jsonObject
        assertEquals(1_699_999_999L, timestamps["start"]!!.jsonPrimitive.content.toLong())
        assertEquals(1_700_000_199L, timestamps["end"]!!.jsonPrimitive.content.toLong())
        assertEquals(0, conn.clearRequests().size)
    }

    @Test
    fun pauseStopAndRemoteTakeoverClearImmediatelyAndHoldConnection() {
        val clock = FakeClock()
        val transport = FakeTransport()
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val conn = transport.connections.single()

        clock.mono += 500L // even inside the 4 s update interval, pause clears immediately
        pub.onPause()
        assertEquals(DiscordRpcStatus.CLEARED, pub.state.value.status)
        assertEquals(1, conn.clearRequests().size)
        val clear = conn.clearRequests().single()
        val clearArgs = clear["args"]!!.jsonObject
        assertEquals("9999", clearArgs["pid"]!!.jsonPrimitive.content)
        assertFalse(clearArgs.containsKey("activity"))
        assertFalse(conn.closed)
        assertEquals(0, conn.closeCalls)
        assertNull(pub.nextWakeDelayMs())

        clock.mono += 4_000L
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertEquals(2, conn.activityRequests().size)
        clock.mono += 500L
        pub.onStop()
        assertEquals(DiscordRpcStatus.CLEARED, pub.state.value.status)
        assertEquals(2, conn.clearRequests().size)
        assertFalse(conn.closed)

        clock.mono += 4_000L
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        clock.mono += 500L
        pub.onRemoteTakeover()
        assertEquals(DiscordRpcStatus.CLEARED, pub.state.value.status)
        assertEquals(3, conn.clearRequests().size)
        assertFalse(conn.closed)
    }

    @Test
    fun conflictResolvedClearBeatsPendingUpdate() {
        val clock = FakeClock()
        val transport = FakeTransport()
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(1, transport.connections.single().activityRequests().size)
        val conn = transport.connections.single()

        clock.mono += 1_000L
        pub.onPlayback(sample(title = "Next"))
        assertEquals(1, conn.activityRequests().size)
        assertEquals(3_000L, pub.nextWakeDelayMs())
        clock.mono += 2_000L
        pub.onPause()
        assertEquals(DiscordRpcStatus.CLEARED, pub.state.value.status)
        assertEquals(1, conn.clearRequests().size)
        assertEquals(1, conn.activityRequests().size)
        assertNull(pub.nextWakeDelayMs())
        clock.mono += 5_000L
        pub.pump()
        assertEquals(1, conn.activityRequests().size)
    }

    @Test
    fun suspendClearsAndResumesWithLatestPlayback() {
        val clock = FakeClock()
        val transport = FakeTransport()
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val conn = transport.connections.single()

        clock.mono += 300L
        pub.onSuspend()
        assertEquals(DiscordRpcStatus.CLEARED, pub.state.value.status)
        assertEquals(1, conn.clearRequests().size)
        assertFalse(conn.closed)

        pub.onPlayback(sample(title = "WhileSuspended"))
        assertEquals(1, conn.activityRequests().size)
        assertEquals(DiscordRpcStatus.CLEARED, pub.state.value.status)
        clock.mono += 4_000L
        pub.onResume()
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertEquals(2, conn.activityRequests().size)
        assertEquals("WhileSuspended", activityOf(conn.activityRequests()[1])["details"]!!.jsonPrimitive.content)
    }

    @Test
    fun optOutAndShutdownClearCloseEvenWhenClearFails() {
        val clock = FakeClock()
        val transport = FakeTransport()
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        val conn = transport.connections.single()

        pub.setOptIn(false)
        assertEquals(DiscordRpcStatus.OFF, pub.state.value.status)
        assertNull(pub.state.value.pipeIndex)
        assertEquals(1, conn.clearRequests().size)
        assertTrue(conn.closed)
        assertEquals(1, conn.closeCalls)
        assertEquals(1, conn.closeFrames().size)
        assertEquals(DiscordRpcProtocol.OP_CLOSE, conn.closeFrames().single().opcode)
        val writtenCount = conn.written.size
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.OFF, pub.state.value.status)
        assertEquals(1, transport.openedIndices.size)
        assertEquals(writtenCount, conn.written.size)

        val failTransport = FakeTransport()
        val failPub = publisher(FakeClock(), FakePipeSource(), failTransport)
        failPub.setOptIn(true)
        failPub.onPlayback(sample())
        val failConn = failTransport.connections.single()
        failConn.failWrites = true
        failPub.setOptIn(false)
        assertEquals(DiscordRpcStatus.OFF, failPub.state.value.status)
        assertTrue(failConn.closed)
        assertEquals(1, failConn.closeCalls)

        val shutdownTransport = FakeTransport()
        val shutdownPub = publisher(FakeClock(), FakePipeSource(), shutdownTransport)
        shutdownPub.setOptIn(true)
        shutdownPub.onPlayback(sample())
        val shutdownConn = shutdownTransport.connections.single()
        shutdownConn.failWrites = true
        shutdownPub.shutdown()
        assertEquals(DiscordRpcStatus.OFF, shutdownPub.state.value.status)
        assertTrue(shutdownConn.closed)
        assertEquals(1, shutdownConn.closeCalls)
        // Shutdown is final: further calls and pumps do nothing.
        shutdownPub.onPlayback(sample())
        shutdownPub.pump()
        shutdownPub.shutdown()
        assertEquals(1, shutdownTransport.openedIndices.size)
        assertEquals(1, shutdownConn.closeCalls)

        val clearTransport = FakeTransport()
        val clearPub = publisher(FakeClock(), FakePipeSource(), clearTransport)
        clearPub.setOptIn(true)
        clearPub.onPlayback(sample())
        val clearConn = clearTransport.connections.single()
        clearPub.shutdown()
        assertEquals(DiscordRpcStatus.OFF, clearPub.state.value.status)
        assertEquals(1, clearConn.clearRequests().size)
        assertTrue(clearConn.closed)
        assertEquals(1, clearConn.closeCalls)
        assertEquals(1, clearConn.closeFrames().size)
    }

    @Test
    fun clientIdChangeClearsOldConnectionAndInvalidIdBlocksPublishing() {
        val clock = FakeClock()
        val transport = FakeTransport()
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        val oldConn = transport.connections.single()

        clock.mono += 1_000L
        pub.setClientId("12345678901234567890")
        assertTrue(oldConn.closed)
        assertEquals(1, oldConn.clearRequests().size)
        assertEquals(1, oldConn.closeFrames().size)
        assertEquals(listOf(0, 0), transport.openedIndices)
        val newConn = transport.connections[1]
        assertEquals("12345678901234567890", newConn.handshakeRequests().single()["client_id"]!!.jsonPrimitive.content)
        // The global 4 s send interval still applies after the old-connection clear.
        assertEquals(DiscordRpcStatus.CONNECTED, pub.state.value.status)
        assertEquals(4_000L, pub.nextWakeDelayMs())
        assertTrue(newConn.activityRequests().isEmpty())
        clock.mono += 4_000L
        pub.pump()
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertEquals("12345678901234567890", pub.state.value.effectiveClientId)
        assertEquals("playing", activityOf(newConn.activityRequests().single())["assets"]!!.jsonObject["small_image"]!!.jsonPrimitive.content)

        clock.mono += 1_000L
        pub.setClientId("0")
        assertEquals(DiscordRpcStatus.INVALID_ID, pub.state.value.status)
        assertNull(pub.state.value.effectiveClientId)
        assertTrue(newConn.closed)
        assertEquals(1, newConn.clearRequests().size)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.INVALID_ID, pub.state.value.status)
        assertEquals(2, transport.openedIndices.size)

        clock.mono += 1_000L
        pub.setClientId("")
        assertEquals(DiscordPolicy.BUNDLED_XMUSIC_APP_ID, pub.state.value.effectiveClientId)
        assertEquals(listOf(0, 0, 0), transport.openedIndices)
        assertEquals(
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            transport.connections[2].handshakeRequests().single()["client_id"]!!.jsonPrimitive.content,
        )
        assertEquals(DiscordRpcStatus.CONNECTED, pub.state.value.status)
        clock.mono += 4_000L
        pub.pump()
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
    }

    @Test
    fun ackRequiresMatchingNonceAndReportsTimeoutRejectionAndHandshakeStates() {
        val transport = FakeTransport()
        transport.configure = { it.ackMode = FakeConnection.AckMode.WRONG_NONCE }
        val pub = publisher(FakeClock(), FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.TIMEOUT, pub.state.value.status)
        assertTrue(transport.connections.single().closed)
        assertEquals(DiscordRpcPublisher.LOST_SESSION_RETRY_DELAY_MS, pub.nextWakeDelayMs())

        val rejectTransport = FakeTransport()
        rejectTransport.configure = { it.ackMode = FakeConnection.AckMode.ERROR }
        val clock = FakeClock()
        val rejectPub = publisher(clock, FakePipeSource(), rejectTransport)
        rejectPub.setOptIn(true)
        rejectPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.REJECTED, rejectPub.state.value.status)
        val rejectConn = rejectTransport.connections.single()
        assertFalse(rejectConn.closed)
        assertNull(rejectPub.nextWakeDelayMs())
        rejectPub.onPlayback(sample())
        assertEquals(1, rejectConn.activityRequests().size) // rejected payload is not resent until change/Retry
        rejectConn.ackMode = FakeConnection.AckMode.OK
        clock.mono += 5_000L
        rejectPub.onPlayback(sample(videoId = "nextVideo1"))
        assertEquals(DiscordRpcStatus.SENT, rejectPub.state.value.status)
        assertEquals(2, rejectConn.activityRequests().size)

        val falseTransport = FakeTransport()
        falseTransport.configure = { it.ackMode = FakeConnection.AckMode.SUCCESS_FALSE }
        val falsePub = publisher(FakeClock(), FakePipeSource(), falseTransport)
        falsePub.setOptIn(true)
        falsePub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.REJECTED, falsePub.state.value.status)

        val hsErrorTransport = FakeTransport()
        hsErrorTransport.configure = { it.handshakeError = true }
        val hsErrorPub = publisher(FakeClock(), FakePipeSource(), hsErrorTransport)
        hsErrorPub.setOptIn(true)
        hsErrorPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.REJECTED, hsErrorPub.state.value.status)
        assertTrue(hsErrorTransport.connections.single().closed)
        assertNull(hsErrorPub.nextWakeDelayMs())
        assertTrue(hsErrorTransport.connections.single().activityRequests().isEmpty())

        val hsTimeoutTransport = FakeTransport()
        hsTimeoutTransport.configure = { it.autoReady = false }
        val hsTimeoutPub = publisher(FakeClock(), FakePipeSource(), hsTimeoutTransport)
        hsTimeoutPub.setOptIn(true)
        hsTimeoutPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.TIMEOUT, hsTimeoutPub.state.value.status)
        assertTrue(hsTimeoutTransport.connections.single().closed)
        assertEquals(DiscordRpcPublisher.CONNECT_RETRY_DELAY_MS, hsTimeoutPub.nextWakeDelayMs())
    }

    @Test
    fun pingIsAnsweredWithPongBeforeAckAndDuringHandshake() {
        val transport = FakeTransport()
        transport.configure = { connection ->
            connection.pingBeforeReady = byteArrayOf(1, 2, 3)
            connection.pingBeforeAck = byteArrayOf(4, 5, 6)
        }
        val pub = publisher(FakeClock(), FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val conn = transport.connections.single()
        val pongs = conn.written.filter { it.opcode == DiscordRpcProtocol.OP_PONG }
        assertEquals(2, pongs.size)
        assertTrue(pongs[0].payload.contentEquals(byteArrayOf(1, 2, 3)))
        assertTrue(pongs[1].payload.contentEquals(byteArrayOf(4, 5, 6)))
    }

    @Test
    fun rateLimitConflatesUpdatesSkipsIdenticalAndDoesNotForceRefresh() {
        val clock = FakeClock()
        val transport = FakeTransport()
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val conn = transport.connections.single()
        assertEquals(1, conn.activityRequests().size)

        clock.mono += 1_000L
        pub.onPlayback(sample(title = "Second"))
        assertEquals(1, conn.activityRequests().size)
        assertEquals(3_000L, pub.nextWakeDelayMs())
        clock.mono += 2_000L
        pub.pump()
        assertEquals(1, conn.activityRequests().size)
        assertEquals(1_000L, pub.nextWakeDelayMs())
        clock.mono += 1_000L
        pub.pump()
        assertEquals(2, conn.activityRequests().size)
        assertEquals("Second", activityOf(conn.activityRequests()[1])["details"]!!.jsonPrimitive.content)
        assertNull(pub.nextWakeDelayMs())

        // Same payload within 60 s is skipped (no write, no pending wake).
        clock.mono += 1_000L
        pub.onPlayback(sample(title = "Second"))
        assertEquals(2, conn.activityRequests().size)
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertNull(pub.nextWakeDelayMs())

        // No forced refresh: advancing time without a state change never sends.
        clock.mono += 60_000L
        assertNull(pub.nextWakeDelayMs())
        pub.pump()
        assertEquals(2, conn.activityRequests().size)

        // An actual change after 60 s may resend the same payload.
        pub.onPlayback(sample(title = "Second"))
        assertEquals(3, conn.activityRequests().size)
    }

    @Test
    fun connectFailureRetriesOnceAfter15sCancelsOnOptOutAndResetsOnTransition() {
        val clock = FakeClock()
        val transport = FakeTransport()
        transport.failOpen = { DiscordRpcIoException("open") }
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.NO_PIPE, pub.state.value.status)
        assertEquals(listOf(0), transport.openedIndices)
        assertEquals(DiscordRpcPublisher.CONNECT_RETRY_DELAY_MS, pub.nextWakeDelayMs())

        clock.mono += 14_999L
        pub.pump()
        assertEquals(listOf(0), transport.openedIndices)
        assertEquals(1L, pub.nextWakeDelayMs())
        clock.mono += 1L
        pub.pump()
        assertEquals(listOf(0, 0), transport.openedIndices)
        assertEquals(DiscordRpcStatus.NO_PIPE, pub.state.value.status)
        assertNull(pub.nextWakeDelayMs())

        clock.mono += 60_000L
        pub.pump()
        assertEquals(listOf(0, 0), transport.openedIndices)

        // A real playback transition resets the retry budget and attempts immediately.
        pub.onPlayback(sample(videoId = "otherVideo1"))
        assertEquals(listOf(0, 0, 0), transport.openedIndices)
        assertEquals(DiscordRpcStatus.NO_PIPE, pub.state.value.status)
        assertEquals(DiscordRpcPublisher.CONNECT_RETRY_DELAY_MS, pub.nextWakeDelayMs())

        pub.setOptIn(false)
        assertEquals(DiscordRpcStatus.OFF, pub.state.value.status)
        assertNull(pub.nextWakeDelayMs())
        clock.mono += 20_000L
        pub.pump()
        assertEquals(listOf(0, 0, 0), transport.openedIndices)
    }

    @Test
    fun noPipeSchedulesOneRetryAndExplicitRetryConnectsIdle() {
        val clock = FakeClock()
        val pipes = FakePipeSource(emptyList())
        val transport = FakeTransport()
        val pub = publisher(clock, pipes, transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.NO_PIPE, pub.state.value.status)
        assertTrue(transport.openedIndices.isEmpty())
        assertEquals(15_000L, pub.nextWakeDelayMs())
        clock.mono += 15_000L
        pipes.current = listOf("discord-ipc-0")
        pub.pump()
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertEquals(listOf(0), transport.openedIndices)

        val idleTransport = FakeTransport()
        val idlePub = publisher(FakeClock(), FakePipeSource(), idleTransport)
        idlePub.setOptIn(true)
        assertEquals(DiscordRpcStatus.CLEARED, idlePub.state.value.status)
        idlePub.retry()
        assertEquals(DiscordRpcStatus.CONNECTED, idlePub.state.value.status)
        assertEquals(listOf(0), idleTransport.openedIndices)
        assertEquals(0, idleTransport.connections.single().activityRequests().size)
        idlePub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, idlePub.state.value.status)
        assertEquals(1, idleTransport.connections.single().activityRequests().size)
    }

    @Test
    fun lostSessionRetriesOnceAfter5s() {
        val clock = FakeClock()
        val transport = FakeTransport()
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        val first = transport.connections.single()
        first.failWrites = true

        clock.mono += 5_000L
        pub.onPlayback(sample(videoId = "nextVideo1"))
        assertEquals(DiscordRpcStatus.NO_PIPE, pub.state.value.status)
        assertTrue(first.closed)
        assertEquals(DiscordRpcPublisher.LOST_SESSION_RETRY_DELAY_MS, pub.nextWakeDelayMs())

        clock.mono += 4_999L
        pub.pump()
        assertEquals(listOf(0), transport.openedIndices)
        // The single retry connection fails during its handshake; no further retry is scheduled
        // for this playback transition.
        transport.configure = { it.failWrites = true }
        clock.mono += 1L
        pub.pump()
        assertEquals(listOf(0, 0), transport.openedIndices)
        assertEquals(DiscordRpcStatus.NO_PIPE, pub.state.value.status)
        assertNull(pub.nextWakeDelayMs())
        val second = transport.connections[1]
        assertTrue(second.closed)
        assertTrue(second.activityRequests().isEmpty())
        clock.mono += 60_000L
        pub.pump()
        assertEquals(listOf(0, 0), transport.openedIndices)
    }

    @Test
    fun peerUnknownAtConnectDoesNotCycleAndRequiresExplicitRetry() {
        val clock = FakeClock()
        val pipes = FakePipeSource(listOf("discord-ipc-0", "discord-ipc-2"))
        val transport = FakeTransport()
        val peers = FakePeerSource().apply { identities.clear() }
        val pub = publisher(clock, pipes, transport, peers)
        pub.setPipeSelection(null, automaticRoutingConfirmed = true)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.PEER_UNKNOWN, pub.state.value.status)
        assertEquals(listOf(0), transport.openedIndices) // no cycling to pipe 2
        val conn = transport.connections.single()
        assertTrue(conn.closed)
        assertTrue(conn.handshakeRequests().isEmpty())
        assertTrue(conn.activityRequests().isEmpty())
        assertNull(pub.nextWakeDelayMs())

        peers.identities[4242L] = DiscordPeerIdentity(
            pid = 4242L,
            executablePath = "C:\\Users\\tester\\AppData\\Local\\Discord\\app-1.0.0\\Discord.exe",
            sessionId = 7,
            startEpochMs = 1_700_000_000_000L,
        )
        pub.retry()
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertEquals(listOf(0, 0), transport.openedIndices)
    }

    @Test
    fun peerIncarnationChangeMidConnectionClosesAndReportsPeerUnknown() {
        val clock = FakeClock()
        val transport = FakeTransport()
        val peers = FakePeerSource()
        val pub = publisher(clock, FakePipeSource(), transport, peers)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val conn = transport.connections.single()
        val identity = peers.identities.getValue(4242L)
        peers.identities[4242L] = identity.copy(startEpochMs = identity.startEpochMs!! + 999L)

        clock.mono += 5_000L
        pub.onPlayback(sample(videoId = "newVideo12"))
        assertEquals(DiscordRpcStatus.PEER_UNKNOWN, pub.state.value.status)
        assertTrue(conn.closed)
        assertEquals(1, conn.activityRequests().size) // new activity was not sent
        assertNull(pub.nextWakeDelayMs())
    }

    @Test
    fun malformedOrMismatchedPeerResponseNeverClaimsAck() {
        val transport = FakeTransport()
        val connectionRef = AtomicReference<FakeConnection?>()
        transport.configure = { connection ->
            connectionRef.set(connection)
            connection.ackMode = FakeConnection.AckMode.TIMEOUT
        }
        val pub = publisher(FakeClock(), FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.TIMEOUT, pub.state.value.status)
        assertTrue(assertNotNull(connectionRef.get()).closed)
        assertTrue(pub.state.value.status != DiscordRpcStatus.SENT)
    }

    @Test
    fun realWindowsNamedPipeTransportRoundTripsFramedIOAndReportsServerPid() {
        if (!WindowsDiscordProbes.isWindows) return
        val server = startTestPipeServer { session ->
            val handshakeFrame = assertNotNull(session.readFrame())
            assertEquals(DiscordRpcProtocol.OP_HANDSHAKE, handshakeFrame.opcode)
            val handshake = Json.parseToJsonElement(String(handshakeFrame.payload, StandardCharsets.UTF_8)).jsonObject
            assertEquals(DiscordPolicy.BUNDLED_XMUSIC_APP_ID, handshake["client_id"]!!.jsonPrimitive.content)
            session.writeFrame(
                DiscordRpcFrame(
                    DiscordRpcProtocol.OP_FRAME,
                    """{"cmd":"DISPATCH","evt":"READY","data":{"user":{"id":"secret"}},"nonce":null}"""
                        .toByteArray(StandardCharsets.UTF_8),
                ),
                fragmented = true,
            )
            val activityFrame = assertNotNull(session.readFrame())
            assertEquals(DiscordRpcProtocol.OP_FRAME, activityFrame.opcode)
            val activityJson = Json.parseToJsonElement(String(activityFrame.payload, StandardCharsets.UTF_8)).jsonObject
            val nonce = activityJson["nonce"]!!.jsonPrimitive.content
            assertEquals("SET_ACTIVITY", activityJson["cmd"]!!.jsonPrimitive.content)
            assertEquals("Track", activityJson["args"]!!.jsonObject["activity"]!!.jsonObject["details"]!!.jsonPrimitive.content)
            session.writeFrame(
                DiscordRpcFrame(
                    DiscordRpcProtocol.OP_FRAME,
                    """{"cmd":"SET_ACTIVITY","data":null,"evt":null,"nonce":"$nonce"}"""
                        .toByteArray(StandardCharsets.UTF_8),
                ),
            )
            val clearFrame = assertNotNull(session.readFrame())
            val clearJson = Json.parseToJsonElement(String(clearFrame.payload, StandardCharsets.UTF_8)).jsonObject
            val clearArgs = clearJson["args"]!!.jsonObject
            assertFalse(clearArgs.containsKey("activity"))
            val clearNonce = clearJson["nonce"]!!.jsonPrimitive.content
            session.writeFrame(
                DiscordRpcFrame(
                    DiscordRpcProtocol.OP_FRAME,
                    """{"cmd":"SET_ACTIVITY","data":null,"evt":null,"nonce":"$clearNonce"}"""
                        .toByteArray(StandardCharsets.UTF_8),
                ),
            )
            val closeFrame = assertNotNull(session.readFrame())
            assertEquals(DiscordRpcProtocol.OP_CLOSE, closeFrame.opcode)
        } ?: return
        try {
            val transport = WindowsNamedPipeTransport()
            val connection = transport.open(server.index)
            try {
                assertEquals(ProcessHandle.current().pid(), connection.serverProcessId())
                val handshake = DiscordRpcProtocol.encodeFrame(
                    DiscordRpcProtocol.buildHandshake(DiscordPolicy.BUNDLED_XMUSIC_APP_ID),
                )
                connection.writeAll(handshake.copyOfRange(0, 5), 5_000)
                connection.writeAll(handshake.copyOfRange(5, handshake.size), 5_000)
                val ready = readFrameFrom(connection)
                assertEquals("READY", DiscordRpcProtocol.parseEnvelope(ready.payload)?.evt)
                val activity = DiscordPresencePayloadBuilder.buildActivity(
                    sample(),
                    DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
                    focusBadgeRequested = true,
                )
                connection.writeAll(
                    DiscordRpcProtocol.encodeFrame(DiscordRpcProtocol.buildSetActivity(4242L, activity, "real-n1")),
                    5_000,
                )
                val ack = readFrameFrom(connection)
                val ackEnvelope = assertNotNull(DiscordRpcProtocol.parseEnvelope(ack.payload))
                assertEquals("real-n1", ackEnvelope.nonce)
                assertEquals("SET_ACTIVITY", ackEnvelope.cmd)
                assertFalse(ackEnvelope.hasError)
                connection.writeAll(
                    DiscordRpcProtocol.encodeFrame(DiscordRpcProtocol.buildSetActivityClear(4242L, "real-n2")),
                    5_000,
                )
                val clearAck = readFrameFrom(connection)
                assertEquals("real-n2", DiscordRpcProtocol.parseEnvelope(clearAck.payload)?.nonce)
                connection.writeAll(
                    DiscordRpcProtocol.encodeFrame(DiscordRpcProtocol.buildClose(DiscordPolicy.BUNDLED_XMUSIC_APP_ID)),
                    5_000,
                )
            } finally {
                connection.close()
            }
            server.await(5_000L)
            assertFalse(server.isAlive, "pipe server did not finish")
            assertNull(server.error.get(), "pipe server failed: ${server.error.get()}")
        } finally {
            server.close()
        }
    }

    @Test
    fun realWindowsPipeServerIsRejectedByPeerPolicyBeforeHandshake() {
        if (!WindowsDiscordProbes.isWindows) return
        val server = startTestPipeServer { session ->
            val frame = session.readFrame()
            assertNull(frame, "publisher must not send a handshake to a rejected peer")
        } ?: return
        try {
            val publisher = DiscordRpcPublisher(
                clock = FakeClock(),
                pipeSource = FakePipeSource(listOf("discord-ipc-${server.index}")),
                transport = WindowsNamedPipeTransport(),
                peerSource = WindowsDiscordPeerSource,
                selfPid = ProcessHandle.current().pid() + 1L,
                focusBadgeRequested = true,
            )
            try {
                publisher.setOptIn(true)
                publisher.onPlayback(sample())
                assertEquals(DiscordRpcStatus.PEER_UNKNOWN, publisher.state.value.status)
                assertNull(publisher.nextWakeDelayMs())
            } finally {
                publisher.close()
            }
            server.await(5_000L)
            assertFalse(server.isAlive, "pipe server did not finish")
            assertNull(server.error.get(), "pipe server failed: ${server.error.get()}")
        } finally {
            server.close()
        }
    }
}

private fun readFrameFrom(connection: DiscordRpcConnection): DiscordRpcFrame {
    val headerBytes = connection.readExact(8, 5_000)
    val header = DiscordRpcProtocol.decodeHeader(headerBytes)
    val payload = if (header.length == 0) ByteArray(0) else connection.readExact(header.length, 5_000)
    return DiscordRpcFrame(header.opcode, payload)
}

private interface RpcTestKernel32 : StdCallLibrary {
    fun CreateNamedPipeW(
        lpName: WString,
        dwOpenMode: Int,
        dwPipeMode: Int,
        nMaxInstances: Int,
        nOutBufferSize: Int,
        nInBufferSize: Int,
        nDefaultTimeOut: Int,
        lpSecurityAttributes: Pointer?,
    ): Pointer?

    fun ConnectNamedPipe(hPipe: Pointer, lpOverlapped: Pointer?): Int
    fun DisconnectNamedPipe(hPipe: Pointer): Int
    fun ReadFile(
        hFile: Pointer,
        lpBuffer: Pointer,
        nNumberOfBytesToRead: Int,
        lpNumberOfBytesRead: IntByReference,
        lpOverlapped: Pointer?,
    ): Int
    fun WriteFile(
        hFile: Pointer,
        lpBuffer: Pointer,
        nNumberOfBytesToWrite: Int,
        lpNumberOfBytesWritten: IntByReference,
        lpOverlapped: Pointer?,
    ): Int
    fun CloseHandle(hObject: Pointer): Int

    companion object {
        val INSTANCE: RpcTestKernel32 by lazy {
            Native.load("kernel32", RpcTestKernel32::class.java, W32APIOptions.DEFAULT_OPTIONS)
        }
    }
}

private class TestPipeServerSession(private val handle: Pointer) {
    fun readFrame(): DiscordRpcFrame? {
        val headerBytes = readExact(8) ?: return null
        val header = DiscordRpcProtocol.decodeHeader(headerBytes)
        val payload = if (header.length == 0) ByteArray(0) else (readExact(header.length) ?: return null)
        return DiscordRpcFrame(header.opcode, payload)
    }

    fun writeFrame(frame: DiscordRpcFrame, fragmented: Boolean = false) {
        val wire = DiscordRpcProtocol.encodeFrame(frame)
        if (fragmented && wire.size > 4) {
            val cut = 3
            writeAll(wire.copyOfRange(0, cut))
            writeAll(wire.copyOfRange(cut, wire.size))
        } else {
            writeAll(wire)
        }
    }

    private fun readExact(count: Int): ByteArray? {
        if (count <= 0) return ByteArray(0)
        val api = RpcTestKernel32.INSTANCE
        val out = ByteArray(count)
        var offset = 0
        while (offset < count) {
            val chunk = minOf(count - offset, 4096)
            val memory = Memory(chunk.toLong())
            val read = IntByReference(0)
            val ok = api.ReadFile(handle, memory, chunk, read, null)
            if (ok == 0) return null
            val got = read.value
            if (got <= 0 || got > chunk) return null
            memory.read(0L, out, offset, got)
            offset += got
        }
        return out
    }

    private fun writeAll(bytes: ByteArray) {
        val api = RpcTestKernel32.INSTANCE
        var offset = 0
        while (offset < bytes.size) {
            val chunk = minOf(bytes.size - offset, 4096)
            val memory = Memory(chunk.toLong())
            memory.write(0L, bytes, offset, chunk)
            val written = IntByReference(0)
            val ok = api.WriteFile(handle, memory, chunk, written, null)
            if (ok == 0) throw DiscordRpcIoException("server_write")
            val sent = written.value
            if (sent <= 0 || sent > chunk) throw DiscordRpcIoException("server_write")
            offset += sent
        }
    }
}

private class RunningTestPipeServer(
    val index: Int,
    private val handle: Pointer,
    body: (TestPipeServerSession) -> Unit,
) {
    val error = AtomicReference<Throwable?>(null)
    private val handleClosed = AtomicBoolean(false)
    private val api: RpcTestKernel32 get() = RpcTestKernel32.INSTANCE
    private val thread: Thread

    init {
        thread = Thread({
            try {
                api.ConnectNamedPipe(handle, null)
                body(TestPipeServerSession(handle))
            } catch (t: Throwable) {
                error.set(t)
            } finally {
                closeHandleInternal()
            }
        }, "xmusic-test-pipe-$index")
        thread.isDaemon = true
        thread.start()
    }

    val isAlive: Boolean get() = thread.isAlive

    fun await(timeoutMs: Long) {
        thread.join(timeoutMs)
    }

    private fun closeHandleInternal() {
        if (!handleClosed.compareAndSet(false, true)) return
        runCatching { api.DisconnectNamedPipe(handle) }
        runCatching { api.CloseHandle(handle) }
    }

    fun close() {
        if (handleClosed.compareAndSet(false, true)) {
            runCatching { api.CloseHandle(handle) }
        }
        thread.join(1_000L)
    }
}

private fun startTestPipeServer(body: (TestPipeServerSession) -> Unit): RunningTestPipeServer? {
    if (!WindowsDiscordProbes.isWindows) return null
    val api = RpcTestKernel32.INSTANCE
    val start = 900 + ((System.nanoTime() ushr 10) % 90).toInt()
    for (attempt in 0 until 10) {
        val index = 900 + ((start - 900 + attempt) % 100)
        val path = WString("\\\\.\\pipe\\discord-ipc-$index")
        val handle = try {
            api.CreateNamedPipeW(path, 0x3, 0x0, 1, 65536, 65536, 0, null)
        } catch (_: Throwable) {
            null
        }
        val raw = handle?.let { Pointer.nativeValue(it) } ?: 0L
        if (handle != null && raw != 0L && raw != -1L) {
            return RunningTestPipeServer(index, handle, body)
        }
    }
    return null
}
