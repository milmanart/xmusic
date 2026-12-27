package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonPrimitive
import kotlinx.serialization.json.longOrNull
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.audio.EngineStatus
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.CONNECT_SIGNOUT_PENDING_KEY_PREFIX
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.innertube.Prefs
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.util.Base64
import java.util.Collections
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger
import kotlin.concurrent.thread
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** Minimal RFC6455 loopback broker for the desktop graph tests (pair, auth.token, hello/time, pair.create). */
private class DesktopTestBroker : AutoCloseable {
    private val server = ServerSocket(0, 50, InetAddress.getLoopbackAddress())
    private val running = AtomicBoolean(true)
    private val sockets = Collections.synchronizedList(ArrayList<Socket>())
    val connections = AtomicInteger()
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
                        put("devices", kotlinx.serialization.json.JsonArray(emptyList()))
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

class DesktopConnectTest {
    private class MemoryPrefs(initial: Map<String, String> = emptyMap()) : Prefs {
        private val map = LinkedHashMap(initial)
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private class FakeEngine : AudioEngine {
        override val version: String = "fake-xcore"
        override fun createTrack(contentLength: Long, indexEnd: Long): AudioTrack = error("no tracks")
        override fun setTrack(track: AudioTrack?, startSample: Long) = Unit
        override fun setNext(track: AudioTrack?) = Unit
        override fun play(fadeMs: Int) = Unit
        override fun pause(fadeMs: Int) = Unit
        override fun seek(sample: Long) = Unit
        override fun setVolume(volume: Float) = Unit
        override fun setVocalOff(on: Boolean) = Unit
        override fun status(): EngineStatus = EngineStatus(PlayState.STOPPED, false, 0, 0, 0, 48_000, 0, 0, 0, -1)
        override fun pollEvent(): EngineEvent? = null
        override fun stopDevice() = Unit
        override fun close() = Unit
    }

    private fun tempDir(): Path = Files.createTempDirectory("xmusic-desktop-connect-test-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { stream ->
            stream.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } }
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

    // ---- configuration ----

    @Test
    fun configIsDisabledByDefaultAndRequiresExplicitValidatedOptIn() {
        val empty = MemoryPrefs()
        assertIs<DesktopConnectConfig.Disabled>(DesktopConnectConfig.resolve(empty, emptyMap()))
        // Smoke always disables Connect, even with an environment override.
        assertIs<DesktopConnectConfig.Disabled>(
            DesktopConnectConfig.resolve(empty, mapOf(DesktopConnectConfig.ENV_URL to "wss://broker.example.test/v1/ws"), smokeMode = true),
        )
        // Enabling without an address is an explicit invalid configuration, not a silent default.
        assertIs<DesktopConnectConfig.Disabled>(DesktopConnectConfig.resolve(MemoryPrefs(mapOf("connect.enabled" to "0")), emptyMap()))
        val missing = DesktopConnectConfig.resolve(MemoryPrefs(mapOf("connect.enabled" to "1")), emptyMap())
        assertIs<DesktopConnectConfig.Invalid>(missing)
        assertEquals(DesktopConnectConfig.Problem.URL_MISSING, missing.problem)

        val url = "wss://broker.example.test/v1/ws"
        val configured = DesktopConnectConfig.resolve(
            MemoryPrefs(mapOf("connect.enabled" to "1", "connect.url" to url)),
            emptyMap(),
        )
        assertIs<DesktopConnectConfig.Configured>(configured)
        assertEquals(url, configured.url)
        assertEquals(DpapiSecretStore.endpointId(url), configured.endpointId)

        // Environment URL is an explicit opt-in and overrides the saved address.
        val envUrl = "wss://env.example.test/v1/ws"
        val fromEnv = DesktopConnectConfig.resolve(
            MemoryPrefs(mapOf("connect.url" to url)),
            mapOf(DesktopConnectConfig.ENV_URL to envUrl),
        )
        assertIs<DesktopConnectConfig.Configured>(fromEnv)
        assertEquals(envUrl, fromEnv.url)

        // Never a compiled production URL: an enabled profile with an invalid address stays unusable.
        val bad = DesktopConnectConfig.resolve(
            MemoryPrefs(mapOf("connect.enabled" to "1", "connect.url" to "http://broker.example.test/v1/ws")),
            emptyMap(),
        )
        assertIs<DesktopConnectConfig.Invalid>(bad)
        assertEquals(DesktopConnectConfig.Problem.SCHEME_NOT_WSS, bad.problem)
    }

    @Test
    fun urlValidationRejectsUnsafeFormsAndAllowsLoopbackWs() {
        fun problem(raw: String): DesktopConnectConfig.Problem? =
            (DesktopConnectConfig.validateUrl(raw) as? UrlCheck.Invalid)?.problem

        assertNull(problem("wss://broker.example.test/v1/ws"))
        assertNull(problem("wss://broker.example.test:65535/v1/ws"))
        assertNull(problem("ws://127.0.0.1:8080/v1/ws"))
        assertNull(problem("ws://localhost:8080/v1/ws"))
        assertNull(problem("ws://[::1]:8080/v1/ws"))
        assertNull(problem("ws://[0:0:0:0:0:0:0:1]:8080/v1/ws"))
        assertNull(problem("wss://broker.example.test/v1/ws?foo=bar"))

        assertEquals(DesktopConnectConfig.Problem.MALFORMED_URL, problem("not a url"))
        assertEquals(DesktopConnectConfig.Problem.SCHEME_NOT_WSS, problem("https://broker.example.test/v1/ws"))
        assertEquals(DesktopConnectConfig.Problem.PLAIN_WS_NOT_LOOPBACK, problem("ws://broker.example.test/v1/ws"))
        assertEquals(DesktopConnectConfig.Problem.CREDENTIALS_IN_URL, problem("wss://user:pass@broker.example.test/v1/ws"))
        assertEquals(DesktopConnectConfig.Problem.FRAGMENT_NOT_ALLOWED, problem("wss://broker.example.test/v1/ws#frag"))
        assertEquals(DesktopConnectConfig.Problem.SENSITIVE_QUERY, problem("wss://broker.example.test/v1/ws?token=abc"))
        assertEquals(DesktopConnectConfig.Problem.SENSITIVE_QUERY, problem("wss://broker.example.test/v1/ws?access%5Ftoken=abc"))
        assertEquals(DesktopConnectConfig.Problem.PATH_INVALID, problem("wss://broker.example.test/v1/../ws"))
        // Port bounds (both must be rejected; the problem may be PORT_OUT_OF_RANGE or HOST_MISSING depending on URI parsing).
        assertEquals(DesktopConnectConfig.Problem.PORT_OUT_OF_RANGE, problem("wss://broker.example.test:0/v1/ws"))
        assertNotNull(problem("wss://broker.example.test:70000/v1/ws"), ":70000 must be rejected")
        assertNotNull(problem("wss://broker.example.test:65536/v1/ws"), ":65536 must be rejected")
        assertNotNull(problem("wss://broker.example.test:abc/v1/ws"), "non-numeric port must be rejected")
        // Percent-encoded path traversal / backslash must be rejected after decoding.
        assertEquals(DesktopConnectConfig.Problem.PATH_INVALID, problem("wss://broker.example.test/%2e%2e/admin"))
        assertEquals(DesktopConnectConfig.Problem.PATH_INVALID, problem("wss://broker.example.test/%5cws"))
        assertEquals(DesktopConnectConfig.Problem.PATH_INVALID, problem("wss://broker.example.test/%252e%252e/ws"))
    }

    @Test
    fun russianConnectStringsContainRealCyrillicAndNoReplacementCharacters() {
        val prev = Lang.current
        try {
            Lang.set("ru")
            fun assertGood(text: String, what: String) {
                assertTrue(text.any { it in '\u0400'..'\u04FF' }, "$what must contain Russian text: $text")
                assertFalse(text.contains('\uFFFD'), "$what contains replacement characters: $text")
            }
            assertGood(assertIs<FeatureState.Unavailable>(connectCapabilityState(DesktopConnectConfig.Disabled, null, false)).message, "disabled")
            for (problem in DesktopConnectConfig.Problem.entries) {
                val state = assertIs<FeatureState.Unavailable>(
                    connectCapabilityState(DesktopConnectConfig.Invalid(problem), null, false),
                )
                assertEquals(ReasonCode.PROBE_FAILED, state.reasonCode)
                assertGood(state.message, "problem $problem")
            }
            val configured = DesktopConnectConfig.Configured("wss://broker.example.test/v1/ws", "0123456789abcdef0123456789abcdef")
            assertGood(assertIs<FeatureState.Unavailable>(connectCapabilityState(configured, ConnectUi(linked = false), true)).message, "sign-in")
            assertGood(assertIs<FeatureState.Unavailable>(connectCapabilityState(configured, ConnectUi(linked = false), false)).message, "sign-in session")
            assertGood(assertIs<FeatureState.Unavailable>(connectCapabilityState(configured, ConnectUi(linked = true, ready = false), true)).message, "reconnecting")
        } finally {
            Lang.set(prev)
        }
    }

    @Test
    fun signOutPendingIsEndpointScopedAndSecretFailureListenerFiresFromInit() = runBlocking<Unit> {
        val prefs = MemoryPrefs()
        val endpointA = DpapiSecretStore.endpointId("wss://a.example.test/v1/ws")
        val keyA = "${CONNECT_SIGNOUT_PENDING_KEY_PREFIX}.$endpointA"
        val token = """{"device_token":"tok-secret","account_id":"a1","device_id":"me"}"""
        class FailingClearStore(private var value: String?) : DesktopSecretStore {
            override val isPersistent: Boolean = true
            override fun get(): String? = value
            override fun put(json: String) { value = json }
            override fun clear() { throw java.io.IOException("locked") }
            override fun close() = Unit
        }
        fun client(secrets: DesktopSecretStore, pendingKey: String, failures: AtomicInteger): ConnectClient = ConnectClient(
            http = HttpClient { install(WebSockets) },
            secrets = secrets,
            prefs = prefs,
            device = { DeviceInfo("pc", "windows", "model", "1.0") },
            urlProvider = { "ws://127.0.0.1:9/never-connected" },
            userAgent = "xMusic/test",
            signOutPendingKey = pendingKey,
            secretStoreFailureListener = { _, _ -> failures.incrementAndGet() },
        )

        val failures = AtomicInteger()
        val a = client(FailingClearStore(token), keyA, failures)
        try {
            assertTrue(a.ui.value.linked)
            a.signOut()
            assertTrue(a.ui.value.signOutPending)
            assertEquals("1", prefs.get(keyA))
            assertNull(prefs.get(CONNECT_SIGNOUT_PENDING_KEY_PREFIX), "endpoint-scoped pending must not touch the legacy global key")
            assertTrue(failures.get() >= 1, "constructor-injected failure listener must observe the failed clear")
        } finally {
            a.close()
        }

        // Another endpoint (default/own pending key) is not suppressed by A's pending sign-out.
        val b = client(InMemorySecretStore().apply { put(token) }, CONNECT_SIGNOUT_PENDING_KEY_PREFIX, failures)
        try {
            assertTrue(b.ui.value.linked, "pending sign-out of endpoint A must not suppress endpoint B")
            assertFalse(b.ui.value.signOutPending)
        } finally {
            b.close()
        }

        // Returning to A still refuses to restore the old token and retries the failing deletion.
        val failures2 = AtomicInteger()
        val a2 = client(FailingClearStore(token), keyA, failures2)
        try {
            assertFalse(a2.ui.value.linked, "old endpoint-A token was restored despite pending sign-out")
            assertTrue(a2.ui.value.signOutPending)
            assertTrue(failures2.get() >= 1, "init retry must report the failed clear through the constructor listener")
            assertEquals("1", prefs.get(keyA))
        } finally {
            a2.close()
        }

        // createDesktopConnectSession must derive the pending key from the endpoint fingerprint.
        val dir = tempDir()
        try {
            val configA = DesktopConnectConfig.Configured("wss://a.example.test/v1/ws", endpointA)
            val sessionPrefs = MemoryPrefs()
            val session = createDesktopConnectSession(
                config = configA,
                profileDir = dir,
                prefs = sessionPrefs,
                version = "1.0",
                capsProvider = { desktopDeviceCaps(false) },
                attach = {},
                httpFactory = { HttpClient { install(WebSockets) } },
                secretsFactory = { _, _ -> FailingClearStore(token) },
            )
            try {
                session.client.signOut()
                assertEquals("1", sessionPrefs.get("${CONNECT_SIGNOUT_PENDING_KEY_PREFIX}.$endpointA"))
                assertNull(sessionPrefs.get(CONNECT_SIGNOUT_PENDING_KEY_PREFIX))
            } finally {
                session.close()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun connectCapabilityIsHonestForEveryStateAndLocalized() {
        val prev = Lang.current
        try {
            Lang.set("en")
            val disabled = assertIs<FeatureState.Unavailable>(
                connectCapabilityState(DesktopConnectConfig.Disabled, null, false),
            )
            assertEquals(ReasonCode.DISABLED_BY_USER, disabled.reasonCode)
            assertFalse(disabled.message.contains("wss://"))

            val invalid = assertIs<FeatureState.Unavailable>(
                connectCapabilityState(DesktopConnectConfig.Invalid(DesktopConnectConfig.Problem.SENSITIVE_QUERY), null, false),
            )
            assertEquals(ReasonCode.PROBE_FAILED, invalid.reasonCode)
            assertTrue(invalid.message.contains("sensitive", ignoreCase = true))

            val configured = DesktopConnectConfig.Configured("wss://broker.example.test/v1/ws", "0123456789abcdef0123456789abcdef")
            val unlinkedPersistent = assertIs<FeatureState.Unavailable>(
                connectCapabilityState(configured, ConnectUi(linked = false), persistent = true),
            )
            assertEquals(ReasonCode.SIGN_IN_REQUIRED, unlinkedPersistent.reasonCode)
            assertFalse(unlinkedPersistent.message.contains("session-only"))
            val unlinkedSession = assertIs<FeatureState.Unavailable>(
                connectCapabilityState(configured, ConnectUi(linked = false), persistent = false),
            )
            assertEquals(ReasonCode.SIGN_IN_REQUIRED, unlinkedSession.reasonCode)
            assertTrue(unlinkedSession.message.contains("session-only"))

            val reconnecting = assertIs<FeatureState.Unavailable>(
                connectCapabilityState(configured, ConnectUi(linked = true, ready = false), persistent = true),
            )
            assertEquals(ReasonCode.SERVICE_UNAVAILABLE, reconnecting.reasonCode)

            val ready = connectCapabilityState(configured, ConnectUi(linked = true, ready = true), persistent = true)
            assertIs<FeatureState.Ready>(ready)
            assertEquals("Connect proto 2", ready.detail)

            Lang.set("ru")
            val ruInvalid = assertIs<FeatureState.Unavailable>(
                connectCapabilityState(DesktopConnectConfig.Invalid(DesktopConnectConfig.Problem.CREDENTIALS_IN_URL), null, false),
            )
            assertTrue(ruInvalid.message.contains("Connect"))
        } finally {
            Lang.set(prev)
        }
    }

    @Test
    fun deviceInfoAndCapsNeverAdvertiseFocusOrFakePlayback() {
        val info = desktopDeviceInfo(
            prefs = MemoryPrefs(),
            version = "1.2.3",
            env = mapOf("COMPUTERNAME" to "STUDIO-PC"),
            osName = "Windows 11",
            osVersion = "10.0",
            arch = "amd64",
        )
        assertEquals("STUDIO-PC", info.name)
        assertEquals("windows", info.platform)
        assertEquals("1.2.3", info.appVersion)
        assertEquals("Windows 11 10.0 (amd64)", info.model)

        val renamed = desktopDeviceInfo(
            prefs = MemoryPrefs(mapOf("connect.name" to "  My PC  ")),
            version = "1.2.3",
            env = mapOf("COMPUTERNAME" to "STUDIO-PC"),
        )
        assertEquals("My PC", renamed.name)

        val noPlayback = desktopDeviceCaps(playback = false)
        assertEquals("false", noPlayback["playback"]?.jsonPrimitive?.content)
        assertEquals("false", noPlayback["gpu_host"]?.jsonPrimitive?.content)
        assertEquals("false", noPlayback["host_available"]?.jsonPrimitive?.content)
        assertEquals("false", noPlayback["npu"]?.jsonPrimitive?.content)
        assertEquals("0.0", noPlayback["host_load"]?.jsonPrimitive?.content)

        // Non-Windows identity must not hardcode Windows platform/name; macOS uses HOSTNAME and the macos tag.
        val mac = desktopDeviceInfo(
            prefs = MemoryPrefs(),
            version = "1.2.3",
            env = mapOf("HOSTNAME" to "Studio-Mac", "COMPUTERNAME" to "WRONG-WINDOWS-NAME"),
            osName = "Mac OS X",
            osVersion = "15.0",
            arch = "aarch64",
            os = DesktopOs.MACOS,
        )
        assertEquals("Studio-Mac", mac.name)
        assertEquals("macos", mac.platform)
        assertEquals("Mac OS X 15.0 (aarch64)", mac.model)
        assertEquals("xMusic/1.2.3 (macos)", desktopUserAgent("1.2.3", DesktopOs.MACOS))
        assertEquals("xMusic/1.2.3 (windows)", desktopUserAgent("1.2.3", DesktopOs.WINDOWS))
        assertEquals("xMusic/1.2.3 (linux)", desktopUserAgent("1.2.3", DesktopOs.OTHER))
        val macDefault = desktopDeviceInfo(MemoryPrefs(), "1.0", env = emptyMap(), os = DesktopOs.MACOS)
        assertEquals("Mac", macDefault.name)
        assertEquals("macos", macDefault.platform)
    }

    @Test
    fun ed25519ConfigSignatureVerificationAcceptsValidAndRejectsBrokenSignatures() {
        val kpg = java.security.KeyPairGenerator.getInstance("Ed25519")
        val pair = kpg.generateKeyPair()
        val publicKey = pair.public.encoded.takeLast(32).toByteArray() // X.509 SPKI ends with the raw 32-byte key
        val publicHex = publicKey.joinToString("") { "%02x".format(it) }
        val payload = "xmusic-config-v1\n{\"ver\":3,\"innertube_web_version\":\"2.20260101\"}".toByteArray(Charsets.UTF_8)
        val signer = java.security.Signature.getInstance("Ed25519")
        signer.initSign(pair.private)
        signer.update(payload)
        val signature = signer.sign()
        val sigHex = signature.joinToString("") { "%02x".format(it) }

        assertTrue(verifyBrokerConfigSignature(payload, sigHex, publicHex))
        assertFalse(verifyBrokerConfigSignature(payload, sigHex, BROKER_CONFIG_PUBLIC_KEY_HEX), "wrong public key must fail")
        val tampered = payload.copyOf().also { it[it.size - 1] = (it[it.size - 1].toInt() xor 1).toByte() }
        assertFalse(verifyBrokerConfigSignature(tampered, sigHex, publicHex))
        assertFalse(verifyBrokerConfigSignature(payload, "not-hex", publicHex))
        assertFalse(verifyBrokerConfigSignature(payload, "", publicHex))
        assertFalse(verifyBrokerConfigSignature(payload, sigHex.take(10), publicHex))
        // Production key is a valid 32-byte Ed25519 key; random signatures are rejected without throwing.
        assertFalse(verifyBrokerConfigSignature(payload, sigHex))
        assertEquals(32, BROKER_CONFIG_PUBLIC_KEY_HEX.chunked(2).map { it.toInt(16).toByte() }.size)
    }

    // ---- graph wiring ----

    @Test
    fun disabledOrInvalidConfigNeverCreatesConnectClientOrHttp() {
        val dir = tempDir()
        try {
            val disabled = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Disabled,
                connectHttpFactory = { error("Connect HTTP must not be created when disabled") },
                connectSecretsFactory = { _, _ -> error("Connect secret store must not be created when disabled") },
            )
            try {
                assertNull(disabled.connect)
                assertFalse(disabled.connectEnabled)
                assertFalse(disabled.connectPersistent)
                val state = assertIs<FeatureState.Unavailable>(disabled.capabilities.get(FeatureKey.CONNECT_SYNC))
                assertEquals(ReasonCode.DISABLED_BY_USER, state.reasonCode)
            } finally {
                disabled.shutdownBlocking()
            }

            val invalid = DesktopGraph.create(
                profileDir = dir,
                audioEngineFactory = { FakeEngine() },
                connectConfig = DesktopConnectConfig.Invalid(DesktopConnectConfig.Problem.SENSITIVE_QUERY),
                connectHttpFactory = { error("Connect HTTP must not be created for an invalid config") },
                connectSecretsFactory = { _, _ -> error("Connect secret store must not be created for an invalid config") },
            )
            try {
                assertNull(invalid.connect)
                assertFalse(invalid.connectEnabled)
                val state = assertIs<FeatureState.Unavailable>(invalid.capabilities.get(FeatureKey.CONNECT_SYNC))
                assertEquals(ReasonCode.PROBE_FAILED, state.reasonCode)
            } finally {
                invalid.shutdownBlocking()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun configuredGraphPairsPersistsDpapiCredentialAcrossRestartAndSignsOut() = runBlocking<Unit> {
        val dir = tempDir()
        DesktopTestBroker().use { broker ->
            try {
                val url = broker.url()
                val endpointId = DpapiSecretStore.endpointId(url)
                val config = DesktopConnectConfig.Configured(url, endpointId)
                val secretFile = dir.resolve(DpapiSecretStore.SECRETS_DIR_NAME).resolve("connect-$endpointId.v1.dpapi")
                var factoryCalls = 0
                val secretsFactory: (Path, String) -> DesktopSecretStore = { profile, id ->
                    factoryCalls++
                    assertEquals(endpointId, id, "graph must pass the endpoint fingerprint into the store factory")
                    DesktopSecretStores.connectToken(profile, id)
                }

                // ---- first run: configured but unlinked opens no socket until pairing ----
                val first = DesktopGraph.create(
                    profileDir = dir,
                    audioEngineFactory = { FakeEngine() },
                    connectConfig = config,
                    connectSecretsFactory = secretsFactory,
                )
                try {
                    assertTrue(first.connectEnabled)
                    assertEquals(endpointId, first.connectEndpointId)
                    val client = assertNotNull(first.connect)
                    assertEquals(1, factoryCalls)
                    assertIs<FeatureState.Unavailable>(first.capabilities.get(FeatureKey.CONNECT_SYNC))
                    assertEquals(ReasonCode.SIGN_IN_REQUIRED, first.capabilities.get(FeatureKey.CONNECT_SYNC).reasonCodeOrNull)
                    delay(150)
                    assertEquals(0, broker.connections.get(), "unlinked configured client must not open a broker socket")

                    // Pair with the 6-digit code; welcome flips CONNECT_SYNC to Ready.
                    val paired = client.pair("123456")
                    assertTrue(paired.isSuccess, "pair failed: ${paired.exceptionOrNull()}")
                    assertTrue(
                        awaitTrue { first.capabilities.get(FeatureKey.CONNECT_SYNC) is FeatureState.Ready },
                        "CONNECT_SYNC should become Ready after welcome: ${first.capabilities.get(FeatureKey.CONNECT_SYNC)}",
                    )
                    assertEquals("Connect proto 2", assertIs<FeatureState.Ready>(first.capabilities.get(FeatureKey.CONNECT_SYNC)).detail)
                    assertEquals(1, broker.connections.get())

                    // The credential is stored in the endpoint-scoped store, never in prefs.json and never plaintext.
                    assertNotNull(first.secrets.get())
                    assertNull(first.prefs.get("connect.device_token"))
                    if (DesktopOs.current() == DesktopOs.WINDOWS) {
                        assertTrue(first.connectPersistent, "Windows must use the persistent DPAPI store")
                        assertTrue(Files.isRegularFile(secretFile))
                        val raw = Files.readAllBytes(secretFile)
                        assertFalse(String(raw, Charsets.ISO_8859_1).contains("tok-secret"), "token must be encrypted at rest")
                        val prefsFile = dir.resolve("prefs.json")
                        val prefsText = if (Files.isRegularFile(prefsFile)) {
                            String(Files.readAllBytes(prefsFile), Charsets.UTF_8)
                        } else ""
                        assertFalse(prefsText.contains("tok-secret"), "prefs must never contain the device token")
                    } else {
                        assertFalse(first.connectPersistent, "non-Windows stays session-only until Keychain exists")
                    }
                } finally {
                    first.shutdown()
                }

                // ---- restart: Windows DPAPI restores and auto-connects; other OS stays unlinked ----
                val second = DesktopGraph.create(
                    profileDir = dir,
                    audioEngineFactory = { FakeEngine() },
                    connectConfig = config,
                    connectSecretsFactory = secretsFactory,
                )
                try {
                    val client2 = assertNotNull(second.connect)
                    if (DesktopOs.current() == DesktopOs.WINDOWS) {
                        assertTrue(second.connectPersistent)
                        assertTrue(
                            awaitTrue { second.capabilities.get(FeatureKey.CONNECT_SYNC) is FeatureState.Ready },
                            "DPAPI credential should auto-link after restart: ${second.capabilities.get(FeatureKey.CONNECT_SYNC)}",
                        )
                        assertTrue(broker.connections.get() >= 2, "restart must reconnect with auth.token")

                        // Durable sign-out clears the DPAPI file and the capability returns to SIGN_IN_REQUIRED.
                        client2.signOut()
                        assertTrue(awaitTrue { !client2.ui.value.linked })
                        assertNull(second.secrets.get())
                        assertFalse(Files.exists(secretFile), "sign-out must delete the encrypted credential file")
                        assertTrue(
                            awaitTrue {
                                (second.capabilities.get(FeatureKey.CONNECT_SYNC) as? FeatureState.Unavailable)?.reasonCode == ReasonCode.SIGN_IN_REQUIRED
                            },
                            "CONNECT_SYNC must return to SIGN_IN_REQUIRED after sign-out",
                        )
                    } else {
                        assertFalse(second.connectPersistent)
                        assertFalse(client2.ui.value.linked)
                    }
                } finally {
                    second.shutdown()
                }
            } finally {
                deleteRecursively(dir)
            }
        }
    }

    @Test
    fun pairCodeCreationAndInvitePanelStateFlowThroughGraphClient() = runBlocking<Unit> {
        val dir = tempDir()
        DesktopTestBroker().use { broker ->
            try {
                val url = broker.url()
                val config = DesktopConnectConfig.Configured(url, DpapiSecretStore.endpointId(url))
                val graph = DesktopGraph.create(
                    profileDir = dir,
                    audioEngineFactory = { FakeEngine() },
                    connectConfig = config,
                    connectSecretsFactory = { _, _ -> InMemorySecretStore() },
                )
                try {
                    val client = assertNotNull(graph.connect)
                    assertTrue(client.pair("123456").isSuccess)
                    assertTrue(awaitTrue { client.ui.value.ready })
                    val code = client.createPairCode()
                    assertTrue(code.isSuccess, "createPairCode failed: ${code.exceptionOrNull()}")
                    assertEquals("654321", client.ui.value.pairCode)
                    assertNotNull(client.ui.value.pairExpiresTs)
                } finally {
                    graph.shutdown()
                }
            } finally {
                deleteRecursively(dir)
            }
        }
    }
}
