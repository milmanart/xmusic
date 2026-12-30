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
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import java.util.ArrayDeque
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference
import java.util.concurrent.locks.ReentrantLock
import kotlin.concurrent.withLock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotEquals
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

private class FakePipeSource(
    var current: List<String> = listOf("discord-ipc-0"),
    var complete: Boolean = true,
) : DiscordPipeSource {
    var scans = 0
        private set
    override fun names(): List<String> {
        scans++
        return current
    }

    override fun observe(): DiscordPipeObservation {
        scans++
        return DiscordPipeObservation(current, complete)
    }
}

private class FakeProcessSource(
    var processes: List<DiscordProcess> = emptyList(),
    var complete: Boolean = true,
) : DiscordProcessSource {
    override fun snapshot(): List<DiscordProcess> = processes
    override fun snapshotComplete(): DiscordProcessSnapshot = DiscordProcessSnapshot(processes, complete)
}

private val TEST_SIGNER = DiscordSignerIdentity(
    subject = "Discord Inc.",
    issuer = "DigiCert Trusted G4 Code Signing RSA4096 SHA384 2021 CA1",
    certificateSha256 = "a".repeat(64),
)

private val TEST_EXECUTABLE = DiscordExecutableIdentity(
    volumeSerial = 0x1234L,
    fileIndexHigh = 1L,
    fileIndexLow = 2L,
    fileSize = 123_456_789L,
    lastWriteTimeUtc = 1_699_999_000_000L,
)

private const val TEST_CLIENT_PATH = "C:\\Users\\tester\\AppData\\Local\\Discord\\app-1.0.0\\Discord.exe"
private const val TEST_CLIENT_ROOT = "C:\\Users\\tester\\AppData\\Local\\Discord\\app-1.0.0"

private fun verifiedImageFor(rawPath: String?, executable: DiscordExecutableIdentity = TEST_EXECUTABLE): DiscordVerifiedImage? {
    val normalized = DiscordPeerPolicy.normalizeImagePath(rawPath ?: return null) ?: return null
    val root = DiscordPeerPolicy.layoutInstallRoot(normalized) ?: return null
    return DiscordVerifiedImage(root, DiscordImageTrust.AUTHENTICODE_SIGNED, TEST_SIGNER, executable)
}

private class FakeImageVerifier(
    var verifier: (String?) -> DiscordVerifiedImage? = { verifiedImageFor(it) },
) : DiscordImageVerifier {
    override fun verify(rawPath: String?): DiscordVerifiedImage? = verifier(rawPath)
}

private fun verifiedClientProcesses(): List<DiscordProcess> = listOf(
    DiscordProcess(4242L, "Discord.exe", TEST_CLIENT_PATH, sessionId = 7),
)

private fun peerIdentity(
    pid: Long = 4242L,
    path: String = TEST_CLIENT_PATH,
    session: Int? = 7,
    start: Long? = 1_700_000_000_000L,
    root: String? = TEST_CLIENT_ROOT,
    trust: DiscordImageTrust? = DiscordImageTrust.AUTHENTICODE_SIGNED,
    signer: DiscordSignerIdentity? = TEST_SIGNER,
    executable: DiscordExecutableIdentity? = TEST_EXECUTABLE,
) = DiscordPeerIdentity(
    pid = pid,
    executablePath = path,
    sessionId = session,
    startEpochMs = start,
    verifiedInstallRoot = root,
    imageTrust = trust,
    signer = signer,
    executableIdentity = executable,
)

private class FakePeerSource(
    var session: Int? = 7,
    val identities: MutableMap<Long, DiscordPeerIdentity> = mutableMapOf(4242L to peerIdentity()),
) : DiscordPeerSource {
    override fun currentSessionId(): Int? = session
    override fun lookup(pid: Long): DiscordPeerIdentity? = identities[pid]
}

private class FakeConnection(
    override val pipeIndex: Int,
    var serverPid: Long? = 4242L,
) : DiscordRpcConnection {
    enum class AckMode { OK, WRONG_NONCE, ERROR, ERROR_EVENT, SUCCESS_FALSE, WRONG_CMD, WRONG_EVENT, TIMEOUT, IO }
    enum class EmptyRead { TIMEOUT, IO }

    private val lock = ReentrantLock()
    private val condition = lock.newCondition()
    // Frames are appended by the publisher thread and polled by awaitCondition loops on the test thread.
    val written: MutableList<DiscordRpcFrame> = java.util.concurrent.CopyOnWriteArrayList()
    private val decoder = DiscordRpcFrameAccumulator()
    private val inbox = ArrayDeque<Byte>()
    @Volatile var closed = false
        private set
    @Volatile var closeCalls = 0
        private set
    var failWrites = false
    var autoReady = true
    var handshakeError = false
    var ackMode = AckMode.OK
    var emptyRead = EmptyRead.TIMEOUT
    var pingBeforeReady: ByteArray? = null
    var pingBeforeAck: ByteArray? = null
    var customHandshakePayload: ByteArray? = null
    var customHandshakeWire: ByteArray? = null
    var customAckPayload: ByteArray? = null
    var customAckWire: ByteArray? = null
    var beforeResponseWire: ByteArray? = null
    var afterResponseWire: ByteArray? = null
    var blockResponse: ((JsonObject) -> Unit)? = null
    var handshakeGate: CountDownLatch? = null
    var beforeReadHook: (() -> Unit)? = null
    var beforeReadCountHook: ((Int) -> Unit)? = null
    var onWrittenFrame: ((DiscordRpcFrame) -> Unit)? = null
    private var cancelRead = false

    private fun enqueueRaw(bytes: ByteArray) {
        lock.withLock {
            for (byte in bytes) inbox.addLast(byte)
            condition.signalAll()
        }
    }

    private fun enqueue(opcode: Int, payload: ByteArray) {
        enqueueRaw(DiscordRpcProtocol.encodeFrame(opcode, payload))
    }

    fun pushFromPeer(opcode: Int, payload: ByteArray) {
        enqueue(opcode, payload)
    }

    fun pushRawFromPeer(bytes: ByteArray) {
        enqueueRaw(bytes)
    }

    private fun onHandshake() {
        val gate = handshakeGate
        if (gate != null) {
            handshakeGate = null
            try {
                gate.await(5, TimeUnit.SECONDS)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return
            }
        }
        val ping = pingBeforeReady
        if (ping != null) {
            pingBeforeReady = null
            enqueue(DiscordRpcProtocol.OP_PING, ping)
        }
        val wire = customHandshakeWire
        if (wire != null) {
            customHandshakeWire = null
            enqueueRaw(wire)
            return
        }
        if (!autoReady) return
        val custom = customHandshakePayload
        val json = custom ?: if (handshakeError) {
            """{"cmd":"DISPATCH","evt":"ERROR","data":{"message":"denied"},"nonce":null}"""
                .toByteArray(StandardCharsets.UTF_8)
        } else {
            """{"cmd":"DISPATCH","evt":"READY","data":{"user":{"id":"secret-user","username":"secret"},"nonce":"nested"},"nonce":null,"s":1}"""
                .toByteArray(StandardCharsets.UTF_8)
        }
        enqueue(DiscordRpcProtocol.OP_FRAME, json)
    }

    private fun onRequest(payload: ByteArray) {
        val json = Json.parseToJsonElement(String(payload, StandardCharsets.UTF_8)).jsonObject
        val cmd = json["cmd"]!!.jsonPrimitive.content
        val nonce = json["nonce"]!!.jsonPrimitive.content
        blockResponse?.invoke(json)
        val before = beforeResponseWire
        if (before != null) {
            beforeResponseWire = null
            enqueueRaw(before)
        }
        val ping = pingBeforeAck
        if (ping != null) {
            pingBeforeAck = null
            enqueue(DiscordRpcProtocol.OP_PING, ping)
        }
        val wire = customAckWire
        if (wire != null) {
            enqueueRaw(wire)
            return
        }
        val custom = customAckPayload
        if (custom != null) {
            enqueue(DiscordRpcProtocol.OP_FRAME, custom)
            return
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
            AckMode.ERROR_EVENT -> enqueue(
                DiscordRpcProtocol.OP_FRAME,
                """{"cmd":"$cmd","data":{"code":1000,"message":"bad"},"evt":"ERROR","nonce":"$nonce"}"""
                    .toByteArray(StandardCharsets.UTF_8),
            )
            AckMode.SUCCESS_FALSE -> enqueue(
                DiscordRpcProtocol.OP_FRAME,
                """{"cmd":"$cmd","data":null,"evt":null,"nonce":"$nonce","success":false}"""
                    .toByteArray(StandardCharsets.UTF_8),
            )
            AckMode.WRONG_CMD -> enqueue(
                DiscordRpcProtocol.OP_FRAME,
                """{"cmd":"OTHER","data":null,"evt":null,"nonce":"$nonce"}""".toByteArray(StandardCharsets.UTF_8),
            )
            AckMode.WRONG_EVENT -> enqueue(
                DiscordRpcProtocol.OP_FRAME,
                """{"cmd":"$cmd","data":null,"evt":"DISPATCH","nonce":"$nonce"}""".toByteArray(StandardCharsets.UTF_8),
            )
            AckMode.TIMEOUT, AckMode.IO -> { }
        }
    }

    override fun serverProcessId(): Long? = if (closed) null else serverPid

    override fun writeAll(data: ByteArray, timeoutMs: Int) {
        if (closed || failWrites) throw DiscordRpcIoException("write")
        val frames = decoder.feed(data)
        for (frame in frames) {
            lock.withLock { written += frame }
            onWrittenFrame?.invoke(frame)
            when (frame.opcode) {
                DiscordRpcProtocol.OP_HANDSHAKE -> onHandshake()
                DiscordRpcProtocol.OP_FRAME -> {
                    onRequest(frame.payload)
                    val tail = afterResponseWire
                    if (tail != null) {
                        afterResponseWire = null
                        enqueueRaw(tail)
                    }
                }
                else -> { }
            }
        }
    }

    fun inboxSize(): Int = lock.withLock { inbox.size }

    fun awaitInboxEmpty(timeoutMs: Long = 2_000L): Boolean = lock.withLock {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (inbox.isNotEmpty()) {
            val remaining = deadline - System.nanoTime()
            if (remaining <= 0L) return@withLock false
            try {
                condition.awaitNanos(remaining)
            } catch (_: InterruptedException) {
                Thread.currentThread().interrupt()
                return@withLock false
            }
        }
        true
    }

    override fun readExact(count: Int, timeoutMs: Int): ByteArray {
        if (closed) throw DiscordRpcIoException("closed")
        if (count == 0) return ByteArray(0)
        return lock.withLock {
            if (inbox.size < count) {
                if (emptyRead == EmptyRead.IO || ackMode == AckMode.IO) throw DiscordRpcIoException("read")
                throw DiscordRpcTimeoutException()
            }
            val out = ByteArray(count)
            for (i in 0 until count) out[i] = inbox.removeFirst()
            condition.signalAll()
            beforeReadHook?.invoke()
            beforeReadCountHook?.invoke(count)
            out
        }
    }

    override fun readSome(maxBytes: Int, timeoutMs: Int): ByteArray {
        if (closed) throw DiscordRpcIoException("closed")
        if (maxBytes <= 0 || timeoutMs <= 0) return ByteArray(0)
        return lock.withLock {
            if (closed) throw DiscordRpcIoException("closed")
            // cancelPendingIo() only cancels a genuinely pending read. A cancel that arrived while no read
            // was in flight (e.g. idle monitor stop after it already finished a chunk) must not poison the
            // next read with a spurious empty/timeout result.
            cancelRead = false
            val deadline = System.nanoTime() + timeoutMs.toLong() * 1_000_000L
            while (inbox.isEmpty() && !closed && !cancelRead) {
                if (emptyRead == EmptyRead.IO || ackMode == AckMode.IO) throw DiscordRpcIoException("read")
                val remaining = deadline - System.nanoTime()
                if (remaining <= 0L) break
                try {
                    condition.awaitNanos(remaining)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (closed) throw DiscordRpcIoException("closed")
            if (inbox.isEmpty()) {
                cancelRead = false
                return@withLock ByteArray(0)
            }
            val count = minOf(maxBytes, inbox.size, 4096)
            val out = ByteArray(count)
            for (i in 0 until count) out[i] = inbox.removeFirst()
            condition.signalAll()
            beforeReadHook?.invoke()
            beforeReadCountHook?.invoke(count)
            out
        }
    }

    override fun cancelPendingIo() {
        lock.withLock {
            cancelRead = true
            condition.signalAll()
        }
    }

    override fun close() {
        lock.withLock {
            if (!closed) {
                closed = true
                closeCalls++
            }
            condition.signalAll()
        }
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

private class DeferredRetirementConnection(
    val delegate: FakeConnection,
    private val retireGate: CountDownLatch,
) : DiscordRpcConnection {
    private val retired = CountDownLatch(1)
    override val pipeIndex: Int get() = delegate.pipeIndex
    override fun serverProcessId(): Long? = delegate.serverProcessId()
    override fun writeAll(data: ByteArray, timeoutMs: Int) = delegate.writeAll(data, timeoutMs)
    override fun readExact(count: Int, timeoutMs: Int): ByteArray = delegate.readExact(count, timeoutMs)
    override fun readSome(maxBytes: Int, timeoutMs: Int): ByteArray = delegate.readSome(maxBytes, timeoutMs)
    override fun cancelPendingIo() = delegate.cancelPendingIo()
    override fun close() {
        delegate.close()
        if (retireGate.count == 0L) retired.countDown()
    }

    fun releaseRetirement() {
        retireGate.countDown()
        retired.countDown()
    }

    override fun isRetired(): Boolean = retired.count == 0L
    override fun awaitRetired(timeoutMs: Long): Boolean = retired.await(timeoutMs, TimeUnit.MILLISECONDS)
}

private class DeferredRetirementTransport : DiscordRpcTransport {
    val openedIndices = ArrayList<Int>()
    val retireGate = CountDownLatch(1)
    val firstDelegate = FakeConnection(0, 4242L)
    val first = DeferredRetirementConnection(firstDelegate, retireGate)
    val second = FakeConnection(0, 4242L)

    override fun open(pipeIndex: Int): DiscordRpcConnection {
        openedIndices += pipeIndex
        return if (openedIndices.size == 1) first else second
    }
}

private class BlockingRequestConnection(
    private val requestWritten: CountDownLatch,
    private val ackFirstRequest: Boolean = false,
) : DiscordRpcConnection {
    override val pipeIndex: Int = 0
    private val lock = ReentrantLock()
    private val condition = lock.newCondition()
    private val decoder = DiscordRpcFrameAccumulator()
    private val inbox = ArrayDeque<Byte>()
    @Volatile var closed = false
        private set
    private var closeCalls = 0
    private var requestFrames = 0

    private fun enqueue(opcode: Int, payload: ByteArray) {
        val wire = DiscordRpcProtocol.encodeFrame(opcode, payload)
        lock.withLock {
            for (byte in wire) inbox.addLast(byte)
            condition.signalAll()
        }
    }

    override fun serverProcessId(): Long? = if (closed) null else 4242L

    override fun writeAll(data: ByteArray, timeoutMs: Int) {
        if (closed) throw DiscordRpcIoException("closed")
        for (frame in decoder.feed(data)) {
            when (frame.opcode) {
                DiscordRpcProtocol.OP_HANDSHAKE -> enqueue(
                    DiscordRpcProtocol.OP_FRAME,
                    """{"cmd":"DISPATCH","evt":"READY","data":{"user":{"id":"secret"}},"nonce":null}"""
                        .toByteArray(StandardCharsets.UTF_8),
                )
                DiscordRpcProtocol.OP_FRAME -> {
                    requestFrames++
                    if (ackFirstRequest && requestFrames == 1) {
                        val json = Json.parseToJsonElement(String(frame.payload, StandardCharsets.UTF_8)).jsonObject
                        val nonce = json["nonce"]!!.jsonPrimitive.content
                        enqueue(
                            DiscordRpcProtocol.OP_FRAME,
                            """{"cmd":"SET_ACTIVITY","data":null,"evt":null,"nonce":"$nonce"}"""
                                .toByteArray(StandardCharsets.UTF_8),
                        )
                    } else {
                        requestWritten.countDown()
                    }
                }
                else -> { }
            }
        }
    }

    override fun readExact(count: Int, timeoutMs: Int): ByteArray {
        return lock.withLock {
            while (inbox.size < count && !closed) {
                try {
                    condition.await(timeoutMs.coerceAtLeast(1).toLong(), TimeUnit.MILLISECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                    break
                }
            }
            if (closed) throw DiscordRpcIoException("closed")
            if (inbox.size < count) throw DiscordRpcTimeoutException()
            val out = ByteArray(count)
            for (i in 0 until count) out[i] = inbox.removeFirst()
            out
        }
    }

    override fun readSome(maxBytes: Int, timeoutMs: Int): ByteArray {
        return lock.withLock {
            if (closed) throw DiscordRpcIoException("closed")
            if (inbox.isEmpty()) return@withLock ByteArray(0)
            val count = minOf(maxBytes, inbox.size)
            val out = ByteArray(count)
            for (i in 0 until count) out[i] = inbox.removeFirst()
            out
        }
    }

    override fun cancelPendingIo() {
        lock.withLock { condition.signalAll() }
    }

    override fun close() {
        lock.withLock {
            if (!closed) {
                closed = true
                closeCalls++
            }
            condition.signalAll()
        }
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
        artistIds = listOf("UC1234567890123456789012"),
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

private class BlockingPipeSource(
    private val names: List<String>,
    private val entered: CountDownLatch,
    private val gate: CountDownLatch,
) : DiscordPipeSource {
    override fun names(): List<String> = error("observe() is required")
    override fun observe(): DiscordPipeObservation {
        entered.countDown()
        try {
            gate.await(5, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return DiscordPipeObservation(names, complete = true)
    }
}

private class TestAbandonedResource : AbandonedNativeResource {
    @Volatile var complete: Boolean = false
    @Volatile var harvested = false
    @Volatile var closedCount = 0
    override fun isComplete(): Boolean = complete
    override fun harvest() {
        harvested = true
    }
    override fun close() {
        closedCount++
    }
}

private class BlockingPeerSource(
    private val entered: CountDownLatch,
    private val gate: CountDownLatch,
    var session: Int? = 7,
    val identities: MutableMap<Long, DiscordPeerIdentity> = mutableMapOf(4242L to peerIdentity()),
) : DiscordPeerSource {
    override fun currentSessionId(): Int? = session
    override fun lookup(pid: Long): DiscordPeerIdentity? {
        entered.countDown()
        try {
            gate.await(5, TimeUnit.SECONDS)
        } catch (_: InterruptedException) {
            Thread.currentThread().interrupt()
        }
        return identities[pid]
    }
}

private fun assertReturnsWithin(timeoutMs: Long, action: () -> Unit) {
    val started = System.nanoTime()
    action()
    val elapsedMs = (System.nanoTime() - started) / 1_000_000L
    assertTrue(elapsedMs < timeoutMs, "call blocked for ${elapsedMs}ms (limit ${timeoutMs}ms)")
}

private fun awaitCondition(timeoutMs: Long = 2_000L, condition: () -> Boolean): Boolean {
    val deadline = System.nanoTime() + timeoutMs * 1_000_000L
    while (!condition()) {
        if (System.nanoTime() >= deadline) return false
        Thread.yield()
    }
    return true
}

class WindowsDiscordRpcTest {
    private fun publisher(
        clock: FakeClock,
        pipes: FakePipeSource,
        transport: DiscordRpcTransport,
        peers: DiscordPeerSource = FakePeerSource(),
        processes: FakeProcessSource = FakeProcessSource(verifiedClientProcesses()),
        imageVerifier: DiscordImageVerifier = FakeImageVerifier(),
    ): DiscordRpcPublisher = DiscordRpcPublisher(
        clock = clock,
        pipeSource = pipes,
        transport = transport,
        peerSource = peers,
        selfPid = 9999L,
        focusBadgeRequested = true,
        processSource = processes,
        imageVerifier = imageVerifier,
    )

    @Test
    fun transportOpensOnlyAnchoredDiscordIpcIndices() {
        assertFailsWith<DiscordRpcIoException> { WindowsNamedPipeTransport().open(-1) }
        assertFailsWith<DiscordRpcIoException> { WindowsNamedPipeTransport().open(1000) }
        assertFailsWith<DiscordRpcIoException> { WindowsNamedPipeTransport().openTestPipe("discord-ipc-0") }
        assertFailsWith<DiscordRpcIoException> { WindowsNamedPipeTransport().openTestPipe("xmusic-test-ipc-../bad") }
        if (!WindowsDiscordProbes.isWindows) {
            assertFailsWith<DiscordRpcIoException> { WindowsNamedPipeTransport().open(0) }
        }
    }

    @Test
    fun pipeSelectionRequiresExplicitChoiceForMultipleClients() {
        assertEquals(DiscordRpcPipeSelection.None, DiscordRpcPipeSelector.select(emptyList(), null, true, runningClientCount = 1))
        assertEquals(
            DiscordRpcPipeSelection.Selected(2),
            DiscordRpcPipeSelector.select(listOf(10, 2), null, true, runningClientCount = 1),
        )
        assertEquals(DiscordRpcPipeSelection.Choose, DiscordRpcPipeSelector.select(listOf(0, 2), null, false, runningClientCount = 1))
        assertEquals(DiscordRpcPipeSelection.Selected(2), DiscordRpcPipeSelector.select(listOf(0, 2, 10), 2, false))
        assertEquals(DiscordRpcPipeSelection.None, DiscordRpcPipeSelector.select(listOf(0, 2), 5, true))
        assertEquals(DiscordRpcPipeSelection.None, DiscordRpcPipeSelector.select(listOf(0), 1000, true))
        assertEquals(DiscordRpcPipeSelection.None, DiscordRpcPipeSelector.select(listOf(0), -1, true))
        // Zero observed clients, missing/incomplete evidence and truncated scans never authorize automatic routing.
        assertEquals(DiscordRpcPipeSelection.Choose, DiscordRpcPipeSelector.select(listOf(0), null, true, runningClientCount = 0))
        assertEquals(DiscordRpcPipeSelection.Choose, DiscordRpcPipeSelector.select(listOf(0), null, true, runningClientCount = null))
        assertEquals(
            DiscordRpcPipeSelection.Choose,
            DiscordRpcPipeSelector.select(listOf(0), null, true, runningClientCount = 1, evidenceComplete = false),
        )
        assertEquals(
            DiscordRpcPipeSelection.Choose,
            DiscordRpcPipeSelector.select(listOf(0), null, true, runningClientCount = 1, truncated = true),
        )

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
            startEpochMs = 1_700_000_000_000L,
            verifiedInstallRoot = "C:\\Users\\t\\AppData\\Local\\Discord\\app-1.0.0",
            imageTrust = DiscordImageTrust.AUTHENTICODE_SIGNED,
            signer = TEST_SIGNER,
            executableIdentity = TEST_EXECUTABLE,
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
        // A same-session C:\Temp\Discord.exe is not an approved Discord installation image.
        assertEquals(
            DiscordPeerRejection.IMAGE,
            (DiscordPeerPolicy.verify(
                base.copy(executablePath = "C:\\Temp\\Discord.exe", verifiedInstallRoot = "C:\\Temp"),
                7,
                null,
                9999L,
            ) as DiscordPeerVerification.Rejected).reason,
        )
        assertEquals(
            DiscordPeerRejection.TRUST,
            (DiscordPeerPolicy.verify(base.copy(imageTrust = null), 7, null, 9999L)
                as DiscordPeerVerification.Rejected).reason,
        )
        assertEquals(
            DiscordPeerRejection.TRUST,
            (DiscordPeerPolicy.verify(
                base.copy(verifiedInstallRoot = "C:\\Users\\t\\AppData\\Local\\Discord\\app-2.0.0"),
                7,
                null,
                9999L,
            ) as DiscordPeerVerification.Rejected).reason,
        )
        assertTrue(DiscordPeerPolicy.sameIncarnation(base, base.copy(executablePath = base.executablePath!!.lowercase())))
        assertFalse(DiscordPeerPolicy.sameIncarnation(base, base.copy(startEpochMs = 1_700_000_000_001L)))
        assertFalse(DiscordPeerPolicy.sameIncarnation(base, base.copy(pid = 4243L)))
        assertFalse(DiscordPeerPolicy.sameIncarnation(base, base.copy(executablePath = null)))
        assertFalse(DiscordPeerPolicy.sameIncarnation(base, base.copy(imageTrust = null)))
        assertFalse(DiscordPeerPolicy.sameIncarnation(base, base.copy(verifiedInstallRoot = null)))
        assertFalse(DiscordPeerPolicy.sameIncarnation(base, base.copy(signer = null)))
        assertFalse(DiscordPeerPolicy.sameIncarnation(base, base.copy(executableIdentity = null)))
        assertFalse(
            DiscordPeerPolicy.sameIncarnation(
                base,
                base.copy(executableIdentity = TEST_EXECUTABLE.copy(fileIndexLow = TEST_EXECUTABLE.fileIndexLow + 1L)),
            ),
        )

        // Trusted Authenticode signer unrelated to Discord is rejected; approved publisher/issuer passes.
        val unrelatedSigner = TEST_SIGNER.copy(subject = "Contoso Ltd.", issuer = "DigiCert Trusted G4 Code Signing RSA4096 SHA384 2021 CA1")
        assertEquals(
            DiscordPeerRejection.TRUST,
            (DiscordPeerPolicy.verify(base.copy(signer = unrelatedSigner), 7, null, 9999L)
                as DiscordPeerVerification.Rejected).reason,
        )
        assertEquals(
            DiscordPeerRejection.TRUST,
            (DiscordPeerPolicy.verify(base.copy(signer = null), 7, null, 9999L)
                as DiscordPeerVerification.Rejected).reason,
        )
        assertEquals(
            DiscordPeerRejection.TRUST,
            (DiscordPeerPolicy.verify(base.copy(executableIdentity = null), 7, null, 9999L)
                as DiscordPeerVerification.Rejected).reason,
        )
        assertTrue(DiscordPeerPolicy.isApprovedDiscordSigner(TEST_SIGNER))
        assertTrue(
            DiscordPeerPolicy.isApprovedDiscordSigner(
                TEST_SIGNER.copy(subject = "CN=Discord Inc., O=Discord Inc., C=US", issuer = "O=DigiCert Inc, CN=DigiCert Trusted G4"),
            ),
        )
        assertFalse(DiscordPeerPolicy.isApprovedDiscordSigner(unrelatedSigner))
        assertFalse(DiscordPeerPolicy.isApprovedDiscordSigner(TEST_SIGNER.copy(certificateSha256 = "not-a-sha256")))
        // Metadata must be consistent per channel executable, not just contain a "discord" substring.
        val normalized = DiscordPeerPolicy.normalizeImagePath(base.executablePath!!)!!
        assertTrue(DiscordPeerPolicy.metadataConsistent("Discord Inc.", "Discord", normalized))
        assertFalse(DiscordPeerPolicy.metadataConsistent("Discord Inc.", "Discord Updater", normalized))
        assertFalse(DiscordPeerPolicy.metadataConsistent("NotDiscord", "Discord", normalized))
        assertFalse(DiscordPeerPolicy.metadataConsistent(null, "Discord", normalized))
        val ptb = DiscordPeerPolicy.normalizeImagePath(
            "C:\\Users\\t\\AppData\\Local\\DiscordPTB\\app-1.0.0\\DiscordPTB.exe",
        )!!
        assertTrue(DiscordPeerPolicy.metadataConsistent("Discord Inc.", "Discord PTB", ptb))
        assertFalse(DiscordPeerPolicy.metadataConsistent("Discord Inc.", "Discord", ptb))
        assertFalse(DiscordPeerPolicy.metadataConsistent("Discord Inc.", "Discord Canary", ptb))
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

        peers.identities[4242L] = peerIdentity()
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
        val invalidEnvelope = FakeTransport()
        invalidEnvelope.configure = { connection ->
            connection.customAckPayload =
                """{"cmd":"SET_ACTIVITY","evt":null,"nonce":"x","error":{"code":1},"error":{"code":2}}"""
                    .toByteArray(StandardCharsets.UTF_8)
        }
        val invalidPub = publisher(FakeClock(), FakePipeSource(), invalidEnvelope)
        invalidPub.setOptIn(true)
        invalidPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.REJECTED, invalidPub.state.value.status)
        assertTrue(invalidEnvelope.connections.single().closed)
        assertTrue(invalidPub.state.value.status != DiscordRpcStatus.SENT)

        val invalidUtf8 = FakeTransport()
        invalidUtf8.configure = { connection ->
            connection.customAckPayload =
                byteArrayOf(0x7B, 0x22, 0x63, 0x6D, 0x64, 0x22, 0x3A, 0x22) + byteArrayOf(0xFF.toByte()) +
                    byteArrayOf(0x22, 0x7D)
        }
        val utf8Pub = publisher(FakeClock(), FakePipeSource(), invalidUtf8)
        utf8Pub.setOptIn(true)
        utf8Pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.REJECTED, utf8Pub.state.value.status)
        assertTrue(invalidUtf8.connections.single().closed)

        val invalidHeader = FakeTransport()
        invalidHeader.configure = { connection ->
            // Opcode 99 with a large payload length: invalid header must close the corrupted session.
            connection.customAckWire = byteArrayOf(99, 0, 0, 0, 0x40, 0, 0, 0)
        }
        val headerPub = publisher(FakeClock(), FakePipeSource(), invalidHeader)
        headerPub.setOptIn(true)
        headerPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.REJECTED, headerPub.state.value.status)
        assertTrue(invalidHeader.connections.single().closed)

        val timeoutTransport = FakeTransport()
        val connectionRef = AtomicReference<FakeConnection?>()
        timeoutTransport.configure = { connection ->
            connectionRef.set(connection)
            connection.ackMode = FakeConnection.AckMode.TIMEOUT
        }
        val pub = publisher(FakeClock(), FakePipeSource(), timeoutTransport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.TIMEOUT, pub.state.value.status)
        assertTrue(assertNotNull(connectionRef.get()).closed)
        assertTrue(pub.state.value.status != DiscordRpcStatus.SENT)
    }

    @Test
    fun errorEventsAndWrongCommandOrEventAreRejectedForActivityAndClear() {
        val eventTransport = FakeTransport()
        eventTransport.configure = { it.ackMode = FakeConnection.AckMode.ERROR_EVENT }
        val eventPub = publisher(FakeClock(), FakePipeSource(), eventTransport)
        eventPub.setOptIn(true)
        eventPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.REJECTED, eventPub.state.value.status)
        assertTrue(eventPub.state.value.status != DiscordRpcStatus.SENT)
        val eventConn = eventTransport.connections.single()
        assertFalse(eventConn.closed)

        val wrongCmdTransport = FakeTransport()
        wrongCmdTransport.configure = { it.ackMode = FakeConnection.AckMode.WRONG_CMD }
        val wrongCmdPub = publisher(FakeClock(), FakePipeSource(), wrongCmdTransport)
        wrongCmdPub.setOptIn(true)
        wrongCmdPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.REJECTED, wrongCmdPub.state.value.status)
        assertTrue(wrongCmdPub.state.value.status != DiscordRpcStatus.SENT)
        assertTrue(wrongCmdTransport.connections.single().closed)

        val wrongEventTransport = FakeTransport()
        wrongEventTransport.configure = { it.ackMode = FakeConnection.AckMode.WRONG_EVENT }
        val wrongEventPub = publisher(FakeClock(), FakePipeSource(), wrongEventTransport)
        wrongEventPub.setOptIn(true)
        wrongEventPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.REJECTED, wrongEventPub.state.value.status)
        assertTrue(wrongEventPub.state.value.status != DiscordRpcStatus.SENT)
        assertTrue(wrongEventTransport.connections.single().closed)

        // Error event on clear must not be reported as CLEARED.
        val clearTransport = FakeTransport()
        val pub = publisher(FakeClock(), FakePipeSource(), clearTransport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        val conn = clearTransport.connections.single()
        conn.ackMode = FakeConnection.AckMode.ERROR_EVENT
        pub.onPause()
        assertEquals(DiscordRpcStatus.REJECTED, pub.state.value.status)
        assertEquals(1, conn.clearRequests().size)

        // Handshake READY must be DISPATCH with a null nonce.
        val wrongReadyTransport = FakeTransport()
        wrongReadyTransport.configure = { connection ->
            connection.customHandshakePayload =
                """{"cmd":"OTHER","evt":"READY","data":{"user":{"id":"secret"}},"nonce":null}"""
                    .toByteArray(StandardCharsets.UTF_8)
        }
        val readyPub = publisher(FakeClock(), FakePipeSource(), wrongReadyTransport)
        readyPub.setOptIn(true)
        readyPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.REJECTED, readyPub.state.value.status)
        assertTrue(wrongReadyTransport.connections.single().closed)
        assertTrue(wrongReadyTransport.connections.single().activityRequests().isEmpty())
    }

    @Test
    fun rejectedActivitiesStillRespectFourSecondIntervalButClearsAreImmediate() {
        val clock = FakeClock()
        val transport = FakeTransport()
        transport.configure = { it.ackMode = FakeConnection.AckMode.ERROR }
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.REJECTED, pub.state.value.status)
        val conn = transport.connections.single()
        assertEquals(1, conn.activityRequests().size)
        conn.ackMode = FakeConnection.AckMode.OK
        clock.mono += 1_000L
        pub.onPlayback(sample(title = "Second"))
        assertEquals(1, conn.activityRequests().size)
        assertEquals(DiscordRpcPublisher.MIN_SEND_INTERVAL_MS - 1_000L, pub.nextWakeDelayMs())
        clock.mono += 2_999L
        pub.pump()
        assertEquals(1, conn.activityRequests().size)
        clock.mono += 1L
        pub.pump()
        assertEquals(2, conn.activityRequests().size)
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        // Clear is still immediate inside the interval.
        clock.mono += 100L
        pub.onPause()
        assertEquals(DiscordRpcStatus.CLEARED, pub.state.value.status)
        assertEquals(1, conn.clearRequests().size)
    }

    @Test
    fun optOutClearsDesiredStateAndReEnableRequiresFreshPlayback() {
        val transport = FakeTransport()
        val clock = FakeClock()
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertEquals(1, transport.openedIndices.size)
        val conn = transport.connections.single()
        pub.setOptIn(false)
        assertEquals(DiscordRpcStatus.OFF, pub.state.value.status)
        // Playback received while opted out is discarded, not retained for re-enable.
        val writtenWhileOff = conn.written.size
        pub.onPlayback(sample(title = "Disabled Sample"))
        pub.onPlayback(sample(title = "Another Disabled Sample"))
        assertEquals(DiscordRpcStatus.OFF, pub.state.value.status)
        assertEquals(writtenWhileOff, conn.written.size)
        assertEquals(1, transport.openedIndices.size)
        pub.setOptIn(true)
        assertEquals(DiscordRpcStatus.CLEARED, pub.state.value.status)
        assertEquals(1, transport.openedIndices.size)
        pub.pump()
        assertEquals(1, transport.openedIndices.size)
        // Re-enable without a fresh sample never publishes retained disabled-state playback.
        assertNull(pub.nextWakeDelayMs())
        // A fresh playback after opt-out is still subject to Discord's 4 s outbound activity interval from the
        // prior attempt; advancing the fake clock makes it immediately due without weakening the rate limit.
        clock.mono += DiscordRpcPublisher.MIN_SEND_INTERVAL_MS
        pub.onPlayback(sample(title = "Fresh Sample"))
        assertEquals(2, transport.openedIndices.size)
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val fresh = transport.connections.last().activityRequests().single()
        assertEquals("Fresh Sample", activityOf(fresh)["details"]!!.jsonPrimitive.content)
        pub.close()
    }

    @Test
    fun automaticRoutingHonorsTruncationAndRunningClientEvidenceAndWaitsForDecision() {
        assertIs<DiscordRpcPipeSelection.Choose>(
            DiscordRpcPipeSelector.select(listOf(0), null, true, truncated = true, runningClientCount = 1),
        )
        assertIs<DiscordRpcPipeSelection.Choose>(
            DiscordRpcPipeSelector.select(listOf(0), null, true, truncated = false, runningClientCount = 2),
        )
        assertIs<DiscordRpcPipeSelection.Choose>(
            DiscordRpcPipeSelector.select(listOf(0), null, true, truncated = false, runningClientCount = null),
        )
        assertIs<DiscordRpcPipeSelection.Selected>(
            DiscordRpcPipeSelector.select(listOf(0, 2), 2, false, truncated = true, runningClientCount = 2),
        )

        val pipes = FakePipeSource(listOf("discord-ipc-0"))
        val processes = FakeProcessSource(
            listOf(
                DiscordProcess(101L, "Discord.exe", "C:\\Users\\t\\AppData\\Local\\Discord\\app-1\\Discord.exe", sessionId = 7),
                DiscordProcess(102L, "Discord.exe", "C:\\Users\\t\\AppData\\Local\\Discord\\app-1\\Discord.exe", sessionId = 7),
                DiscordProcess(201L, "DiscordPTB.exe", "C:\\Users\\t\\AppData\\Local\\DiscordPTB\\app-1\\DiscordPTB.exe", sessionId = 7),
            ),
        )
        val transport = FakeTransport()
        val pub = publisher(FakeClock(), pipes, transport, processes = processes)
        pub.setPipeSelection(null, automaticRoutingConfirmed = true)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.CHOOSE_PIPE, pub.state.value.status)
        assertTrue(transport.openedIndices.isEmpty())
        val scansAfterChoose = pipes.scans
        // Repeated samples and even a new track do not re-enumerate while waiting for an explicit decision.
        pub.onPlayback(sample())
        pub.onPlayback(sample(title = "Next", videoId = "otherVideo1"))
        assertEquals(scansAfterChoose, pipes.scans)
        assertEquals(DiscordRpcStatus.CHOOSE_PIPE, pub.state.value.status)
        assertNull(pub.nextWakeDelayMs())
        // Explicit selection resolves without a new enumeration beyond the connect path.
        pub.setPipeSelection(0, automaticRoutingConfirmed = false)
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertEquals(listOf(0), transport.openedIndices)
    }

    @Test
    fun truncatedPipeScanBlocksAutomaticRouting() {
        // FakePipeSource returns raw names; >64 unique pipes trips PipeScan.truncated.
        val names = (0 until 70).map { "discord-ipc-$it" }
        val pipes = FakePipeSource(names)
        val processes = FakeProcessSource(
            listOf(DiscordProcess(101L, "Discord.exe", "C:\\Users\\t\\AppData\\Local\\Discord\\app-1\\Discord.exe", sessionId = 7)),
        )
        val transport = FakeTransport()
        val pub = publisher(FakeClock(), pipes, transport, processes = processes)
        pub.setPipeSelection(null, automaticRoutingConfirmed = true)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.CHOOSE_PIPE, pub.state.value.status)
        assertTrue(transport.openedIndices.isEmpty())
    }

    @Test
    fun timestampsFreezePerIncarnationAndUpdateOnRealSeekRevisionChange() {
        val clock = FakeClock()
        val transport = FakeTransport()
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample(sampledAtUtcMs = 1_700_000_010_000L, positionMs = 10_000L))
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val conn = transport.connections.single()
        val first = conn.activityRequests().single()["args"]!!.jsonObject["activity"]!!.jsonObject
        val firstTs = first["timestamps"]!!.jsonObject
        assertEquals(1_700_000_000L, firstTs["start"]!!.jsonPrimitive.content.toLong())
        assertEquals(1_700_000_200L, firstTs["end"]!!.jsonPrimitive.content.toLong())

        // Jittered progress sample (no seek) within the same incarnation keeps frozen timestamps and skips send.
        clock.mono += 5_000L
        pub.onPlayback(
            sample(sampledAtUtcMs = 1_700_000_015_000L, positionMs = 15_001L),
        )
        assertEquals(1, conn.activityRequests().size)
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertNull(pub.nextWakeDelayMs())

        // A real seek changes seekRevision and updates the frozen pair.
        clock.mono += 55_000L
        pub.onPlayback(
            sample(
                sampledAtUtcMs = 1_700_000_075_000L,
                positionMs = 30_000L,
                seekRevision = 1L,
            ),
        )
        assertEquals(2, conn.activityRequests().size)
        val second = conn.activityRequests()[1]["args"]!!.jsonObject["activity"]!!.jsonObject
        val secondTs = second["timestamps"]!!.jsonObject
        assertEquals(1_700_000_045L, secondTs["start"]!!.jsonPrimitive.content.toLong())
        assertEquals(1_700_000_245L, secondTs["end"]!!.jsonPrimitive.content.toLong())
    }

    @Test
    fun nullClientIdIsRejectedAndEmptyStringSelectsBundledDefault() {
        val transport = FakeTransport()
        val pub = publisher(FakeClock(), FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        pub.setClientId(null)
        assertEquals(DiscordRpcStatus.INVALID_ID, pub.state.value.status)
        assertNull(pub.state.value.effectiveClientId)
        assertTrue(transport.connections.single().closed)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.INVALID_ID, pub.state.value.status)
        assertEquals(1, transport.openedIndices.size)

        val okTransport = FakeTransport()
        val okPub = publisher(FakeClock(), FakePipeSource(), okTransport)
        okPub.setOptIn(true)
        okPub.setClientId(null)
        assertEquals(DiscordRpcStatus.INVALID_ID, okPub.state.value.status)
        okPub.setClientId("")
        assertEquals(DiscordPolicy.BUNDLED_XMUSIC_APP_ID, okPub.state.value.effectiveClientId)
        okPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, okPub.state.value.status)
    }

    @Test
    fun idleConnectionProcessesPingAndDetectsCloseOrCorruptFrame() {
        val pingTransport = FakeTransport()
        val pingLatch = CountDownLatch(1)
        pingTransport.configure = { connection ->
            connection.onWrittenFrame = { frame ->
                if (frame.opcode == DiscordRpcProtocol.OP_PONG && frame.payload.contentEquals(byteArrayOf(9, 8, 7))) {
                    pingLatch.countDown()
                }
            }
        }
        val pingPub = publisher(FakeClock(), FakePipeSource(), pingTransport)
        pingPub.setOptIn(true)
        pingPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pingPub.state.value.status)
        val pingConn = pingTransport.connections.single()
        pingConn.pushFromPeer(DiscordRpcProtocol.OP_PING, byteArrayOf(9, 8, 7))
        assertTrue(pingLatch.await(2, TimeUnit.SECONDS), "idle PING was not answered with PONG")
        assertEquals(DiscordRpcStatus.SENT, pingPub.state.value.status)

        val closeTransport = FakeTransport()
        val closeClock = FakeClock()
        val closePub = publisher(closeClock, FakePipeSource(), closeTransport)
        closePub.setOptIn(true)
        closePub.onPlayback(sample())
        val closeConn = closeTransport.connections.single()
        closeConn.pushFromPeer(
            DiscordRpcProtocol.OP_CLOSE,
            """{"v":1,"client_id":"1576693200893120772"}""".toByteArray(StandardCharsets.UTF_8),
        )
        val lostState = runBlocking {
            withTimeout(2_000L) { closePub.state.first { it.status != DiscordRpcStatus.SENT } }
        }
        assertEquals(DiscordRpcStatus.NO_PIPE, lostState.status)
        assertTrue(closeConn.closed)
        assertEquals(DiscordRpcPublisher.LOST_SESSION_RETRY_DELAY_MS, closePub.nextWakeDelayMs())

        val corruptTransport = FakeTransport()
        val corruptPub = publisher(FakeClock(), FakePipeSource(), corruptTransport)
        corruptPub.setOptIn(true)
        corruptPub.onPlayback(sample())
        val corruptConn = corruptTransport.connections.single()
        corruptConn.pushFromPeer(DiscordRpcProtocol.OP_FRAME, """{"cmd":"SET_ACTIVITY","cmd":"OTHER"}""".toByteArray(StandardCharsets.UTF_8))
        val corruptState = runBlocking {
            withTimeout(2_000L) { corruptPub.state.first { it.status != DiscordRpcStatus.SENT } }
        }
        assertEquals(DiscordRpcStatus.REJECTED, corruptState.status)
        assertTrue(corruptConn.closed)

        // Clean up idle monitor threads from this test.
        pingPub.close()
        closePub.close()
        corruptPub.close()
    }

    @Test
    fun serviceLifecycleInvalidationReachesPublisherDuringBlockedDiscovery() = runBlocking<Unit> {
        val profile = java.nio.file.Files.createTempDirectory("xmusic-discord-service-blocked-")
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val clock = FakeClock()
        val publisher = DiscordRpcPublisher(
            clock = clock,
            pipeSource = BlockingPipeSource(listOf("discord-ipc-0"), entered, gate),
            transport = FakeTransport(),
            peerSource = FakePeerSource(),
            selfPid = 9999L,
            processSource = FakeProcessSource(verifiedClientProcesses()),
            imageVerifier = FakeImageVerifier(),
        )
        val prefs = win.milmanart.xmusic.desktop.FilePrefs(profile.resolve("prefs.json"))
        val roots = DiscordRoots(profile.resolve("Local"), profile.resolve("Roaming"), profile)
        val fs = RealDiscordFileSystem()
        val protector = object : win.milmanart.xmusic.desktop.SecretProtector {
            override fun protect(plain: ByteArray, entropy: ByteArray, description: String): ByteArray = plain
            override fun unprotect(blob: ByteArray, entropy: ByteArray): ByteArray = blob
        }
        val service = DesktopDiscordService(
            profileDir = profile,
            prefs = prefs,
            roots = roots,
            scannerProvider = {
                DiscordScannerPort { rev ->
                    DiscordInventory(
                        revision = rev,
                        checkedAtUtcMs = 1L,
                        durationMs = 0L,
                        completeness = DiscordCompleteness.COMPLETE,
                    )
                }
            },
            vencordManager = DiscordVencordManager(roots, fs, InMemoryDiscordMutex(), clock),
            phoecordManager = DiscordPhoeCordManager(roots, fs, InMemoryDiscordMutex(), clock),
            protector = protector,
            picker = { null },
            publisherFactory = { DiscordRpcPublisherAdapter(publisher) },
            clock = clock,
            fs = fs,
            runtimeAvailable = true,
            externalScope = null,
            ioDispatcher = Dispatchers.Unconfined,
        )
        try {
            service.setEnabled(true)
            val ui = win.milmanart.xmusic.player.PlayerUi(
                queue = listOf(
                    win.milmanart.xmusic.innertube.Song(
                        videoId = "dQw4w9WgXcQ",
                        title = "Track",
                        artists = listOf("Artist"),
                        durationMs = 200_000L,
                    ),
                ),
                index = 0,
                playing = true,
                wantPlay = true,
                load = win.milmanart.xmusic.player.Load.Idle,
            )
            service.onPlaybackState(
                DiscordPlaybackSnapshot(
                    ui = ui,
                    progress = win.milmanart.xmusic.player.Progress(positionMs = 1_000L, durationMs = 200_000L),
                ),
            )
            assertTrue(entered.await(2, TimeUnit.SECONDS), "publisher discovery did not block")
            assertReturnsWithin(1_000L) { service.onSuspend() }
            assertEquals(DiscordRpcStatus.CLEARED, publisher.state.value.status)
            assertReturnsWithin(1_500L) { service.setEnabled(false) }
            assertEquals(DiscordRpcStatus.OFF, publisher.state.value.status)
        } finally {
            gate.countDown()
            service.close()
            runCatching {
                java.nio.file.Files.walk(profile).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { java.nio.file.Files.deleteIfExists(it) }
                }
            }
        }
    }

    @Test
    fun serviceSuspendReachesPublisherDuringBlockedRequest() = runBlocking<Unit> {
        val profile = java.nio.file.Files.createTempDirectory("xmusic-discord-service-request-")
        val requestWritten = CountDownLatch(1)
        val connection = BlockingRequestConnection(requestWritten)
        val transport = object : DiscordRpcTransport {
            override fun open(pipeIndex: Int): DiscordRpcConnection = connection
        }
        val clock = FakeClock()
        val publisher = DiscordRpcPublisher(
            clock = clock,
            pipeSource = FakePipeSource(),
            transport = transport,
            peerSource = FakePeerSource(),
            selfPid = 9999L,
            processSource = FakeProcessSource(verifiedClientProcesses()),
            imageVerifier = FakeImageVerifier(),
        )
        val prefs = win.milmanart.xmusic.desktop.FilePrefs(profile.resolve("prefs.json"))
        val roots = DiscordRoots(profile.resolve("Local"), profile.resolve("Roaming"), profile)
        val fs = RealDiscordFileSystem()
        val protector = object : win.milmanart.xmusic.desktop.SecretProtector {
            override fun protect(plain: ByteArray, entropy: ByteArray, description: String): ByteArray = plain
            override fun unprotect(blob: ByteArray, entropy: ByteArray): ByteArray = blob
        }
        val service = DesktopDiscordService(
            profileDir = profile,
            prefs = prefs,
            roots = roots,
            scannerProvider = {
                DiscordScannerPort { rev ->
                    DiscordInventory(
                        revision = rev,
                        checkedAtUtcMs = 1L,
                        durationMs = 0L,
                        completeness = DiscordCompleteness.COMPLETE,
                    )
                }
            },
            vencordManager = DiscordVencordManager(roots, fs, InMemoryDiscordMutex(), clock),
            phoecordManager = DiscordPhoeCordManager(roots, fs, InMemoryDiscordMutex(), clock),
            protector = protector,
            picker = { null },
            publisherFactory = { DiscordRpcPublisherAdapter(publisher) },
            clock = clock,
            fs = fs,
            runtimeAvailable = true,
            externalScope = null,
            ioDispatcher = Dispatchers.Unconfined,
        )
        try {
            service.setEnabled(true)
            val song = win.milmanart.xmusic.innertube.Song(
                videoId = "dQw4w9WgXcQ",
                title = "Track",
                artists = listOf("Artist"),
                durationMs = 200_000L,
            )
            service.onPlaybackState(
                DiscordPlaybackSnapshot(
                    ui = win.milmanart.xmusic.player.PlayerUi(
                        queue = listOf(song),
                        index = 0,
                        playing = true,
                        wantPlay = true,
                        load = win.milmanart.xmusic.player.Load.Idle,
                    ),
                    progress = win.milmanart.xmusic.player.Progress(positionMs = 1_000L, durationMs = 200_000L),
                ),
            )
            assertTrue(requestWritten.await(2, TimeUnit.SECONDS), "request was not written")
            assertReturnsWithin(1_500L) { service.onSuspend() }
            assertTrue(connection.closed)
            assertTrue(publisher.state.value.status != DiscordRpcStatus.SENT)
        } finally {
            service.close()
            runCatching {
                java.nio.file.Files.walk(profile).use { stream ->
                    stream.sorted(Comparator.reverseOrder()).forEach { java.nio.file.Files.deleteIfExists(it) }
                }
            }
        }
    }

    @Test
    fun lifecycleChangeCancelsInflightRequestWithoutHoldingStateMonitor() {
        val requestWritten = CountDownLatch(1)
        val connection = BlockingRequestConnection(requestWritten)
        val transport = object : DiscordRpcTransport {
            override fun open(pipeIndex: Int): DiscordRpcConnection = connection
        }
        val pub = DiscordRpcPublisher(
            clock = FakeClock(),
            pipeSource = FakePipeSource(),
            transport = transport,
            peerSource = FakePeerSource(),
            selfPid = 9999L,
            focusBadgeRequested = true,
            processSource = FakeProcessSource(verifiedClientProcesses()),
            imageVerifier = FakeImageVerifier(),
        )
        pub.setOptIn(true)
        val worker = Thread({ pub.onPlayback(sample()) }, "xmusic-test-publisher-worker")
        worker.isDaemon = true
        worker.start()
        assertTrue(requestWritten.await(2, TimeUnit.SECONDS), "request was not written")
        // Pause must advance the epoch and cancel the blocked request without waiting for I/O completion.
        val pauseDone = CountDownLatch(1)
        val pauseThread = Thread({
            pub.onPause()
            pauseDone.countDown()
        }, "xmusic-test-publisher-pause")
        pauseThread.isDaemon = true
        pauseThread.start()
        assertTrue(pauseDone.await(2, TimeUnit.SECONDS), "pause blocked on in-flight I/O")
        worker.join(2_000L)
        pauseThread.join(2_000L)
        assertFalse(worker.isAlive, "in-flight request did not observe cancellation")
        // No clear was acknowledged for the cancelled connection; do not report CLEARED.
        assertEquals(DiscordRpcStatus.NO_PIPE, pub.state.value.status)
        assertTrue(connection.closed)
        assertTrue(pub.state.value.status != DiscordRpcStatus.CLEARED)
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
        }
        try {
            val transport = WindowsNamedPipeTransport()
            val connection = transport.openTestPipe(server.name)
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
        }
        try {
            val publisher = DiscordRpcPublisher(
                clock = FakeClock(),
                pipeSource = FakePipeSource(listOf("discord-ipc-${server.index}")),
                transport = TestPipeTransport(server),
                peerSource = WindowsDiscordPeerSource,
                selfPid = ProcessHandle.current().pid() + 1L,
                focusBadgeRequested = true,
                processSource = FakeProcessSource(verifiedClientProcesses()),
                imageVerifier = FakeImageVerifier(),
            )
            try {
                publisher.setPipeSelection(server.index, automaticRoutingConfirmed = false)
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

    @Test
    fun realWindowsNamedPipeTransportTimesOutStalledReadAndWriteWithinBounds() {
        if (!WindowsDiscordProbes.isWindows) return
        val releaseRead = CountDownLatch(1)
        val readServer = startTestPipeServer { _ -> releaseRead.await(5, TimeUnit.SECONDS) }
        try {
            val connection = WindowsNamedPipeTransport().openTestPipe(readServer.name)
            try {
                val started = System.nanoTime()
                val idle = connection.readSome(64, 100)
                assertTrue(idle.isEmpty(), "stalled readSome should return empty on timeout")
                val firstElapsedMs = (System.nanoTime() - started) / 1_000_000L
                assertTrue(firstElapsedMs < 5_000L, "stalled readSome exceeded bound ($firstElapsedMs ms)")

                val startedRead = System.nanoTime()
                assertFailsWith<DiscordRpcTimeoutException> { connection.readExact(8, 150) }
                val readElapsedMs = (System.nanoTime() - startedRead) / 1_000_000L
                assertTrue(readElapsedMs < 5_000L, "stalled readExact exceeded bound ($readElapsedMs ms)")
            } finally {
                connection.close()
            }
        } finally {
            releaseRead.countDown()
            readServer.close()
        }

        val releaseWrite = CountDownLatch(1)
        val writeServer = startTestPipeServer(pipeBufferSize = 4096) { _ -> releaseWrite.await(5, TimeUnit.SECONDS) }
        try {
            val connection = WindowsNamedPipeTransport().openTestPipe(writeServer.name)
            try {
                val payload = ByteArray(DiscordRpcProtocol.MAX_FRAME_BYTES) { 0x41 }
                val started = System.nanoTime()
                assertFailsWith<DiscordRpcTimeoutException> { connection.writeAll(payload, 200) }
                val writeElapsedMs = (System.nanoTime() - started) / 1_000_000L
                assertTrue(writeElapsedMs < 5_000L, "stalled write exceeded bound ($writeElapsedMs ms)")
            } finally {
                connection.close()
            }
        } finally {
            releaseWrite.countDown()
            writeServer.close()
        }
    }

    @Test
    fun automaticRoutingRequiresCompleteVerifiedCurrentSessionEvidenceAndMatchingPeer() {
        val incompleteSnapshotTransport = FakeTransport()
        val incompleteSnapshot = publisher(
            FakeClock(),
            FakePipeSource(),
            incompleteSnapshotTransport,
            processes = FakeProcessSource(verifiedClientProcesses(), complete = false),
        )
        incompleteSnapshot.setOptIn(true)
        incompleteSnapshot.onPlayback(sample())
        assertEquals(DiscordRpcStatus.CHOOSE_PIPE, incompleteSnapshot.state.value.status)
        assertTrue(incompleteSnapshotTransport.openedIndices.isEmpty())
        incompleteSnapshot.close()

        val noSessionTransport = FakeTransport()
        val noSession = publisher(
            FakeClock(),
            FakePipeSource(),
            noSessionTransport,
            processes = FakeProcessSource(listOf(DiscordProcess(4242L, "Discord.exe", TEST_CLIENT_PATH, sessionId = null))),
        )
        noSession.setOptIn(true)
        noSession.onPlayback(sample())
        assertEquals(DiscordRpcStatus.CHOOSE_PIPE, noSession.state.value.status)
        assertTrue(noSessionTransport.openedIndices.isEmpty())
        noSession.close()

        // Another session does not count as current-session evidence; zero accepted clients blocks routing.
        val otherSessionTransport = FakeTransport()
        val otherSession = publisher(
            FakeClock(),
            FakePipeSource(),
            otherSessionTransport,
            processes = FakeProcessSource(listOf(DiscordProcess(4242L, "Discord.exe", TEST_CLIENT_PATH, sessionId = 8))),
        )
        otherSession.setOptIn(true)
        otherSession.onPlayback(sample())
        assertEquals(DiscordRpcStatus.CHOOSE_PIPE, otherSession.state.value.status)
        assertTrue(otherSessionTransport.openedIndices.isEmpty())
        otherSession.close()

        val zeroClientsTransport = FakeTransport()
        val zeroClients = publisher(
            FakeClock(),
            FakePipeSource(),
            zeroClientsTransport,
            processes = FakeProcessSource(emptyList(), complete = true),
        )
        zeroClients.setOptIn(true)
        zeroClients.onPlayback(sample())
        assertEquals(DiscordRpcStatus.CHOOSE_PIPE, zeroClients.state.value.status)
        assertTrue(zeroClientsTransport.openedIndices.isEmpty())
        zeroClients.close()

        // Unclassifiable candidate processes block automatic routing even alongside one verified client.
        val unresolvedTransport = FakeTransport()
        val unresolved = publisher(
            FakeClock(),
            FakePipeSource(),
            unresolvedTransport,
            processes = FakeProcessSource(
                verifiedClientProcesses() + DiscordProcess(777L, "", null, sessionId = 7),
                complete = true,
            ),
        )
        unresolved.setOptIn(true)
        unresolved.onPlayback(sample())
        assertEquals(DiscordRpcStatus.CHOOSE_PIPE, unresolved.state.value.status)
        assertTrue(unresolvedTransport.openedIndices.isEmpty())
        unresolved.close()

        val unresolvedDiscordTransport = FakeTransport()
        val unresolvedDiscord = publisher(
            FakeClock(),
            FakePipeSource(),
            unresolvedDiscordTransport,
            processes = FakeProcessSource(
                verifiedClientProcesses() + DiscordProcess(778L, "Discord.exe", null, sessionId = 7),
                complete = true,
            ),
        )
        unresolvedDiscord.setOptIn(true)
        unresolvedDiscord.onPlayback(sample())
        assertEquals(DiscordRpcStatus.CHOOSE_PIPE, unresolvedDiscord.state.value.status)
        assertTrue(unresolvedDiscordTransport.openedIndices.isEmpty())
        unresolvedDiscord.close()

        val unverifiedTransport = FakeTransport()
        val unverified = publisher(
            FakeClock(),
            FakePipeSource(),
            unverifiedTransport,
            imageVerifier = FakeImageVerifier { null },
        )
        unverified.setOptIn(true)
        unverified.onPlayback(sample())
        assertEquals(DiscordRpcStatus.CHOOSE_PIPE, unverified.state.value.status)
        assertTrue(unverifiedTransport.openedIndices.isEmpty())
        unverified.close()

        val incompletePipesTransport = FakeTransport()
        val incompletePipes = publisher(
            FakeClock(),
            FakePipeSource(listOf("discord-ipc-0"), complete = false),
            incompletePipesTransport,
        )
        incompletePipes.setOptIn(true)
        incompletePipes.onPlayback(sample())
        assertEquals(DiscordRpcStatus.CHOOSE_PIPE, incompletePipes.state.value.status)
        assertTrue(incompletePipesTransport.openedIndices.isEmpty())
        incompletePipes.close()

        // The selected pipe server peer must match the verified observed client image identity.
        val mismatchedTransport = FakeTransport()
        val mismatchedPeers = FakePeerSource().apply {
            identities[4242L] = peerIdentity(
                executable = TEST_EXECUTABLE.copy(fileIndexLow = TEST_EXECUTABLE.fileIndexLow + 77L),
            )
        }
        val mismatched = publisher(
            FakeClock(),
            FakePipeSource(),
            mismatchedTransport,
            peers = mismatchedPeers,
        )
        mismatched.setOptIn(true)
        mismatched.onPlayback(sample())
        assertEquals(DiscordRpcStatus.CHOOSE_PIPE, mismatched.state.value.status)
        assertEquals(listOf(0), mismatchedTransport.openedIndices)
        val mismatchedConn = mismatchedTransport.connections.single()
        assertTrue(mismatchedConn.closed)
        assertTrue(mismatchedConn.handshakeRequests().isEmpty())
        mismatched.close()

        // Conflicting Toolhelp basename vs image basename is contradictory evidence, never a skipped record.
        val conflictTransport = FakeTransport()
        val conflict = publisher(
            FakeClock(),
            FakePipeSource(),
            conflictTransport,
            processes = FakeProcessSource(
                listOf(DiscordProcess(4242L, "other.exe", TEST_CLIENT_PATH, sessionId = 7)),
                complete = true,
            ),
        )
        conflict.setOptIn(true)
        conflict.onPlayback(sample())
        assertEquals(DiscordRpcStatus.CHOOSE_PIPE, conflict.state.value.status)
        assertTrue(conflictTransport.openedIndices.isEmpty())
        conflict.close()

        val reverseConflictTransport = FakeTransport()
        val reverseConflict = publisher(
            FakeClock(),
            FakePipeSource(),
            reverseConflictTransport,
            processes = FakeProcessSource(
                listOf(
                    DiscordProcess(
                        4242L,
                        "Discord.exe",
                        "C:\\Users\\tester\\AppData\\Local\\Discord\\app-1.0.0\\Other.exe",
                        sessionId = 7,
                    ),
                ),
                complete = true,
            ),
        )
        reverseConflict.setOptIn(true)
        reverseConflict.onPlayback(sample())
        assertEquals(DiscordRpcStatus.CHOOSE_PIPE, reverseConflict.state.value.status)
        assertTrue(reverseConflictTransport.openedIndices.isEmpty())
        reverseConflict.close()

        // PID zero/System pseudo-processes and inaccessible unrelated processes do not block positive routing.
        val positiveTransport = FakeTransport()
        val positive = publisher(
            FakeClock(),
            FakePipeSource(),
            positiveTransport,
            processes = FakeProcessSource(
                listOf(
                    DiscordProcess(0L, "System Idle Process", null, sessionId = 0),
                    DiscordProcess(4L, "System", null, sessionId = 0),
                    DiscordProcess(100L, "svchost.exe", null, sessionId = 0),
                    DiscordProcess(4242L, "Discord.exe", TEST_CLIENT_PATH, sessionId = 7),
                ),
                complete = true,
            ),
        )
        positive.setOptIn(true)
        positive.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, positive.state.value.status)
        assertEquals(listOf(0), positiveTransport.openedIndices)
        positive.close()

        // Explicit selection remains allowed without automatic-routing evidence.
        val explicitTransport = FakeTransport()
        val explicit = publisher(
            FakeClock(),
            FakePipeSource(listOf("discord-ipc-0"), complete = false),
            explicitTransport,
            processes = FakeProcessSource(emptyList(), complete = false),
        )
        explicit.setPipeSelection(0, automaticRoutingConfirmed = false)
        explicit.setOptIn(true)
        explicit.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, explicit.state.value.status)
        assertEquals(listOf(0), explicitTransport.openedIndices)
        explicit.close()
    }

    @Test
    fun oversizedEnvelopeFieldsAreRejectedInHandshakeAndAck() {
        val oversized = "x".repeat(DiscordRpcProtocol.MAX_ENVELOPE_STRING + 1)
        val handshakeTransport = FakeTransport()
        handshakeTransport.configure = { connection ->
            connection.customHandshakePayload =
                """{"cmd":"DISPATCH","evt":"READY","data":{"user":{"id":"secret"}},"nonce":"$oversized"}"""
                    .toByteArray(StandardCharsets.UTF_8)
        }
        val handshakePub = publisher(FakeClock(), FakePipeSource(), handshakeTransport)
        handshakePub.setOptIn(true)
        handshakePub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.REJECTED, handshakePub.state.value.status)
        assertTrue(handshakeTransport.connections.single().closed)
        assertTrue(handshakeTransport.connections.single().activityRequests().isEmpty())
        handshakePub.close()

        val ackTransport = FakeTransport()
        val ackNonce = AtomicReference<String?>()
        ackTransport.configure = { connection ->
            connection.blockResponse = { json ->
                val nonce = json["nonce"]!!.jsonPrimitive.content
                ackNonce.set(nonce)
                connection.customAckPayload =
                    """{"cmd":"SET_ACTIVITY","evt":"$oversized","nonce":"$nonce"}""".toByteArray(StandardCharsets.UTF_8)
            }
        }
        val ackPub = publisher(FakeClock(), FakePipeSource(), ackTransport)
        ackPub.setOptIn(true)
        ackPub.onPlayback(sample())
        assertNotNull(ackNonce.get())
        assertEquals(DiscordRpcStatus.REJECTED, ackPub.state.value.status)
        assertTrue(ackTransport.connections.single().closed)
        ackPub.close()
    }

    @Test
    fun idleMonitorHandoffPreservesFragmentedPingAndCloseFrames() {
        val pingTransport = FakeTransport()
        val pongReceived = CountDownLatch(1)
        val pingPayload = "frag-ping".toByteArray(StandardCharsets.UTF_8)
        val pingFrameWire = DiscordRpcProtocol.encodeFrame(DiscordRpcProtocol.OP_PING, pingPayload)
        pingTransport.configure = { connection ->
            connection.onWrittenFrame = { frame ->
                if (frame.opcode == DiscordRpcProtocol.OP_PONG && frame.payload.contentEquals(pingPayload)) {
                    pongReceived.countDown()
                }
            }
        }
        val pingClock = FakeClock()
        val pingPub = publisher(pingClock, FakePipeSource(), pingTransport)
        pingPub.setOptIn(true)
        pingPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pingPub.state.value.status)
        val pingConn = pingTransport.connections.single()
        val split = 8 + 2 // full header and a partial payload before the idle-to-request transition
        pingConn.pushRawFromPeer(pingFrameWire.copyOfRange(0, split))
        assertTrue(pingConn.awaitInboxEmpty())
        pingConn.beforeResponseWire = pingFrameWire.copyOfRange(split, pingFrameWire.size)
        pingClock.mono += DiscordRpcPublisher.MIN_SEND_INTERVAL_MS
        pingPub.onPlayback(sample(title = "Second", videoId = "nextVideo1"))
        assertTrue(pongReceived.await(2, TimeUnit.SECONDS), "fragmented idle PING was not answered after handoff")
        assertEquals(DiscordRpcStatus.SENT, pingPub.state.value.status)
        assertEquals(2, pingConn.activityRequests().size)
        pingPub.close()

        val closeTransport = FakeTransport()
        val closeClock = FakeClock()
        val closePub = publisher(closeClock, FakePipeSource(), closeTransport)
        closePub.setOptIn(true)
        closePub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, closePub.state.value.status)
        val closeConn = closeTransport.connections.single()
        val closeWire = DiscordRpcProtocol.encodeFrame(
            DiscordRpcProtocol.OP_CLOSE,
            """{"v":1}""".toByteArray(StandardCharsets.UTF_8),
        )
        closeConn.pushRawFromPeer(closeWire.copyOfRange(0, 3))
        assertTrue(closeConn.awaitInboxEmpty())
        closeConn.beforeResponseWire = closeWire.copyOfRange(3, closeWire.size)
        closeClock.mono += DiscordRpcPublisher.MIN_SEND_INTERVAL_MS
        closePub.onPlayback(sample(title = "Second", videoId = "nextVideo1"))
        assertEquals(DiscordRpcStatus.NO_PIPE, closePub.state.value.status)
        assertTrue(closeConn.closed)
        closePub.close()
    }

    @Test
    fun unchangedProgressDuringDiscoveryAndHandshakeDoesNotInvalidateOrBlockConnection() {
        val discoveryEntered = CountDownLatch(1)
        val discoveryGate = CountDownLatch(1)
        val discoveryTransport = FakeTransport()
        val discoveryPub = DiscordRpcPublisher(
            clock = FakeClock(),
            pipeSource = BlockingPipeSource(listOf("discord-ipc-0"), discoveryEntered, discoveryGate),
            transport = discoveryTransport,
            peerSource = FakePeerSource(),
            selfPid = 9999L,
            focusBadgeRequested = true,
            processSource = FakeProcessSource(verifiedClientProcesses()),
            imageVerifier = FakeImageVerifier(),
        )
        discoveryPub.setOptIn(true)
        val discoveryWorker = Thread({ discoveryPub.onPlayback(sample()) }, "xmusic-test-discovery-worker")
        discoveryWorker.isDaemon = true
        discoveryWorker.start()
        assertTrue(discoveryEntered.await(2, TimeUnit.SECONDS))
        assertReturnsWithin(1_000L) {
            discoveryPub.onPlayback(sample(positionMs = 1_700L, sampledAtUtcMs = 1_700_000_000_700L))
        }
        assertTrue(discoveryTransport.openedIndices.isEmpty())
        discoveryGate.countDown()
        discoveryWorker.join(3_000L)
        assertFalse(discoveryWorker.isAlive, "connection attempt was invalidated by unchanged progress")
        assertEquals(DiscordRpcStatus.SENT, discoveryPub.state.value.status)
        assertEquals(listOf(0), discoveryTransport.openedIndices)
        assertEquals(1, discoveryTransport.connections.single().activityRequests().size)
        discoveryPub.close()

        val handshakeTransport = FakeTransport()
        val handshakeWritten = CountDownLatch(1)
        val handshakeGate = CountDownLatch(1)
        handshakeTransport.configure = { connection ->
            connection.handshakeGate = handshakeGate
            connection.onWrittenFrame = { frame ->
                if (frame.opcode == DiscordRpcProtocol.OP_HANDSHAKE) handshakeWritten.countDown()
            }
        }
        val handshakePub = publisher(FakeClock(), FakePipeSource(), handshakeTransport)
        handshakePub.setOptIn(true)
        val handshakeWorker = Thread(
            { handshakePub.onPlayback(sample(focusActive = true)) },
            "xmusic-test-handshake-worker",
        )
        handshakeWorker.isDaemon = true
        handshakeWorker.start()
        assertTrue(handshakeWritten.await(2, TimeUnit.SECONDS))
        assertReturnsWithin(1_000L) {
            handshakePub.onPlayback(
                sample(positionMs = 2_000L, sampledAtUtcMs = 1_700_000_001_000L, focusActive = true),
            )
            handshakePub.setFocusBadgeRequested(false)
        }
        assertEquals(listOf(0), handshakeTransport.openedIndices)
        handshakeGate.countDown()
        handshakeWorker.join(3_000L)
        assertFalse(handshakeWorker.isAlive, "handshake was invalidated by ordinary progress or focus change")
        assertEquals(DiscordRpcStatus.SENT, handshakePub.state.value.status)
        assertEquals(listOf(0), handshakeTransport.openedIndices)
        val handshakeConn = handshakeTransport.connections.single()
        assertFalse(handshakeConn.closed)
        assertEquals(1, handshakeConn.activityRequests().size)
        val assets = activityOf(handshakeConn.activityRequests().single())["assets"]!!.jsonObject
        assertEquals(
            DiscordPresencePayloadBuilder.BUNDLED_PLAYING_BADGE_URL,
            assets["small_image"]!!.jsonPrimitive.content,
        )
        handshakePub.close()
    }

    @Test
    fun lifecycleClearRetiresOldSessionBeforeReplacementPublication() {
        val clock = FakeClock()
        val transport = FakeTransport()
        val clearStarted = CountDownLatch(1)
        val clearGate = CountDownLatch(1)
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val oldConn = transport.connections.single()
        oldConn.blockResponse = { json ->
            val args = json["args"]?.jsonObject
            if (args != null && !args.containsKey("activity")) {
                clearStarted.countDown()
                try {
                    clearGate.await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
        val switchWorker = Thread({ pub.setClientId("12345678901234567890") }, "xmusic-test-id-switch")
        switchWorker.isDaemon = true
        switchWorker.start()
        assertTrue(clearStarted.await(2, TimeUnit.SECONDS))
        assertReturnsWithin(1_000L) {
            pub.onPlayback(sample(title = "Replacement", videoId = "nextVideo1"))
        }
        // Replacement publication waits behind the unacknowledged old-session clear.
        assertEquals(listOf(0), transport.openedIndices)
        assertEquals(1, oldConn.clearRequests().size)
        clearGate.countDown()
        switchWorker.join(3_000L)
        assertFalse(switchWorker.isAlive, "ID switch did not finish after clear acknowledgement")
        assertTrue(oldConn.closed)
        assertEquals(1, oldConn.closeFrames().size)
        assertEquals(listOf(0, 0), transport.openedIndices)
        val newConn = transport.connections[1]
        assertEquals(
            "12345678901234567890",
            newConn.handshakeRequests().single()["client_id"]!!.jsonPrimitive.content,
        )
        assertEquals(DiscordRpcStatus.CONNECTED, pub.state.value.status)
        clock.mono += DiscordRpcPublisher.MIN_SEND_INTERVAL_MS
        pub.pump()
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertEquals("Replacement", activityOf(newConn.activityRequests().single())["details"]!!.jsonPrimitive.content)
        pub.close()
    }

    @Test
    fun pauseDuringActiveUpdateAfterAcknowledgedActivityReportsUnconfirmedDisconnect() {
        val clock = FakeClock()
        val secondRequestWritten = CountDownLatch(1)
        val connection = BlockingRequestConnection(secondRequestWritten, ackFirstRequest = true)
        val transport = object : DiscordRpcTransport {
            override fun open(pipeIndex: Int): DiscordRpcConnection = connection
        }
        val pub = DiscordRpcPublisher(
            clock = clock,
            pipeSource = FakePipeSource(),
            transport = transport,
            peerSource = FakePeerSource(),
            selfPid = 9999L,
            focusBadgeRequested = true,
            processSource = FakeProcessSource(verifiedClientProcesses()),
            imageVerifier = FakeImageVerifier(),
        )
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertFalse(connection.closed)
        clock.mono += DiscordRpcPublisher.MIN_SEND_INTERVAL_MS
        val worker = Thread(
            { pub.onPlayback(sample(title = "Second", videoId = "nextVideo1")) },
            "xmusic-test-active-update",
        )
        worker.isDaemon = true
        worker.start()
        assertTrue(secondRequestWritten.await(2, TimeUnit.SECONDS), "second activity request was not written")
        assertReturnsWithin(2_000L) { pub.onPause() }
        worker.join(2_000L)
        assertFalse(worker.isAlive, "in-flight request did not observe cancellation")
        assertTrue(connection.closed)
        assertEquals(DiscordRpcStatus.NO_PIPE, pub.state.value.status)
        assertTrue(pub.state.value.status != DiscordRpcStatus.CLEARED)
        // Repeated inactive notifications must preserve the unconfirmed outcome instead of reporting CLEARED.
        pub.onPause()
        assertEquals(DiscordRpcStatus.NO_PIPE, pub.state.value.status)
        pub.onPlayback(null)
        assertEquals(DiscordRpcStatus.NO_PIPE, pub.state.value.status)
        pub.onStop()
        assertEquals(DiscordRpcStatus.NO_PIPE, pub.state.value.status)
    }

    @Test
    fun failedClearOutcomeSurvivesDuplicateInactiveSamples() {
        val transport = FakeTransport()
        val pub = publisher(FakeClock(), FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        val conn = transport.connections.single()
        conn.ackMode = FakeConnection.AckMode.ERROR
        pub.onPause()
        assertEquals(DiscordRpcStatus.REJECTED, pub.state.value.status)
        assertTrue(conn.closed)
        pub.onPause()
        assertEquals(DiscordRpcStatus.REJECTED, pub.state.value.status)
        pub.onPlayback(null)
        assertEquals(DiscordRpcStatus.REJECTED, pub.state.value.status)
        pub.onStop()
        assertEquals(DiscordRpcStatus.REJECTED, pub.state.value.status)
    }

    @Test
    fun abandonedIoResourcesBoundsAdmissionAndReclaimsCompletedResources() {
        val resources = AbandonedIoResources(maxOutstanding = 2, pollIntervalMs = 10L)
        assertTrue(resources.tryAcquirePermit())
        val first = TestAbandonedResource()
        resources.retain(first)
        assertTrue(resources.tryAcquirePermit())
        assertFalse(resources.tryAcquirePermit())
        assertEquals(2, resources.outstandingCount())
        assertEquals(1, resources.retainedCount())
        first.complete = true
        assertTrue(
            awaitCondition(2_000L) { resources.retainedCount() == 0 && resources.outstandingCount() == 1 },
            "completed abandoned resource was not reclaimed",
        )
        assertEquals(0, resources.retainedCount())
        assertEquals(1, resources.outstandingCount())
        assertTrue(first.harvested)
        assertEquals(1, first.closedCount)
        resources.releasePermit()
        assertEquals(0, resources.outstandingCount())
        assertTrue(resources.tryAcquirePermit())
        assertTrue(resources.tryAcquirePermit())
        assertFalse(resources.tryAcquirePermit())
    }

    @Test
    fun realWindowsNamedPipeTransportSerializesConcurrentIoAndDefersCloseUntilRetired() {
        if (!WindowsDiscordProbes.isWindows) return
        val receivedLock = Any()
        val received = ArrayList<DiscordRpcFrame>()
        val server = startTestPipeServer { session ->
            repeat(2) {
                val frame = session.readFrame()
                if (frame != null) {
                    synchronized(receivedLock) { received += frame }
                }
            }
        }
        try {
            val connection = WindowsNamedPipeTransport().openTestPipe(server.name)
            try {
                val frameA = DiscordRpcProtocol.encodeFrame(
                    DiscordRpcProtocol.OP_FRAME,
                    """{"cmd":"A","nonce":"a"}""".toByteArray(StandardCharsets.UTF_8),
                )
                val frameB = DiscordRpcProtocol.encodeFrame(
                    DiscordRpcProtocol.OP_FRAME,
                    """{"cmd":"B","nonce":"b"}""".toByteArray(StandardCharsets.UTF_8),
                )
                val startGate = CountDownLatch(1)
                val writerA = Thread({
                    startGate.await(2, TimeUnit.SECONDS)
                    connection.writeAll(frameA, 5_000)
                }, "xmusic-test-writer-a")
                val writerB = Thread({
                    startGate.await(2, TimeUnit.SECONDS)
                    connection.writeAll(frameB, 5_000)
                }, "xmusic-test-writer-b")
                writerA.isDaemon = true
                writerB.isDaemon = true
                writerA.start()
                writerB.start()
                startGate.countDown()
                writerA.join(5_000L)
                writerB.join(5_000L)
                assertFalse(writerA.isAlive)
                assertFalse(writerB.isAlive)
            } finally {
                connection.close()
            }
            server.await(5_000L)
            assertFalse(server.isAlive)
            assertNull(server.error.get())
            val payloads = synchronized(receivedLock) {
                received.map { String(it.payload, StandardCharsets.UTF_8) }.toSet()
            }
            assertEquals(setOf("""{"cmd":"A","nonce":"a"}""", """{"cmd":"B","nonce":"b"}"""), payloads)
        } finally {
            server.close()
        }

        val closeServer = startTestPipeServer { session ->
            assertNull(session.readFrame())
        }
        try {
            val connection = WindowsNamedPipeTransport().openTestPipe(closeServer.name)
            val native = connection as WindowsNamedPipeConnection
            val readDone = CountDownLatch(1)
            val readSubmitted = CountDownLatch(1)
            native.onNativeSubmittedForTest = { readSubmitted.countDown() }
            val reader = Thread({
                try {
                    connection.readSome(64, 5_000)
                } catch (_: Throwable) {
                    // Expected cancellation/closure.
                } finally {
                    readDone.countDown()
                }
            }, "xmusic-test-close-reader")
            reader.isDaemon = true
            reader.start()
            assertTrue(readSubmitted.await(2, TimeUnit.SECONDS), "read did not submit native operation")
            assertReturnsWithin(2_000L) { connection.close() }
            assertTrue(readDone.await(3, TimeUnit.SECONDS), "pending read did not retire after close")
            reader.join(1_000L)
            assertFalse(reader.isAlive)
            closeServer.await(5_000L)
            assertFalse(closeServer.isAlive)
            assertNull(closeServer.error.get())
        } finally {
            closeServer.close()
        }

        val releaseWrite = CountDownLatch(1)
        val writeCloseServer = startTestPipeServer(pipeBufferSize = 4096) { _ ->
            releaseWrite.await(5, TimeUnit.SECONDS)
        }
        try {
            val connection = WindowsNamedPipeTransport().openTestPipe(writeCloseServer.name)
            val native = connection as WindowsNamedPipeConnection
            val writeDone = CountDownLatch(1)
            val writeSubmitted = CountDownLatch(1)
            native.onNativeSubmittedForTest = { writeSubmitted.countDown() }
            val writer = Thread({
                try {
                    connection.writeAll(ByteArray(DiscordRpcProtocol.MAX_FRAME_BYTES) { 0x41 }, 5_000)
                } catch (_: Throwable) {
                    // Expected cancellation/closure.
                } finally {
                    writeDone.countDown()
                }
            }, "xmusic-test-close-writer")
            writer.isDaemon = true
            writer.start()
            assertTrue(writeSubmitted.await(2, TimeUnit.SECONDS), "write did not submit native operation")
            assertReturnsWithin(2_000L) { connection.close() }
            assertTrue(writeDone.await(3, TimeUnit.SECONDS), "stalled write did not retire after close")
            writer.join(1_000L)
            assertFalse(writer.isAlive)
        } finally {
            releaseWrite.countDown()
            writeCloseServer.close()
        }
    }

    @Test
    fun realWindowsNamedPipeTransportRetiresConnectionOnUnconfirmedCancellation() {
        if (!WindowsDiscordProbes.isWindows) return
        val release = CountDownLatch(1)
        val writeCompleted = CountDownLatch(1)
        val server = startTestPipeServer { session ->
            release.await(5, TimeUnit.SECONDS)
            session.writeFrame(DiscordRpcFrame(DiscordRpcProtocol.OP_PING, byteArrayOf(1, 2)))
            writeCompleted.countDown()
        }
        try {
            val resources = AbandonedIoResources(maxOutstanding = 1, pollIntervalMs = 10L)
            val connection = WindowsNamedPipeTransport().openTestPipeWithHooks(
                server.name,
                resources,
                cancelIo = { _, _ -> 0 },
            )
            try {
                val started = System.nanoTime()
                assertFailsWith<DiscordRpcIoException> { connection.readSome(64, 100) }
                val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                assertTrue(elapsedMs < 5_000L, "unconfirmed cancellation exceeded bound ($elapsedMs ms)")
                assertEquals(1, resources.retainedCount())
                assertEquals(1, resources.outstandingCount())
                // Retired immediately: no competing read is issued on the same connection.
                assertFailsWith<DiscordRpcIoException> { connection.readSome(64, 100) }
                connection.close()
                assertFalse(connection.isRetired(), "retirement completed while the abandoned operation was pending")
                assertFalse(connection.awaitRetired(50L))
                release.countDown()
                assertTrue(writeCompleted.await(2, TimeUnit.SECONDS))
                assertTrue(
                    awaitCondition(3_000L) { resources.retainedCount() == 0 && resources.outstandingCount() == 0 },
                    "abandoned resources were not reclaimed",
                )
                assertTrue(connection.awaitRetired(3_000L), "transport did not expose actual retirement completion")
                assertEquals(0, resources.retainedCount())
                assertEquals(0, resources.outstandingCount())
            } finally {
                release.countDown()
                connection.close()
            }
            server.await(5_000L)
            assertFalse(server.isAlive)
            assertNull(server.error.get())
        } finally {
            release.countDown()
            server.close()
        }
    }

    @Test
    fun driveHonorsPendingWorkPublishedAtFinalDrainTransition() {
        val clock = FakeClock()
        val transport = FakeTransport()
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onDrivePassCompleteForTest = {
            pub.onDrivePassCompleteForTest = null
            clock.mono += DiscordRpcPublisher.MIN_SEND_INTERVAL_MS
            pub.onPlayback(sample(title = "Final", videoId = "nextVideo1"))
        }
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val conn = transport.connections.single()
        assertEquals(2, conn.activityRequests().size)
        assertEquals("Final", activityOf(conn.activityRequests().last())["details"]!!.jsonPrimitive.content)
        pub.close()
    }

    @Test
    fun cancelPendingIoWithoutPendingReadDoesNotPoisonNextRead() {
        val connection = FakeConnection(0)
        connection.cancelPendingIo()
        connection.pushFromPeer(DiscordRpcProtocol.OP_PING, byteArrayOf(7))
        val chunk = connection.readSome(64, 200)
        assertTrue(chunk.isNotEmpty(), "stale cancellation flag poisoned the next read")
        assertEquals(9, chunk.size) // 8-byte header + 1-byte payload
    }

    @Test
    fun lifecycleCancellationIsBoundedDuringBlockedPeerVerification() {
        val clock = FakeClock()
        val entered = CountDownLatch(1)
        val gate = CountDownLatch(1)
        val transport = FakeTransport()
        val peers = BlockingPeerSource(entered, gate)
        val pub = publisher(clock, FakePipeSource(), transport, peers = peers)
        pub.setOptIn(true)
        val worker = Thread({ pub.onPlayback(sample()) }, "xmusic-test-blocked-peer")
        worker.isDaemon = true
        worker.start()
        assertTrue(entered.await(2, TimeUnit.SECONDS), "peer verification did not start")
        assertEquals(listOf(0), transport.openedIndices)
        val firstConn = transport.connections.single()
        // Pause must return bounded even though synchronous peer verification still owns processing.
        assertReturnsWithin(1_000L) { pub.onPause() }
        assertTrue(firstConn.closed)
        assertEquals(DiscordRpcStatus.CLEARED, pub.state.value.status)
        // Replacement playback requested during retirement waits behind the outstanding session barrier.
        assertReturnsWithin(1_000L) {
            pub.onPlayback(sample(title = "Replacement", videoId = "nextVideo1"))
        }
        assertEquals(listOf(0), transport.openedIndices)
        gate.countDown()
        worker.join(3_000L)
        assertFalse(worker.isAlive, "blocked verification worker did not retire")
        assertEquals(listOf(0, 0), transport.openedIndices)
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val newConn = transport.connections[1]
        assertEquals("Replacement", activityOf(newConn.activityRequests().single())["details"]!!.jsonPrimitive.content)
        pub.close()
    }

    @Test
    fun idleMonitorDrainsCombinedFragmentedPingAckAndClose() {
        val transport = FakeTransport()
        val clock = FakeClock()
        val pongReceived = CountDownLatch(1)
        val pingPayload = "frag-ping".toByteArray(StandardCharsets.UTF_8)
        val pingWire = DiscordRpcProtocol.encodeFrame(DiscordRpcProtocol.OP_PING, pingPayload)
        val closeWire = DiscordRpcProtocol.encodeFrame(
            DiscordRpcProtocol.OP_CLOSE,
            """{"v":1}""".toByteArray(StandardCharsets.UTF_8),
        )
        transport.configure = { connection ->
            connection.onWrittenFrame = { frame ->
                if (frame.opcode == DiscordRpcProtocol.OP_PONG && frame.payload.contentEquals(pingPayload)) {
                    pongReceived.countDown()
                }
            }
        }
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val conn = transport.connections.single()
        val split = 8 + 2 // complete header and partial payload decoded before the request
        conn.pushRawFromPeer(pingWire.copyOfRange(0, split))
        assertTrue(conn.awaitInboxEmpty())
        conn.beforeResponseWire = pingWire.copyOfRange(split, pingWire.size)
        conn.afterResponseWire = closeWire
        clock.mono += DiscordRpcPublisher.MIN_SEND_INTERVAL_MS
        pub.onPlayback(sample(title = "Second", videoId = "nextVideo1"))
        assertTrue(pongReceived.await(2, TimeUnit.SECONDS), "fragmented PING was not answered")
        val closedState = runBlocking {
            withTimeout(2_000L) { pub.state.first { it.status == DiscordRpcStatus.NO_PIPE } }
        }
        assertEquals(DiscordRpcStatus.NO_PIPE, closedState.status)
        assertTrue(conn.closed)
        assertEquals(2, conn.activityRequests().size)
        pub.close()
    }

    @Test
    fun lateReadyAndAckPastDeadlineAreRejected() {
        val readyClock = FakeClock()
        val readyTransport = FakeTransport()
        readyTransport.configure = { connection ->
            connection.beforeReadCountHook = { count ->
                // Header is 8 bytes; advance time only when the final payload read completes.
                if (count > DiscordRpcProtocol.HEADER_BYTES) {
                    connection.beforeReadCountHook = null
                    readyClock.mono += DiscordRpcProtocol.HANDSHAKE_TIMEOUT_MS + 1L
                }
            }
        }
        val readyPub = publisher(readyClock, FakePipeSource(), readyTransport)
        readyPub.setOptIn(true)
        readyPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.TIMEOUT, readyPub.state.value.status)
        assertTrue(readyTransport.connections.single().closed)
        assertTrue(readyTransport.connections.single().activityRequests().isEmpty())
        readyPub.close()

        val ackClock = FakeClock()
        val ackTransport = FakeTransport()
        ackTransport.configure = { connection ->
            connection.blockResponse = {
                connection.beforeReadCountHook = { count ->
                    if (count > DiscordRpcProtocol.HEADER_BYTES) {
                        connection.beforeReadCountHook = null
                        ackClock.mono += DiscordRpcProtocol.REQUEST_TIMEOUT_MS + 1L
                    }
                }
            }
        }
        val ackPub = publisher(ackClock, FakePipeSource(), ackTransport)
        ackPub.setOptIn(true)
        ackPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.TIMEOUT, ackPub.state.value.status)
        assertTrue(ackTransport.connections.single().closed)
        assertTrue(ackPub.state.value.status != DiscordRpcStatus.SENT)
        ackPub.close()

        // Fragmented completion: the final fragment is delivered through the partial-frame path and advances
        // the clock before the parser can accept the acknowledgement.
        val fragClock = FakeClock()
        val fragTransport = FakeTransport()
        val fragPub = publisher(fragClock, FakePipeSource(), fragTransport)
        fragPub.setOptIn(true)
        fragPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, fragPub.state.value.status)
        val fragConn = fragTransport.connections.single()
        val secondAck = DiscordRpcProtocol.encodeFrame(
            DiscordRpcProtocol.OP_FRAME,
            """{"cmd":"SET_ACTIVITY","data":null,"evt":null,"nonce":"xmusic-2"}""".toByteArray(StandardCharsets.UTF_8),
        )
        val split = 10
        fragConn.pushRawFromPeer(secondAck.copyOfRange(0, split))
        assertTrue(fragConn.awaitInboxEmpty())
        Thread.sleep(100L)
        fragConn.ackMode = FakeConnection.AckMode.TIMEOUT
        fragConn.beforeResponseWire = secondAck.copyOfRange(split, secondAck.size)
        fragConn.beforeReadCountHook = { count ->
            if (count > 0) {
                fragConn.beforeReadCountHook = null
                fragClock.mono += DiscordRpcProtocol.REQUEST_TIMEOUT_MS + 1L
            }
        }
        fragClock.mono += DiscordRpcPublisher.MIN_SEND_INTERVAL_MS
        fragPub.onPlayback(sample(title = "Fragmented", videoId = "nextVideo1"))
        assertEquals(DiscordRpcStatus.TIMEOUT, fragPub.state.value.status)
        assertTrue(fragConn.closed)
        assertTrue(fragPub.state.value.status != DiscordRpcStatus.SENT)
        fragPub.close()
    }

    @Test
    fun boundedPlaybackIdentityHandlesMissingIdsAndLargeInvalidArtistLists() {
        val clock = FakeClock()
        val transport = FakeTransport()
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        val invalidArtists = (0 until 10_000).map { "./private-recording.wav" } + listOf("Late Valid Artist")
        val track = DiscordTrackMetadata(
            title = "Missing IDs",
            artists = invalidArtists,
            artistIds = emptyList(),
            album = null,
            albumId = null,
            videoId = null,
            artworkUrl = null,
        )
        val playback = DiscordPlaybackSample(
            track = track,
            sampledAtUtcMs = 1_700_000_000_000L,
            positionMs = 1_000L,
            durationMs = 200_000L,
        )
        assertReturnsWithin(1_000L) { pub.onPlayback(playback) }
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val conn = transport.connections.single()
        val activity = activityOf(conn.activityRequests().single())
        assertEquals("Missing IDs", activity["details"]!!.jsonPrimitive.content)
        assertFalse(activity.containsKey("details_url"))
        assertFalse(activity.containsKey("state"))
        assertFalse(activity.containsKey("state_url"))
        assertFalse(activity.containsKey("buttons"))
        assertEquals("Missing IDs", activity["assets"]!!.jsonObject["large_text"]!!.jsonPrimitive.content)
        // Progress with the same large invalid metadata remains bounded and conflated.
        assertReturnsWithin(1_000L) {
            pub.onPlayback(playback.copy(positionMs = 1_500L, sampledAtUtcMs = 1_700_000_005_000L))
        }
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertEquals(1, conn.activityRequests().size)
        pub.close()
    }

    @Test
    fun realWindowsNamedPipeTransportIncludesLockWaitInDeadline() {
        if (!WindowsDiscordProbes.isWindows) return
        val server = startTestPipeServer { session -> assertNull(session.readFrame()) }
        try {
            val connection = WindowsNamedPipeTransport().openTestPipe(server.name)
            val native = connection as WindowsNamedPipeConnection
            val readerDone = CountDownLatch(1)
            val readSubmitted = CountDownLatch(1)
            native.onNativeSubmittedForTest = { readSubmitted.countDown() }
            val reader = Thread({
                try {
                    connection.readSome(64, 5_000)
                } catch (_: Throwable) {
                    // Expected cancellation/closure.
                } finally {
                    readerDone.countDown()
                }
            }, "xmusic-test-contended-reader")
            reader.isDaemon = true
            try {
                reader.start()
                assertTrue(readSubmitted.await(2, TimeUnit.SECONDS), "first read did not submit native operation")
                val started = System.nanoTime()
                assertFailsWith<DiscordRpcTimeoutException> { connection.readExact(1, 120) }
                val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                assertTrue(elapsedMs < 1_500L, "lock contention wait exceeded deadline ($elapsedMs ms)")
            } finally {
                connection.close()
            }
            assertTrue(readerDone.await(3, TimeUnit.SECONDS), "contended reader did not retire after close")
            reader.join(1_000L)
            assertFalse(reader.isAlive)
            server.await(5_000L)
            assertFalse(server.isAlive)
            assertNull(server.error.get())
        } finally {
            server.close()
        }
    }

    @Test
    fun realWindowsNamedPipeTransportDoesNotReturnLateCompletionAfterTimeout() {
        if (!WindowsDiscordProbes.isWindows) return
        val releaseWrite = CountDownLatch(1)
        val wrote = CountDownLatch(1)
        val server = startTestPipeServer { session ->
            assertTrue(releaseWrite.await(5, TimeUnit.SECONDS))
            session.writeFrame(DiscordRpcFrame(DiscordRpcProtocol.OP_PING, byteArrayOf(1, 2, 3)))
            wrote.countDown()
        }
        try {
            val resources = AbandonedIoResources()
            val connection = WindowsNamedPipeTransport().openTestPipeWithHooks(
                server.name,
                resources,
                cancelIo = { _, _ ->
                    releaseWrite.countDown()
                    0
                },
            )
            try {
                val started = System.nanoTime()
                assertFailsWith<DiscordRpcIoException> {
                    connection.readSome(64, 120)
                }
                val elapsedMs = (System.nanoTime() - started) / 1_000_000L
                assertTrue(elapsedMs < 5_000L)
                assertTrue(wrote.await(2, TimeUnit.SECONDS))
                // A late read consumed stream bytes; the connection must be retired so framing cannot desynchronize.
                assertTrue(connection.isRetired(), "late completion did not retire the connection")
                assertFailsWith<DiscordRpcIoException> { connection.readSome(64, 120) }
                assertFailsWith<DiscordRpcIoException> { connection.readExact(8, 120) }
            } finally {
                connection.close()
            }
            server.await(5_000L)
            assertFalse(server.isAlive)
            assertNull(server.error.get())
        } finally {
            releaseWrite.countDown()
            server.close()
        }
    }

    @Test
    fun realProcessSnapshotProvidesBasenameForCurrentProcessWithoutCommandLineFallback() {
        if (!WindowsDiscordProbes.isWindows) return
        val snapshot = ProcessHandleDiscordProcessSource(4096).snapshotComplete()
        assertTrue(snapshot.complete, "ordinary Toolhelp enumeration must be complete")
        assertTrue(snapshot.processes.none { it.pid <= 0L }, "system pseudo-processes must be excluded")
        val selfPid = ProcessHandle.current().pid()
        val current = assertNotNull(snapshot.processes.firstOrNull { it.pid == selfPid })
        assertTrue(current.name.isNotBlank())
        assertFalse(current.name.contains('\\'))
        assertFalse(current.name.contains('/'))
        assertTrue(snapshot.processes.filter { it.imagePath == null }.all { !it.name.contains(" -") })
    }

    @Test
    fun realWindowsPeerLookupBindsProcessIdentityAndRejectsUnregisteredImage() {
        if (!WindowsDiscordProbes.isWindows) return
        val selfPid = ProcessHandle.current().pid()
        val identity = assertNotNull(WindowsDiscordPeerSource.lookup(selfPid))
        assertEquals(selfPid, identity.pid)
        val path = assertNotNull(identity.executablePath)
        assertTrue(path.isNotEmpty())
        assertNotNull(identity.startEpochMs)
        val verification = DiscordPeerPolicy.verify(
            identity,
            WindowsDiscordPeerSource.currentSessionId(),
            null,
            selfPid + 100_000L,
        )
        assertTrue(verification is DiscordPeerVerification.Rejected, "test JVM image must not be approved as Discord")
        assertNull(identity.imageTrust)
        assertNull(identity.executableIdentity)
    }

    @Test
    fun failedClearDoesNotConsumeNewerPlaybackRetryBudget() {
        val clock = FakeClock()
        val transport = FakeTransport()
        val clearStarted = CountDownLatch(1)
        val clearGate = CountDownLatch(1)
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val oldConn = transport.connections.single()
        oldConn.blockResponse = { json ->
            val args = json["args"]?.jsonObject
            if (args != null && !args.containsKey("activity")) {
                oldConn.ackMode = FakeConnection.AckMode.ERROR
                clearStarted.countDown()
                try {
                    clearGate.await(5, TimeUnit.SECONDS)
                } catch (_: InterruptedException) {
                    Thread.currentThread().interrupt()
                }
            }
        }
        val pauseWorker = Thread({ pub.onPause() }, "xmusic-test-gated-clear")
        pauseWorker.isDaemon = true
        pauseWorker.start()
        assertTrue(clearStarted.await(2, TimeUnit.SECONDS))
        assertReturnsWithin(1_000L) {
            pub.onPlayback(sample(title = "Resumed", videoId = "nextVideo1"))
        }
        assertEquals(listOf(0), transport.openedIndices)
        clearGate.countDown()
        pauseWorker.join(3_000L)
        assertFalse(pauseWorker.isAlive)
        assertTrue(
            awaitCondition(2_000L) { transport.openedIndices.size == 2 },
            "newer playback transition lost its connect eligibility after old clear failed",
        )
        val newConn = transport.connections[1]
        assertTrue(oldConn.closed)
        clock.mono += DiscordRpcPublisher.MIN_SEND_INTERVAL_MS
        pub.pump()
        assertTrue(awaitCondition(2_000L) { pub.state.value.status == DiscordRpcStatus.SENT })
        assertEquals("Resumed", activityOf(newConn.activityRequests().single())["details"]!!.jsonPrimitive.content)
        pub.close()
    }

    @Test
    fun unconfirmedClearSurvivesResumeAndPeerRevalidationFailure() {
        val transport = FakeTransport()
        val pub = publisher(FakeClock(), FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val conn = transport.connections.single()
        conn.ackMode = FakeConnection.AckMode.ERROR
        pub.onSuspend()
        assertEquals(DiscordRpcStatus.REJECTED, pub.state.value.status)
        assertTrue(conn.closed)
        pub.onResume()
        assertEquals(DiscordRpcStatus.REJECTED, pub.state.value.status)
        pub.onPause()
        assertEquals(DiscordRpcStatus.REJECTED, pub.state.value.status)
        pub.onStop()
        assertEquals(DiscordRpcStatus.REJECTED, pub.state.value.status)
        pub.onPlayback(null)
        assertEquals(DiscordRpcStatus.REJECTED, pub.state.value.status)
        pub.close()

        val clock = FakeClock()
        val peerTransport = FakeTransport()
        val peers = FakePeerSource()
        val peerPub = publisher(clock, FakePipeSource(), peerTransport, peers = peers)
        peerPub.setOptIn(true)
        peerPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, peerPub.state.value.status)
        val peerConn = peerTransport.connections.single()
        peers.identities[4242L] = peerIdentity(start = 1_700_000_500_000L)
        clock.mono += DiscordRpcPublisher.MIN_SEND_INTERVAL_MS
        peerPub.onPlayback(sample(title = "Second", videoId = "nextVideo1"))
        assertEquals(DiscordRpcStatus.PEER_UNKNOWN, peerPub.state.value.status)
        assertTrue(peerConn.closed)
        assertEquals(1, peerConn.activityRequests().size)
        peerPub.onPause()
        assertEquals(DiscordRpcStatus.PEER_UNKNOWN, peerPub.state.value.status)
        peerPub.onStop()
        assertEquals(DiscordRpcStatus.PEER_UNKNOWN, peerPub.state.value.status)
        peerPub.onPlayback(null)
        assertEquals(DiscordRpcStatus.PEER_UNKNOWN, peerPub.state.value.status)
        peerPub.close()
    }

    @Test
    fun bufferedTerminalFramePersistsAcrossMonitorStopAndDetachedClearDrainsBufferedFrames() {
        // A stop racing with an already-dequeued terminal CLOSE must leave the receiver permanently terminal.
        val monitorConn = FakeConnection(0, 4242L)
        val receiver = ConnectionReceiveState()
        val lost = AtomicBoolean(false)
        val monitor = IdleReceiveMonitor(monitorConn, receiver, onLost = { lost.set(true) })
        monitor.onFramePolledForTest = {
            monitor.onFramePolledForTest = null
            monitor.stop()
        }
        monitorConn.pushFromPeer(DiscordRpcProtocol.OP_CLOSE, """{"v":1}""".toByteArray(StandardCharsets.UTF_8))
        monitor.start()
        assertTrue(awaitCondition(2_000L) { receiver.terminal() == ReceiveTerminal.CLOSE })
        Thread.sleep(50L)
        assertFalse(lost.get())
        monitorConn.close()

        // Buffered PING is drained (answered) before a detached lifecycle clear is sent.
        val pingTransport = FakeTransport()
        val pingMonitor = AtomicReference<IdleReceiveMonitor?>()
        val pingPolled = CountDownLatch(1)
        val pingPub = publisher(FakeClock(), FakePipeSource(), pingTransport)
        pingPub.configureMonitorForTest = { created ->
            pingMonitor.set(created)
            created.onFramePolledForTest = {
                created.onFramePolledForTest = null
                pingPolled.countDown()
                created.stop()
            }
        }
        pingPub.setOptIn(true)
        pingPub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pingPub.state.value.status)
        val pingConn = pingTransport.connections.single()
        val pingPayload = "buffered-ping".toByteArray(StandardCharsets.UTF_8)
        pingConn.pushFromPeer(DiscordRpcProtocol.OP_PING, pingPayload)
        assertTrue(pingPolled.await(2, TimeUnit.SECONDS))
        assertTrue(awaitCondition(2_000L) { pingMonitor.get()?.receiveStateForTest?.pendingFrameCountForTest() == 1 })
        pingPub.setOptIn(false)
        assertTrue(pingConn.written.any { it.opcode == DiscordRpcProtocol.OP_PONG && it.payload.contentEquals(pingPayload) })
        assertEquals(1, pingConn.clearRequests().size)
        val pongIndex = pingConn.written.indexOfFirst { it.opcode == DiscordRpcProtocol.OP_PONG }
        val clearIndex = pingConn.written.indexOfFirst { frame ->
            frame.opcode == DiscordRpcProtocol.OP_FRAME &&
                runCatching {
                    val json = Json.parseToJsonElement(String(frame.payload, StandardCharsets.UTF_8)).jsonObject
                    (json["args"] as? JsonObject)?.containsKey("activity") == false
                }.getOrDefault(false)
        }
        assertTrue(pongIndex >= 0 && clearIndex > pongIndex, "buffered PING was not drained before the detached clear")
        assertTrue(pingConn.closed)
        pingPub.close()

        // A buffered terminal CLOSE blocks the detached clear instead of sending a clear on a dead stream.
        val closeTransport = FakeTransport()
        val closeMonitor = AtomicReference<IdleReceiveMonitor?>()
        val closePolled = CountDownLatch(1)
        val closePub = publisher(FakeClock(), FakePipeSource(), closeTransport)
        closePub.configureMonitorForTest = { created ->
            closeMonitor.set(created)
            created.onFramePolledForTest = {
                created.onFramePolledForTest = null
                closePolled.countDown()
                created.stop()
            }
        }
        closePub.setOptIn(true)
        closePub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, closePub.state.value.status)
        val closeConn = closeTransport.connections.single()
        closeConn.pushFromPeer(DiscordRpcProtocol.OP_CLOSE, """{"v":1}""".toByteArray(StandardCharsets.UTF_8))
        assertTrue(closePolled.await(2, TimeUnit.SECONDS))
        assertTrue(awaitCondition(2_000L) { closeMonitor.get()?.receiveStateForTest?.terminal() == ReceiveTerminal.CLOSE })
        closePub.setOptIn(false)
        assertTrue(closeConn.clearRequests().isEmpty(), "detached clear was written despite a terminal buffered CLOSE")
        assertTrue(closeConn.closed)
        closePub.close()
    }

    @Test
    fun retirementBarrierHoldsReplacementPublicationUntilNativeRetirementCompletes() {
        val clock = FakeClock()
        val transport = DeferredRetirementTransport()
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertEquals(listOf(0), transport.openedIndices)
        assertEquals(1, transport.firstDelegate.activityRequests().size)
        pub.setClientId("12345678901234567890")
        assertTrue(transport.firstDelegate.closed)
        assertEquals(1, transport.firstDelegate.clearRequests().size)
        assertTrue(transport.first.isRetired().not())
        assertFalse(transport.first.awaitRetired(50L))
        assertReturnsWithin(1_000L) {
            pub.onPlayback(sample(title = "Replacement", videoId = "nextVideo1"))
        }
        Thread.sleep(100L)
        assertEquals(listOf(0), transport.openedIndices, "replacement opened before old native retirement")
        transport.first.releaseRetirement()
        assertTrue(
            awaitCondition(3_000L) { transport.openedIndices.size == 2 },
            "replacement did not publish after native retirement completed",
        )
        clock.mono += DiscordRpcPublisher.MIN_SEND_INTERVAL_MS
        pub.pump()
        assertTrue(
            awaitCondition(3_000L) { transport.second.activityRequests().size == 1 },
            "replacement activity was not published after retirement",
        )
        assertEquals(
            "Replacement",
            activityOf(transport.second.activityRequests().single())["details"]!!.jsonPrimitive.content,
        )
        pub.close()
    }

    @Test
    fun driveHonorsConcurrentPendingWorkAtFinalDrainTransition() {
        val clock = FakeClock()
        val transport = FakeTransport()
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        pub.onDrivePassCompleteForTest = {
            pub.onDrivePassCompleteForTest = null
            clock.mono += DiscordRpcPublisher.MIN_SEND_INTERVAL_MS
            val requested = CountDownLatch(1)
            val worker = Thread(
                {
                    pub.onPlayback(sample(title = "Final", videoId = "nextVideo1"))
                    requested.countDown()
                },
                "xmusic-test-concurrent-final",
            )
            worker.isDaemon = true
            worker.start()
            assertTrue(requested.await(2, TimeUnit.SECONDS), "second thread did not finish its request")
            worker.join(1_000L)
        }
        pub.onPlayback(sample())
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val conn = transport.connections.single()
        assertEquals(2, conn.activityRequests().size)
        assertEquals("Final", activityOf(conn.activityRequests().last())["details"]!!.jsonPrimitive.content)
        pub.close()
    }

    @Test
    fun distinctLongPlaybackKeysAndMetadataBoundsStayDistinctAndBounded() {
        val clock = FakeClock()
        val transport = FakeTransport()
        val pub = publisher(clock, FakePipeSource(), transport)
        pub.setOptIn(true)
        val prefix = "k".repeat(400)
        pub.onPlayback(
            sample(
                title = "Same",
                videoId = "dQw4w9WgXcQ",
                sampledAtUtcMs = 1_700_000_000_000L,
                positionMs = 0L,
                playbackKey = prefix + "A",
            ),
        )
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        val conn = transport.connections.single()
        val firstStart = activityOf(conn.activityRequests()[0])["timestamps"]!!.jsonObject["start"]!!.jsonPrimitive.content
        clock.mono += DiscordRpcPublisher.MIN_SEND_INTERVAL_MS
        pub.onPlayback(
            sample(
                title = "Same",
                videoId = "dQw4w9WgXcQ",
                sampledAtUtcMs = 1_700_000_500_000L,
                positionMs = 0L,
                playbackKey = prefix + "B",
            ),
        )
        assertEquals(DiscordRpcStatus.SENT, pub.state.value.status)
        assertEquals(2, conn.activityRequests().size)
        val secondStart = activityOf(conn.activityRequests()[1])["timestamps"]!!.jsonObject["start"]!!.jsonPrimitive.content
        assertNotEquals(firstStart, secondStart, "truncated playback keys confused distinct long identities")
        pub.close()

        val metadataClock = FakeClock()
        val metadataTransport = FakeTransport()
        val metadataPub = publisher(metadataClock, FakePipeSource(), metadataTransport)
        metadataPub.setOptIn(true)
        val huge = " ".repeat(100_000)
        val boundedSample = DiscordPlaybackSample(
            track = DiscordTrackMetadata(
                title = "Relative",
                artists = listOf("recordings/private.wav", "AC/DC"),
                artistIds = listOf(huge + "UC1234567890123456789012"),
                album = "recordings/private.wav",
                albumId = huge + "OLAK5uy_kAlbum",
                videoId = huge + "dQw4w9WgXcQ",
                artworkUrl = null,
            ),
            sampledAtUtcMs = 1_700_000_000_000L,
            positionMs = 0L,
            durationMs = 200_000L,
            playbackKey = "bounded",
        )
        assertReturnsWithin(1_000L) { metadataPub.onPlayback(boundedSample) }
        assertEquals(DiscordRpcStatus.SENT, metadataPub.state.value.status)
        val metaActivity = activityOf(metadataTransport.connections.single().activityRequests().single())
        assertFalse(metaActivity.containsKey("details_url"))
        assertFalse(metaActivity.containsKey("large_url"))
        assertEquals("AC/DC", metaActivity["state"]!!.jsonPrimitive.content)
        assertEquals(
            "https://music.youtube.com/search?q=AC%2FDC",
            metaActivity["state_url"]!!.jsonPrimitive.content,
        )
        metadataPub.close()
    }

    @Test
    fun realWindowsAuthenticodeVerificationAcceptsKnownSignedExecutable() {
        if (!WindowsDiscordProbes.isWindows) return
        // Windows inbox binaries such as cmd.exe/notepad.exe are catalog-signed and intentionally fail the
        // embedded-signature WinVerifyTrust path. Prefer the signed JDK launchers used to run this test, then
        // other commonly embedded-signed runner executables, while keeping real native positive coverage.
        val candidates = LinkedHashSet<Path>()
        System.getProperty("java.home")?.trim()?.takeIf { it.isNotEmpty() }?.let { home ->
            val bin = Path.of(home, "bin")
            candidates.add(bin.resolve("java.exe"))
            candidates.add(bin.resolve("javaw.exe"))
            candidates.add(bin.resolve("javac.exe"))
        }
        System.getenv("ProgramFiles")?.trim()?.takeIf { it.isNotEmpty() }?.let { pf ->
            val root = Path.of(pf)
            candidates.add(root.resolve("PowerShell").resolve("7").resolve("pwsh.exe"))
            candidates.add(root.resolve("Git").resolve("cmd").resolve("git.exe"))
            candidates.add(root.resolve("Git").resolve("bin").resolve("git.exe"))
            candidates.add(root.resolve("nodejs").resolve("node.exe"))
            candidates.add(root.resolve("dotnet").resolve("dotnet.exe"))
        }
        System.getenv("SystemRoot")?.trim()?.takeIf { it.isNotEmpty() }?.let { root ->
            val win = Path.of(root)
            candidates.add(win.resolve("explorer.exe"))
            candidates.add(win.resolve("System32").resolve("drivers").resolve("ntfs.sys"))
            candidates.add(win.resolve("System32").resolve("WindowsPowerShell").resolve("v1.0").resolve("powershell.exe"))
            candidates.add(win.resolve("System32").resolve("msiexec.exe"))
            candidates.add(win.resolve("System32").resolve("curl.exe"))
        }
        val existing = candidates.filter { Files.isRegularFile(it) }
        assertTrue(existing.isNotEmpty(), "no known embedded-signed executable candidate is available")
        val attempts = ArrayList<String>()
        var signer: DiscordSignerIdentity? = null
        for (candidate in existing) {
            val probe = WindowsDiscordImageVerifier.probeAuthenticodeForTest(candidate.toString())
            val verified = probe.signer
            if (verified != null) {
                signer = verified
                break
            }
            val status = probe.verifyStatus?.let { "0x" + Integer.toHexString(it) } ?: "none"
            attempts += "${candidate.fileName}:status=$status,failure=${probe.failure}"
        }
        val verified = assertNotNull(
            signer,
            "known embedded-signed Windows executable failed Authenticode verification: ${attempts.joinToString("; ")}",
        )
        assertTrue(verified.subject.isNotBlank())
        assertTrue(verified.issuer.isNotBlank())
        assertEquals(64, verified.certificateSha256.length)
    }

    @Test
    fun realWindowsHandlePathAssociationRejectsNativeIdentityMismatch() {
        if (!WindowsDiscordProbes.isWindows) return
        val dir = Files.createTempDirectory("xmusic-d2-assoc")
        val fileA = dir.resolve("a.bin")
        val fileB = dir.resolve("b.bin")
        try {
            Files.write(fileA, ByteArray(128) { 0x11 })
            Files.write(fileB, ByteArray(128) { 0x22 })
            val handleA = assertNotNull(WindowsDiscordImageVerifier.openHandleForTest(fileA.toString()))
            try {
                val idA = assertNotNull(
                    WindowsDiscordImageVerifier.associateHandleIdentityForTest(handleA, fileA.toString()),
                )
                assertNull(
                    WindowsDiscordImageVerifier.associateHandleIdentityForTest(handleA, fileB.toString()),
                    "handle associated with a mismatched pathname",
                )
                val handleB = assertNotNull(WindowsDiscordImageVerifier.openHandleForTest(fileB.toString()))
                try {
                    val idB = assertNotNull(
                        WindowsDiscordImageVerifier.associateHandleIdentityForTest(handleB, fileB.toString()),
                    )
                    assertNotEquals(idA, idB)
                    assertFalse(WindowsDiscordImageVerifier.sameExecutableIdentityForTest(idA, idB))
                    assertTrue(WindowsDiscordImageVerifier.sameExecutableIdentityForTest(idA, idA))
                    val handleA2 = assertNotNull(WindowsDiscordImageVerifier.openHandleForTest(fileA.toString()))
                    try {
                        val idA2 = assertNotNull(
                            WindowsDiscordImageVerifier.associateHandleIdentityForTest(handleA2, fileA.toString()),
                        )
                        assertTrue(WindowsDiscordImageVerifier.sameExecutableIdentityForTest(idA, idA2))
                    } finally {
                        WindowsDiscordImageVerifier.closeHandleForTest(handleA2)
                    }
                } finally {
                    WindowsDiscordImageVerifier.closeHandleForTest(handleB)
                }
            } finally {
                WindowsDiscordImageVerifier.closeHandleForTest(handleA)
            }
        } finally {
            Files.deleteIfExists(fileA)
            Files.deleteIfExists(fileB)
            Files.deleteIfExists(dir)
        }
    }
}


private class TestPipeTransport(private val server: RunningTestPipeServer) : DiscordRpcTransport {
    private val delegate = WindowsNamedPipeTransport()
    override fun open(pipeIndex: Int): DiscordRpcConnection = delegate.openTestPipe(server.name)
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
    val name: String,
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

private fun startTestPipeServer(
    pipeBufferSize: Int = 65536,
    body: (TestPipeServerSession) -> Unit,
): RunningTestPipeServer {
    check(WindowsDiscordProbes.isWindows) { "isolated named pipe tests require Windows" }
    val api = RpcTestKernel32.INSTANCE
    val pid = ProcessHandle.current().pid()
    val nonce = System.nanoTime()
    for (attempt in 0 until 16) {
        val index = 900 + attempt
        val name = "xmusic-test-ipc-$pid-$nonce-$attempt"
        val path = WString("\\\\.\\pipe\\$name")
        val handle = try {
            api.CreateNamedPipeW(path, 0x3, 0x0, 1, pipeBufferSize, pipeBufferSize, 0, null)
        } catch (_: Throwable) {
            null
        }
        val raw = handle?.let { Pointer.nativeValue(it) } ?: 0L
        if (handle != null && raw != 0L && raw != -1L) {
            return RunningTestPipeServer(name, index, handle, body)
        }
    }
    throw AssertionError("failed to create isolated xmusic-test-ipc-* pipe server")
}
