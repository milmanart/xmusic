package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import io.ktor.websocket.Frame
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.async
import kotlinx.coroutines.cancel
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.put
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.tr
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
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFails
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

private fun writeTextFrame(output: OutputStream, text: String) {
    val payload = text.toByteArray(Charsets.UTF_8)
    output.write(0x81)
    if (payload.size < 126) {
        output.write(payload.size)
    } else if (payload.size < 65536) {
        output.write(126)
        output.write((payload.size shr 8) and 0xFF)
        output.write(payload.size and 0xFF)
    } else {
        output.write(127)
        for (shift in 56 downTo 0 step 8) output.write(((payload.size.toLong() shr shift) and 0xFF).toInt())
    }
    output.write(payload)
    output.flush()
}

class DesktopYtSyncTest {
    private class MemoryPrefs : Prefs {
        private val values = LinkedHashMap<String, String>()
        @Synchronized override fun get(key: String): String? = values[key]
        @Synchronized override fun put(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    /**
     * Minimal RFC6455 loopback broker for the yt.sync tests: pairing + welcome, optional server-pushed frames and a
     * response hook for `yt.sync.req`. Never touches a real broker or the network beyond loopback.
     */
    private class YtSyncTestBroker : AutoCloseable {
        private val server = ServerSocket(0, 50, InetAddress.getByName("127.0.0.1"))
        private val running = AtomicBoolean(true)
        private val json = Json { ignoreUnknownKeys = true; isLenient = true }
        private val received = Collections.synchronizedList(ArrayList<JsonObject>())
        private val conns = Collections.synchronizedList(ArrayList<Conn>())
        private val sockets = Collections.synchronizedList(ArrayList<Socket>())
        @Volatile var onYtSyncReq: ((JsonObject, Conn) -> Unit)? = null

        fun dropConnections() {
            val snapshot = synchronized(sockets) { sockets.toList() }
            for (s in snapshot) runCatching { s.close() }
        }

        class Conn internal constructor(private val output: OutputStream) {
            private val writeLock = Any()
            fun send(msg: JsonObject) {
                synchronized(writeLock) { runCatching { writeTextFrame(output, msg.toString()) } }
            }
        }

        val port: Int get() = server.localPort
        fun url(): String = "ws://127.0.0.1:$port/v1/ws"

        private val acceptThread = thread(isDaemon = true, name = "yt-sync-test-broker") {
            while (running.get()) {
                try {
                    val socket = server.accept()
                    thread(isDaemon = true, name = "yt-sync-test-conn") { handle(socket) }
                } catch (_: Throwable) {
                    if (!running.get()) break
                }
            }
        }

        fun framesOfType(type: String): List<JsonObject> =
            synchronized(received) { received.filter { it["t"]?.jsonPrimitive?.contentOrNull == type } }

        fun push(msg: JsonObject) {
            val snapshot = synchronized(conns) { conns.toList() }
            for (conn in snapshot) conn.send(msg)
        }

        private fun handle(socket: Socket) {
            var conn: Conn? = null
            try {
                socket.tcpNoDelay = true
                sockets.add(socket)
                val input = socket.getInputStream()
                val output = socket.getOutputStream()
                val headers = readHeaders(input)
                val keyLine = headers.lineSequence()
                    .firstOrNull { it.lowercase().startsWith("sec-websocket-key:") } ?: return
                val key = keyLine.substringAfter(':').trim()
                val accept = Base64.getEncoder().encodeToString(
                    MessageDigest.getInstance("SHA-1")
                        .digest((key + "258EAFA5-E914-47DA-95CA-C5AB0DC85B11").toByteArray(Charsets.US_ASCII)),
                )
                output.write(
                    ("HTTP/1.1 101 Switching Protocols\r\nUpgrade: websocket\r\nConnection: Upgrade\r\n" +
                        "Sec-WebSocket-Accept: $accept\r\n\r\n").toByteArray(Charsets.US_ASCII),
                )
                output.flush()
                val c = Conn(output)
                conn = c
                conns.add(c)
                while (running.get()) {
                    val text = readTextFrame(input) ?: break
                    val msg = runCatching { json.parseToJsonElement(text) as? JsonObject }.getOrNull() ?: continue
                    received.add(msg)
                    val type = msg["t"]?.jsonPrimitive?.contentOrNull.orEmpty()
                    val id = msg["id"]?.jsonPrimitive?.intOrNull
                    when (type) {
                        "ping" -> Unit
                        "auth.token", "auth.pair" -> c.send(buildJsonObject {
                            if (id != null) put("re", id)
                            put("t", type)
                            put("device_token", "tok-secret")
                            put("account_id", "acc1")
                            put("device_id", "pc1")
                        })
                        "hello" -> c.send(buildJsonObject {
                            if (id != null) put("re", id)
                            put("t", "welcome")
                            put("account_id", "acc1")
                            put("device_id", "pc1")
                            put("devices", JsonArray(emptyList()))
                            put("config_ver", 0)
                            put("link_prompt_v1", true)
                        })
                        "link.ready", "link.shown", "link.end" -> if (id != null) c.send(buildJsonObject {
                            put("re", id)
                            put("t", "ok")
                        })
                        "link.request" -> if (id != null) c.send(buildJsonObject {
                            put("re", id)
                            put("t", "link.queued")
                            put("attempt", msg["attempt"] ?: JsonPrimitive(1))
                            put("rid", "rid-auto")
                            put("to", "a_dev")
                            put("expires_ts", System.currentTimeMillis() + 90_000L)
                        })
                        "time" -> c.send(buildJsonObject {
                            if (id != null) put("re", id)
                            put("t", "time")
                            put("c0", msg["c0"] ?: JsonPrimitive(0L))
                            put("s1", System.currentTimeMillis())
                            put("s2", System.currentTimeMillis())
                        })
                        "yt.sync.req" -> onYtSyncReq?.invoke(msg, c)
                        else -> if (id != null) c.send(buildJsonObject {
                            put("re", id)
                            put("t", type.ifEmpty { "ok" })
                        })
                    }
                }
            } catch (_: Throwable) {
            } finally {
                if (conn != null) conns.remove(conn)
                sockets.remove(socket)
                runCatching { socket.close() }
            }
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

        override fun close() {
            running.set(false)
            runCatching { server.close() }
            val snapshot = synchronized(conns) { conns.toList() }
            conns.clear()
            for (conn in snapshot) runCatching { conn.send(buildJsonObject { put("t", "bye") }) }
            runCatching { acceptThread.join(500) }
        }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 5_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (condition()) return true
            delay(20)
        }
        return condition()
    }

    private suspend fun connectPc(broker: YtSyncTestBroker): Pair<ConnectClient, HttpClient> {
        val http = HttpClient { install(WebSockets) }
        val client = ConnectClient(
            http = http,
            secrets = InMemorySecretStore(),
            prefs = MemoryPrefs(),
            device = { DeviceInfo("pc1", "windows", "model", "1.0") },
            urlProvider = { broker.url() },
            userAgent = "xMusic/test",
        )
        val paired = client.pair("123456")
        assertTrue(paired.isSuccess, "pair failed: ${paired.exceptionOrNull()}")
        assertTrue(
            awaitTrue(5_000) { client.ui.value.ready && client.ui.value.deviceId == "pc1" },
            "Connect session did not become ready: ${client.ui.value}",
        )
        return client to http
    }

    @Test
    fun sealAndDecryptRoundTripMatchesAndroidAadContract() {
        val key = ByteArray(32) { (it + 1).toByte() }
        val cookie = "__Secure-3PAPISID=abc; SAPISID=def; PREF=f1=50000000"
        val (nonce, ct) = sealYtSync(key, "sid-1", "pc", "phone", "challenge-1", cookie)
        val decoder = Base64.getUrlDecoder()
        assertEquals(12, decoder.decode(nonce).size)
        assertFalse('=' in nonce || '=' in ct || '+' in nonce || '+' in ct || '/' in nonce || '/' in ct)
        assertEquals(cookie, decryptYtSync(key, "sid-1", "pc", "phone", "challenge-1", nonce, ct))

        // Seal output decrypts with a manual AES-256-GCM cipher using the exact Android AAD string.
        val manual = Cipher.getInstance("AES/GCM/NoPadding")
        manual.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, decoder.decode(nonce)))
        manual.updateAAD("sid-1:pc:phone:challenge-1".toByteArray(Charsets.UTF_8))
        assertEquals(cookie, String(manual.doFinal(decoder.decode(ct)), Charsets.UTF_8))

        // Manual Android-compatible ciphertext decrypts through desktop decryptYtSync.
        val nonce2 = ByteArray(12) { (it + 7).toByte() }
        val androidCipher = Cipher.getInstance("AES/GCM/NoPadding")
        androidCipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce2))
        androidCipher.updateAAD("sid-2:phone:pc:challenge-2".toByteArray(Charsets.UTF_8))
        val ct2 = androidCipher.doFinal(cookie.toByteArray(Charsets.UTF_8))
        val encoder = Base64.getUrlEncoder().withoutPadding()
        assertEquals(
            cookie,
            decryptYtSync(
                key, "sid-2", "phone", "pc", "challenge-2",
                encoder.encodeToString(nonce2), encoder.encodeToString(ct2),
            ),
        )

        // Any AAD field, key or ciphertext change must fail authentication.
        assertFails { decryptYtSync(key, "sid-x", "pc", "phone", "challenge-1", nonce, ct) }
        assertFails { decryptYtSync(key, "sid-1", "other", "phone", "challenge-1", nonce, ct) }
        assertFails { decryptYtSync(key, "sid-1", "pc", "other", "challenge-1", nonce, ct) }
        assertFails { decryptYtSync(key, "sid-1", "pc", "phone", "challenge-x", nonce, ct) }
        val wrongKey = key.copyOf().also { it[0] = (it[0].toInt() xor 1).toByte() }
        assertFails { decryptYtSync(wrongKey, "sid-1", "pc", "phone", "challenge-1", nonce, ct) }
        val ctBytes = decoder.decode(ct)
        ctBytes[0] = (ctBytes[0].toInt() xor 1).toByte()
        assertFails {
            decryptYtSync(key, "sid-1", "pc", "phone", "challenge-1", nonce, encoder.encodeToString(ctBytes))
        }

        // QR offer URI round-trip and malformed rejects.
        val offer = createYtSyncOffer("pc1")
        val parsed = assertNotNull(parseYtSyncUri(assertNotNull(offer.uri)))
        assertEquals("pc1", parsed.deviceId)
        assertEquals(offer.sid, parsed.sid)
        assertTrue(offer.key.contentEquals(parsed.key))
        assertEquals(32, parsed.key.size)

        // Combined sender QR: extra c= pairing code is ignored by the E2EE parser; link alias host is accepted.
        val keyB64 = Base64.getUrlEncoder().withoutPadding().encodeToString(offer.key)
        val combined = assertNotNull(parseYtSyncUri("xmusic://yt-sync?d=pc1&s=${offer.sid}&k=$keyB64&c=123456"))
        assertEquals("pc1", combined.deviceId)
        assertEquals(offer.sid, combined.sid)
        assertTrue(offer.key.contentEquals(combined.key))
        val link = assertNotNull(parseYtSyncUri("xmusic://link?c=654321&d=pc1&s=${offer.sid}&k=$keyB64"))
        assertEquals("pc1", link.deviceId)
        assertTrue(offer.key.contentEquals(link.key))

        assertNull(parseYtSyncUri("https://example.com"))
        assertNull(parseYtSyncUri("xmusic://yt-sync?d=pc1&s=sid&k=short"))
        assertNull(parseYtSyncUri("xmusic://link?d=pc1&s=sid"))
    }

    @Test
    fun hostOfferIsSingleUseAndWipesKeyOnCancel() = runBlocking {
        YtSyncTestBroker().use { broker ->
            val (client, http) = connectPc(broker)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val cookies = "__Secure-3PAPISID=abc; SAPISID=def"
                val host = DesktopYtSyncHost(client, scope, { cookies }, { true })
                host.start()
                host.show()
                val shown = host.ui.value
                val uri = assertNotNull(shown.uri, "expected an offer after show(): $shown")
                val parsed = assertNotNull(parseYtSyncUri(uri))
                assertEquals("pc1", parsed.deviceId)
                assertTrue(shown.remainingSec in 89..90, "TTL should be ~90 s, got ${shown.remainingSec}")
                assertFalse(shown.sent)

                val challenge = "phone-challenge-1"
                broker.push(buildJsonObject {
                    put("t", "yt.sync.req")
                    put("from", "phone1")
                    put("id", 42)
                    put("sid", parsed.sid)
                    put("challenge", challenge)
                })
                assertTrue(awaitTrue(5_000) { broker.framesOfType("yt.sync.res").isNotEmpty() })
                val res = broker.framesOfType("yt.sync.res").single()
                assertEquals(42, res["re"]?.jsonPrimitive?.intOrNull)
                assertEquals(parsed.sid, res["sid"]?.jsonPrimitive?.contentOrNull)
                assertNull(res["error"]?.jsonPrimitive?.contentOrNull)
                val nonce = res["nonce"]!!.jsonPrimitive.content
                val ct = res["ct"]!!.jsonPrimitive.content
                // The phone decrypts with sender=pc1 and receiver=phone1.
                assertEquals(cookies, decryptYtSync(parsed.key, parsed.sid, "pc1", "phone1", challenge, nonce, ct))
                assertTrue(awaitTrue(2_000) { host.ui.value.sent })
                assertNull(host.ui.value.uri, "consuming the request must retire the encoded-key URI")
                val spentKey = assertNotNull(host.activeOfferKeyForTest(), "offer material may remain for ACK tracking")
                assertTrue(spentKey.all { it == 0.toByte() }, "key must be wiped as soon as the single request copies it")

                // One request per offer: the second attempt is answered with error=expired.
                broker.push(buildJsonObject {
                    put("t", "yt.sync.req")
                    put("from", "phone1")
                    put("id", 43)
                    put("sid", parsed.sid)
                    put("challenge", "phone-challenge-2")
                })
                assertTrue(awaitTrue(5_000) { broker.framesOfType("yt.sync.res").size >= 2 })
                val second = broker.framesOfType("yt.sync.res")[1]
                assertEquals(43, second["re"]?.jsonPrimitive?.intOrNull)
                assertEquals("expired", second["error"]?.jsonPrimitive?.contentOrNull)

                // Phone ack flips the sheet to done.
                broker.push(buildJsonObject {
                    put("t", "yt.sync.ack")
                    put("from", "phone1")
                    put("sid", parsed.sid)
                    put("ok", true)
                })
                assertTrue(awaitTrue(2_000) { host.ui.value.done })

                // Refresh then cancel wipes the one-time key material.
                host.show()
                val liveKey = assertNotNull(host.activeOfferKeyForTest())
                assertTrue(liveKey.any { it != 0.toByte() })
                host.cancel()
                assertNull(host.ui.value.uri)
                assertNull(host.activeOfferKeyForTest())
                assertTrue(liveKey.all { it == 0.toByte() }, "cancel() must wipe the one-time key")
            } finally {
                scope.cancel()
                client.close()
                http.close()
            }
        }
    }

    @Test
    fun receiveFromUriRequestsDecryptsAndSendsAck() = runBlocking {
        YtSyncTestBroker().use { broker ->
            val (client, http) = connectPc(broker)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val cookies = "__Secure-3PAPISID=phone-cookie; SAPISID=phone-sid"
                val offer = createYtSyncOffer("phone1")
                broker.onYtSyncReq = { msg, conn ->
                    val id = msg["id"]?.jsonPrimitive?.intOrNull ?: 0
                    val sid = msg["sid"]?.jsonPrimitive?.contentOrNull ?: ""
                    val challenge = msg["challenge"]?.jsonPrimitive?.contentOrNull ?: ""
                    // In the real protocol the broker stamps `from` = requester (PC) before the phone answers;
                    // here the broker plays the phone, so the receiver is this PC device id.
                    val (nonce, ct) = sealYtSync(offer.key, sid, "phone1", "pc1", challenge, cookies)
                    conn.send(buildJsonObject {
                        put("re", id)
                        put("t", "yt.sync.res")
                        put("from", "phone1")
                        put("sid", sid)
                        put("nonce", nonce)
                        put("ct", ct)
                    })
                }
                var received: String? = null
                val host = DesktopYtSyncHost(
                    connect = client,
                    scope = scope,
                    cookiesProvider = { null },
                    onCookiesReceived = { raw ->
                        received = raw
                        true
                    },
                )
                val result = host.receiveFromUri(assertNotNull(offer.uri))
                assertTrue(result.isSuccess, "receiveFromUri failed: ${result.exceptionOrNull()?.message}")
                assertEquals(cookies, result.getOrNull())
                assertEquals(cookies, received)

                val req = broker.framesOfType("yt.sync.req").single()
                assertEquals("phone1", req["to"]?.jsonPrimitive?.contentOrNull)
                assertEquals(offer.sid, req["sid"]?.jsonPrimitive?.contentOrNull)
                val challenge = req["challenge"]!!.jsonPrimitive.content
                assertEquals(16, Base64.getUrlDecoder().decode(challenge).size)

                assertTrue(awaitTrue(2_000) { broker.framesOfType("yt.sync.ack").isNotEmpty() })
                val ack = broker.framesOfType("yt.sync.ack").single()
                assertEquals("phone1", ack["to"]?.jsonPrimitive?.contentOrNull)
                assertEquals(offer.sid, ack["sid"]?.jsonPrimitive?.contentOrNull)
                assertEquals(true, ack["ok"]?.jsonPrimitive?.booleanOrNull)

                // A non-QR string fails cleanly without touching Connect.
                assertTrue(host.receiveFromUri("not-a-qr").isFailure)
            } finally {
                scope.cancel()
                client.close()
                http.close()
            }
        }
    }

    @Test
    fun decryptSanitizesParityRejectsOversizedCiphertextAndWipesPlainBytes() {
        val key = ByteArray(32) { (it + 3).toByte() }
        val sid = "sid-parity"
        val challenge = "challenge-parity"
        val dirty = "SAPISID=s1;\n__Secure-3PAPISID=s2\r\nX=1"
        val (nonce, ct) = sealYtSync(key, sid, "pc", "phone", challenge, dirty)
        var rawPlain: ByteArray? = null
        var plainCopy: ByteArray? = null
        val clean = decryptYtSyncObserved(key, sid, "pc", "phone", challenge, nonce, ct) { raw ->
            rawPlain = raw
            plainCopy = raw.copyOf()
        }
        assertTrue(rawPlain!!.isNotEmpty())
        assertTrue(plainCopy!!.isNotEmpty())
        assertTrue(rawPlain!!.all { it == 0.toByte() }, "decrypted plaintext bytes must be zeroed")
        assertFalse('\n' in clean || '\r' in clean)
        assertTrue("SAPISID=s1" in clean && "__Secure-3PAPISID=s2" in clean)

        // A valid ciphertext without a SAPISID session cookie is rejected with desktop/Android parity.
        val (noSessionNonce, noSessionCt) = sealYtSync(key, sid, "pc", "phone", challenge, "PREF=abc")
        assertFails { decryptYtSync(key, sid, "pc", "phone", challenge, noSessionNonce, noSessionCt) }

        // Oversized ciphertext is rejected before decryption.
        val (hugeNonce, hugeCt) = sealYtSync(
            key, sid, "pc", "phone", challenge,
            "SAPISID=s1; __Secure-3PAPISID=s2; pad=" + "x".repeat(MAX_YOUTUBE_COOKIE_BYTES + 1),
        )
        assertFails { decryptYtSync(key, sid, "pc", "phone", challenge, hugeNonce, hugeCt) }
    }

    @Test
    fun offerExpiryWipesKeyAndDropsUri() = runBlocking {
        YtSyncTestBroker().use { broker ->
            val (client, http) = connectPc(broker)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val cookies = "__Secure-3PAPISID=abc; SAPISID=def"
                val host = DesktopYtSyncHost(client, scope, { cookies }, { true })
                host.start()
                var now = 1_000_000L
                host.nowMs = { now }
                host.show()
                val shown = host.ui.value
                val uri = assertNotNull(shown.uri)
                val payload = assertNotNull(parseYtSyncUri(uri))
                val key = assertNotNull(host.activeOfferKeyForTest())
                assertTrue(shown.remainingSec in 89..90)
                assertTrue(key.any { it != 0.toByte() })

                now += 90_001L
                assertTrue(
                    awaitTrue(3_500) {
                        host.ui.value.uri == null && host.ui.value.remainingSec == 0 &&
                            host.activeOfferKeyForTest() == null
                    },
                    "expiry must drop the URI and wipe the active key: ${host.ui.value}",
                )
                assertTrue(key.all { it == 0.toByte() }, "expired offer key must be zeroed")
                assertTrue(host.ui.value.error == null, "expiry shows the plain expired state")

                // A request for the expired offer is refused without sealing or returning key material.
                broker.push(buildJsonObject {
                    put("t", "yt.sync.req")
                    put("from", "phone1")
                    put("id", 7)
                    put("sid", payload.sid)
                    put("challenge", "late-challenge")
                })
                assertTrue(awaitTrue(5_000) { broker.framesOfType("yt.sync.res").isNotEmpty() })
                val res = broker.framesOfType("yt.sync.res").last()
                assertEquals("expired", res["error"]?.jsonPrimitive?.contentOrNull)
                assertNull(res["nonce"]?.jsonPrimitive?.contentOrNull)
                assertNull(res["ct"]?.jsonPrimitive?.contentOrNull)

                // A new offer after expiry stays alive: the old ticker never clears it.
                host.show()
                val newUri = assertNotNull(host.ui.value.uri)
                assertTrue(newUri != uri)
                val liveKey = assertNotNull(host.activeOfferKeyForTest())
                assertTrue(liveKey.any { it != 0.toByte() })
                delay(1_200)
                assertEquals(newUri, host.ui.value.uri, "old expired ticker must not clear a new offer")
                assertNotNull(host.activeOfferKeyForTest())
                assertTrue(host.ui.value.remainingSec > 0)
            } finally {
                scope.cancel()
                client.close()
                http.close()
            }
        }
    }

    @Test
    fun wrongPeerAndEarlyAckIgnored() = runBlocking {
        YtSyncTestBroker().use { broker ->
            val (client, http) = connectPc(broker)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val cookies = "__Secure-3PAPISID=abc; SAPISID=def"
                val host = DesktopYtSyncHost(client, scope, { cookies }, { true })
                host.start()
                host.show()
                val parsed = assertNotNull(parseYtSyncUri(assertNotNull(host.ui.value.uri)))
                val key = assertNotNull(host.activeOfferKeyForTest())

                // Early ACK before any phone request is ignored.
                broker.push(buildJsonObject {
                    put("t", "yt.sync.ack")
                    put("from", "phone1")
                    put("sid", parsed.sid)
                    put("ok", true)
                })
                delay(300)
                assertFalse(host.ui.value.done, "early ACK must not complete an unsent offer")
                assertNotNull(host.ui.value.uri)
                assertTrue(key.any { it != 0.toByte() })

                broker.push(buildJsonObject {
                    put("t", "yt.sync.req")
                    put("from", "phone1")
                    put("id", 21)
                    put("sid", parsed.sid)
                    put("challenge", "ch-21")
                })
                assertTrue(awaitTrue(5_000) { broker.framesOfType("yt.sync.res").isNotEmpty() && host.ui.value.sent })

                // Wrong peer ACK is ignored.
                broker.push(buildJsonObject {
                    put("t", "yt.sync.ack")
                    put("from", "intruder")
                    put("sid", parsed.sid)
                    put("ok", true)
                })
                delay(250)
                assertFalse(host.ui.value.done, "ACK from another device must be ignored")
                assertNull(host.ui.value.uri, "URI stays retired after consumption")
                assertNotNull(host.activeOfferKeyForTest())

                // Wrong sid from the expected peer is ignored.
                broker.push(buildJsonObject {
                    put("t", "yt.sync.ack")
                    put("from", "phone1")
                    put("sid", "different-sid")
                    put("ok", true)
                })
                delay(250)
                assertFalse(host.ui.value.done, "ACK with a different sid must be ignored")
                assertNull(host.ui.value.uri, "URI stays retired after consumption")
                assertNotNull(host.activeOfferKeyForTest())

                // Matching ACK completes the offer and removes its material.
                broker.push(buildJsonObject {
                    put("t", "yt.sync.ack")
                    put("from", "phone1")
                    put("sid", parsed.sid)
                    put("ok", true)
                })
                assertTrue(awaitTrue(2_000) { host.ui.value.done })
                assertNull(host.ui.value.uri)
                assertNull(host.activeOfferKeyForTest())
                assertTrue(key.all { it == 0.toByte() }, "completed offer key must be wiped")
            } finally {
                scope.cancel()
                client.close()
                http.close()
            }
        }
    }

    @Test
    fun refreshAndDisconnectRetireOldOffer() = runBlocking {
        YtSyncTestBroker().use { broker ->
            val (client, http) = connectPc(broker)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val cookies = "__Secure-3PAPISID=abc; SAPISID=def"
                val host = DesktopYtSyncHost(client, scope, { cookies }, { true })
                host.start()
                host.show()
                val firstUri = assertNotNull(host.ui.value.uri)
                val first = assertNotNull(parseYtSyncUri(firstUri))
                val firstKey = assertNotNull(host.activeOfferKeyForTest())

                // Refresh replaces the offer and wipes the previous key.
                host.show()
                val secondUri = assertNotNull(host.ui.value.uri)
                val second = assertNotNull(parseYtSyncUri(secondUri))
                assertTrue(secondUri != firstUri)
                assertTrue(first.sid != second.sid)
                assertTrue(firstKey.all { it == 0.toByte() }, "refresh must wipe old key")
                val secondKey = assertNotNull(host.activeOfferKeyForTest())
                assertTrue(secondKey.any { it != 0.toByte() })

                // Requests against the retired first offer are refused.
                broker.push(buildJsonObject {
                    put("t", "yt.sync.req")
                    put("from", "phone1")
                    put("id", 31)
                    put("sid", first.sid)
                    put("challenge", "old")
                })
                assertTrue(awaitTrue(5_000) { broker.framesOfType("yt.sync.res").isNotEmpty() })
                assertEquals("expired", broker.framesOfType("yt.sync.res").last()["error"]?.jsonPrimitive?.contentOrNull)

                // Losing the Connect session/identity retires the live offer and wipes its key.
                broker.dropConnections()
                assertTrue(
                    awaitTrue(4_000) { host.ui.value.uri == null && host.activeOfferKeyForTest() == null },
                    "disconnect must retire the active offer: ${host.ui.value}",
                )
                assertTrue(secondKey.all { it == 0.toByte() }, "retired offer key must be zeroed")
            } finally {
                scope.cancel()
                client.close()
                http.close()
            }
        }
    }

    @Test
    fun finalSealedDeliveryIsGatedAcrossCancelExpiryAndReconnect() = runBlocking {
        for (scenario in listOf("cancel", "expire", "reconnect")) {
            YtSyncTestBroker().use { broker ->
                val (client, http) = connectPc(broker)
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val cookies = "__Secure-3PAPISID=abc; SAPISID=def"
                    val host = DesktopYtSyncHost(client, scope, { cookies }, { true })
                    var now = 1_000_000L
                    host.nowMs = { now }
                    host.start()
                    host.show()
                    val parsed = assertNotNull(parseYtSyncUri(assertNotNull(host.ui.value.uri)))
                    val entered = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val settled = CompletableDeferred<Unit>()
                    host.beforeFinalDeliveryForTest = {
                        entered.complete(Unit)
                        release.await()
                    }
                    host.onFinalDeliveryFinishedForTest = {
                        if (!settled.isCompleted) settled.complete(Unit)
                    }
                    broker.push(buildJsonObject {
                        put("t", "yt.sync.req")
                        put("from", "phone1")
                        put("id", 71)
                        put("sid", parsed.sid)
                        put("challenge", "ch-gate-$scenario")
                    })
                    withTimeout(5_000) { entered.await() }
                    when (scenario) {
                        "cancel" -> host.cancel()
                        "expire" -> now += 90_001L
                        "reconnect" -> {
                            val oldTicket = client.syncSession.value
                            broker.dropConnections()
                            assertTrue(
                                awaitTrue(5_000) {
                                    val cur = client.syncSession.value
                                    cur != null && cur !== oldTicket && client.ui.value.ready
                                },
                                "client should reconnect with a new ticket",
                            )
                        }
                    }
                    release.complete(Unit)
                    withTimeout(5_000) { settled.await() }
                    // Prove broker-side processing of every frame ordered before a marker sent after settlement: a
                    // stale queued yt.sync.res would be read by the broker's connection handler before this ACK.
                    val marker = "delivery-barrier-$scenario"
                    client.sendYtSyncAck("phone1", marker, ok = false, error = "cancelled")
                    assertTrue(
                        awaitTrue(5_000) {
                            broker.framesOfType("yt.sync.ack").any {
                                it["sid"]?.jsonPrimitive?.contentOrNull == marker
                            }
                        },
                        "$scenario broker never processed the post-settlement frame barrier",
                    )
                    assertTrue(
                        broker.framesOfType("yt.sync.res").isEmpty(),
                        "$scenario must drop final sealed delivery instead of sending: ${broker.framesOfType("yt.sync.res")}",
                    )
                } finally {
                    scope.cancel()
                    client.close()
                    http.close()
                }
            }
        }
    }

    @Test
    fun blockedOutgoingChannelDropsFinalDeliveryAcrossCancelAndExpireAndCapacityRestore() = runBlocking {
        for (scenario in listOf("cancel", "expire")) {
            YtSyncTestBroker().use { broker ->
                val (client, http) = connectPc(broker)
                val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
                try {
                    val cookies = "__Secure-3PAPISID=abc; SAPISID=def"
                    val host = DesktopYtSyncHost(client, scope, { cookies }, { true })
                    var now = 1_000_000L
                    host.nowMs = { now }
                    host.start()
                    host.show()
                    val parsed = assertNotNull(parseYtSyncUri(assertNotNull(host.ui.value.uri)))
                    val blocked = Channel<Frame>(1)
                    assertTrue(blocked.trySend(Frame.Text("sentinel")).isSuccess)
                    val enqueueAttempted = CompletableDeferred<Unit>()
                    client.ytSyncResEnqueueForTest = { _, frame ->
                        // Complete only after the non-blocking enqueue attempt actually happened; signalling first
                        // would allow the expiry scenario to restore capacity before trySend() runs.
                        val accepted = blocked.trySend(frame).isSuccess
                        if (!enqueueAttempted.isCompleted) enqueueAttempted.complete(Unit)
                        accepted
                    }
                    val settled = CompletableDeferred<Unit>()
                    host.onFinalDeliveryFinishedForTest = {
                        if (!settled.isCompleted) settled.complete(Unit)
                    }
                    broker.push(buildJsonObject {
                        put("t", "yt.sync.req")
                        put("from", "phone1")
                        put("id", 81)
                        put("sid", parsed.sid)
                        put("challenge", "ch-blocked-$scenario")
                    })
                    withTimeout(5_000) { enqueueAttempted.await() }
                    when (scenario) {
                        "cancel" -> host.cancel()
                        "expire" -> now += 90_001L
                    }
                    // Restore outgoing capacity after revocation; the bounded admission must never retry later.
                    assertNotNull(blocked.tryReceive().getOrNull())
                    withTimeout(5_000) { settled.await() }
                    assertTrue(blocked.tryReceive().isFailure, "blocked final frame must not appear after capacity restores")
                    assertTrue(
                        broker.framesOfType("yt.sync.res").isEmpty(),
                        "$scenario must not deliver a blocked final frame after capacity is restored: " +
                            broker.framesOfType("yt.sync.res"),
                    )
                } finally {
                    client.ytSyncResEnqueueForTest = null
                    scope.cancel()
                    client.close()
                    http.close()
                }
            }
        }
    }

    @Test
    fun receiveRefusesChangedTicketAndRedactsFailure() = runBlocking {
        YtSyncTestBroker().use { broker ->
            val (client, http) = connectPc(broker)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                var applied = 0
                val host = DesktopYtSyncHost(
                    connect = client,
                    scope = scope,
                    cookiesProvider = { null },
                    onCookiesReceived = { applied++; true },
                )
                broker.onYtSyncReq = { msg, conn ->
                    val id = msg["id"]?.jsonPrimitive?.intOrNull ?: 0
                    val sid = msg["sid"]?.jsonPrimitive?.contentOrNull ?: ""
                    conn.send(buildJsonObject {
                        put("re", id)
                        put("t", "yt.sync.res")
                        put("from", "phone1")
                        put("sid", sid)
                        put("error", "SAPISID=SUPER_SECRET_LEAK_FROM_PHONE")
                    })
                }
                val offer = createYtSyncOffer("phone1")
                val result = host.receiveFromUri(assertNotNull(offer.uri))
                assertTrue(result.isFailure)
                assertEquals(0, applied, "failed receive must never apply cookies")
                val message = result.exceptionOrNull()?.message.orEmpty()
                assertFalse("SAPISID" in message || "SUPER_SECRET" in message || "LEAK" in message, "raw peer text leaked: $message")
                assertTrue(awaitTrue(2_000) { broker.framesOfType("yt.sync.ack").isNotEmpty() })
                val ack = broker.framesOfType("yt.sync.ack").last()
                assertEquals("failed", ack["error"]?.jsonPrimitive?.contentOrNull, "ACK carries only a stable category")
                assertFalse("SUPER_SECRET" in ack.toString() || "SAPISID" in ack.toString())

                // Changing the Connect ticket while the request is in flight refuses to apply the session.
                val reqReceived = CompletableDeferred<Unit>()
                broker.onYtSyncReq = { _, _ -> reqReceived.complete(Unit) }
                val oldTicket = client.syncSession.value
                assertNotNull(oldTicket)
                val pending = async { host.receiveFromUri(assertNotNull(createYtSyncOffer("phone1").uri)) }
                withTimeout(3_000) { reqReceived.await() }
                broker.dropConnections()
                assertTrue(
                    awaitTrue(5_000) {
                        val cur = client.syncSession.value
                        cur != null && cur !== oldTicket && client.ui.value.ready
                    },
                    "Connect should reconnect with a new ticket",
                )
                val changed = withTimeout(5_000) { pending.await() }
                assertTrue(changed.isFailure)
                assertEquals(0, applied, "ticket change must not apply a session")
            } finally {
                scope.cancel()
                client.close()
                http.close()
            }
        }
    }

    @Test
    fun showUsesStableMachineErrorCodes() = runBlocking {
        YtSyncTestBroker().use { broker ->
            val (client, http) = connectPc(broker)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            val unpairedHttp = HttpClient { install(WebSockets) }
            try {
                var cookies: String? = null
                var failProvider = false
                val host = DesktopYtSyncHost(
                    connect = client,
                    scope = scope,
                    cookiesProvider = {
                        if (failProvider) throw IllegalStateException("simulated storage failure")
                        cookies
                    },
                    onCookiesReceived = { true },
                )
                host.show()
                assertNull(host.ui.value.uri)
                assertEquals("not_signed_in", host.ui.value.error, "missing YouTube session must map to a stable code")

                failProvider = true
                host.show()
                assertEquals("save_failed", host.ui.value.error, "storage failure must map to save_failed")

                // Unlinked Connect client -> not_linked.
                val unlinked = ConnectClient(
                    http = unpairedHttp,
                    secrets = InMemorySecretStore(),
                    prefs = MemoryPrefs(),
                    device = { DeviceInfo("pc9", "windows", "model", "1.0") },
                    urlProvider = { broker.url() },
                    userAgent = "xMusic/test",
                )
                val unlinkedHost = DesktopYtSyncHost(unlinked, scope, { cookies }, { true })
                unlinkedHost.show()
                assertEquals("not_linked", unlinkedHost.ui.value.error)
                assertNull(unlinkedHost.ui.value.uri)

                // A storage error is no longer reported as "not signed in"; valid cookies still create an offer.
                failProvider = false
                cookies = "__Secure-3PAPISID=abc; SAPISID=def"
                host.show()
                assertNotNull(host.ui.value.uri)
                assertNull(host.ui.value.error)
            } finally {
                scope.cancel()
                runCatching { unpairedHttp.close() }
                client.close()
                http.close()
            }
        }
    }

    @Test
    fun showReportsOfflineWhenConnectIsNotReady() = runBlocking {
        YtSyncTestBroker().use { broker ->
            val (client, http) = connectPc(broker)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val host = DesktopYtSyncHost(client, scope, { "__Secure-3PAPISID=abc; SAPISID=def" }, { true })
                host.show()
                assertNotNull(host.ui.value.uri)
                // Shut the broker down for good (drop live sockets and stop accepting) so reconnect cannot race the check.
                broker.dropConnections()
                broker.close()
                var sawOffline = false
                val deadline = System.nanoTime() + 5_000_000_000L
                while (System.nanoTime() < deadline) {
                    if (!client.ui.value.ready) {
                        host.show()
                        if (host.ui.value.error == "offline" && host.ui.value.uri == null) {
                            sawOffline = true
                            break
                        }
                    }
                    delay(5)
                }
                assertTrue(sawOffline, "show() while disconnected must report offline: ${host.ui.value} / ${client.ui.value}")
            } finally {
                scope.cancel()
                client.close()
                http.close()
            }
        }
    }

    @Test
    fun selfTransferRejectedBeforeNetwork() = runBlocking {
        YtSyncTestBroker().use { broker ->
            val (client, http) = connectPc(broker)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                var applied = 0
                val host = DesktopYtSyncHost(
                    connect = client,
                    scope = scope,
                    cookiesProvider = { null },
                    onCookiesReceived = { applied++; true },
                )
                val selfOffer = createYtSyncOffer("pc1")
                val result = host.receiveFromUri(assertNotNull(selfOffer.uri))
                assertTrue(result.isFailure, "self-transfer must be rejected")
                assertEquals(
                    tr(
                        "Не удалось получить сессию. Обновите код и повторите попытку",
                        "Could not receive the session. Refresh the code and try again",
                    ),
                    result.exceptionOrNull()?.message,
                )
                assertEquals(0, applied)
                delay(200)
                assertTrue(broker.framesOfType("yt.sync.req").isEmpty(), "self-transfer must fail before any network request")
                assertTrue(broker.framesOfType("yt.sync.ack").isEmpty(), "local rejection must not send an ACK")
            } finally {
                scope.cancel()
                client.close()
                http.close()
            }
        }
    }

    @Test
    fun ackCarriesFixedCodeWhenApplyThrows() = runBlocking {
        YtSyncTestBroker().use { broker ->
            val (client, http) = connectPc(broker)
            val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
            try {
                val cookies = "__Secure-3PAPISID=phone-cookie; SAPISID=phone-sid"
                val offer = createYtSyncOffer("phone1")
                broker.onYtSyncReq = { msg, conn ->
                    val id = msg["id"]?.jsonPrimitive?.intOrNull ?: 0
                    val sid = msg["sid"]?.jsonPrimitive?.contentOrNull ?: ""
                    val challenge = msg["challenge"]?.jsonPrimitive?.contentOrNull ?: ""
                    val (nonce, ct) = sealYtSync(offer.key, sid, "phone1", "pc1", challenge, cookies)
                    conn.send(buildJsonObject {
                        put("re", id)
                        put("t", "yt.sync.res")
                        put("from", "phone1")
                        put("sid", sid)
                        put("nonce", nonce)
                        put("ct", ct)
                    })
                }
                val host = DesktopYtSyncHost(
                    connect = client,
                    scope = scope,
                    cookiesProvider = { null },
                    onCookiesReceived = { throw IllegalStateException("SAPISID=SECRET_TOKEN_LEAK boom") },
                )
                val result = host.receiveFromUri(assertNotNull(offer.uri))
                assertTrue(result.isFailure)
                val message = result.exceptionOrNull()?.message.orEmpty()
                assertFalse("SECRET_TOKEN_LEAK" in message || "SAPISID" in message, "raw exception leaked: $message")
                assertTrue(awaitTrue(2_000) { broker.framesOfType("yt.sync.ack").isNotEmpty() })
                val ack = broker.framesOfType("yt.sync.ack").last()
                val code = ack["error"]?.jsonPrimitive?.contentOrNull
                assertTrue(
                    code in setOf("failed", "save_failed", "decrypt_failed"),
                    "ACK must carry a fixed machine code, got: $code",
                )
                assertFalse(
                    "SECRET_TOKEN_LEAK" in ack.toString() || "SAPISID" in ack.toString(),
                    "ACK must not echo raw exception text: $ack",
                )
            } finally {
                scope.cancel()
                client.close()
                http.close()
            }
        }
    }
    @Test
    fun automaticOfferBindsPromptRecipientAndLinkIdBeforeSealing() = runBlocking {
        val broker = YtSyncTestBroker()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val (client, http) = connectPc(broker)
        try {
            assertTrue(awaitTrue(5_000) { client.ui.value.linkPromptSupported })
            val host = DesktopYtSyncHost(
                connect = client,
                scope = scope,
                cookiesProvider = { "SAPISID=abc; __Secure-3PAPISID=def" },
                onCookiesReceived = { true },
            )
            host.nowMs = { System.currentTimeMillis() }
            host.start()
            host.showAutomatic(
                rid = "rid-auto",
                fromDeviceId = "a_dev",
                expiresTs = client.serverNowMs() + 60_000L,
                authorizePublication = { true },
                authorizeOffer = { true },
            )
            assertTrue(awaitTrue(5_000) {
                host.ui.value.linkId == "rid-auto" && host.ui.value.uri != null && host.ui.value.ref != null
            }, "automatic offer did not publish: ${host.ui.value}")
            val uri = assertNotNull(host.ui.value.uri)
            val sid = uri.substringAfter("s=").substringBefore("&")
            val ref = assertNotNull(host.ui.value.ref)
            assertEquals(6, ref.length)
            assertEquals("rid-auto", host.ui.value.linkId)
            // No pair.create is ever issued for an automatic prompt.
            assertTrue(broker.framesOfType("pair.create").isEmpty())

            // Wrong link_id or sender is rejected before the one-shot key is spent; the correct sender then gets data.
            broker.push(buildJsonObject {
                put("t", "yt.sync.req"); put("id", 401); put("from", "evil_dev")
                put("sid", sid); put("challenge", "ch-1"); put("link_id", "rid-auto")
            })
            assertTrue(awaitTrue(5_000) { broker.framesOfType("yt.sync.res").isNotEmpty() })
            val firstRes = broker.framesOfType("yt.sync.res").last()
            assertEquals("expired", firstRes["error"]?.jsonPrimitive?.contentOrNull)
            assertFalse(host.ui.value.sent, "rejected request must not consume the offer")
            assertNotNull(host.ui.value.uri)

            broker.push(buildJsonObject {
                put("t", "yt.sync.req"); put("id", 402); put("from", "a_dev")
                put("sid", sid); put("challenge", "ch-2"); put("link_id", "rid-auto")
            })
            assertTrue(awaitTrue(5_000) {
                broker.framesOfType("yt.sync.res").any { it["re"]?.jsonPrimitive?.intOrNull == 402 && it["nonce"] != null }
            }, "valid automatic pull did not receive sealed data")
            assertTrue(awaitTrue(2_000) { host.ui.value.sent && host.ui.value.uri == null })
            broker.push(buildJsonObject {
                put("t", "yt.sync.ack"); put("from", "a_dev"); put("sid", sid); put("ok", true)
            })
            assertTrue(awaitTrue(5_000) { host.ui.value.done })
            assertEquals("rid-auto", host.ui.value.linkId, "done snapshot keeps prompt id for the UI")
            assertNull(host.activeOfferKeyForTest(), "offer key must be wiped after ACK")
        } finally {
            scope.cancel()
            client.close()
            http.close()
            broker.close()
        }
    }

    @Test
    fun connectClientTracksAutomaticPromptOutgoingShownAndEnded() = runBlocking {
        val broker = YtSyncTestBroker()
        val (client, http) = connectPc(broker)
        try {
            assertTrue(awaitTrue(5_000) { client.ui.value.linkPromptSupported })
            broker.push(buildJsonObject {
                put("t", "link.prompt"); put("rid", "rid-in"); put("from", "pc-a")
                put("name", "Alex PC"); put("platform", "windows"); put("expires_ts", System.currentTimeMillis() + 60_000L)
            })
            assertTrue(awaitTrue(5_000) { client.ui.value.incomingLinkPrompt?.rid == "rid-in" })
            val incoming = assertNotNull(client.ui.value.incomingLinkPrompt)
            assertEquals("Alex PC", incoming.fromName)
            assertEquals("windows", incoming.platform)
            assertTrue(client.markLinkShown("rid-in", "123456").isSuccess)
            assertTrue(awaitTrue(5_000) {
                broker.framesOfType("link.shown").any { it["rid"]?.jsonPrimitive?.contentOrNull == "rid-in" }
            })
            broker.push(buildJsonObject { put("t", "link.ended"); put("rid", "rid-in"); put("reason", "completed") })
            assertTrue(awaitTrue(5_000) { client.ui.value.incomingLinkPrompt == null })

            assertTrue(client.requestLinkPrompt().isSuccess)
            assertTrue(awaitTrue(5_000) {
                client.ui.value.outgoingLinkAttempt?.rid == "rid-auto" &&
                    client.ui.value.outgoingLinkAttempt?.phase == win.milmanart.xmusic.connect.LinkAttemptPhase.QUEUED
            })
            val attempt = assertNotNull(client.ui.value.outgoingLinkAttempt).attempt
            assertEquals("a_dev", client.ui.value.outgoingLinkAttempt?.toDeviceId)
            broker.push(buildJsonObject {
                put("t", "link.shown"); put("rid", "rid-auto"); put("attempt", attempt); put("from", "a_dev")
                put("ref", "654321"); put("expires_ts", System.currentTimeMillis() + 60_000L)
            })
            assertTrue(awaitTrue(5_000) {
                val out = client.ui.value.outgoingLinkAttempt
                out?.phase == win.milmanart.xmusic.connect.LinkAttemptPhase.SHOWN && out.ref == "654321"
            })
            assertTrue(client.endLink(attempt = attempt, reason = "cancelled").isSuccess)
            assertNull(client.ui.value.outgoingLinkAttempt)
            assertTrue(awaitTrue(5_000) {
                broker.framesOfType("link.end").any { it["attempt"]?.jsonPrimitive?.intOrNull == attempt }
            })
        } finally {
            client.close()
            http.close()
            broker.close()
        }
    }

}
