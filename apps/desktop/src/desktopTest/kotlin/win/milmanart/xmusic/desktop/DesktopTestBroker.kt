package win.milmanart.xmusic.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonObject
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
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import java.util.concurrent.atomic.AtomicLong
import kotlin.concurrent.thread

/**
 * Minimal RFC6455 loopback broker for the desktop graph tests: pairing, auth.token, hello/time, pair.create,
 * state.put, prefs.get/put/clear and analytics/analytics.clear. Keeps in-memory prefs devices, erase epoch and
 * counters so personalization sync can be verified without any production endpoint.
 */
internal class DesktopTestBroker : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val running = AtomicBoolean(true)
    private val sockets = Collections.synchronizedList(ArrayList<Socket>())
    val connections = AtomicInteger()

    // In-memory account preference state for prefs.* testing.
    @Volatile var prefsDevices: JsonObject = JsonObject(emptyMap())
    @Volatile var prefsEraseEpoch: Long = 0L
    private val prefsRev = AtomicLong(0L)
    val prefsGetCount = AtomicInteger()
    val prefsPutCount = AtomicInteger()
    val prefsClearCount = AtomicInteger()
    val analyticsBatches = AtomicInteger()
    val analyticsEvents = AtomicInteger()
    val analyticsClears = AtomicInteger()
    val lastPutBucket: JsonObject?
        get() = putBucketRef.get()
    private val putBucketRef = java.util.concurrent.atomic.AtomicReference<JsonObject?>(null)

    val port: Int get() = server.localPort
    private val json = Json { ignoreUnknownKeys = true; isLenient = true }
    private val acceptThread = thread(isDaemon = true, name = "desktop-test-broker") {
        while (running.get()) {
            try {
                val socket = server.accept()
                sockets.add(socket)
                connections.incrementAndGet()
                thread(isDaemon = true, name = "desktop-test-broker-conn") { handle(socket) }
            } catch (_: Throwable) {
                if (!running.get()) break
            }
        }
    }

    fun url(): String = "ws://127.0.0.1:$port/v1/ws"

    private fun handle(socket: Socket) {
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
            while (running.get()) {
                val text = readTextFrame(input) ?: break
                val msg = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: continue
                val id = msg["id"]?.jsonPrimitive?.intOrNull
                val t = msg["t"]?.jsonPrimitive?.content.orEmpty()
                val response = when (t) {
                    "auth.token", "auth.pair" -> buildJsonObject {
                        if (id != null) put("re", id)
                        put("t", t)
                        put("device_token", "tok-secret")
                        put("account_id", "a1")
                        put("device_id", "me")
                    }
                    "hello" -> buildJsonObject {
                        if (id != null) put("re", id)
                        put("t", "welcome")
                        put("account_id", "a1")
                        put("device_id", "me")
                        put("devices", JsonArray(emptyList()))
                    }
                    "time" -> buildJsonObject {
                        if (id != null) put("re", id)
                        put("t", "time")
                        val c0 = msg["c0"]?.jsonPrimitive?.longOrNull ?: 0L
                        val now = Platform.nowMs()
                        put("c0", c0); put("s1", now); put("s2", now)
                    }
                    "pair.create" -> buildJsonObject {
                        if (id != null) put("re", id)
                        put("t", "pair.create")
                        put("code", "654321")
                        put("expires_ts", Platform.nowMs() + 300_000L)
                    }
                    "state.put" -> buildJsonObject {
                        if (id != null) put("re", id)
                        put("t", "state.put")
                        put("rev", 1)
                    }
                    "prefs.get" -> {
                        prefsGetCount.incrementAndGet()
                        prefsStateResponse(id)
                    }
                    "prefs.put" -> {
                        prefsPutCount.incrementAndGet()
                        val bucket = msg["bucket"] as? JsonObject
                        if (bucket != null) {
                            putBucketRef.set(bucket)
                            // A real broker keys the bucket by the authenticated connection's device id ("me" here).
                            val merged = LinkedHashMap<String, JsonObject>()
                            for ((k, v) in prefsDevices) (v as? JsonObject)?.let { merged[k] = it }
                            merged["me"] = bucket
                            prefsDevices = JsonObject(merged)
                        }
                        prefsRev.incrementAndGet()
                        prefsStateResponse(id)
                    }
                    "prefs.clear" -> {
                        prefsClearCount.incrementAndGet()
                        val requested = msg["erase_epoch"]?.jsonPrimitive?.longOrNull ?: 0L
                        prefsEraseEpoch = maxOf(prefsEraseEpoch + 1L, requested)
                        prefsDevices = JsonObject(emptyMap())
                        prefsRev.incrementAndGet()
                        buildJsonObject {
                            if (id != null) put("re", id)
                            put("t", "prefs.cleared")
                            put("erase_epoch", prefsEraseEpoch)
                            put("state_rev", prefsRev.get())
                        }
                    }
                    "analytics" -> {
                        analyticsBatches.incrementAndGet()
                        val events = (msg["events"] as? JsonArray)?.size ?: 0
                        analyticsEvents.addAndGet(events)
                        buildJsonObject {
                            if (id != null) put("re", id)
                            put("t", "analytics.ack")
                            put("count", events)
                        }
                    }
                    "analytics.clear" -> {
                        analyticsClears.incrementAndGet()
                        buildJsonObject {
                            if (id != null) put("re", id)
                            put("t", "analytics.cleared")
                        }
                    }
                    "pair.approve", "device.revoke", "device.update", "transfer" -> buildJsonObject {
                        if (id != null) put("re", id)
                        put("t", t)
                        put("ok", true)
                    }
                    "ping" -> continue
                    else -> buildJsonObject {
                        if (id != null) put("re", id)
                        put("t", t.ifEmpty { "ok" })
                    }
                }
                writeTextFrame(output, response.toString())
            }
        } catch (_: Throwable) {
        } finally {
            runCatching { socket.close() }
            sockets.remove(socket)
        }
    }

    private fun prefsStateResponse(id: Int?): JsonObject = buildJsonObject {
        if (id != null) put("re", id)
        put("t", "prefs.state")
        put("account_id", "a1")
        put("device_id", "me")
        put("erase_epoch", prefsEraseEpoch)
        put("state_rev", prefsRev.get())
        put("devices", prefsDevices)
    }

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
        synchronized(output) {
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
    }

    override fun close() {
        running.set(false)
        runCatching { server.close() }
        synchronized(sockets) {
            for (s in sockets) runCatching { s.close() }
            sockets.clear()
        }
        runCatching { acceptThread.join(500) }
    }
}
