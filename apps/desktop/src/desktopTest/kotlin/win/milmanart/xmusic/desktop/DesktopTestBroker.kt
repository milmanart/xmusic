package win.milmanart.xmusic.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Platform
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicReference
import kotlin.concurrent.thread

/**
 * Minimal RFC6455 loopback broker for the desktop graph tests: pairing, auth.token, hello/time, pair.create,
 * state.put, prefs.get/put/clear and analytics/analytics.clear. Keeps in-memory per-account prefs documents,
 * erase epoch, state revision, audit IDs and counters so sync can be verified without any production endpoint.
 *
 * Reference semantics for `prefs.*` follow `old/xmusic-desktop/connect_server/server.py:1383-1463`:
 * - `prefs.get` replies with correlated `prefs.state` (schema_version=1, erase_epoch, state_rev, devices).
 * - `prefs.put` with a stale or future epoch replies with correlated `prefs.state` and does not mutate.
 * - `prefs.put` with the same epoch and seq <= stored seq replies `prefs.ack` carrying the stored seq/epoch/rev.
 * - A first or advancing seq replaces only the authenticated device, increments state_rev once, replies
 *   `prefs.ack`, and pushes uncorrelated `prefs.state` to other ready devices of that account only.
 * - `prefs.clear` sets `erase_epoch = max(current + 1, requested)`, increments state_rev, empties devices,
 *   replies `prefs.cleared` and pushes uncorrelated `prefs.state` to other ready devices.
 */
internal class DesktopTestBroker : AutoCloseable {
    /** Deterministic gate that holds the broker thread just before it sends one reply. */
    class AuthReplyGate internal constructor() {
        private val entered = CountDownLatch(1)
        private val release = CountDownLatch(1)
        private val finished = CountDownLatch(1)
        @Volatile
        private var timedOut: Boolean = false

        fun awaitEntered(timeoutMs: Long = 15_000): Boolean = entered.await(timeoutMs, TimeUnit.MILLISECONDS)

        fun release() {
            release.countDown()
        }

        fun awaitFinished(timeoutMs: Long = 15_000): Boolean = finished.await(timeoutMs, TimeUnit.MILLISECONDS)

        /** True when the broker-side gate timed out before the test released it. */
        fun timedOut(): Boolean = timedOut

        /** Releases the gate and waits (bounded) for the broker side to finish; false on timeout. */
        fun releaseAndAwaitFinished(timeoutMs: Long = 15_000): Boolean {
            release()
            return finished.await(timeoutMs, TimeUnit.MILLISECONDS) && !timedOut
        }

        internal fun block() {
            entered.countDown()
            val released = release.await(30, TimeUnit.SECONDS)
            if (!released) timedOut = true
            finished.countDown()
        }
    }

    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val running = AtomicBoolean(true)
    private val sockets = Collections.synchronizedList(ArrayList<Socket>())
    val connections = AtomicInteger()

    private val stateLock = Any()

    private class PrefsDoc {
        var eraseEpoch: Long = 0L
        var stateRev: Long = 0L
        val devices = LinkedHashMap<String, JsonObject>()

        fun devicesJson(): JsonObject = JsonObject(LinkedHashMap(devices))
    }

    private class SignedConfig(val ver: Int, val body: String, val sig: String)

    private inner class Conn(
        val socket: Socket,
        val output: OutputStream,
        val account: String,
        val device: String,
    ) {
        @Volatile
        var ready: Boolean = false
        private val writeLock = Any()

        fun send(msg: JsonObject): Boolean = runCatching {
            synchronized(writeLock) { writeTextFrame(output, msg.toString()) }
            true
        }.getOrDefault(false)

        fun sendClose(code: Int, reason: String) {
            runCatching {
                synchronized(writeLock) {
                    val reasonBytes = reason.take(120).toByteArray(Charsets.UTF_8)
                    val len = 2 + reasonBytes.size
                    output.write(0x88)
                    if (len < 126) {
                        output.write(len)
                    } else {
                        output.write(126)
                        output.write((len shr 8) and 0xFF)
                        output.write(len and 0xFF)
                    }
                    output.write((code shr 8) and 0xFF)
                    output.write(code and 0xFF)
                    output.write(reasonBytes)
                    output.flush()
                }
            }
        }
    }

    private class Outgoing(
        val reply: JsonObject? = null,
        val peers: List<Conn> = emptyList(),
        val push: JsonObject? = null,
        val disconnectRequester: Boolean = false,
    )

    private class PutOutcome(
        val reply: JsonObject,
        val push: JsonObject?,
        val peers: List<Conn>,
    )

    private class ClearOutcome(
        val drop: Boolean,
        val reply: JsonObject,
        val state: JsonObject,
        val peers: List<Conn>,
    )

    private var nextAccount = "a1"
    private var nextDevice = "me"
    private var nextToken = "tok-secret"
    @Volatile private var nextAuthErrorCode: String? = null
    /** Optional baseline state/queue included in `welcome` (used to test push ordering during clock sync). */
    @Volatile var welcomeState: JsonObject? = null
    @Volatile var welcomeQueue: JsonObject? = null
    private val docs = LinkedHashMap<String, PrefsDoc>()
    private val conns = ArrayList<Conn>()
    private val hooks = HashMap<String, ArrayDeque<() -> Unit>>()
    private val traceList = ArrayList<String>()
    private val messagesByType = HashMap<String, MutableList<JsonObject>>()
    private val analyticsByDevice = HashMap<Pair<String, String>, MutableList<JsonObject>>()
    private val auditIds = HashMap<Pair<String, String>, MutableList<String>>()
    private var dropClearReplyNext = false
    private var closeReplyType: String? = null
    private var closeReplyCode: Int = 0
    private var closeReplyReason: String = ""
    private var failAnalyticsClearNext = false
    private var nextAnalyticsCount: Int? = null
    private val replyGates = Collections.synchronizedList(ArrayList<AuthReplyGate>())
    @Volatile
    private var signed: SignedConfig? = null

    // In-memory account preference state for prefs.* testing (default account view kept for compatibility).
    var prefsDevices: JsonObject
        get() = synchronized(stateLock) { docLocked("a1").devicesJson() }
        set(value) {
            synchronized(stateLock) {
                val doc = docLocked("a1")
                doc.devices.clear()
                for ((k, v) in value) (v as? JsonObject)?.let { doc.devices[k] = it }
            }
        }
    var prefsEraseEpoch: Long
        get() = synchronized(stateLock) { docLocked("a1").eraseEpoch }
        set(value) {
            synchronized(stateLock) { docLocked("a1").eraseEpoch = value }
        }
    val prefsGetCount = AtomicInteger()
    val prefsPutCount = AtomicInteger()
    val prefsClearCount = AtomicInteger()
    val analyticsBatches = AtomicInteger()
    val analyticsEvents = AtomicInteger()
    val analyticsClears = AtomicInteger()
    val lastPutBucket: JsonObject?
        get() = putBucketRef.get()
    private val putBucketRef = AtomicReference<JsonObject?>(null)

    val port: Int get() = server.localPort
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val acceptThread = thread(isDaemon = true, name = "desktop-test-broker") {
        while (running.get()) {
            try {
                val socket = server.accept()
                // Capture the socket identity exactly once at accept time.
                val (account, device, token) = synchronized(stateLock) { Triple(nextAccount, nextDevice, nextToken) }
                sockets.add(socket)
                connections.incrementAndGet()
                thread(isDaemon = true, name = "desktop-test-broker-conn") { handle(socket, account, device, token) }
            } catch (_: Throwable) {
                if (!running.get()) break
            }
        }
    }

    fun url(): String = "ws://127.0.0.1:$port/v1/ws"

    // ---- test controls -------------------------------------------------------------------------------------------

    /** Identity (account/device/token) assigned to sockets connected from now on; default `a1/me`, captured per socket. */
    fun nextIdentity(account: String, device: String, token: String = "tok-secret") {
        synchronized(stateLock) {
            nextAccount = account
            nextDevice = device
            nextToken = token
        }
    }

    /** Fails the next auth.pair/auth.google/auth.token reply with [code] instead of issuing credentials. */
    fun failNextAuth(code: String) {
        synchronized(stateLock) { nextAuthErrorCode = code }
    }

    /** Sends an uncorrelated raw frame to every handshake-ready client socket. */
    fun pushRaw(msg: JsonObject) {
        val ready = synchronized(stateLock) { conns.filter { it.ready }.toList() }
        for (peer in ready) peer.send(msg)
    }

    /** Closes every live client socket; connected clients reconnect and re-authenticate. */
    fun disconnectAll() {
        val copy = synchronized(sockets) { sockets.toList() }
        synchronized(stateLock) { for (c in conns) c.ready = false }
        for (s in copy) runCatching { s.close() }
    }

    /** Applies a peer device's prefs.put transition to [account] and pushes to other ready devices. */
    fun peerPut(account: String, device: String, bucket: JsonObject) {
        val outcome = synchronized(stateLock) { applyPutLocked(account, device, bucket) }
        val push = outcome.push ?: return
        for (peer in outcome.peers) peer.send(push)
    }

    /** Commits the next prefs.clear transition, then disconnects the requester without sending the reply. */
    fun dropNextPrefsClearReply() {
        synchronized(stateLock) { dropClearReplyNext = true }
    }

    /** Replaces the next reply to [type] with a WebSocket close frame (e.g. 4001/4002) and closes the socket. */
    fun closeNextReply(type: String, code: Int, reason: String = "closed") {
        synchronized(stateLock) {
            closeReplyType = type
            closeReplyCode = code
            closeReplyReason = reason
        }
    }

    /** Answers the next analytics.clear with a correlated error instead of committing. */
    fun failNextAnalyticsClear() {
        synchronized(stateLock) { failAnalyticsClearNext = true }
    }

    /** Overrides the count in the next analytics.ack (one-shot); events are still received and audited. */
    fun ackNextAnalytics(count: Int) {
        synchronized(stateLock) { nextAnalyticsCount = count }
    }

    /** Runs [hook] once, outside the state lock, right before the next reply to a request of [type]. */
    fun beforeReply(type: String, hook: () -> Unit) {
        synchronized(stateLock) {
            hooks.getOrPut(type) { ArrayDeque() }.addLast(hook)
        }
    }

    /**
     * Holds the next `auth.pair`/`auth.google` reply before it is sent, so tests can deterministically complete
     * sign-out while the broker has not yet replied (and before the client can reach storeCreds()).
     */
    fun gateNextReply(type: String): AuthReplyGate {
        val gate = AuthReplyGate()
        replyGates.add(gate)
        beforeReply(type) { gate.block() }
        return gate
    }

    /** Holds the next auth.pair/auth.google reply before it is sent. */
    fun gateNextAuthReply(type: String): AuthReplyGate = gateNextReply(type)

    /** Live broker-side sockets; used to observe auth-session teardown after a gated reply. */
    fun liveConnections(): Int = synchronized(stateLock) { conns.size }

    /** Chronological audit IDs received in analytics batches for [account]/[device]; never erased by clear. */
    fun receivedIds(account: String, device: String): List<String> =
        synchronized(stateLock) { auditIds[account to device]?.toList() ?: emptyList() }

    /** Ordered RPC types (messages carrying a non-null `id`) observed by the broker. */
    fun trace(): List<String> = synchronized(stateLock) { traceList.toList() }

    /** Signed config served in welcome (`config_ver`) and `config.get` (`ver`, `body`, `sig`). */
    fun signedConfig(ver: Int, body: String, sig: String) {
        signed = SignedConfig(ver, body, sig)
    }

    /** Captured request messages of [type] (newest last), for asserting hello/device.update contents. */
    fun receivedMessages(type: String): List<JsonObject> =
        synchronized(stateLock) { messagesByType[type]?.toList() ?: emptyList() }

    // ---- connection handling -------------------------------------------------------------------------------------

    private fun handle(socket: Socket, socketAccount: String, socketDevice: String, socketToken: String) {
        var conn: Conn? = null
        try {
            socket.tcpNoDelay = true
            val input = socket.getInputStream()
            val output = socket.getOutputStream()
            val request = readHeaders(input)
            val keyLine = request.lineSequence().firstOrNull { it.lowercase().startsWith("sec-websocket-key:") } ?: return
            val key = keyLine.substringAfter(':').trim()
            val accept = Base64.getEncoder().encodeToString(
                MessageDigest.getInstance("SHA-1").digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII)),
            )
            output.write(
                ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                    "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(Charsets.US_ASCII),
            )
            output.flush()
            val c = Conn(socket, output, socketAccount, socketDevice)
            conn = c
            synchronized(stateLock) { conns.add(c) }
            while (running.get()) {
                val text = readTextFrame(input) ?: break
                val msg = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: continue
                val id = msg["id"]?.jsonPrimitive?.intOrNull
                val t = msg["t"]?.jsonPrimitive?.content.orEmpty()
                if (t == "ping") continue
                synchronized(stateLock) {
                    if (id != null) traceList.add(t)
                    messagesByType.getOrPut(t) { ArrayList() }.add(msg)
                }
                val hook = synchronized(stateLock) {
                    val q = hooks[t]
                    val h = if (q != null && q.isNotEmpty()) q.removeFirst() else null
                    if (q != null && q.isEmpty()) hooks.remove(t)
                    h
                }
                val authError = if (t == "auth.token" || t == "auth.pair" || t == "auth.google") {
                    synchronized(stateLock) {
                        val code = nextAuthErrorCode
                        nextAuthErrorCode = null
                        code
                    }
                } else {
                    null
                }
                val out: Outgoing = when (t) {
                    "auth.token", "auth.pair", "auth.google" -> if (authError != null) {
                        Outgoing(
                            reply = buildJsonObject {
                                if (id != null) put("re", id)
                                put("t", "error")
                                put("code", authError)
                                put("message", authError)
                            },
                        )
                    } else {
                        Outgoing(
                            reply = buildJsonObject {
                                if (id != null) put("re", id)
                                put("t", t)
                                put("device_token", socketToken)
                                put("account_id", c.account)
                                put("device_id", c.device)
                            },
                        )
                    }
                    "hello" -> {
                        val configVer = signed?.ver ?: 0
                        Outgoing(
                            reply = buildJsonObject {
                                if (id != null) put("re", id)
                                put("t", "welcome")
                                put("account_id", c.account)
                                put("device_id", c.device)
                                put("devices", JsonArray(emptyList()))
                                put("config_ver", configVer)
                                welcomeState?.let { put("state", it) }
                                welcomeQueue?.let { put("queue", it) }
                            },
                        )
                    }
                    "time" -> Outgoing(
                        reply = buildJsonObject {
                            if (id != null) put("re", id)
                            put("t", "time")
                            val c0 = msg["c0"]?.jsonPrimitive?.longOrNull ?: 0L
                            val now = Platform.nowMs()
                            put("c0", c0); put("s1", now); put("s2", now)
                        },
                    )
                    "auth.challenge" -> Outgoing(
                        reply = buildJsonObject {
                            if (id != null) put("re", id)
                            put("t", "auth.challenge")
                            put("challenge", "challenge-test")
                        },
                    )
                    "pair.create" -> Outgoing(
                        reply = buildJsonObject {
                            if (id != null) put("re", id)
                            put("t", "pair.create")
                            put("code", "654321")
                            put("expires_ts", Platform.nowMs() + 300_000L)
                        },
                    )
                    "config.get" -> {
                        val cfg = signed
                        Outgoing(
                            reply = buildJsonObject {
                                if (id != null) put("re", id)
                                put("t", "config")
                                put("ver", cfg?.ver ?: 0)
                                if (cfg != null) {
                                    put("body", cfg.body)
                                    put("sig", cfg.sig)
                                }
                            },
                        )
                    }
                    "state.put" -> Outgoing(
                        reply = buildJsonObject {
                            if (id != null) put("re", id)
                            put("t", "state.put")
                            put("rev", 1)
                        },
                    )
                    "prefs.get" -> {
                        prefsGetCount.incrementAndGet()
                        val state = synchronized(stateLock) { stateJsonLocked(docLocked(c.account), id) }
                        Outgoing(reply = state)
                    }
                    "prefs.put" -> {
                        prefsPutCount.incrementAndGet()
                        val bucket = msg["bucket"] as? JsonObject
                        if (bucket == null) {
                            Outgoing(
                                reply = withRe(
                                    buildJsonObject {
                                        put("t", "error")
                                        put("code", "bad_message")
                                    },
                                    id,
                                ),
                            )
                        } else {
                            putBucketRef.set(bucket)
                            val outcome = synchronized(stateLock) { applyPutLocked(c.account, c.device, bucket) }
                            Outgoing(
                                reply = withRe(outcome.reply, id),
                                peers = outcome.peers,
                                push = outcome.push,
                            )
                        }
                    }
                    "prefs.clear" -> {
                        prefsClearCount.incrementAndGet()
                        val requested = msg["erase_epoch"]?.jsonPrimitive?.longOrNull ?: 0L
                        val clear = synchronized(stateLock) {
                            val drop = dropClearReplyNext
                            dropClearReplyNext = false
                            val doc = docLocked(c.account)
                            val newEpoch = maxOf(doc.eraseEpoch + 1L, requested)
                            doc.eraseEpoch = newEpoch
                            doc.stateRev += 1
                            doc.devices.clear()
                            val reply = buildJsonObject {
                                put("t", "prefs.cleared")
                                put("erase_epoch", newEpoch)
                                put("state_rev", doc.stateRev)
                            }
                            ClearOutcome(
                                drop = drop,
                                reply = withRe(reply, id),
                                state = stateJsonLocked(doc),
                                peers = readyPeersLocked(c.account, c.device),
                            )
                        }
                        Outgoing(
                            reply = if (clear.drop) null else clear.reply,
                            peers = clear.peers,
                            push = clear.state,
                            disconnectRequester = clear.drop,
                        )
                    }
                    "analytics" -> {
                        analyticsBatches.incrementAndGet()
                        val events = msg["events"] as? JsonArray
                        val eventCount = events?.size ?: 0
                        analyticsEvents.addAndGet(eventCount)
                        val ackCount = synchronized(stateLock) {
                            val key = c.account to c.device
                            val store = analyticsByDevice.getOrPut(key) { ArrayList() }
                            val audit = auditIds.getOrPut(key) { ArrayList() }
                            if (events != null) {
                                for (el in events) {
                                    val obj = el as? JsonObject
                                    if (obj != null) {
                                        store.add(obj)
                                        val eid = obj.stringField("eventId") ?: obj.stringField("event_id")
                                        if (eid != null) audit.add(eid)
                                    }
                                }
                            }
                            val override = nextAnalyticsCount
                            nextAnalyticsCount = null
                            override ?: eventCount
                        }
                        Outgoing(
                            reply = buildJsonObject {
                                if (id != null) put("re", id)
                                put("t", "analytics.ack")
                                put("count", ackCount)
                            },
                        )
                    }
                    "analytics.clear" -> {
                        analyticsClears.incrementAndGet()
                        val fail = synchronized(stateLock) {
                            val f = failAnalyticsClearNext
                            failAnalyticsClearNext = false
                            f
                        }
                        if (fail) {
                            Outgoing(
                                reply = withRe(
                                    buildJsonObject {
                                        put("t", "error")
                                        put("code", "analytics_io")
                                    },
                                    id,
                                ),
                            )
                        } else {
                            synchronized(stateLock) { analyticsByDevice.remove(c.account to c.device) }
                            Outgoing(
                                reply = buildJsonObject {
                                    if (id != null) put("re", id)
                                    put("t", "analytics.cleared")
                                },
                            )
                        }
                    }
                    "pair.approve", "device.revoke", "device.update", "transfer" -> Outgoing(
                        reply = buildJsonObject {
                            if (id != null) put("re", id)
                            put("t", t)
                            put("ok", true)
                        },
                    )
                    else -> Outgoing(
                        reply = buildJsonObject {
                            if (id != null) put("re", id)
                            put("t", t.ifEmpty { "ok" })
                        },
                    )
                }
                // Hook and all output happen outside the state lock; Conn.send serializes frames per socket.
                hook?.invoke()
                val closeNow = synchronized(stateLock) {
                    val type = closeReplyType
                    if (type == t) {
                        closeReplyType = null
                        closeReplyCode to closeReplyReason
                    } else {
                        null
                    }
                }
                if (closeNow != null) {
                    c.sendClose(closeNow.first, closeNow.second)
                    break
                }
                if (out.reply != null) c.send(out.reply)
                // A device becomes push-ready only after its welcome frame was written.
                if (t == "hello") synchronized(stateLock) { c.ready = true }
                if (out.push != null) {
                    for (peer in out.peers) peer.send(out.push)
                }
                if (out.disconnectRequester) {
                    runCatching { socket.close() }
                    break
                }
            }
        } catch (_: Throwable) {
        } finally {
            val c = conn
            if (c != null) {
                synchronized(stateLock) {
                    conns.remove(c)
                    c.ready = false
                }
            }
            runCatching { socket.close() }
            sockets.remove(socket)
        }
    }

    // ---- state helpers (call with stateLock held) ----------------------------------------------------------------

    private fun docLocked(account: String): PrefsDoc = docs.getOrPut(account) { PrefsDoc() }

    private fun stateJsonLocked(doc: PrefsDoc, re: Int? = null): JsonObject = buildJsonObject {
        put("t", "prefs.state")
        if (re != null) put("re", re)
        put("schema_version", 1)
        put("erase_epoch", doc.eraseEpoch)
        put("state_rev", doc.stateRev)
        put("devices", doc.devicesJson())
    }

    private fun readyPeersLocked(account: String, device: String): List<Conn> =
        conns.filter { it.ready && it.account == account && it.device != device }.toList()

    private fun applyPutLocked(account: String, device: String, bucket: JsonObject): PutOutcome {
        val doc = docLocked(account)
        val bucketEpoch = bucket.longField("erase_epoch") ?: 0L
        val bucketSeq = bucket.longField("seq") ?: 0L
        val prev = doc.devices[device]
        val prevEpoch = prev?.longField("erase_epoch") ?: 0L
        val prevSeq = prev?.longField("seq") ?: 0L
        if (bucketEpoch < doc.eraseEpoch || bucketEpoch > doc.eraseEpoch) {
            return PutOutcome(stateJsonLocked(doc), null, emptyList())
        }
        if (prev != null && bucketEpoch == prevEpoch && bucketSeq <= prevSeq) {
            val ack = buildJsonObject {
                put("t", "prefs.ack")
                put("erase_epoch", doc.eraseEpoch)
                put("state_rev", doc.stateRev)
                put("seq", prevSeq)
            }
            return PutOutcome(ack, null, emptyList())
        }
        doc.devices[device] = bucket
        doc.stateRev += 1
        val ack = buildJsonObject {
            put("t", "prefs.ack")
            put("erase_epoch", doc.eraseEpoch)
            put("state_rev", doc.stateRev)
            put("seq", bucketSeq)
        }
        return PutOutcome(ack, stateJsonLocked(doc), readyPeersLocked(account, device))
    }

    private fun withRe(reply: JsonObject, id: Int?): JsonObject =
        if (id == null) reply else JsonObject(reply + ("re" to JsonPrimitive(id)))

    private fun JsonObject.longField(key: String): Long? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.longOrNull

    private fun JsonObject.stringField(key: String): String? =
        (this[key] as? JsonPrimitive)?.takeIf { it !is kotlinx.serialization.json.JsonNull }?.contentOrNull

    private fun readHeaders(input: InputStream): String {
        val bytes = ByteArrayOutputStream()
        var matched = 0
        val end = "\r\n\r\n".toByteArray(Charsets.US_ASCII)
        while (matched < end.size) {
            val b = input.read()
            if (b < 0) break
            bytes.write(b)
            if (b.toByte() == end[matched]) matched++ else matched = if (b.toByte() == end[0]) 1 else 0
        }
        return bytes.toString(Charsets.US_ASCII.name())
    }

    private fun readFully(input: InputStream, n: Int): ByteArray {
        val out = ByteArray(n)
        var off = 0
        while (off < n) {
            val r = input.read(out, off, n - off)
            if (r < 0) throw java.io.EOFException()
            off += r
        }
        return out
    }

    private fun readTextFrame(input: InputStream): String? {
        val b1 = input.read()
        if (b1 < 0) return null
        val b2 = input.read()
        if (b2 < 0) return null
        val opcode = b1 and 0x0F
        if (opcode == 0x8) return null
        var len = (b2 and 0x7F).toLong()
        if (len == 126L) {
            val ext = readFully(input, 2)
            len = (((ext[0].toInt() and 0xFF) shl 8) or (ext[1].toInt() and 0xFF)).toLong()
        } else if (len == 127L) {
            val ext = readFully(input, 8)
            var v = 0L
            for (byte in ext) v = (v shl 8) or (byte.toLong() and 0xFF)
            len = v
        }
        val masked = (b2 and 0x80) != 0
        val mask = if (masked) readFully(input, 4) else ByteArray(4)
        val payload = readFully(input, len.toInt())
        if (masked) for (i in payload.indices) payload[i] = (payload[i].toInt() xor mask[i % 4].toInt()).toByte()
        return if (opcode == 0x1) String(payload, Charsets.UTF_8) else null
    }

    private fun writeTextFrame(output: OutputStream, text: String) {
        val payload = text.toByteArray(Charsets.UTF_8)
        output.write(0x81)
        if (payload.size < 126) {
            output.write(payload.size)
        } else {
            output.write(126)
            output.write((payload.size shr 8) and 0xFF)
            output.write(payload.size and 0xFF)
        }
        output.write(payload)
        output.flush()
    }

    override fun close() {
        running.set(false)
        for (gate in replyGates) gate.release()
        replyGates.clear()
        runCatching { server.close() }
        synchronized(stateLock) {
            for (c in conns) c.ready = false
            conns.clear()
        }
        synchronized(sockets) {
            for (s in sockets) runCatching { s.close() }
            sockets.clear()
        }
        runCatching { acceptThread.join(500) }
    }
}
