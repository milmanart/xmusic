package win.milmanart.xmusic.desktop

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.cancelAndJoin
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.coroutines.withTimeoutOrNull
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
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
import win.milmanart.xmusic.connect.CredentialTransactionLockProvider
import win.milmanart.xmusic.connect.ConnectException
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.connect.SECRET_STORE_TOMBSTONE
import win.milmanart.xmusic.connect.SecretStore
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.HostDeviceKind
import win.milmanart.xmusic.player.Player
import win.milmanart.xmusic.player.ResumePoint
import java.io.ByteArrayOutputStream
import java.io.InputStream
import java.io.OutputStream
import java.lang.ref.WeakReference
import java.net.InetAddress
import java.net.ServerSocket
import java.net.Socket
import java.nio.file.Files
import java.nio.file.Path
import java.security.MessageDigest
import java.sql.DriverManager
import java.util.Base64
import java.util.Collections
import java.util.concurrent.CopyOnWriteArrayList
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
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

class DesktopConnectTest {
    private class MemoryPrefs(initial: Map<String, String> = emptyMap()) : Prefs {
        private val map = LinkedHashMap(initial)
        var failDurableRemove = false
        @Volatile var failDurableWrite: ((String, String?) -> Boolean)? = null
        @Synchronized override fun get(key: String): String? = map[key]
        @Synchronized override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
        @Synchronized override fun putDurable(key: String, value: String?): Boolean {
            if (value == null && map[key] == "1" && failDurableRemove) return false
            val hook = failDurableWrite
            if (hook != null && hook(key, value)) return false
            return try {
                put(key, value)
                get(key) == value
            } catch (_: Throwable) {
                false
            }
        }
        @Synchronized fun snapshot(): Map<String, String> = LinkedHashMap(map)
    }

    /** Secret store whose next put blocks deterministically, letting a sign-out race a successful broker auth. */
    private class BlockingSecretStore(private var value: String? = null) : DesktopSecretStore {
        override val isPersistent: Boolean = true
        @Volatile var blockNextPut = false
        @Volatile var failClear = false
        @Volatile var failTombstone = false
        @Volatile var failGet = false
        @Volatile var blockPutAfterWrite = false
        /** Absolute put call number (1-based) to pause before writing; does not hold the store monitor. */
        @Volatile var blockPutNumber: Int? = null
        /** Absolute put call number (1-based) whose write persists and then throws (failed commit after memory update). */
        @Volatile var failPutAfterWriteNumber: Int? = null
        /** Absolute put call number (1-based) after whose write subsequent reads fail, simulating post-write I/O loss. */
        @Volatile var failGetAfterPutNumber: Int? = null
        val putEntered = CountDownLatch(1)
        val putWrittenEntered = CountDownLatch(1)
        val releasePut = CountDownLatch(1)
        val putNumberEntered = CountDownLatch(1)
        val releasePutNumber = CountDownLatch(1)
        val putNumberTimedOut = AtomicBoolean(false)
        val putCalls = AtomicInteger()
        val clearCalls = AtomicInteger()
        val tombstoneCalls = AtomicInteger()
        val putReleaseTimedOut = AtomicBoolean(false)
        @Synchronized override fun get(): String? {
            if (failGet) throw java.io.IOException("simulated secret read failure")
            return value
        }
        override fun put(json: String) {
            val call = putCalls.incrementAndGet()
            val blockBeforeWrite = synchronized(this) {
                if (blockPutNumber == call) {
                    blockPutNumber = null
                    true
                } else {
                    false
                }
            }
            if (blockBeforeWrite) {
                putNumberEntered.countDown()
                if (!releasePutNumber.await(60, TimeUnit.SECONDS)) putNumberTimedOut.set(true)
            }
            var blockAfterWrite = false
            var failAfterWrite = false
            synchronized(this) {
                if (blockNextPut) {
                    blockNextPut = false
                    putEntered.countDown()
                    if (!releasePut.await(15, TimeUnit.SECONDS)) putReleaseTimedOut.set(true)
                }
                value = json
                if (failGetAfterPutNumber == call) {
                    failGetAfterPutNumber = null
                    failGet = true
                }
                if (blockPutAfterWrite) {
                    blockPutAfterWrite = false
                    blockAfterWrite = true
                }
                if (failPutAfterWriteNumber == call) {
                    failPutAfterWriteNumber = null
                    failAfterWrite = true
                }
            }
            if (failAfterWrite) throw java.io.IOException("simulated commit failure after write")
            // Gate after the durable value update without holding the store monitor so a reconstructed client
            // can read the staged envelope while this write is still in flight.
            if (blockAfterWrite) {
                putWrittenEntered.countDown()
                if (!releasePut.await(15, TimeUnit.SECONDS)) putReleaseTimedOut.set(true)
            }
        }
        @Synchronized override fun clear() {
            clearCalls.incrementAndGet()
            if (failClear) throw java.io.IOException("simulated clear failure")
            value = null
        }
        @Synchronized override fun tombstone(): Boolean {
            tombstoneCalls.incrementAndGet()
            if (failTombstone) return false
            value = SECRET_STORE_TOMBSTONE
            return value == SECRET_STORE_TOMBSTONE
        }
        override fun close() = Unit
    }

    /** Plain non-provider SecretStore used to exercise ConnectClient's fallback identity lock (L1). */
    private class PlainSecretStore(var value: String? = null) : SecretStore {
        override fun get(): String? = value
        override fun put(json: String) { value = json }
        override fun clear() { value = null }
    }

    /** Distinct store wrapper instances sharing one durable backing and one transaction lock (models Android endpoint stores). */
    private class SharedEndpointSecretStore(
        private val backing: BlockingSecretStore,
        override val credentialTransactionLock: Any = backing,
    ) : DesktopSecretStore, CredentialTransactionLockProvider {
        override val isPersistent: Boolean = true
        override fun get(): String? = backing.get()
        override fun put(json: String) = backing.put(json)
        override fun clear() = backing.clear()
        override fun tombstone(): Boolean = backing.tombstone()
        override fun close() = Unit
    }

    private fun clientFor(
        broker: DesktopTestBroker,
        secrets: DesktopSecretStore,
        prefs: Prefs,
    ): ConnectClient = ConnectClient(
        http = HttpClient { install(WebSockets) },
        secrets = secrets,
        prefs = prefs,
        device = { DeviceInfo("pc", "windows", "model", "1.0") },
        urlProvider = { broker.url() },
        userAgent = "xMusic/test",
    )

    private fun offlineClient(
        secrets: SecretStore,
        prefs: Prefs,
        initMarkerInspected: (() -> Unit)? = null,
    ): ConnectClient = ConnectClient(
        http = HttpClient { install(WebSockets) },
        secrets = secrets,
        prefs = prefs,
        device = { DeviceInfo("pc", "windows", "model", "1.0") },
        urlProvider = { "ws://127.0.0.1:9/never-connected" },
        userAgent = "xMusic/test",
        onInitMarkerInspectedForTest = initMarkerInspected,
    )

    private fun credentialField(raw: String, field: String): String =
        ((Json.parseToJsonElement(raw) as JsonObject)[field] as JsonPrimitive).content

    private fun syntheticGoogleIdToken(sub: String): String {
        val payload = buildJsonObject {
            put("iss", "https://accounts.google.com")
            put("sub", sub)
            put("email", "marker@example.test")
        }.toString()
        val encodedPayload = Base64.getUrlEncoder().withoutPadding()
            .encodeToString(payload.toByteArray(Charsets.UTF_8))
        return "e30.$encodedPayload.sig"
    }

    private class EphemeralSigner {
        private val pair = java.security.KeyPairGenerator.getInstance("Ed25519").generateKeyPair()
        val publicHex: String = pair.public.encoded.takeLast(32).toByteArray().joinToString("") { "%02x".format(it) }

        fun sign(body: String): String {
            val signer = java.security.Signature.getInstance("Ed25519")
            signer.initSign(pair.private)
            signer.update(("xmusic-config-v1\n" + body).toByteArray(Charsets.UTF_8))
            return signer.sign().joinToString("") { "%02x".format(it) }
        }
    }

    private fun newBrokerClient(broker: DesktopTestBroker, prefs: MemoryPrefs = MemoryPrefs()): ConnectClient =
        ConnectClient(
            http = HttpClient { install(WebSockets) },
            secrets = InMemorySecretStore(),
            prefs = prefs,
            device = { DeviceInfo("pc", "windows", "model", "1.0") },
            urlProvider = { broker.url() },
            userAgent = "xMusic/test",
        )

    private suspend fun awaitSyncSession(client: ConnectClient, timeoutMs: Long = 5_000): ConnectClient.SyncSession {
        val ok = awaitTrue(timeoutMs) {
            val t = client.syncSession.value
            t != null && client.isCurrent(t) && client.ui.value.ready
        }
        assertTrue(ok, "sync session ticket was not published (ui=${client.ui.value})")
        return assertNotNull(client.syncSession.value)
    }

    private fun analyticsEvent(id: String): JsonObject = buildJsonObject {
        put("eventId", id)
        put("sessionId", "s1")
        put("createdUtcMs", 1_000L)
        put("type", "impression")
    }

    private fun prefsBucket(seq: Long, epoch: Long): JsonObject = buildJsonObject {
        put("schema_version", 1)
        put("seq", seq)
        put("erase_epoch", epoch)
        put("device_kind", "desktop")
        put("ref_utc_ms", 1_700_000_000_000L)
        put("global", buildJsonObject { put("rock", 0.5) })
        put("hours", buildJsonObject {})
        put("months", buildJsonObject {})
        put("impressions", buildJsonObject {})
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
    fun releaseDefaultsUseProductionBrokerWhileSmokeAndDevStayIsolated() {
        val empty = MemoryPrefs()
        // Release build: fresh profile defaults to the production broker and stays reachable for pairing.
        val release = DesktopConnectConfig.resolve(empty, emptyMap(), releaseMode = true)
        assertIs<DesktopConnectConfig.Configured>(release)
        assertEquals("wss://xmusic.milmanart.win/v1/ws", release.url)
        assertEquals(DesktopReleaseDefaults.RELEASE_CONNECT_BROKER_URL, release.url)
        assertEquals(DpapiSecretStore.endpointId(release.url), release.endpointId)

        val prevLang = Lang.current
        try {
            for (lang in listOf("ru", "en")) {
                Lang.set(lang)
                val state = assertIs<FeatureState.Unavailable>(connectCapabilityState(release, null, true))
                assertEquals(ReasonCode.SIGN_IN_REQUIRED, state.reasonCode)
                assertTrue(state.message.isNotBlank())
                assertFalse(state.message.contains("выключена", ignoreCase = true))
                assertFalse(state.message.contains("turned off", ignoreCase = true))
                // Dev/smoke disabled diagnostics must never advertise broker URLs or env/profile knobs in the UI.
                val disabled = assertIs<FeatureState.Unavailable>(
                    connectCapabilityState(DesktopConnectConfig.Disabled, null, false),
                )
                assertEquals(ReasonCode.DISABLED_BY_USER, disabled.reasonCode)
                assertFalse(disabled.message.contains("XMUSIC_CONNECT_URL"))
                assertFalse(disabled.message.contains("брокер", ignoreCase = true))
                assertFalse(disabled.message.contains("broker", ignoreCase = true))
                assertFalse(disabled.message.contains("профил", ignoreCase = true))
                assertFalse(disabled.message.contains("profile", ignoreCase = true))
            }
        } finally {
            Lang.set(prevLang)
        }

        // Dev/test runs without the release flag keep Connect disabled by default.
        assertIs<DesktopConnectConfig.Disabled>(DesktopConnectConfig.resolve(empty, emptyMap(), releaseMode = false))
        // Smoke always wins over release mode and environment overrides.
        assertIs<DesktopConnectConfig.Disabled>(
            DesktopConnectConfig.resolve(
                empty,
                mapOf(DesktopConnectConfig.ENV_URL to "wss://broker.example.test/v1/ws"),
                smokeMode = true,
                releaseMode = true,
            ),
        )

        // Explicit user disable is honored in release.
        assertIs<DesktopConnectConfig.Disabled>(
            DesktopConnectConfig.resolve(MemoryPrefs(mapOf("connect.enabled" to "0")), emptyMap(), releaseMode = true),
        )
        // Enabling without a custom URL in release falls back to the built-in production broker.
        val enabledOnly = DesktopConnectConfig.resolve(
            MemoryPrefs(mapOf("connect.enabled" to "1")),
            emptyMap(),
            releaseMode = true,
        )
        assertIs<DesktopConnectConfig.Configured>(enabledOnly)
        assertEquals(DesktopReleaseDefaults.RELEASE_CONNECT_BROKER_URL, enabledOnly.url)

        // Saved local/custom override wins over the release default; environment wins over saved/disabled prefs.
        val local = "ws://127.0.0.1:8095/v1/ws"
        val custom = DesktopConnectConfig.resolve(MemoryPrefs(mapOf("connect.url" to local)), emptyMap(), releaseMode = true)
        assertIs<DesktopConnectConfig.Configured>(custom)
        assertEquals(local, custom.url)
        val envUrl = "wss://env.example.test/v1/ws"
        val fromEnv = DesktopConnectConfig.resolve(
            MemoryPrefs(mapOf("connect.enabled" to "0", "connect.url" to local)),
            mapOf(DesktopConnectConfig.ENV_URL to envUrl),
            releaseMode = true,
        )
        assertIs<DesktopConnectConfig.Configured>(fromEnv)
        assertEquals(envUrl, fromEnv.url)

        // An explicit invalid override stays unusable instead of silently falling back to production.
        val bad = DesktopConnectConfig.resolve(
            MemoryPrefs(mapOf("connect.enabled" to "1", "connect.url" to "http://broker.example.test/v1/ws")),
            emptyMap(),
            releaseMode = true,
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
    fun connectSignOutWithFailingClearAndRealFilePrefsWriteFailureStaysUnlinked() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val prefsFile = dir.resolve("prefs.json")
            val prefs = FilePrefs(prefsFile)
            val token = """{"device_token":"tok-secret","account_id":"a1","device_id":"me"}"""
            class FailingClearStore(private var value: String?) : DesktopSecretStore {
                override val isPersistent: Boolean = true
                override fun get(): String? = value
                override fun put(json: String) { value = json }
                override fun clear() { throw java.io.IOException("locked") }
                override fun close() = Unit
            }
            val secrets = FailingClearStore(token)
            val endpoint = DpapiSecretStore.endpointId("wss://real-prefs.example.test/v1/ws")
            val pendingKey = "${CONNECT_SIGNOUT_PENDING_KEY_PREFIX}.$endpoint"
            fun client(p: FilePrefs, s: DesktopSecretStore): ConnectClient = ConnectClient(
                http = HttpClient { install(WebSockets) },
                secrets = s,
                prefs = p,
                device = { DeviceInfo("pc", "windows", "model", "1.0") },
                urlProvider = { "ws://127.0.0.1:9/never-connected" },
                userAgent = "xMusic/test",
                signOutPendingKey = pendingKey,
            )
            val c = client(prefs, secrets)
            try {
                assertTrue(c.ui.value.linked)
                prefs.writeFailureForTest = { true }
                c.signOut()
                assertTrue(c.ui.value.signOutPending)
                assertEquals(DESKTOP_SECRET_TOMBSTONE, secrets.get(), "failing clear must tombstone the secret")
                assertNull(prefs.get(pendingKey), "failed FilePrefs write must not be cached as a durable marker")
            } finally {
                c.close()
            }
            prefs.writeFailureForTest = null
            // Reload from disk: both the marker write failed and the old token was tombstoned.
            val reloaded = FilePrefs(prefsFile)
            val c2 = client(reloaded, secrets)
            try {
                assertFalse(c2.ui.value.linked, "tombstoned credential must never restore after restart")
                assertFalse(c2.ui.value.ready)
                // A healthy prefs store may now durably record the pending clear for the next retry.
                assertEquals("1", reloaded.get(pendingKey))
            } finally {
                c2.close()
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun pairSignOutRacingSuccessfulAuthResponseLeavesFreshClientUnlinked() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs()
            val client = clientFor(broker, secrets, prefs)
            try {
                secrets.blockNextPut = true
                val pair = async(Dispatchers.Default) { client.pair("123456") }
                assertTrue(secrets.putEntered.await(15, TimeUnit.SECONDS), "successful auth must reach credential commit")
                assertTrue(broker.receivedMessages("auth.pair").isNotEmpty(), "local broker must have answered auth.pair")
                val signOut = async(Dispatchers.Default) { client.signOut() }
                // signOut cancels the pending auth result before waiting for the serialized credential lock.
                val pairResult = withTimeout(10_000) { pair.await() }
                assertTrue(pairResult.isFailure, "cancelled pairing must fail")
                secrets.releasePut.countDown()
                withTimeout(15_000) { signOut.await() }

                assertTrue(secrets.putCalls.get() >= 1, "successful auth response reached the commit path")
                assertTrue(secrets.clearCalls.get() >= 1, "cancelled commit must roll the secret back")
                assertNull(secrets.get(), "sign-out racing a successful auth must leave no persisted credential")
                assertEquals("1", prefs.get("connect.manual.unlink"))
                assertFalse(client.ui.value.linked)
                assertFalse(client.ui.value.signOutPending)
                assertFalse(client.ui.value.connected)
                assertFalse(client.ui.value.ready)
                assertNull(client.ui.value.error)
                assertNull(prefs.get("connect.signout.pending"))
                assertFalse(secrets.putReleaseTimedOut.get(), "credential put gate must be released by the test thread")
            } finally {
                secrets.releasePut.countDown()
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertFalse(fresh.ui.value.linked, "fresh client must not reconstruct a cancelled login")
                assertFalse(fresh.ui.value.ready)
                assertNull(secrets.get())
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun googleSignInPersistsSubjectAndManualUnlinkInSerializedCredentialCommit() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = InMemorySecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            try {
                val result = client.signInGoogle(syntheticGoogleIdToken("google-sub-marker-1"), "challenge-1")
                assertTrue(result.isSuccess, "Google auth failed: ${result.exceptionOrNull()}")
                assertTrue(broker.receivedMessages("auth.google").isNotEmpty())
                val persisted = assertNotNull(secrets.get())
                assertTrue("\"google_sub\":\"google-sub-marker-1\"" in persisted)
                assertNull(prefs.get("connect.manual.unlink"), "Google login clears manual unlink in the same commit")
                assertTrue(awaitTrue { client.ui.value.linked && client.ui.value.ready })
            } finally {
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertTrue(fresh.ui.value.linked, "fresh client must reconstruct persisted Google login")
                val persisted = assertNotNull(secrets.get())
                assertTrue("\"google_sub\":\"google-sub-marker-1\"" in persisted)
                fresh.start()
                assertTrue(awaitTrue { fresh.ui.value.ready }, "reconstructed client should reconnect with saved token")
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun googleSignOutRacingSuccessfulAuthResponseLeavesFreshClientUnlinked() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            try {
                secrets.blockNextPut = true
                val auth = async(Dispatchers.Default) {
                    client.signInGoogle(syntheticGoogleIdToken("google-sub-race"), "challenge-race")
                }
                assertTrue(secrets.putEntered.await(15, TimeUnit.SECONDS), "Google auth must reach credential commit")
                assertTrue(broker.receivedMessages("auth.google").isNotEmpty())
                val signOut = async(Dispatchers.Default) { client.signOut() }
                val authResult = withTimeout(10_000) { auth.await() }
                assertTrue(authResult.isFailure, "cancelled Google auth must fail")
                secrets.releasePut.countDown()
                withTimeout(15_000) { signOut.await() }

                assertTrue(secrets.putCalls.get() >= 1, "successful Google auth response reached the commit path")
                assertTrue(secrets.clearCalls.get() >= 1, "cancelled Google commit must roll the secret back")
                assertNull(secrets.get(), "sign-out must clear Google credentials committed by the race")
                assertEquals("1", prefs.get("connect.manual.unlink"))
                assertFalse(client.ui.value.linked)
                assertFalse(client.ui.value.signOutPending)
                assertFalse(client.ui.value.connected)
                assertFalse(client.ui.value.ready)
                assertNull(client.ui.value.error)
                assertNull(prefs.get("connect.signout.pending"))
                assertFalse(secrets.putReleaseTimedOut.get(), "credential put gate must be released by the test thread")
            } finally {
                secrets.releasePut.countDown()
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertFalse(fresh.ui.value.linked, "fresh client must not restore cancelled Google login")
                assertNull(secrets.get())
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun pairSignOutBeforeBrokerReplySkipsCredentialPutAndFreshClientIsUnlinked() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs()
            val client = clientFor(broker, secrets, prefs)
            val gate = broker.gateNextAuthReply("auth.pair")
            val teardown = CompletableDeferred<Long>()
            client.onSessionTeardown = { gen -> if (teardown.isActive) teardown.complete(gen) }
            try {
                val pair = async(Dispatchers.Default) { client.pair("123456") }
                assertTrue(gate.awaitEntered(15_000), "broker must hold auth.pair reply before storeCreds")
                assertTrue(broker.receivedMessages("auth.pair").isNotEmpty())
                withTimeout(15_000) { client.signOut() }
                assertEquals("1", prefs.get("connect.manual.unlink"), "signOut marks manual unlink before reply")
                assertTrue(gate.releaseAndAwaitFinished(15_000), "auth.pair gate must finish released")
                val pairResult = withTimeout(15_000) { pair.await() }
                assertTrue(pairResult.isFailure, "pairing cancelled before broker reply must fail")
                withTimeout(10_000) { teardown.await() }
                assertTrue(awaitTrue(10_000) { broker.liveConnections() == 0 }, "gated auth socket must tear down")

                assertEquals(0, secrets.putCalls.get(), "signOut before broker reply must skip secrets.put")
                assertNull(secrets.get(), "no credential may be persisted")
                assertEquals("1", prefs.get("connect.manual.unlink"))
                assertNull(client.ui.value.error, "signOut error state must not be polluted by the late reply")
                assertFalse(client.ui.value.linked)
                assertFalse(client.ui.value.connected)
                assertFalse(client.ui.value.ready)
                assertFalse(client.ui.value.signOutPending)
                assertNull(prefs.get("connect.signout.pending"))
            } finally {
                gate.release()
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertFalse(fresh.ui.value.linked, "fresh client must not restore a pre-reply cancelled pairing")
                assertFalse(fresh.ui.value.ready)
                assertNull(secrets.get())
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun googleSignOutBeforeBrokerReplySkipsCredentialPutAndFreshClientIsUnlinked() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs()
            val client = clientFor(broker, secrets, prefs)
            val gate = broker.gateNextAuthReply("auth.google")
            val teardown = CompletableDeferred<Long>()
            client.onSessionTeardown = { gen -> if (teardown.isActive) teardown.complete(gen) }
            try {
                val auth = async(Dispatchers.Default) {
                    client.signInGoogle(syntheticGoogleIdToken("google-sub-late-reply"), "challenge-late")
                }
                assertTrue(gate.awaitEntered(15_000), "broker must hold auth.google reply before storeCreds")
                assertTrue(broker.receivedMessages("auth.google").isNotEmpty())
                withTimeout(15_000) { client.signOut() }
                assertEquals("1", prefs.get("connect.manual.unlink"), "signOut marks manual unlink before reply")
                assertTrue(gate.releaseAndAwaitFinished(15_000), "auth.google gate must finish released")
                val authResult = withTimeout(15_000) { auth.await() }
                assertTrue(authResult.isFailure, "Google auth cancelled before broker reply must fail")
                withTimeout(10_000) { teardown.await() }
                assertTrue(awaitTrue(10_000) { broker.liveConnections() == 0 }, "gated auth socket must tear down")

                assertEquals(0, secrets.putCalls.get(), "signOut before broker reply must skip secrets.put")
                assertNull(secrets.get(), "no Google credential may be persisted")
                assertEquals("1", prefs.get("connect.manual.unlink"), "manual unlink must stay set")
                assertNull(client.ui.value.error, "signOut error state must not be polluted by the late reply")
                assertFalse(client.ui.value.linked)
                assertFalse(client.ui.value.connected)
                assertFalse(client.ui.value.ready)
                assertFalse(client.ui.value.signOutPending)
                assertNull(prefs.get("connect.signout.pending"))
            } finally {
                gate.release()
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertFalse(fresh.ui.value.linked, "fresh client must not restore pre-reply cancelled Google auth")
                assertFalse(fresh.ui.value.ready)
                assertNull(secrets.get())
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun pairCancellationDuringCredentialPutRollsBackAndFreshClientIsUnlinked() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            try {
                secrets.blockNextPut = true
                val pair = async(Dispatchers.Default) { client.pair("123456") }
                assertTrue(secrets.putEntered.await(15, TimeUnit.SECONDS), "pairing must reach credential put")
                assertTrue(broker.receivedMessages("auth.pair").isNotEmpty())
                pair.cancelAndJoin()
                secrets.releasePut.countDown()
                assertTrue(
                    awaitTrue(10_000) { secrets.clearCalls.get() >= 1 },
                    "cancelled auth must roll back persisted credentials after put returns",
                )

                assertEquals(1, secrets.putCalls.get())
                assertNull(secrets.get(), "rolled-back credential must not remain on disk")
                assertEquals("1", prefs.get("connect.manual.unlink"), "cancelled pairing must not touch manual unlink")
                assertTrue(
                    awaitTrue(5_000) { !client.ui.value.linked && !client.ui.value.connected && !client.ui.value.ready },
                    "cancelled auth session must tear down after rollback",
                )
                assertNull(client.ui.value.error)
                assertFalse(client.ui.value.signOutPending)
                assertFalse(secrets.putReleaseTimedOut.get(), "credential put gate must be released by the test thread")
            } finally {
                secrets.releasePut.countDown()
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertFalse(fresh.ui.value.linked, "fresh client must not restore a rolled-back pairing")
                assertNull(secrets.get())
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun googleCancellationDuringCredentialPutRollsBackAndFreshClientIsUnlinked() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            try {
                secrets.blockNextPut = true
                val auth = async(Dispatchers.Default) {
                    client.signInGoogle(syntheticGoogleIdToken("google-sub-cancelled-put"), "challenge-put")
                }
                assertTrue(secrets.putEntered.await(15, TimeUnit.SECONDS), "Google auth must reach credential put")
                assertTrue(broker.receivedMessages("auth.google").isNotEmpty())
                auth.cancelAndJoin()
                secrets.releasePut.countDown()
                assertTrue(
                    awaitTrue(10_000) { secrets.clearCalls.get() >= 1 },
                    "cancelled Google auth must roll back persisted credentials after put returns",
                )

                assertEquals(1, secrets.putCalls.get())
                assertNull(secrets.get(), "rolled-back Google credential must not remain on disk")
                assertEquals("1", prefs.get("connect.manual.unlink"), "cancelled Google auth must not clear manual unlink")
                assertTrue(
                    awaitTrue(5_000) { !client.ui.value.linked && !client.ui.value.connected && !client.ui.value.ready },
                    "cancelled Google auth session must tear down after rollback",
                )
                assertNull(client.ui.value.error)
                assertFalse(client.ui.value.signOutPending)
                assertFalse(secrets.putReleaseTimedOut.get(), "credential put gate must be released by the test thread")
            } finally {
                secrets.releasePut.countDown()
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertFalse(fresh.ui.value.linked, "fresh client must not restore rolled-back Google auth")
                assertNull(secrets.get())
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun savedTokenReconnectCannotRepersistAfterOfflineSignOut() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val saved = """{"device_token":"tok-secret","account_id":"a1","device_id":"me"}"""
            val secrets = BlockingSecretStore(saved)
            val prefs = MemoryPrefs()
            val urlEntered = CountDownLatch(1)
            val releaseUrl = CountDownLatch(1)
            val urlReleaseTimedOut = AtomicBoolean(false)
            val idle = CountDownLatch(1)
            val client = ConnectClient(
                http = HttpClient { install(WebSockets) },
                secrets = secrets,
                prefs = prefs,
                device = { DeviceInfo("pc", "windows", "model", "1.0") },
                urlProvider = {
                    urlEntered.countDown()
                    if (!releaseUrl.await(15, TimeUnit.SECONDS)) urlReleaseTimedOut.set(true)
                    broker.url()
                },
                userAgent = "xMusic/test",
            )
            client.onLoopWaitingForWork = { idle.countDown() }
            try {
                client.start()
                assertTrue(urlEntered.await(15, TimeUnit.SECONDS), "reconnect must capture saved token then block URL resolution")
                withTimeout(15_000) { client.signOut() }
                assertEquals("1", prefs.get("connect.manual.unlink"), "offline signOut sets manual unlink")
                releaseUrl.countDown()
                assertTrue(idle.await(15, TimeUnit.SECONDS), "loop must settle without token after stale reconnect abort")
                assertEquals(0, secrets.putCalls.get(), "stale reconnect must never write credentials")
                assertNull(secrets.get(), "offline sign-out must stay deleted")
                assertEquals(0, broker.connections.get(), "stale reconnect must not open a socket")
                assertNull(client.ui.value.error, "stale reconnect must not pollute UI error")
                assertFalse(client.ui.value.linked)
                assertFalse(client.ui.value.connected)
                assertFalse(client.ui.value.ready)
                assertFalse(client.ui.value.signOutPending)
                assertEquals("1", prefs.get("connect.manual.unlink"))
                assertFalse(urlReleaseTimedOut.get(), "URL resolution rendezvous must be released")
            } finally {
                releaseUrl.countDown()
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertFalse(fresh.ui.value.linked, "fresh client must stay unlinked after offline sign-out")
                assertNull(secrets.get())
                assertEquals("1", prefs.get("connect.manual.unlink"))
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun pairCancelDuringGatedHelloLeavesNoCredentialOrLinkedUi() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            val helloGate = broker.gateNextReply("hello")
            val teardown = CompletableDeferred<Long>()
            client.onSessionTeardown = { gen -> if (teardown.isActive) teardown.complete(gen) }
            try {
                val pair = async(Dispatchers.Default) { client.pair("123456") }
                assertTrue(helloGate.awaitEntered(15_000), "pairing must reach gated hello")
                assertTrue(broker.receivedMessages("auth.pair").isNotEmpty())
                assertEquals(0, secrets.putCalls.get(), "candidate credentials must stay in memory until terminal commit")
                assertNull(secrets.get(), "gated hello must not overwrite the active credential store")
                assertFalse(client.ui.value.linked, "uncommitted credentials must not link UI")
                pair.cancelAndJoin()
                // Reconstruct immediately while hello is still blocked: a killed cancelled process must stay unlinked.
                val duringGate = clientFor(broker, secrets, prefs)
                try {
                    assertFalse(duringGate.ui.value.linked, "cancelled hello must not become restart-restorable")
                    assertNull(secrets.get())
                    assertEquals("1", prefs.get("connect.manual.unlink"))
                } finally {
                    duringGate.close()
                }
                assertTrue(helloGate.releaseAndAwaitFinished(15_000), "hello gate must finish released")
                withTimeout(10_000) { teardown.await() }
                assertEquals(0, secrets.putCalls.get(), "cancelled hello must never write a credential")
                assertEquals(0, secrets.clearCalls.get(), "nothing was written, so no destructive rollback is needed")
                assertNull(secrets.get())
                assertEquals("1", prefs.get("connect.manual.unlink"))
                assertNull(client.ui.value.error)
                assertFalse(client.ui.value.linked)
                assertFalse(client.ui.value.connected)
                assertFalse(client.ui.value.ready)
                assertFalse(client.ui.value.signOutPending)
            } finally {
                helloGate.release()
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertFalse(fresh.ui.value.linked)
                assertNull(secrets.get())
                assertEquals("1", prefs.get("connect.manual.unlink"))
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun googleCancelDuringGatedHelloLeavesNoCredentialOrLinkedUi() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            val helloGate = broker.gateNextReply("hello")
            val teardown = CompletableDeferred<Long>()
            client.onSessionTeardown = { gen -> if (teardown.isActive) teardown.complete(gen) }
            try {
                val auth = async(Dispatchers.Default) {
                    client.signInGoogle(syntheticGoogleIdToken("google-sub-gated-hello"), "challenge-hello")
                }
                assertTrue(helloGate.awaitEntered(15_000), "Google auth must reach gated hello")
                assertTrue(broker.receivedMessages("auth.google").isNotEmpty())
                assertEquals(0, secrets.putCalls.get(), "Google credentials must stay in memory until terminal commit")
                assertNull(secrets.get())
                assertFalse(client.ui.value.linked, "uncommitted Google credentials must not link UI")
                auth.cancelAndJoin()
                val duringGate = clientFor(broker, secrets, prefs)
                try {
                    assertFalse(duringGate.ui.value.linked, "cancelled Google hello must not become restart-restorable")
                    assertNull(secrets.get())
                    assertEquals("1", prefs.get("connect.manual.unlink"))
                } finally {
                    duringGate.close()
                }
                assertTrue(helloGate.releaseAndAwaitFinished(15_000), "hello gate must finish released")
                withTimeout(10_000) { teardown.await() }
                assertEquals(0, secrets.putCalls.get(), "cancelled Google hello must never write a credential")
                assertEquals(0, secrets.clearCalls.get())
                assertNull(secrets.get())
                assertEquals("1", prefs.get("connect.manual.unlink"))
                assertNull(client.ui.value.error)
                assertFalse(client.ui.value.linked)
                assertFalse(client.ui.value.connected)
                assertFalse(client.ui.value.ready)
                assertFalse(client.ui.value.signOutPending)
            } finally {
                helloGate.release()
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertFalse(fresh.ui.value.linked)
                assertNull(secrets.get())
                assertEquals("1", prefs.get("connect.manual.unlink"))
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun gatedHelloCancellationNeverTouchesPreviousCredentialOrCallsDestructiveRollback() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val previous = """{"device_token":"tok-prev","account_id":"a1","device_id":"me"}"""
            val secrets = BlockingSecretStore(previous).apply {
                failClear = true
                failTombstone = true
            }
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            assertTrue(client.ui.value.linked)
            broker.nextIdentity("a2", "me2", "tok-replacement")
            val helloGate = broker.gateNextReply("hello")
            val teardown = CompletableDeferred<Long>()
            client.onSessionTeardown = { gen -> if (teardown.isActive) teardown.complete(gen) }
            try {
                val pair = async(Dispatchers.Default) { client.pair("654321") }
                assertTrue(helloGate.awaitEntered(15_000), "replacement must reach gated hello")
                assertEquals(0, secrets.putCalls.get(), "replacement candidate must stay in memory before terminal commit")
                assertEquals(previous, secrets.get(), "active replacement must not overwrite the prior credential")
                assertNull(client.ui.value.error)
                pair.cancelAndJoin()
                val duringGate = clientFor(broker, secrets, prefs)
                try {
                    assertTrue(duringGate.ui.value.linked, "prior valid login must remain restart-restorable")
                    assertEquals(previous, secrets.get())
                } finally {
                    duringGate.close()
                }
                assertTrue(helloGate.releaseAndAwaitFinished(15_000))
                withTimeout(10_000) { teardown.await() }
                assertEquals(0, secrets.putCalls.get())
                assertEquals(0, secrets.clearCalls.get())
                assertEquals(0, secrets.tombstoneCalls.get())
                assertEquals(previous, secrets.get())
                assertEquals("1", prefs.get("connect.manual.unlink"))
                assertFalse(client.ui.value.signOutPending)
                assertNull(client.ui.value.error)
            } finally {
                helloGate.release()
                client.close()
            }
            secrets.failClear = false
            secrets.failTombstone = false
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertTrue(fresh.ui.value.linked)
                assertEquals(previous, secrets.get())
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun cancellationRollbackFailureRecordsDurableRecovery() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore().apply {
                failClear = true
                failTombstone = true
            }
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            try {
                secrets.blockNextPut = true
                val pair = async(Dispatchers.Default) { client.pair("123456") }
                assertTrue(secrets.putEntered.await(15, TimeUnit.SECONDS), "pairing must reach serialized commit put")
                assertTrue(broker.receivedMessages("auth.pair").isNotEmpty())
                pair.cancelAndJoin()
                secrets.releasePut.countDown()
                assertTrue(
                    awaitTrue(10_000) { secrets.clearCalls.get() >= 1 && secrets.tombstoneCalls.get() >= 1 },
                    "failed rollback must attempt clear and tombstone",
                )
                assertTrue(
                    awaitTrue(5_000) {
                        !client.ui.value.linked && !client.ui.value.connected && !client.ui.value.ready &&
                            client.ui.value.signOutPending
                    },
                    "failed rollback must leave fail-closed UI",
                )
                assertEquals("1", prefs.get("connect.signout.pending"), "failed rollback must durably record recovery")
                assertEquals("1", prefs.get("connect.manual.unlink"))
                assertNull(client.ui.value.error)
                assertNotNull(secrets.get(), "both clear and tombstone failures leave the store blob for retry")
                assertFalse(secrets.putReleaseTimedOut.get(), "credential put gate must be released by the test thread")
            } finally {
                secrets.releasePut.countDown()
                client.close()
            }
            // Fresh client sees the durable pending marker and stays fail-closed even while the store still fails.
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertFalse(fresh.ui.value.linked)
                assertTrue(fresh.ui.value.signOutPending)
                assertEquals("1", prefs.get("connect.signout.pending"))
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun cancellationRollbackTombstoneFailureAndDeletionFailureAreHandled() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore().apply {
                failClear = true
                failTombstone = false
            }
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            try {
                secrets.blockNextPut = true
                val pair = async(Dispatchers.Default) { client.pair("123456") }
                assertTrue(secrets.putEntered.await(15, TimeUnit.SECONDS))
                pair.cancelAndJoin()
                secrets.releasePut.countDown()
                assertTrue(awaitTrue(10_000) { secrets.tombstoneCalls.get() >= 1 })
                assertTrue(awaitTrue(5_000) { client.ui.value.signOutPending && !client.ui.value.linked })
                assertEquals(SECRET_STORE_TOMBSTONE, secrets.get(), "tombstone fallback must invalidate the replacement")
                assertEquals("1", prefs.get("connect.signout.pending"))
                assertFalse(secrets.putReleaseTimedOut.get(), "credential put gate must be released by the test thread")
            } finally {
                secrets.releasePut.countDown()
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertFalse(fresh.ui.value.linked)
                assertTrue(fresh.ui.value.signOutPending)
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun failedReplacementPreservesPriorValidCredentialsAndManualUnlink() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = InMemorySecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            val teardowns = AtomicInteger()
            client.onSessionTeardown = { teardowns.incrementAndGet() }
            var previous: String? = null
            try {
                assertTrue(client.pair("123456").isSuccess)
                assertTrue(awaitTrue { client.ui.value.linked && client.ui.value.ready })
                previous = assertNotNull(secrets.get())
                broker.nextIdentity("a2", "me2", "tok-replacement-distinct")
                val helloGate = broker.gateNextReply("hello")
                try {
                    val replacement = async(Dispatchers.Default) { client.pair("654321") }
                    assertTrue(helloGate.awaitEntered(15_000), "replacement must reach gated hello")
                    assertEquals(previous, secrets.get(), "distinct replacement must not be written before terminal commit")
                    replacement.cancelAndJoin()
                    val reconstructDuringGate = clientFor(broker, secrets, prefs)
                    try {
                        assertTrue(reconstructDuringGate.ui.value.linked, "prior login reconstructs while replacement is cancelled")
                        assertEquals(previous, secrets.get())
                    } finally {
                        reconstructDuringGate.close()
                    }
                    assertTrue(helloGate.releaseAndAwaitFinished(15_000))
                    assertTrue(awaitTrue(10_000) { teardowns.get() >= 2 }, "replacement session must finish teardown")
                } finally {
                    helloGate.release()
                }
                assertEquals(previous, secrets.get(), "prior valid credential must be preserved on failed replacement")
                assertEquals("1", prefs.get("connect.manual.unlink"), "manual unlink must be preserved")
                assertTrue(client.ui.value.linked, "prior in-memory login must not be cleared by failed replacement")
                assertNull(client.ui.value.error)
            } finally {
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertTrue(fresh.ui.value.linked)
                assertEquals(previous, secrets.get())
                assertEquals("1", prefs.get("connect.manual.unlink"))
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun failedPreviousSecretReadPreservesPriorLoginWithoutWriteOrClear() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val previous = """{"device_token":"tok-prev-secret","account_id":"a1","device_id":"me"}"""
            val secrets = BlockingSecretStore(previous)
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            assertTrue(client.ui.value.linked, "saved prior login loads before the failing auth")
            broker.nextIdentity("a2", "me2", "tok-new-secret")
            secrets.failGet = true
            try {
                val result = withTimeout(15_000) { client.pair("654321") }
                assertTrue(result.isFailure, "auth must fail closed when the prior credential cannot be read")
                assertEquals("secret_read_failed", (result.exceptionOrNull() as? ConnectException)?.code)
                assertEquals(0, secrets.putCalls.get(), "failed previous-secret read must not overwrite the store")
                assertEquals(0, secrets.clearCalls.get(), "failed previous-secret read must not delete the prior login")
                assertTrue(client.ui.value.linked, "prior in-memory login remains linked")
            } finally {
                secrets.failGet = false
            }
            try {
                assertEquals(previous, secrets.get(), "prior stored credential must be untouched")
                val fresh = clientFor(broker, secrets, prefs)
                try {
                    assertTrue(fresh.ui.value.linked, "prior login must remain restart-restorable")
                    assertEquals(previous, secrets.get())
                } finally {
                    fresh.close()
                }
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun cancelImmediatelyAfterPendingAuthPublicationNeverPersistsOrConnects() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val published = CountDownLatch(1)
            val releasePublished = CountDownLatch(1)
            val releaseUrl = CountDownLatch(1)
            val publishTimedOut = AtomicBoolean(false)
            val urlTimedOut = AtomicBoolean(false)
            val idle = CountDownLatch(1)
            val client = ConnectClient(
                http = HttpClient { install(WebSockets) },
                secrets = secrets,
                prefs = prefs,
                device = { DeviceInfo("pc", "windows", "model", "1.0") },
                urlProvider = {
                    if (!releaseUrl.await(15, TimeUnit.SECONDS)) urlTimedOut.set(true)
                    broker.url()
                },
                userAgent = "xMusic/test",
            )
            client.onLoopWaitingForWork = { idle.countDown() }
            client.onPendingAuthPublished = {
                published.countDown()
                if (!releasePublished.await(15, TimeUnit.SECONDS)) publishTimedOut.set(true)
            }
            try {
                val pair = async(Dispatchers.Default) { client.pair("123456") }
                assertTrue(published.await(15, TimeUnit.SECONDS), "pending auth must be published before the gate")
                pair.cancel()
                releasePublished.countDown()
                val outcome = withTimeoutOrNull(15_000) { runCatching { pair.await() } }
                assertNotNull(outcome, "cancelled pair must finish")
                assertTrue(outcome.isFailure, "cancelled pair must fail")
                releaseUrl.countDown()
                assertTrue(idle.await(15, TimeUnit.SECONDS), "loop settles idle without observing the cancelled auth")
                assertEquals(0, secrets.putCalls.get(), "cancellation right after publication must never write")
                assertEquals(0, secrets.clearCalls.get())
                assertNull(secrets.get())
                assertEquals(0, broker.connections.get(), "cancelled pending auth must not open a socket")
                assertFalse(client.ui.value.linked)
                assertFalse(client.ui.value.connected)
                assertFalse(client.ui.value.ready)
                assertNull(client.ui.value.error)
                assertEquals("1", prefs.get("connect.manual.unlink"))
                assertFalse(publishTimedOut.get(), "publication rendezvous must be released")
                assertFalse(urlTimedOut.get(), "URL rendezvous must be released")
            } finally {
                releasePublished.countDown()
                releaseUrl.countDown()
                client.close()
            }
        }
    }

    @Test
    fun sessionPushesDuringClockSyncAreBufferedAppliedAfterWelcomeAndPreserveNewerRevisions() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            fun stateJson(rev: Int, track: String) = buildJsonObject {
                put("rev", rev)
                put("active_device_id", "me")
                put("track_id", track)
                put("queue_ver", rev)
            }
            fun queueJson(ver: Int, context: String) = buildJsonObject {
                put("ver", ver)
                put("context", context)
                put("items", kotlinx.serialization.json.JsonArray(emptyList()))
            }
            broker.welcomeState = stateJson(1, "welcome-track")
            broker.welcomeQueue = queueJson(1, "welcome-queue")
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            val prefsPushes = AtomicInteger()
            val cmds = AtomicInteger()
            val prefsReadyAtDelivery = AtomicBoolean(false)
            client.onPrefsState = {
                prefsPushes.incrementAndGet()
                prefsReadyAtDelivery.set(client.ui.value.ready)
            }
            client.onCmd = { _, _ -> cmds.incrementAndGet(); true }
            val timeGate = broker.gateNextReply("time")
            try {
                val pair = async(Dispatchers.Default) { client.pair("123456") }
                assertTrue(timeGate.awaitEntered(15_000), "pairing must reach the first clock exchange")
                broker.pushRaw(buildJsonObject {
                    put("t", "state")
                    put("state", stateJson(2, "newer-track"))
                })
                broker.pushRaw(buildJsonObject {
                    put("t", "queue")
                    put("queue", queueJson(2, "newer-queue"))
                })
                broker.pushRaw(buildJsonObject { put("t", "prefs.state"); put("schema_version", 1) })
                broker.pushRaw(buildJsonObject {
                    put("t", "cmd")
                    put("id", "cmd-1")
                    put("from", "d_phone")
                    put("action", "play")
                    put("args", JsonObject(emptyMap()))
                })
                assertTrue(timeGate.releaseAndAwaitFinished(15_000), "time gate must finish released")
                val result = withTimeout(15_000) { pair.await() }
                assertTrue(result.isSuccess, "pairing should commit: ${result.exceptionOrNull()}")
                assertTrue(
                    awaitTrue(5_000) {
                        client.state.value.rev == 2 && client.state.value.trackId == "newer-track" &&
                            client.queue.value.ver == 2 && client.queue.value.context == "newer-queue" &&
                            prefsPushes.get() == 1 && cmds.get() == 1
                    },
                    "buffered pushes must replay after welcome and preserve newer revisions: " +
                        "state=${client.state.value} queue=${client.queue.value} prefs=${prefsPushes.get()} cmds=${cmds.get()}",
                )
                assertTrue(prefsReadyAtDelivery.get(), "buffered preference push must execute only after auth commit")
            } finally {
                timeGate.release()
                client.close()
            }
        }
    }

    @Test
    fun sessionPushesDuringClockSyncAreDiscardedOnCancellationWithZeroSideEffects() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            fun stateJson(rev: Int, track: String) = buildJsonObject {
                put("rev", rev)
                put("active_device_id", "me")
                put("track_id", track)
                put("queue_ver", rev)
            }
            fun queueJson(ver: Int, context: String) = buildJsonObject {
                put("ver", ver)
                put("context", context)
                put("items", kotlinx.serialization.json.JsonArray(emptyList()))
            }
            broker.welcomeState = stateJson(1, "welcome-track")
            broker.welcomeQueue = queueJson(1, "welcome-queue")
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            val prefsPushes = AtomicInteger()
            val cmds = AtomicInteger()
            client.onPrefsState = { prefsPushes.incrementAndGet() }
            client.onCmd = { _, _ -> cmds.incrementAndGet(); true }
            val teardown = CompletableDeferred<Long>()
            client.onSessionTeardown = { gen -> if (teardown.isActive) teardown.complete(gen) }
            val timeGate = broker.gateNextReply("time")
            try {
                val pair = async(Dispatchers.Default) { client.pair("123456") }
                assertTrue(timeGate.awaitEntered(15_000), "pairing must reach the first clock exchange")
                broker.pushRaw(buildJsonObject { put("t", "state"); put("state", stateJson(2, "newer-track")) })
                broker.pushRaw(buildJsonObject { put("t", "queue"); put("queue", queueJson(2, "newer-queue")) })
                broker.pushRaw(buildJsonObject { put("t", "prefs.state"); put("schema_version", 1) })
                broker.pushRaw(buildJsonObject {
                    put("t", "cmd")
                    put("id", "cmd-1")
                    put("from", "d_phone")
                    put("action", "play")
                    put("args", JsonObject(emptyMap()))
                })
                pair.cancelAndJoin()
                assertTrue(timeGate.releaseAndAwaitFinished(15_000), "time gate must finish released")
                withTimeout(10_000) { teardown.await() }
                assertEquals(0, client.state.value.rev, "cancelled attempt must not apply pushed state")
                assertNull(client.state.value.trackId)
                assertEquals(0, client.queue.value.ver, "cancelled attempt must not apply pushed queue")
                assertNull(client.queue.value.context)
                assertEquals(0, prefsPushes.get(), "cancelled attempt must not execute preference pushes")
                assertEquals(0, cmds.get(), "cancelled attempt must not execute commands")
                assertEquals(0, secrets.putCalls.get(), "cancelled attempt must not persist credentials")
                assertNull(secrets.get())
                assertEquals("1", prefs.get("connect.manual.unlink"))
                assertFalse(client.ui.value.linked)
                assertFalse(client.ui.value.ready)
            } finally {
                timeGate.release()
                client.close()
            }
        }
    }

    @Test
    fun staleExpectedAuthorizationGenerationRejectsGoogleWithoutRestoringUnlink() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            try {
                val capturedGeneration = client.authorizationGeneration()
                withTimeout(15_000) { client.signOut() }
                assertEquals("1", prefs.get("connect.manual.unlink"))
                val result = withTimeout(15_000) {
                    client.signInGoogle(
                        syntheticGoogleIdToken("google-sub-stale-generation"),
                        "challenge-stale",
                        expectedAuthGeneration = capturedGeneration,
                    )
                }
                assertTrue(result.isFailure, "stale pre-sign-out generation must never authenticate")
                assertEquals("signed_out", (result.exceptionOrNull() as? ConnectException)?.code)
                assertEquals(0, secrets.putCalls.get(), "rejected stale generation must not write credentials")
                assertNull(secrets.get())
                assertEquals("1", prefs.get("connect.manual.unlink"), "manual unlink must be preserved")
                assertTrue(broker.receivedMessages("auth.google").isEmpty(), "stale OAuth must not reach the broker")
                assertFalse(client.ui.value.linked)
            } finally {
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertFalse(fresh.ui.value.linked)
                assertNull(secrets.get())
                assertEquals("1", prefs.get("connect.manual.unlink"))
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun googleSignOutWhileHelloBlockedLeavesFreshClientUnlinkedAndManualUnlink() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            val generation = client.authorizationGeneration()
            val helloGate = broker.gateNextReply("hello")
            val teardown = CompletableDeferred<Long>()
            client.onSessionTeardown = { gen -> if (teardown.isActive) teardown.complete(gen) }
            try {
                val auth = async(Dispatchers.Default) {
                    client.signInGoogle(
                        syntheticGoogleIdToken("google-sub-signout-hello"),
                        "challenge-signout-hello",
                        expectedAuthGeneration = generation,
                    )
                }
                assertTrue(helloGate.awaitEntered(15_000), "Google auth must reach gated hello")
                assertEquals(0, secrets.putCalls.get(), "gated hello must not persist candidate credentials")
                assertEquals("1", prefs.get("connect.manual.unlink"))
                val signOut = async(Dispatchers.Default) { client.signOut() }
                val authResult = withTimeout(15_000) { auth.await() }
                assertTrue(authResult.isFailure, "signed-out Google auth must fail")
                assertTrue(helloGate.releaseAndAwaitFinished(15_000), "hello gate must finish released")
                withTimeout(15_000) { signOut.await() }
                withTimeout(10_000) { teardown.await() }
                assertEquals(0, secrets.putCalls.get())
                assertNull(secrets.get())
                assertEquals("1", prefs.get("connect.manual.unlink"), "manual unlink must remain set")
                assertNull(client.ui.value.error)
                assertFalse(client.ui.value.linked)
                assertFalse(client.ui.value.ready)
            } finally {
                helloGate.release()
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertFalse(fresh.ui.value.linked)
                assertNull(secrets.get())
                assertEquals("1", prefs.get("connect.manual.unlink"))
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun rejectedExplicitReplacementBadTokenPreservesPreviousLogin() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            var previous: String? = null
            var putsAfterInitial = 0
            try {
                assertTrue(client.pair("123456").isSuccess)
                assertTrue(awaitTrue { client.ui.value.linked && client.ui.value.ready })
                previous = assertNotNull(secrets.get())
                putsAfterInitial = secrets.putCalls.get()
                broker.nextIdentity("a2", "me2", "tok-new-rejected")
                broker.failNextAuth("bad_token")
                val replacement = withTimeout(15_000) { client.pair("654321") }
                assertTrue(replacement.isFailure, "explicit replacement rejection must fail")
                assertEquals("bad_token", (replacement.exceptionOrNull() as? ConnectException)?.code)
                assertEquals(putsAfterInitial, secrets.putCalls.get(), "rejected replacement must not write")
                assertEquals(previous, secrets.get(), "saved login must be preserved on bad_token rejection")
                assertEquals("1", prefs.get("connect.manual.unlink"))
                assertTrue(client.ui.value.linked, "prior in-memory login stays linked")
            } finally {
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertTrue(fresh.ui.value.linked)
                assertEquals(previous, secrets.get())
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun attemptErrorPublicationValidatesEpochInsideMutation() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            assertTrue(client.pair("123456").isSuccess)
            assertTrue(awaitTrue { client.ui.value.ready })
            val gateEntered = CountDownLatch(1)
            val releaseGate = CountDownLatch(1)
            val gateTimedOut = AtomicBoolean(false)
            client.onBeforeErrorPublish = {
                gateEntered.countDown()
                if (!releaseGate.await(15, TimeUnit.SECONDS)) gateTimedOut.set(true)
            }
            broker.failNextAuth("auth_denied")
            try {
                val replacement = async(Dispatchers.Default) { client.pair("654321") }
                assertTrue(gateEntered.await(15, TimeUnit.SECONDS), "attempt error publication must reach gate")
                val signOut = async(Dispatchers.Default) { client.signOut() }
                withTimeout(15_000) { signOut.await() }
                releaseGate.countDown()
                val result = withTimeout(15_000) { replacement.await() }
                assertTrue(result.isFailure)
                assertTrue(secrets.putCalls.get() <= 2, "replacement must not persist")
                assertNull(secrets.get())
                assertNull(client.ui.value.error, "sign-out must not be repopulated by a stale attempt error")
                assertFalse(client.ui.value.linked)
                assertEquals("1", prefs.get("connect.manual.unlink"))
                assertFalse(gateTimedOut.get(), "error publication gate must be released by the test thread")
            } finally {
                releaseGate.countDown()
                client.onBeforeErrorPublish = null
                client.close()
            }
        }
    }

    @Test
    fun pairSwitchingAccountsClearsCarriedGoogleSubject() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = InMemorySecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            try {
                val googleResult = client.signInGoogle(syntheticGoogleIdToken("google-sub-account-a"), "challenge-a")
                assertTrue(googleResult.isSuccess, "Google auth failed: ${googleResult.exceptionOrNull()}")
                assertTrue(awaitTrue { client.ui.value.linked && client.ui.value.ready })
                assertTrue("\"google_sub\":\"google-sub-account-a\"" in assertNotNull(secrets.get()))

                broker.nextIdentity("a2", "me2")
                val pairResult = client.pair("123456")
                assertTrue(pairResult.isSuccess, "pair failed: ${pairResult.exceptionOrNull()}")
                assertEquals("a2", client.ui.value.accountId)
                val persisted = assertNotNull(secrets.get())
                assertTrue("\"account_id\":\"a2\"" in persisted)
                assertFalse("google_sub" in persisted, "cross-account pair must clear carried google_sub: $persisted")
            } finally {
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertTrue(fresh.ui.value.linked)
                val persisted = assertNotNull(secrets.get())
                assertTrue("\"account_id\":\"a2\"" in persisted)
                assertFalse("google_sub" in persisted)
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun connectLoginPendingMarkerRemovalFailureFailsClosedAndFreshClientRecovers() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs()
            val client = clientFor(broker, secrets, prefs)
            try {
                // Simulate a durable pending-clear marker left by a previous failed sign-out.
                prefs.put("connect.signout.pending", "1")
                prefs.failDurableRemove = true
                val result = client.pair("123456")
                assertTrue(result.isFailure, "login must not report success while the clear marker remains")
                assertEquals("sign_out_pending", (result.exceptionOrNull() as? ConnectException)?.code)
                assertFalse(client.ui.value.linked)
                assertTrue(client.ui.value.signOutPending, "recovery state must stay fail-closed")
                assertNull(secrets.get(), "newly written credential must be invalidated on marker-removal failure")
                assertEquals("1", prefs.get("connect.signout.pending"))
            } finally {
                prefs.failDurableRemove = false
                client.close()
            }
            val fresh = clientFor(broker, secrets, prefs)
            try {
                assertFalse(fresh.ui.value.linked)
                assertFalse(fresh.ui.value.signOutPending)
                assertNull(prefs.get("connect.signout.pending"), "fresh start with working prefs finishes marker cleanup")
            } finally {
                fresh.close()
            }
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

    // ---- scoped session tickets, transport and reference broker semantics ----

    @Test
    fun scopedRpcRejectsOldSocketEvenAfterSameIdentityReconnect() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val client = newBrokerClient(broker)
            try {
                assertTrue(client.pair("123456").isSuccess)
                val first = awaitSyncSession(client)
                assertEquals("a1", first.accountId)
                assertEquals("me", first.deviceId)
                assertTrue(client.isCurrent(first))

                // Reconnect with the same broker identity: old ticket is rejected before anything is sent.
                broker.disconnectAll()
                val changed = awaitTrue(8_000) {
                    val cur = client.syncSession.value
                    cur != null && cur !== first && client.isCurrent(cur) && client.ui.value.ready
                }
                assertTrue(changed, "client should publish a fresh ticket after reconnect")
                val second = assertNotNull(client.syncSession.value)
                assertEquals(first.accountId, second.accountId)
                assertEquals(first.deviceId, second.deviceId)
                assertFalse(client.isCurrent(first), "old ticket must not survive an identical-identity reconnect")

                val prefGetsBefore = broker.trace().count { it == "prefs.get" }
                val getsBefore = broker.prefsGetCount.get()
                val staleEx = assertIs<ConnectException>(runCatching { client.getPrefs(first) }.exceptionOrNull())
                assertEquals("stale_session", staleEx.code)
                assertEquals("Session changed", staleEx.message)
                assertEquals(
                    prefGetsBefore,
                    broker.trace().count { it == "prefs.get" },
                    "stale ticket must fail before registration/send",
                )
                assertEquals(getsBefore, broker.prefsGetCount.get())

                val fresh = client.getPrefs(second)
                assertEquals("prefs.state", fresh["t"]?.jsonPrimitive?.content)
                assertEquals(getsBefore + 1, broker.prefsGetCount.get())

                // Barrier before the old socket's reply; switch A -> B. The stale operation must not succeed and
                // no A payload may be attributed to B.
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                broker.beforeReply("analytics") {
                    entered.countDown()
                    release.await()
                }
                val oldCall = async(Dispatchers.Default) {
                    runCatching { client.uploadAnalytics(second, listOf(analyticsEvent("old-A-payload"))) }
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS), "broker should reach the reply barrier")
                broker.nextIdentity("a2", "dev2")
                broker.disconnectAll()
                val switched = awaitTrue(8_000) {
                    val cur = client.syncSession.value
                    cur != null && cur !== second && cur.accountId == "a2" && cur.deviceId == "dev2" &&
                        client.isCurrent(cur) && client.ui.value.ready
                }
                assertTrue(switched, "client should reconnect under the new identity")
                val third = assertNotNull(client.syncSession.value)
                assertFalse(client.isCurrent(first))
                assertFalse(client.isCurrent(second), "old A ticket must not be current after switching to B")
                release.countDown()
                val oldResult = oldCall.await()
                assertTrue(oldResult.isFailure, "stale ticket operation must not report success")
                assertIs<ConnectException>(oldResult.exceptionOrNull())
                assertEquals(emptyList(), broker.receivedIds("a2", "dev2"), "no A payload may reach B")
                assertEquals(listOf("old-A-payload"), broker.receivedIds("a1", "me"))
                val after = client.getPrefs(third)
                assertEquals("prefs.state", after["t"]?.jsonPrimitive?.content)
                assertTrue(client.isCurrent(third))
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun latePrefsReplyIsNotAPeerPush() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val client = newBrokerClient(broker)
            try {
                assertTrue(client.pair("123456").isSuccess)
                val ticket = awaitSyncSession(client)
                val pushes = Collections.synchronizedList(ArrayList<Pair<ConnectClient.SyncSession, JsonObject>>())
                val legacyPushes = Collections.synchronizedList(ArrayList<JsonObject>())
                client.onSessionPrefsState = { s, msg -> pushes.add(s to msg) }

                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                broker.beforeReply("prefs.get") {
                    entered.countDown()
                    release.await()
                }
                val blocked = launch(Dispatchers.Default) {
                    try {
                        client.getPrefs(ticket)
                    } catch (_: Throwable) {
                    }
                }
                assertTrue(entered.await(5, TimeUnit.SECONDS), "broker should reach the prefs.get reply barrier")
                blocked.cancelAndJoin()
                release.countDown()
                // Frame order on the same socket guarantees the late reply is read before this reply.
                val next = client.getPrefs(ticket)
                assertEquals("prefs.state", next["t"]?.jsonPrimitive?.content)
                delay(150)
                assertTrue(pushes.isEmpty(), "late correlated prefs.state must be dropped, not delivered as a push")

                // A genuine uncorrelated peer update is delivered exactly once with the reader ticket.
                broker.peerPut("a1", "peer-pc", prefsBucket(seq = 1, epoch = 0))
                assertTrue(awaitTrue(5_000) { pushes.size == 1 }, "uncorrelated peer update should be delivered once")
                delay(150)
                assertEquals(1, pushes.size, "peer update must be delivered exactly once")
                val (pushTicket, pushMsg) = pushes[0]
                assertTrue(pushTicket === ticket, "push must carry the reader's exact session ticket")
                assertEquals("prefs.state", pushMsg["t"]?.jsonPrimitive?.content)
                assertNull(pushMsg["re"], "uncorrelated push must not carry re")
                assertEquals("0", pushMsg["erase_epoch"]?.jsonPrimitive?.content)
                assertNotNull((pushMsg["devices"] as? JsonObject)?.get("peer-pc"))

                // Original unscoped Android push path still works independently.
                client.onSessionPrefsState = null
                client.onPrefsState = { msg -> legacyPushes.add(msg) }
                broker.peerPut("a1", "peer-pc", prefsBucket(seq = 2, epoch = 0))
                assertTrue(awaitTrue(5_000) { legacyPushes.size == 1 }, "legacy unscoped prefs.state path must deliver")
                delay(150)
                assertEquals(1, legacyPushes.size)
                assertEquals(1, pushes.size, "scoped callback was detached")
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun brokerPutAcknowledgesOnlyMatchingEpochAndAdvancingSequence() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            broker.nextIdentity("a1", "me")
            val client1 = newBrokerClient(broker)
            val client2 = newBrokerClient(broker)
            try {
                assertTrue(client1.pair("123456").isSuccess)
                val t1 = awaitSyncSession(client1)
                broker.nextIdentity("a1", "peer")
                assertTrue(client2.pair("123456").isSuccess)
                val t2 = awaitSyncSession(client2)
                assertEquals("a1", t1.accountId)
                assertEquals("me", t1.deviceId)
                assertEquals("a1", t2.accountId)
                assertEquals("peer", t2.deviceId)

                val selfPushes = Collections.synchronizedList(ArrayList<JsonObject>())
                val peerPushes = Collections.synchronizedList(ArrayList<Pair<ConnectClient.SyncSession, JsonObject>>())
                client1.onSessionPrefsState = { _, msg -> selfPushes.add(msg) }
                client2.onSessionPrefsState = { s, msg -> peerPushes.add(s to msg) }

                // Future epoch: correlated state, no mutation, no push.
                val futureReply = client1.putPrefs(t1, prefsBucket(seq = 1, epoch = 1))
                assertEquals("prefs.state", futureReply["t"]?.jsonPrimitive?.content)
                assertNotNull(futureReply["re"], "mismatch reply must be correlated")
                assertEquals("1", futureReply["schema_version"]?.jsonPrimitive?.content)
                assertEquals("0", futureReply["erase_epoch"]?.jsonPrimitive?.content)
                assertEquals("0", futureReply["state_rev"]?.jsonPrimitive?.content)
                assertTrue((futureReply["devices"] as JsonObject).isEmpty())
                delay(150)
                assertTrue(selfPushes.isEmpty() && peerPushes.isEmpty())

                // First sequence: ack with stored seq/new rev, exactly one peer push, no self echo.
                val firstAck = client1.putPrefs(t1, prefsBucket(seq = 1, epoch = 0))
                assertEquals("prefs.ack", firstAck["t"]?.jsonPrimitive?.content)
                assertEquals("1", firstAck["seq"]?.jsonPrimitive?.content)
                assertEquals("0", firstAck["erase_epoch"]?.jsonPrimitive?.content)
                assertEquals("1", firstAck["state_rev"]?.jsonPrimitive?.content)
                assertNull(firstAck["devices"], "prefs.ack must not carry devices")
                assertTrue(awaitTrue(5_000) { peerPushes.size == 1 }, "updated put must push to the other ready device")
                delay(150)
                assertEquals(1, peerPushes.size)
                assertTrue(selfPushes.isEmpty(), "no self echo to the uploading device")
                assertTrue(peerPushes[0].first === t2)
                val pushMsg = peerPushes[0].second
                assertNull(pushMsg["re"], "push must not carry re")
                assertEquals("1", pushMsg["schema_version"]?.jsonPrimitive?.content)
                assertEquals("0", pushMsg["erase_epoch"]?.jsonPrimitive?.content)
                assertEquals("1", pushMsg["state_rev"]?.jsonPrimitive?.content)
                val pushedMe = (pushMsg["devices"] as JsonObject)["me"] as JsonObject
                assertEquals("1", pushedMe["seq"]?.jsonPrimitive?.content)

                // Duplicate and lower sequence: ack unchanged with stored seq/rev, no push.
                val dupAck = client1.putPrefs(t1, prefsBucket(seq = 1, epoch = 0))
                assertEquals("prefs.ack", dupAck["t"]?.jsonPrimitive?.content)
                assertEquals("1", dupAck["seq"]?.jsonPrimitive?.content)
                assertEquals("0", dupAck["erase_epoch"]?.jsonPrimitive?.content)
                assertEquals("1", dupAck["state_rev"]?.jsonPrimitive?.content)
                val lowerAck = client1.putPrefs(t1, prefsBucket(seq = 0, epoch = 0))
                assertEquals("prefs.ack", lowerAck["t"]?.jsonPrimitive?.content)
                assertEquals("1", lowerAck["seq"]?.jsonPrimitive?.content)
                assertEquals("0", lowerAck["erase_epoch"]?.jsonPrimitive?.content)
                assertEquals("1", lowerAck["state_rev"]?.jsonPrimitive?.content)
                delay(150)
                assertEquals(1, peerPushes.size, "unchanged puts must not push")
                assertTrue(selfPushes.isEmpty())

                // Clear twice with the same requested target increments epoch and rev twice.
                val clear1 = client1.clearPrefs(t1, 1L)
                assertEquals("prefs.cleared", clear1["t"]?.jsonPrimitive?.content)
                assertEquals("1", clear1["erase_epoch"]?.jsonPrimitive?.content)
                assertEquals("2", clear1["state_rev"]?.jsonPrimitive?.content)
                assertTrue(awaitTrue(5_000) { peerPushes.size == 2 })
                val clearPush1 = peerPushes[1].second
                assertNull(clearPush1["re"])
                assertEquals("1", clearPush1["erase_epoch"]?.jsonPrimitive?.content)
                assertEquals("2", clearPush1["state_rev"]?.jsonPrimitive?.content)
                assertTrue((clearPush1["devices"] as JsonObject).isEmpty())

                val clear2 = client1.clearPrefs(t1, 1L)
                assertEquals("prefs.cleared", clear2["t"]?.jsonPrimitive?.content)
                assertEquals("2", clear2["erase_epoch"]?.jsonPrimitive?.content)
                assertEquals("3", clear2["state_rev"]?.jsonPrimitive?.content)
                assertTrue(awaitTrue(5_000) { peerPushes.size == 3 })
                val clearPush2 = peerPushes[2].second
                assertNull(clearPush2["re"])
                assertEquals("2", clearPush2["erase_epoch"]?.jsonPrimitive?.content)
                assertEquals("3", clearPush2["state_rev"]?.jsonPrimitive?.content)
                assertTrue((clearPush2["devices"] as JsonObject).isEmpty())
                assertEquals(2L, broker.prefsEraseEpoch)
                assertTrue(broker.prefsDevices.isEmpty())
                delay(150)
                assertTrue(selfPushes.isEmpty(), "clear must not echo to the clearing device")

                // Stale epoch: correlated current state, no mutation, no push.
                val staleReply = client1.putPrefs(t1, prefsBucket(seq = 5, epoch = 1))
                assertEquals("prefs.state", staleReply["t"]?.jsonPrimitive?.content)
                assertNotNull(staleReply["re"])
                assertEquals("2", staleReply["erase_epoch"]?.jsonPrimitive?.content)
                assertEquals("3", staleReply["state_rev"]?.jsonPrimitive?.content)
                assertTrue((staleReply["devices"] as JsonObject).isEmpty())
                delay(150)
                assertEquals(3, peerPushes.size)
                assertTrue(selfPushes.isEmpty())
            } finally {
                client1.close()
                client2.close()
            }
        }
    }

    @Test
    fun verifiedConfigIsStoredOnly() = runBlocking<Unit> {
        val signer = EphemeralSigner()
        val now = Platform.nowMs()
        // Fixed storage-only log line: exact wording, count only, never payload values or keys.
        val logLine = verifiedConfigStorageLogLine(3)
        assertEquals("desktop: received 3 verified Connect config values for storage only", logLine)
        for (secret in listOf("2.20260101", "19.01.1", "19.01.2", "unknown_value", "innertube_")) {
            assertFalse(logLine.contains(secret), "log line must not contain payload values or keys: $secret")
        }

        DesktopTestBroker().use { broker ->
            val dir = tempDir()
            fun sessionFor(prefs: MemoryPrefs): DesktopConnectSession {
                val url = broker.url()
                return createDesktopConnectSession(
                    config = DesktopConnectConfig.Configured(url, DpapiSecretStore.endpointId(url)),
                    profileDir = dir,
                    prefs = prefs,
                    version = "1.0",
                    capsProvider = { desktopDeviceCaps(false) },
                    attach = { client ->
                        // Ephemeral test key installed through the existing pre-start attach hook.
                        client.verifyConfigSignature = { body, sigHex ->
                            verifyBrokerConfigSignature(body, sigHex, signer.publicHex)
                        }
                    },
                    httpFactory = { HttpClient { install(WebSockets) } },
                    secretsFactory = { _, _ -> InMemorySecretStore() },
                )
            }
            try {
                // Valid signed config: three allowlisted keys stored, unknown key ignored.
                val prefs = MemoryPrefs()
                val validBody = """{"ver":3,"expires_ts":${now + 600_000L},"innertube_web_version":"2.20260101","innertube_android_version":"19.01.1","innertube_ios_version":"19.01.2","unknown_key":"unknown_value"}"""
                broker.signedConfig(3, validBody, signer.sign(validBody))
                val validSession = sessionFor(prefs)
                try {
                    val client = validSession.client
                    assertTrue(client.pair("123456").isSuccess)
                    awaitSyncSession(client)
                    assertTrue(
                        awaitTrue(5_000) {
                            prefs.get("connect.config.ver") == "3" &&
                                prefs.get("config.innertube_web_version") == "2.20260101"
                        },
                        "verified config should be stored: ${prefs.snapshot()}",
                    )
                    assertEquals("19.01.1", prefs.get("config.innertube_android_version"))
                    assertEquals("19.01.2", prefs.get("config.innertube_ios_version"))
                    assertNull(prefs.get("config.unknown_key"))
                    val configKeys = prefs.snapshot().keys.filter { it.startsWith("config.") }.sorted()
                    assertEquals(
                        listOf(
                            "config.innertube_android_version",
                            "config.innertube_ios_version",
                            "config.innertube_web_version",
                        ),
                        configKeys,
                    )

                    // No override in the next captured hello / device.update.
                    val hellosBefore = broker.receivedMessages("hello").size
                    broker.disconnectAll()
                    assertTrue(
                        awaitTrue(8_000) {
                            broker.receivedMessages("hello").size > hellosBefore &&
                                client.ui.value.ready &&
                                client.syncSession.value?.let(client::isCurrent) == true
                        },
                        "client should reconnect with a fresh hello",
                    )
                    val hello = broker.receivedMessages("hello").last().toString()
                    for (forbidden in listOf("innertube_", "2.20260101", "19.01.1", "19.01.2")) {
                        assertFalse(hello.contains(forbidden), "hello must not carry stored config ($forbidden): $hello")
                    }
                    client.updateCaps()
                    assertTrue(
                        awaitTrue(5_000) { broker.receivedMessages("device.update").isNotEmpty() },
                        "device.update should be captured",
                    )
                    val deviceUpdate = broker.receivedMessages("device.update").last().toString()
                    for (forbidden in listOf("innertube_", "2.20260101", "19.01.1", "19.01.2")) {
                        assertFalse(deviceUpdate.contains(forbidden), "device.update must not carry stored config ($forbidden): $deviceUpdate")
                    }
                } finally {
                    validSession.close()
                }

                // Expired signed config (valid signature) is ignored.
                val prefsExpired = MemoryPrefs()
                val expiredBody = """{"ver":4,"expires_ts":${now - 1_000L},"innertube_web_version":"9.9.9"}"""
                broker.signedConfig(4, expiredBody, signer.sign(expiredBody))
                val configGetsBeforeExpired = broker.receivedMessages("config.get").size
                val expiredSession = sessionFor(prefsExpired)
                try {
                    assertTrue(expiredSession.client.pair("123456").isSuccess)
                    awaitSyncSession(expiredSession.client)
                    assertTrue(
                        awaitTrue(5_000) { broker.receivedMessages("config.get").size > configGetsBeforeExpired },
                        "expired config should be fetched then rejected",
                    )
                    delay(200)
                    assertNull(prefsExpired.get("connect.config.ver"))
                    assertTrue(prefsExpired.snapshot().keys.none { it.startsWith("config.") }, "expired config must not be stored")
                } finally {
                    expiredSession.close()
                }

                // Tampered signed config (signature valid for different bytes) is ignored.
                val prefsTampered = MemoryPrefs()
                val tamperedBody = """{"ver":5,"expires_ts":${now + 600_000L},"innertube_web_version":"8.8.8"}"""
                val otherBody = """{"ver":5,"expires_ts":${now + 600_000L},"innertube_web_version":"7.7.7"}"""
                broker.signedConfig(5, tamperedBody, signer.sign(otherBody))
                val configGetsBeforeTampered = broker.receivedMessages("config.get").size
                val tamperedSession = sessionFor(prefsTampered)
                try {
                    assertTrue(tamperedSession.client.pair("123456").isSuccess)
                    awaitSyncSession(tamperedSession.client)
                    assertTrue(
                        awaitTrue(5_000) { broker.receivedMessages("config.get").size > configGetsBeforeTampered },
                        "tampered config should be fetched then rejected",
                    )
                    delay(200)
                    assertNull(prefsTampered.get("connect.config.ver"))
                    assertTrue(prefsTampered.snapshot().keys.none { it.startsWith("config.") }, "tampered config must not be stored")
                } finally {
                    tamperedSession.close()
                }
            } finally {
                deleteRecursively(dir)
            }
        }
    }

    @Test
    fun cancelledPairingAfterStagedWriteIsNeverRestartRestorableAndRestoresPrevious() = runBlocking<Unit> {
        val existing = """{"device_token":"tok-existing","account_id":"a1","device_id":"me"}"""
        for (previous in listOf<String?>(null, existing)) {
            DesktopTestBroker().use { broker ->
                val secrets = BlockingSecretStore(previous)
                val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
                val client = clientFor(broker, secrets, prefs)
                try {
                    if (previous != null) assertTrue(client.ui.value.linked)
                    broker.nextIdentity("a2", "me2", "tok-candidate")
                    secrets.blockPutAfterWrite = true
                    val pair = async(Dispatchers.Default) { client.pair("123456") }
                    assertTrue(
                        secrets.putWrittenEntered.await(15, TimeUnit.SECONDS),
                        "pairing must reach the durable staged write",
                    )
                    val staged = assertNotNull(secrets.get())
                    assertTrue(staged != previous, "staged envelope must preserve the previous credential separately")
                    // Model a fresh process: it reads the shared backing through a reconstructed wrapper whose
                    // transaction monitor is not the in-flight writer's monitor.
                    val during = clientFor(broker, SharedEndpointSecretStore(secrets, Any()), prefs)
                    try {
                        val stagedActive = (Json.parseToJsonElement(staged) as JsonObject)["active"]
                        if (previous == null) {
                            assertTrue(stagedActive is JsonNull, "staged envelope must have no active credential: staged=$staged")
                            assertFalse(during.ui.value.linked, "during must be unlinked: ui=${during.ui.value} stored=${secrets.get()}")
                            assertNull(during.ui.value.accountId)
                            assertNull(during.ui.value.deviceId)
                        } else {
                            val active = assertNotNull((stagedActive as? JsonPrimitive)?.content)
                            assertEquals(previous, active, "staged envelope must preserve the exact previous credential")
                            val activeObj = Json.parseToJsonElement(active) as JsonObject
                            assertEquals("tok-existing", (activeObj["device_token"] as? JsonPrimitive)?.content)
                            assertEquals("a1", (activeObj["account_id"] as? JsonPrimitive)?.content)
                            assertEquals("me", (activeObj["device_id"] as? JsonPrimitive)?.content)
                            assertTrue(
                                during.ui.value.linked,
                                "reconstruction before rollback must restore only the previous active credential",
                            )
                            assertEquals("a1", during.ui.value.accountId, "previous account identity must survive staging")
                            assertEquals("me", during.ui.value.deviceId, "previous device identity must survive staging")
                        }
                        if (previous != null) {
                            broker.nextIdentity(
                                credentialField(previous, "account_id"),
                                credentialField(previous, "device_id"),
                                credentialField(previous, "device_token"),
                            )
                            val authTokensBefore = broker.receivedMessages("auth.token").size
                            // Hold the handshake at hello so the reconstructed client proves its outbound auth.token
                            // without reaching the credential transaction that the staged pair write is occupying.
                            val helloGate = broker.gateNextReply("hello")
                            try {
                                during.start()
                                assertTrue(
                                    awaitTrue(5_000) { broker.receivedMessages("auth.token").size > authTokensBefore },
                                    "reconstructed client must start and send outbound auth.token with the preserved pairing token",
                                )
                                val authTokens = broker.receivedMessages("auth.token")
                                assertEquals(
                                    credentialField(previous, "device_token"),
                                    authTokens.last()["token"]?.jsonPrimitive?.content,
                                    "reconstructed client must send the exact preserved outbound auth.token",
                                )
                                assertTrue(helloGate.awaitEntered(5_000), "reconstructed client must reach hello")
                                during.close()
                            } finally {
                                assertTrue(helloGate.releaseAndAwaitFinished(5_000), "hello gate must complete")
                            }
                        }
                        assertEquals("1", prefs.get("connect.manual.unlink"))
                    } finally {
                        during.close()
                    }
                    pair.cancelAndJoin()
                    // Close before releasing the staged write so the failed attempt cannot auto-reconnect and
                    // overwrite the restored prior credential through the test broker's replacement identity.
                    client.close()
                    secrets.releasePut.countDown()
                    withTimeout(10_000) { client.closeAndJoin(10_000) }
                    if (previous == null) {
                        assertNull(secrets.get(), "cancelled pairing must roll back the staged envelope")
                        assertTrue(secrets.clearCalls.get() >= 1)
                    } else {
                        assertEquals(previous, secrets.get(), "cancelled pairing must roll back the staged envelope")
                        assertEquals(0, secrets.clearCalls.get(), "distinct previous credential must be restored, not cleared")
                    }
                    assertFalse(secrets.putReleaseTimedOut.get(), "staged write gate must be released by the test thread")
                } finally {
                    secrets.releasePut.countDown()
                    client.close()
                }
                val fresh = clientFor(broker, secrets, prefs)
                try {
                    assertEquals(previous != null, fresh.ui.value.linked)
                    if (previous == null) assertNull(secrets.get()) else assertEquals(previous, secrets.get())
                    assertEquals("1", prefs.get("connect.manual.unlink"))
                } finally {
                    fresh.close()
                }
            }
        }
    }

    @Test
    fun cancelledGoogleAfterStagedWriteIsNeverRestartRestorableAndRestoresPrevious() = runBlocking<Unit> {
        val existing = """{"device_token":"tok-existing-google","account_id":"a1","device_id":"me","google_sub":"old-sub"}"""
        for (previous in listOf<String?>(null, existing)) {
            DesktopTestBroker().use { broker ->
                val secrets = BlockingSecretStore(previous)
                val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
                val client = clientFor(broker, secrets, prefs)
                try {
                    if (previous != null) assertTrue(client.ui.value.linked)
                    broker.nextIdentity("a2", "me2", "tok-google-candidate")
                    secrets.blockPutAfterWrite = true
                    val auth = async(Dispatchers.Default) {
                        client.signInGoogle(syntheticGoogleIdToken("google-sub-staged-cancel"), "challenge-staged")
                    }
                    assertTrue(
                        secrets.putWrittenEntered.await(15, TimeUnit.SECONDS),
                        "Google auth must reach the durable staged write",
                    )
                    val staged = assertNotNull(secrets.get())
                    assertTrue(staged != previous)
                    // Model a fresh process with an independent transaction monitor over the shared backing.
                    val during = clientFor(broker, SharedEndpointSecretStore(secrets, Any()), prefs)
                    try {
                        val stagedActive = (Json.parseToJsonElement(staged) as JsonObject)["active"]
                        if (previous == null) {
                            assertTrue(stagedActive is JsonNull, "staged envelope must have no active credential: staged=$staged")
                            assertFalse(during.ui.value.linked, "during must be unlinked: ui=${during.ui.value} stored=${secrets.get()}")
                            assertNull(during.ui.value.accountId)
                            assertNull(during.ui.value.deviceId)
                        } else {
                            val active = assertNotNull((stagedActive as? JsonPrimitive)?.content)
                            assertEquals(previous, active, "staged envelope must preserve the exact previous Google credential")
                            val activeObj = Json.parseToJsonElement(active) as JsonObject
                            assertEquals("tok-existing-google", (activeObj["device_token"] as? JsonPrimitive)?.content)
                            assertEquals("old-sub", (activeObj["google_sub"] as? JsonPrimitive)?.content)
                            assertEquals("a1", (activeObj["account_id"] as? JsonPrimitive)?.content)
                            assertEquals("me", (activeObj["device_id"] as? JsonPrimitive)?.content)
                            assertTrue(
                                during.ui.value.linked,
                                "reconstruction before rollback must restore only the previous active credential",
                            )
                            assertEquals("a1", during.ui.value.accountId, "previous account identity must survive Google staging")
                            assertEquals("me", during.ui.value.deviceId, "previous device identity must survive Google staging")
                        }
                        if (previous != null) {
                            broker.nextIdentity(
                                credentialField(previous, "account_id"),
                                credentialField(previous, "device_id"),
                                credentialField(previous, "device_token"),
                            )
                            val authTokensBefore = broker.receivedMessages("auth.token").size
                            // Hold the handshake at hello so the reconstructed client proves its outbound auth.token
                            // without reaching the credential transaction that the staged Google write is occupying.
                            val helloGate = broker.gateNextReply("hello")
                            try {
                                during.start()
                                assertTrue(
                                    awaitTrue(5_000) { broker.receivedMessages("auth.token").size > authTokensBefore },
                                    "reconstructed client must start and send outbound auth.token with the preserved Google token",
                                )
                                val authTokens = broker.receivedMessages("auth.token")
                                assertEquals(
                                    credentialField(previous, "device_token"),
                                    authTokens.last()["token"]?.jsonPrimitive?.content,
                                    "reconstructed client must send the exact preserved outbound Google auth.token",
                                )
                                assertTrue(helloGate.awaitEntered(5_000), "reconstructed client must reach hello")
                                during.close()
                            } finally {
                                assertTrue(helloGate.releaseAndAwaitFinished(5_000), "hello gate must complete")
                            }
                        }
                        assertEquals("1", prefs.get("connect.manual.unlink"))
                    } finally {
                        during.close()
                    }
                    auth.cancelAndJoin()
                    client.close()
                    secrets.releasePut.countDown()
                    withTimeout(10_000) { client.closeAndJoin(10_000) }
                    if (previous == null) {
                        assertNull(secrets.get(), "cancelled Google login must roll back the staged envelope")
                        assertTrue(secrets.clearCalls.get() >= 1)
                    } else {
                        assertEquals(previous, secrets.get(), "cancelled Google login must roll back the staged envelope")
                        assertEquals(0, secrets.clearCalls.get())
                    }
                    assertEquals("1", prefs.get("connect.manual.unlink"), "cancelled Google login must not clear manual unlink")
                    assertFalse(secrets.putReleaseTimedOut.get())
                } finally {
                    secrets.releasePut.countDown()
                    client.close()
                }
                val fresh = clientFor(broker, secrets, prefs)
                try {
                    assertEquals(previous != null, fresh.ui.value.linked)
                    if (previous == null) assertNull(secrets.get()) else assertEquals(previous, secrets.get())
                    assertEquals("1", prefs.get("connect.manual.unlink"))
                } finally {
                    fresh.close()
                }
            }
        }
    }

    @Test
    fun bufferedCommandsRunFifoAndStaleCommandsAndPrefsNeverRunOrAckAfterSessionChange() = runBlocking<Unit> {
        // FIFO: the second command must wait behind a suspended first command and acknowledgements stay ordered.
        DesktopTestBroker().use { broker ->
            val client = clientFor(broker, BlockingSecretStore(), MemoryPrefs())
            try {
                assertTrue(client.pair("123456").isSuccess)
                assertTrue(awaitTrue(5_000) { client.ui.value.ready && client.syncSession.value != null })
                val firstStarted = CompletableDeferred<Unit>()
                val releaseFirst = CompletableDeferred<Unit>()
                val secondStarted = CompletableDeferred<Unit>()
                val order = CopyOnWriteArrayList<String>()
                client.onCmd = { action, _ ->
                    order += action
                    if (action == "first") {
                        firstStarted.complete(Unit)
                        releaseFirst.await()
                    }
                    if (action == "second") secondStarted.complete(Unit)
                    true
                }
                broker.pushRaw(buildJsonObject {
                    put("t", "cmd"); put("id", "cmd-1"); put("from", "d_phone")
                    put("action", "first"); put("args", JsonObject(emptyMap()))
                })
                withTimeout(5_000) { firstStarted.await() }
                broker.pushRaw(buildJsonObject {
                    put("t", "cmd"); put("id", "cmd-2"); put("from", "d_phone")
                    put("action", "second"); put("args", JsonObject(emptyMap()))
                })
                assertNull(
                    withTimeoutOrNull(400) { secondStarted.await() },
                    "second command must not run concurrently with the suspended first command",
                )
                releaseFirst.complete(Unit)
                assertTrue(awaitTrue(5_000) { broker.receivedMessages("cmd.result").size == 2 })
                assertEquals(listOf("first", "second"), order.toList(), "commands must execute in FIFO order")
                assertEquals(
                    listOf("cmd-1", "cmd-2"),
                    broker.receivedMessages("cmd.result").mapNotNull { (it["re"] as? JsonPrimitive)?.content },
                    "command acknowledgements must preserve FIFO order",
                )
            } finally {
                client.close()
            }
        }
        // Stale isolation: suspending the pump, then signing out or switching accounts, cancels the in-flight
        // command and drops the queued second command + preference push without database mutation or acknowledgements.
        for (mode in listOf("signout", "switch")) {
            DesktopTestBroker().use { broker ->
                val secrets = BlockingSecretStore()
                val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
                val client = clientFor(broker, secrets, prefs)
                val teardowns = AtomicInteger()
                client.onSessionTeardown = { teardowns.incrementAndGet() }
                try {
                    assertTrue(client.pair("123456").isSuccess)
                    assertTrue(awaitTrue(5_000) { client.ui.value.ready && client.syncSession.value != null })
                    val blockStarted = CompletableDeferred<Unit>()
                    val release = CompletableDeferred<Unit>()
                    val invoked = CopyOnWriteArrayList<String>()
                    var prefsMutations = 0
                    client.onCmd = { action, _ ->
                        invoked += action
                        if (action == "block") {
                            blockStarted.complete(Unit)
                            try {
                                release.await()
                            } catch (_: CancellationException) {
                                // Handler resumes after cancellation; the client must still refuse to ack.
                            }
                        }
                        true
                    }
                    client.onSessionPrefsState = { _, _ -> prefsMutations++ }
                    broker.pushRaw(buildJsonObject {
                        put("t", "cmd"); put("id", "cmd-old-1"); put("from", "d_phone")
                        put("action", "block"); put("args", JsonObject(emptyMap()))
                    })
                    withTimeout(5_000) { blockStarted.await() }
                    broker.pushRaw(buildJsonObject {
                        put("t", "cmd"); put("id", "cmd-old-2"); put("from", "d_phone")
                        put("action", "after"); put("args", JsonObject(emptyMap()))
                    })
                    broker.pushRaw(buildJsonObject { put("t", "prefs.state"); put("schema_version", 1) })
                    if (mode == "signout") {
                        withTimeout(15_000) { client.signOut() }
                        assertTrue(awaitTrue(5_000) { teardowns.get() >= 1 }, "old session must finish teardown")
                    } else {
                        broker.nextIdentity("a2", "me2", "tok-switched")
                        val replacement = async(Dispatchers.Default) { client.pair("654321") }
                        assertTrue(awaitTrue(5_000) { teardowns.get() >= 1 }, "old session must finish teardown")
                        assertTrue(withTimeout(15_000) { replacement.await() }.isSuccess)
                        assertTrue(awaitTrue(5_000) { client.ui.value.ready && client.ui.value.deviceId == "me2" })
                    }
                    release.complete(Unit)
                    assertEquals(listOf("block"), invoked.toList(), "queued stale command must never execute")
                    assertEquals(0, prefsMutations, "stale preference push must not reach persistence")
                    assertTrue(
                        broker.receivedMessages("cmd.result").isEmpty(),
                        "stale command must never send its acknowledgement (including via a replacement socket)",
                    )
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun resumedPreferenceHandlerFailsLiveTicketGuardAfterSignOutOrAccountSwitch() = runBlocking<Unit> {
        runCatching { Class.forName("org.sqlite.JDBC") }
        for (mode in listOf("signout", "switch")) {
            val dir = tempDir()
            val dbFile = dir.resolve("prefs-${mode}.db")
            try {
                DesktopTestBroker().use { broker ->
                    val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
                    val client = clientFor(broker, BlockingSecretStore(), prefs)
                    val release = CountDownLatch(1)
                    try {
                        assertTrue(client.pair("123456").isSuccess)
                        assertTrue(awaitTrue(5_000) { client.ui.value.ready && client.syncSession.value != null })
                        DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
                            conn.createStatement().use { st ->
                                st.executeUpdate("CREATE TABLE IF NOT EXISTS prefs(scope TEXT PRIMARY KEY, value TEXT NOT NULL)")
                            }
                        }
                        val entered = CountDownLatch(1)
                        val done = CountDownLatch(1)
                        val releaseTimedOut = AtomicBoolean(false)
                        val committedRows = AtomicInteger()
                        client.onSessionPrefsState = { ticket, _ ->
                            entered.countDown()
                            if (!release.await(60, TimeUnit.SECONDS)) releaseTimedOut.set(true)
                            try {
                                // Models Android's SQLite transaction-boundary guard: recheck the live ticket and client
                                // identity before writing and committing the transaction.
                                DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
                                    conn.autoCommit = false
                                    try {
                                        if (client.syncSession.value === ticket && client.isCurrent(ticket)) {
                                            conn.prepareStatement("INSERT OR REPLACE INTO prefs(scope, value) VALUES (?, ?)").use { ps ->
                                                ps.setString(1, "account")
                                                ps.setString(2, "applied")
                                                ps.executeUpdate()
                                            }
                                            conn.commit()
                                            committedRows.incrementAndGet()
                                        } else {
                                            conn.rollback()
                                        }
                                    } catch (t: Throwable) {
                                        runCatching { conn.rollback() }
                                        throw t
                                    } finally {
                                        runCatching { conn.autoCommit = true }
                                    }
                                }
                            } finally {
                                done.countDown()
                            }
                        }
                        broker.pushRaw(buildJsonObject { put("t", "prefs.state"); put("schema_version", 1) })
                        assertTrue(entered.await(60, TimeUnit.SECONDS), "preference push must start executing")
                        if (mode == "signout") {
                            withTimeout(60_000) { client.signOut() }
                        } else {
                            broker.nextIdentity("a2", "me2", "tok-switched-prefs")
                            val replacement = async(Dispatchers.Default) { client.pair("654321") }
                            assertTrue(
                                awaitTrue(5_000) { client.syncSession.value == null },
                                "starting a replacement invalidates the old ticket before commit",
                            )
                            release.countDown()
                            assertTrue(withTimeout(60_000) { replacement.await() }.isSuccess)
                            assertTrue(awaitTrue(5_000) { client.ui.value.ready && client.ui.value.deviceId == "me2" })
                        }
                        release.countDown()
                        assertTrue(done.await(60, TimeUnit.SECONDS), "blocked preference handler must finish after release")
                        assertFalse(releaseTimedOut.get(), "preference handler release latch must not time out")
                        assertEquals(0, committedRows.get(), "$mode must fail the live-ticket SQLite mutation guard")
                        val persisted = DriverManager.getConnection("jdbc:sqlite:${dbFile.toAbsolutePath()}").use { conn ->
                            conn.createStatement().use { st ->
                                st.executeQuery("SELECT COUNT(*) FROM prefs").use { rs ->
                                    rs.next()
                                    rs.getInt(1)
                                }
                            }
                        }
                        assertEquals(0, persisted, "$mode must commit zero SQLite rows")
                    } finally {
                        release.countDown()
                        client.close()
                    }
                }
            } finally {
                deleteRecursively(dir)
            }
        }
    }

    @Test
    fun replacementClose4001DuringHelloOrFirstTimeClockPreservesExistingCredential() = runBlocking<Unit> {
        for (stage in listOf("hello", "time")) {
            DesktopTestBroker().use { broker ->
                val secrets = BlockingSecretStore()
                val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
                val client = clientFor(broker, secrets, prefs)
                var previous: String? = null
                try {
                    assertTrue(client.pair("123456").isSuccess)
                    assertTrue(awaitTrue(5_000) { client.ui.value.ready })
                    previous = assertNotNull(secrets.get())
                    broker.nextIdentity("a2", "me2", "tok-replacement")
                    broker.closeNextReply(stage, 4001, "device removed")
                    val replacement = withTimeout(15_000) { client.pair("654321") }
                    assertTrue(replacement.isFailure, "$stage close must fail the replacement auth")
                    client.close()
                    assertEquals(
                        previous,
                        secrets.get(),
                        "uncommitted replacement 4001 during $stage must not delete the existing credential",
                    )
                    assertEquals("1", prefs.get("connect.manual.unlink"))
                    assertTrue(client.ui.value.linked, "existing in-memory link remains linked")
                    assertFalse(client.ui.value.signOutPending)
                } finally {
                    client.close()
                }
                val fresh = clientFor(broker, secrets, prefs)
                try {
                    assertTrue(fresh.ui.value.linked, "existing account must still restore after $stage close")
                    assertEquals(previous, secrets.get())
                } finally {
                    fresh.close()
                }
            }
        }
    }

    @Test
    fun challengeAcquiredBeforeSignOutAndClosedClientIdentityCannotAuthenticateLater() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val secrets = BlockingSecretStore()
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = clientFor(broker, secrets, prefs)
            try {
                assertTrue(client.pair("123456").isSuccess)
                assertTrue(awaitTrue(5_000) { client.ui.value.ready })
                val generation = client.authorizationGeneration()
                val challenge = client.requestAuthChallenge("sign_in").getOrThrow()
                assertEquals("challenge-test", challenge)
                withTimeout(15_000) { client.signOut() }
                assertEquals("1", prefs.get("connect.manual.unlink"))
                val late = withTimeout(15_000) {
                    client.signInGoogle(
                        syntheticGoogleIdToken("google-sub-after-challenge"),
                        challenge,
                        expectedAuthGeneration = generation,
                    )
                }
                assertTrue(late.isFailure, "token from a pre-sign-out challenge must be rejected")
                assertEquals("signed_out", (late.exceptionOrNull() as? ConnectException)?.code)
                assertTrue(broker.receivedMessages("auth.google").isEmpty(), "stale OAuth must never reach the broker")
                assertNull(secrets.get())
                assertEquals("1", prefs.get("connect.manual.unlink"))
            } finally {
                client.close()
            }

            // A recreated client for another endpoint starts with the same numeric generation. The old client
            // identity is closed, so an in-flight verification from it can never submit its token to the new client.
            val secretsA = BlockingSecretStore()
            val prefsA = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val clientA = clientFor(broker, secretsA, prefsA)
            val generationA = clientA.authorizationGeneration()
            clientA.close()
            val secretsB = BlockingSecretStore()
            val prefsB = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val clientB = clientFor(broker, secretsB, prefsB)
            try {
                assertEquals(generationA, clientB.authorizationGeneration(), "fresh endpoint clients share generation 0")
                assertFalse(clientA.isAuthorizationCurrent(generationA), "closed old client identity is stale")
                val googleFramesBefore = broker.receivedMessages("auth.google").size
                val rejected = clientA.signInGoogle(
                    syntheticGoogleIdToken("google-sub-old-endpoint"),
                    "challenge-old-endpoint",
                    expectedAuthGeneration = generationA,
                )
                assertTrue(rejected.isFailure)
                assertEquals(googleFramesBefore, broker.receivedMessages("auth.google").size)
                assertNull(secretsA.get())
                assertNull(secretsB.get())
                assertEquals("1", prefsA.get("connect.manual.unlink"))
                assertEquals("1", prefsB.get("connect.manual.unlink"))
            } finally {
                clientB.close()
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
    @Test
    fun pendingSignOutMarkerRemovalNeverRestoresInvalidatedCredentialDuringStagedAuth() = runBlocking<Unit> {
        val stale = """{"device_token":"tok-stale","account_id":"old-acct","device_id":"old-dev","google_sub":"old-google-sub"}"""
        for (authKind in listOf("pair", "google")) {
            DesktopTestBroker().use { broker ->
                val secrets = BlockingSecretStore(stale).apply {
                    failClear = true
                    failTombstone = true
                }
                val prefs = MemoryPrefs()
                val client = clientFor(broker, secrets, prefs)
                try {
                    assertTrue(client.ui.value.linked, "stale credential loads before failed sign-out")
                    withTimeout(60_000) { client.signOut() }
                    assertTrue(client.ui.value.signOutPending, "failed clear/tombstone must stay fail-closed")
                    assertEquals("1", prefs.get("connect.signout.pending"))
                    assertEquals(stale, secrets.get(), "failed sign-out leaves the stale blob protected only by the marker")
                    assertFalse(client.ui.value.linked)

                    secrets.failClear = false
                    secrets.failTombstone = false
                    secrets.blockPutNumber = 2 // stage first, then hold promotion before writing
                    broker.nextIdentity("new-acct", "new-dev", "tok-new-$authKind")
                    val auth = async(Dispatchers.Default) {
                        if (authKind == "pair") client.pair("123456")
                        else client.signInGoogle(syntheticGoogleIdToken("new-google-sub"), "challenge-h1")
                    }
                    assertTrue(secrets.putNumberEntered.await(60, TimeUnit.SECONDS), "$authKind must reach promotion write")
                    assertNull(prefs.get("connect.signout.pending"), "marker is cleared immediately before promotion")
                    val staged = assertNotNull(secrets.get())
                    val stagedObj = Json.parseToJsonElement(staged) as JsonObject
                    assertTrue(stagedObj["active"] is JsonNull, "$authKind must stage no eligible previous credential: staged=$staged")
                    // Reconstruct from the shared backing with a fresh process' independent transaction monitor.
                    val fresh = clientFor(broker, SharedEndpointSecretStore(secrets, Any()), prefs)
                    try {
                        assertFalse(fresh.ui.value.linked, "$authKind must not restore stale credential after marker removal")
                        assertNull(fresh.ui.value.accountId)
                        assertNull(fresh.ui.value.deviceId)
                        assertFalse(fresh.ui.value.signOutPending)
                    } finally {
                        fresh.close()
                    }
                    secrets.releasePutNumber.countDown()
                    assertTrue(withTimeout(60_000) { auth.await() }.isSuccess, "$authKind login should complete after staged promotion")
                    assertFalse(secrets.putNumberTimedOut.get(), "promotion gate must be released by the test thread")
                } finally {
                    secrets.releasePutNumber.countDown()
                    client.close()
                }
            }
        }
    }

    @Test
    fun pendingSignOutPromotionFailureFailsClosedAndNeverRestoresInvalidatedCredential() = runBlocking<Unit> {
        val stale = """{"device_token":"tok-stale","account_id":"old-acct","device_id":"old-dev","google_sub":"old-google-sub"}"""
        for (authKind in listOf("pair", "google")) {
            DesktopTestBroker().use { broker ->
                val secrets = BlockingSecretStore(stale).apply {
                    failClear = true
                    failTombstone = true
                }
                val prefs = MemoryPrefs()
                val client = clientFor(broker, secrets, prefs)
                try {
                    withTimeout(60_000) { client.signOut() }
                    assertTrue(client.ui.value.signOutPending)
                    assertEquals("1", prefs.get("connect.signout.pending"))
                    assertEquals(stale, secrets.get())
                    secrets.failClear = false
                    secrets.failTombstone = false
                    secrets.failPutAfterWriteNumber = 2 // promotion persists candidate then reports commit failure
                    broker.nextIdentity("new-acct", "new-dev", "tok-new-$authKind")
                    val result = withTimeout(60_000) {
                        if (authKind == "pair") client.pair("123456")
                        else client.signInGoogle(syntheticGoogleIdToken("new-google-sub"), "challenge-h1-fail")
                    }
                    assertTrue(result.isFailure, "$authKind promotion failure must fail the login")
                    assertNull(secrets.get(), "$authKind promotion failure must invalidate the partially written candidate")
                    val fresh = clientFor(broker, secrets, prefs)
                    try {
                        assertFalse(fresh.ui.value.linked, "$authKind promotion failure must stay unlinked after restart")
                        assertNull(fresh.ui.value.accountId)
                        assertNull(fresh.ui.value.deviceId)
                        assertFalse(fresh.ui.value.signOutPending)
                    } finally {
                        fresh.close()
                    }
                } finally {
                    client.close()
                }
            }
        }
    }

    @Test
    fun retiredEndpointClientRollbackCannotOverwriteNewerClientOutcome() = runBlocking<Unit> {
        val initial = """{"device_token":"tok-initial","account_id":"a1","device_id":"me"}"""
        for (outcome in listOf("signout", "auth")) {
            DesktopTestBroker().use { broker ->
                val backing = BlockingSecretStore(initial)
                val endpointLock = Any()
                val prefsA = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
                val clientA1 = clientFor(broker, SharedEndpointSecretStore(backing, endpointLock), prefsA)
                val stagedEntered = CountDownLatch(1)
                val releaseStaged = CountDownLatch(1)
                val stagedTimedOut = AtomicBoolean(false)
                clientA1.onStagedCredentialWritten = {
                    stagedEntered.countDown()
                    if (!releaseStaged.await(60, TimeUnit.SECONDS)) stagedTimedOut.set(true)
                }
                try {
                    assertTrue(clientA1.ui.value.linked)
                    broker.nextIdentity("replacement-a1", "dev-a1", "tok-replacement-a1")
                    val authA1 = async(Dispatchers.Default) { clientA1.pair("123456") }
                    assertTrue(stagedEntered.await(60, TimeUnit.SECONDS), "A1 must reach staged credential write")
                    val staged = assertNotNull(backing.get())
                    assertTrue("xmusic_connect_staged_v1" in staged)

                    // Retire A1, recreate B (different endpoint), then recreate A2 for the same endpoint with a fresh
                    // store wrapper instance sharing the backing and transaction lock (models Android stores).
                    clientA1.close()
                    val clientB = clientFor(broker, SharedEndpointSecretStore(BlockingSecretStore(), Any()), MemoryPrefs())
                    clientB.close()

                    val clientA2 = clientFor(broker, SharedEndpointSecretStore(backing, endpointLock), prefsA)
                    try {
                        assertTrue(clientA2.ui.value.linked, "A2 must restore the active credential from the staged envelope")
                        assertEquals("a1", clientA2.ui.value.accountId)
                        assertEquals("me", clientA2.ui.value.deviceId)
                        if (outcome == "signout") {
                            withTimeout(60_000) { clientA2.signOut() }
                            assertFalse(clientA2.ui.value.linked)
                            assertNull(backing.get())
                        } else {
                            broker.nextIdentity("a1", "me", "tok-initial")
                            clientA2.start()
                            assertTrue(awaitTrue(5_000) { clientA2.ui.value.ready && clientA2.syncSession.value != null })
                            broker.nextIdentity("a2-new", "dev-a2", "tok-a2-new")
                            val result = withTimeout(60_000) { clientA2.pair("654321") }
                            assertTrue(result.isSuccess, "A2 auth failed: ${result.exceptionOrNull()}")
                            val durable = assertNotNull(backing.get())
                            assertTrue("\"account_id\":\"a2-new\"" in durable && "\"device_token\":\"tok-a2-new\"" in durable)
                        }
                    } finally {
                        clientA2.close()
                    }

                    releaseStaged.countDown()
                    withTimeout(60_000) { clientA1.closeAndJoin(15_000) }
                    runCatching { withTimeout(60_000) { authA1.await() } }
                    assertFalse(stagedTimedOut.get(), "A1 staged gate must be released by the test thread")

                    val fresh = clientFor(broker, SharedEndpointSecretStore(backing, endpointLock), prefsA)
                    try {
                        if (outcome == "signout") {
                            assertFalse(fresh.ui.value.linked, "fresh client must keep A2 sign-out outcome")
                            assertNull(backing.get(), "A1 rollback must not resurrect a sign-out credential")
                        } else {
                            assertTrue(fresh.ui.value.linked, "fresh client must keep A2 authentication outcome")
                            assertEquals("a2-new", fresh.ui.value.accountId)
                            assertEquals("dev-a2", fresh.ui.value.deviceId)
                            val durable = assertNotNull(backing.get())
                            assertTrue("\"device_token\":\"tok-a2-new\"" in durable)
                        }
                    } finally {
                        fresh.close()
                    }
                } finally {
                    releaseStaged.countDown()
                    clientA1.close()
                }
            }
        }
    }

    @Test
    fun accountReplacementResetsPushDerivedStateAndPendingPairConfirm() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val client = clientFor(broker, BlockingSecretStore(), MemoryPrefs(mapOf("connect.manual.unlink" to "1")))
            try {
                broker.welcomeState = buildJsonObject {
                    put("rev", 50)
                    put("active_device_id", "old-active")
                    put("track_id", "old-track")
                    put("queue_ver", 50)
                }
                broker.welcomeQueue = buildJsonObject {
                    put("ver", 50)
                    put("context", "radio")
                    put("items", JsonArray(emptyList()))
                }
                assertTrue(client.pair("123456").isSuccess)
                assertTrue(awaitTrue(5_000) { client.ui.value.ready && client.syncSession.value != null })
                assertEquals(50, client.state.value.rev)
                assertEquals("old-track", client.state.value.trackId)
                assertEquals(50, client.queue.value.ver)
                broker.pushRaw(buildJsonObject {
                    put("t", "pair.confirm")
                    put("req_id", "pair-a")
                    put("device", buildJsonObject { put("name", "Phone A"); put("platform", "android") })
                })
                assertTrue(awaitTrue(5_000) { client.ui.value.pendingPairConfirm?.reqId == "pair-a" })

                broker.welcomeState = null
                broker.welcomeQueue = null
                broker.nextIdentity("a2", "me2", "tok-b")
                assertTrue(client.pair("654321").isSuccess)
                assertTrue(awaitTrue(5_000) { client.ui.value.ready && client.ui.value.accountId == "a2" && client.ui.value.deviceId == "me2" })
                assertEquals(0, client.state.value.rev, "B empty welcome must reset A's high state revision")
                assertNull(client.state.value.trackId)
                assertEquals(0, client.queue.value.ver, "B empty welcome must reset A's queue revision")
                assertTrue(client.queue.value.items.isEmpty())
                assertNull(client.ui.value.pendingPairConfirm, "A's pending pairing confirmation must not survive account replacement")
                assertNull(client.ui.value.profileEmail)
                assertNull(client.ui.value.profileName)

                val staleResponse = client.respondPairConfirm("pair-a", true)
                assertTrue(staleResponse.isFailure, "stale pair confirmation response must fail")
                assertTrue(broker.receivedMessages("pair.approve").isEmpty(), "stale confirmation must never be sent on B's socket")

                broker.pushRaw(buildJsonObject {
                    put("t", "state")
                    put("state", buildJsonObject { put("rev", 1); put("track_id", "b-track") })
                })
                broker.pushRaw(buildJsonObject {
                    put("t", "queue")
                    put("queue", buildJsonObject { put("ver", 1); put("context", "radio"); put("items", JsonArray(emptyList())) })
                })
                assertTrue(awaitTrue(5_000) { client.state.value.rev == 1 && client.state.value.trackId == "b-track" },
                    "lower B state revision must apply after account reset")
                assertTrue(awaitTrue(5_000) { client.queue.value.ver == 1 },
                    "lower B queue revision must apply after account reset")
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun queuedRemoteCommandCannotMutatePlayerAfterSignOutInvalidatesSession() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val http = HttpClient { install(WebSockets) }
            val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
            val client = ConnectClient(
                http = http,
                secrets = BlockingSecretStore(),
                prefs = prefs,
                device = { DeviceInfo("pc", "windows", "model", "1.0") },
                urlProvider = { broker.url() },
                userAgent = "xMusic/test",
            )
            val engine = FakeEngine()
            val player = Player(InnerTube(http, prefs), http, engine, HostDeviceKind.PC)
            val releaseSerial = CountDownLatch(1)
            val releaseRevoke = CountDownLatch(1)
            try {
                assertTrue(client.pair("123456").isSuccess)
                assertTrue(awaitTrue(5_000) { client.ui.value.ready && client.syncSession.value != null })
                player.restoreVolume(0.75f)
                assertEquals(0.75f, player.ui.value.volume)

                // Occupy the player's serial dispatcher before attaching so the remote command queues behind an
                // unrevoked session (the collector is queued on the same serial dispatcher).
                val serialBlocked = CountDownLatch(1)
                val serialTimedOut = AtomicBoolean(false)
                val park = async(Dispatchers.Default) {
                    player.parkIfIdle(ResumePoint(listOf(Song(videoId = "gate-track", title = "Gate")), 0, 0L, false)) {
                        serialBlocked.countDown()
                        if (!releaseSerial.await(60, TimeUnit.SECONDS)) serialTimedOut.set(true)
                        false
                    }
                }
                assertTrue(serialBlocked.await(60, TimeUnit.SECONDS), "player serial barrier must be occupied")
                player.attachConnect(client)

                val handler = assertNotNull(client.onCmdEnvelopeScoped, "player must install the session-authorized command handler")
                val commandEntered = CountDownLatch(1)
                val commandFinished = CountDownLatch(1)
                client.onCmdEnvelopeScoped = { auth, env ->
                    commandEntered.countDown()
                    try {
                        handler(auth, env)
                    } finally {
                        commandFinished.countDown()
                    }
                }
                broker.pushRaw(buildJsonObject {
                    put("t", "cmd")
                    put("id", "cmd-stale")
                    put("from", "d_phone")
                    put("action", "set_volume")
                    put("args", buildJsonObject { put("volume", 0.1) })
                })
                assertTrue(commandEntered.await(60, TimeUnit.SECONDS), "remote command must reach the player callback boundary")

                val revokeEntered = CountDownLatch(1)
                val revokeTimedOut = AtomicBoolean(false)
                broker.beforeReply("device.revoke") {
                    revokeEntered.countDown()
                    if (!releaseRevoke.await(60, TimeUnit.SECONDS)) revokeTimedOut.set(true)
                }
                val signOut = async(Dispatchers.Default) { client.signOut() }
                assertTrue(revokeEntered.await(60, TimeUnit.SECONDS), "sign-out must invalidate the epoch before awaiting device.revoke")

                releaseSerial.countDown()
                assertFalse(withTimeout(60_000) { park.await() }, "gate callback must not park a queue")
                assertTrue(commandFinished.await(60, TimeUnit.SECONDS), "queued command must finish its serial boundary check")
                assertEquals(0.75f, player.ui.value.volume, "stale queued command must not mutate playback volume after sign-out")
                assertFalse(serialTimedOut.get(), "player serial barrier must be released by the test thread")

                releaseRevoke.countDown()
                withTimeout(60_000) { signOut.await() }
                assertFalse(revokeTimedOut.get(), "revoke gate must be released by the test thread")
                // Assert the broker actually reached the processing boundary for the signed-out connection (its
                // socket-reading thread is no longer parked in the revoke hook) before checking for stale acks.
                assertTrue(
                    awaitTrue(5_000) { broker.liveConnections() == 0 },
                    "broker must finish processing and close the signed-out connection",
                )
                assertTrue(broker.receivedMessages("cmd.result").none { it["re"]?.toString()?.contains("cmd-stale") == true })
            } finally {
                releaseSerial.countDown()
                releaseRevoke.countDown()
                runCatching { withTimeoutOrNull(15_000) { player.shutdown() } }
                client.close()
                http.close()
            }
        }
    }


    @Test
    fun retiredClientSignOutCannotClearNewerCredentialOrSharedMarkerPrefs() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val c1 = """{"device_token":"tok-a1","account_id":"a1","device_id":"me"}"""
            val backing = BlockingSecretStore(c1)
            val endpointLock = Any()
            val sharedPrefs = MemoryPrefs()
            val a1 = clientFor(broker, SharedEndpointSecretStore(backing, endpointLock), sharedPrefs)
            val revokeEntered = CountDownLatch(1)
            val releaseRevoke = CountDownLatch(1)
            val revokeTimedOut = AtomicBoolean(false)
            val clearEntered = CountDownLatch(1)
            val releaseClear = CountDownLatch(1)
            val clearTimedOut = AtomicBoolean(false)
            var a2: ConnectClient? = null
            var a3: ConnectClient? = null
            try {
                broker.nextIdentity("a1", "me", "tok-a1")
                a1.onBeforeCredentialClear = {
                    clearEntered.countDown()
                    if (!releaseClear.await(60, TimeUnit.SECONDS)) clearTimedOut.set(true)
                }
                broker.beforeReply("device.revoke") {
                    revokeEntered.countDown()
                    if (!releaseRevoke.await(60, TimeUnit.SECONDS)) revokeTimedOut.set(true)
                }
                a1.start()
                assertTrue(awaitTrue(5_000) { a1.ui.value.ready && a1.syncSession.value != null }, "A1 must authenticate")
                val signOut = async(Dispatchers.Default) { a1.signOut() }
                assertTrue(revokeEntered.await(60, TimeUnit.SECONDS), "A1 sign-out must suspend awaiting device.revoke")
                a1.close() // retire A1 while its sign-out is awaiting broker revocation
                assertTrue(clearEntered.await(60, TimeUnit.SECONDS), "A1 sign-out must reach the local clear boundary")

                broker.nextIdentity("a2", "dev-a2", "tok-a2")
                val clientA2 = clientFor(broker, SharedEndpointSecretStore(backing, endpointLock), sharedPrefs)
                a2 = clientA2
                assertTrue(clientA2.ui.value.linked, "A2 must restore A1's credential before authenticating")
                clientA2.start()
                assertTrue(
                    awaitTrue(5_000) { clientA2.ui.value.ready && clientA2.ui.value.accountId == "a2" },
                    "A2 must authenticate its replacement identity",
                )
                val a2Pair = clientA2.pair("654321")
                assertTrue(a2Pair.isSuccess, "A2 authentication must succeed: ${a2Pair.exceptionOrNull()}")
                val c2 = assertNotNull(backing.get())
                assertEquals("tok-a2", credentialField(c2, "device_token"))
                assertEquals("a2", credentialField(c2, "account_id"))
                assertEquals("dev-a2", credentialField(c2, "device_id"))

                // Resume A1's suspended sign-out (revoke reply and/or retired-rpc failure) only after A2 committed.
                releaseRevoke.countDown()
                assertFalse(revokeTimedOut.get(), "revoke gate must be released by the test thread")
                releaseClear.countDown()
                withTimeout(60_000) { signOut.await() }
                assertFalse(clearTimedOut.get(), "A1 clear gate must be released by the test thread")
                assertEquals(c2, backing.get(), "stale A1 sign-out must not clear A2's exact credential")
                assertNull(sharedPrefs.get("connect.manual.unlink"), "stale A1 sign-out must not write manual unlink")
                assertNull(sharedPrefs.get("connect.signout.pending"), "stale A1 sign-out must not write pending marker")

                // Reconstruct A3 from the preserved store and prove A2's exact credential performs outbound auth.token.
                val clientA3 = clientFor(broker, SharedEndpointSecretStore(backing, endpointLock), sharedPrefs)
                a3 = clientA3
                assertEquals("a2", clientA3.ui.value.accountId)
                assertEquals("dev-a2", clientA3.ui.value.deviceId)
                broker.nextIdentity("a2", "dev-a2", "tok-a2")
                val authTokensBefore = broker.receivedMessages("auth.token").size
                clientA3.start()
                assertTrue(
                    awaitTrue(5_000) {
                        clientA3.ui.value.ready && clientA3.syncSession.value?.let(clientA3::isCurrent) == true
                    },
                    "reconstructed A3 must authenticate with A2's credential",
                )
                val authTokens = broker.receivedMessages("auth.token")
                assertTrue(authTokens.size > authTokensBefore, "reconstructed A3 must send auth.token")
                assertEquals("tok-a2", authTokens.last()["token"]?.jsonPrimitive?.content)
            } finally {
                releaseClear.countDown()
                releaseRevoke.countDown()
                a3?.close()
                a2?.close()
                a1.close()
            }
        }
    }

    @Test
    fun staleRetiredClientRevokedDeviceAndBadTokenCleanupCannotClearNewerCredential() = runBlocking<Unit> {
        for (mode in listOf("close4001", "close4002", "bad_token")) {
            DesktopTestBroker().use { broker ->
                val tokenA1 = "tok-a1-$mode"
                val c1 = """{"device_token":"$tokenA1","account_id":"a1","device_id":"me"}"""
                val backing = BlockingSecretStore(c1)
                val endpointLock = Any()
                val sharedPrefs = MemoryPrefs()
                val a1 = clientFor(broker, SharedEndpointSecretStore(backing, endpointLock), sharedPrefs)
                val clearEntered = CountDownLatch(1)
                val releaseClear = CountDownLatch(1)
                val clearTimedOut = AtomicBoolean(false)
                var a2: ConnectClient? = null
                try {
                    broker.nextIdentity("a1", "me", tokenA1)
                    if (mode == "bad_token") {
                        broker.failNextAuth("bad_token")
                    } else {
                        broker.closeNextReply("auth.token", if (mode == "close4001") 4001 else 4002, "device removed")
                    }
                    a1.onBeforeCredentialClear = {
                        clearEntered.countDown()
                        if (!releaseClear.await(60, TimeUnit.SECONDS)) clearTimedOut.set(true)
                    }
                    a1.start()
                    assertTrue(clearEntered.await(60, TimeUnit.SECONDS), "$mode must reach destructive cleanup")

                    val tokenA2 = "tok-a2-$mode"
                    broker.nextIdentity("a2-$mode", "dev-a2", tokenA2)
                    val clientA2 = clientFor(broker, SharedEndpointSecretStore(backing, endpointLock), sharedPrefs)
                    a2 = clientA2
                    clientA2.start()
                    assertTrue(
                        awaitTrue(5_000) {
                            clientA2.ui.value.ready && clientA2.ui.value.accountId == "a2-$mode"
                        },
                        "$mode: A2 must authenticate its replacement identity",
                    )
                    val a2Pair = clientA2.pair("654321")
                    assertTrue(
                        a2Pair.isSuccess,
                        "$mode: A2 authentication must succeed: ${a2Pair.exceptionOrNull()} " +
                            "trace=${broker.trace()} authPair=${broker.receivedMessages("auth.pair").size} " +
                            "hellos=${broker.receivedMessages("hello").size} a2ui=${clientA2.ui.value}",
                    )
                    val c2 = assertNotNull(backing.get())
                    assertEquals(tokenA2, credentialField(c2, "device_token"))

                    a1.close()
                    releaseClear.countDown()
                    withTimeout(15_000) { a1.closeAndJoin(10_000) }
                    assertFalse(clearTimedOut.get(), "$mode clear gate must be released by the test thread")
                    assertEquals(c2, backing.get(), "$mode stale cleanup must not clear A2's exact credential")
                    assertNull(sharedPrefs.get("connect.manual.unlink"), "$mode stale cleanup must not write manual unlink")
                    assertNull(sharedPrefs.get("connect.signout.pending"), "$mode stale cleanup must not write marker")
                    val ticketA2 = assertNotNull(clientA2.syncSession.value)
                    assertTrue(clientA2.isCurrent(ticketA2), "$mode must leave A2's live session current")
                } finally {
                    releaseClear.countDown()
                    a2?.close()
                    a1.close()
                }
            }
        }
    }

    @Test
    fun queuedPublicationAcrossAccountReplacementNeverUsesReplacementSession() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val client = clientFor(broker, BlockingSecretStore(), MemoryPrefs(mapOf("connect.manual.unlink" to "1")))
            try {
                assertTrue(client.pair("123456").isSuccess)
                awaitSyncSession(client)
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val timedOut = AtomicBoolean(false)
                val firstGate = AtomicBoolean(true)
                client.onPublishAdmissionForTest = {
                    if (firstGate.compareAndSet(true, false)) {
                        entered.countDown()
                        if (!release.await(60, TimeUnit.SECONDS)) timedOut.set(true)
                    }
                }
                val results = Collections.synchronizedList(ArrayList<Boolean>())
                val resultsDone = CountDownLatch(2)
                val first = async(Dispatchers.Default) {
                    client.publish(buildJsonObject { put("track_id", "stale-a") }) { ok ->
                        results.add(ok)
                        resultsDone.countDown()
                    }
                }
                assertTrue(entered.await(60, TimeUnit.SECONDS), "first publish must hold publishLock")
                // UNDISPATCHED publish starts synchronously and suspends immediately behind the held publishLock.
                client.publish(buildJsonObject { put("track_id", "queued-a") }) { ok ->
                    results.add(ok)
                    resultsDone.countDown()
                }

                broker.nextIdentity("a2", "dev2", "tok2")
                assertTrue(client.pair("654321").isSuccess, "replacement account authentication must succeed")
                assertTrue(
                    awaitTrue(5_000) { client.ui.value.ready && client.ui.value.accountId == "a2" },
                    "replacement account must become ready",
                )
                release.countDown()
                first.await()
                assertTrue(resultsDone.await(60, TimeUnit.SECONDS), "both publications must complete")
                assertFalse(timedOut.get(), "publish admission gate must be released by the test thread")
                assertTrue(results.all { !it }, "stale queued publications must report failure: $results")
                assertTrue(broker.receivedMessages("state.put").isEmpty(), "stale publications must not send state.put through B")
                assertEquals(0, client.state.value.rev, "stale publications must not mutate B's reset state")
                assertNull(client.state.value.trackId)
            } finally {
                client.onPublishAdmissionForTest = null
                client.close()
            }
        }
    }

    @Test
    fun delayedPublishedReplyAcrossAccountReplacementDoesNotMutateResetState() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val client = clientFor(broker, BlockingSecretStore(), MemoryPrefs(mapOf("connect.manual.unlink" to "1")))
            try {
                assertTrue(client.pair("123456").isSuccess)
                val ticketA = awaitSyncSession(client)
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val timedOut = AtomicBoolean(false)
                client.onBeforePublishedEchoForTest = { ticket ->
                    if (ticket === ticketA) {
                        entered.countDown()
                        if (!release.await(60, TimeUnit.SECONDS)) timedOut.set(true)
                    }
                }
                val result = CompletableDeferred<Boolean>()
                val publication = async(Dispatchers.Default) {
                    client.publish(buildJsonObject { put("track_id", "stale-echo") }) { ok ->
                        result.complete(ok)
                    }
                }
                assertTrue(entered.await(60, TimeUnit.SECONDS), "A's state.put reply must be delivered before B replacement")
                assertEquals(1, broker.receivedMessages("state.put").size)

                broker.nextIdentity("a2", "dev2", "tok2")
                assertTrue(client.pair("654321").isSuccess, "replacement account authentication must succeed")
                assertTrue(
                    awaitTrue(5_000) { client.ui.value.ready && client.ui.value.accountId == "a2" },
                    "replacement account must become ready",
                )
                assertEquals(0, client.state.value.rev)
                assertNull(client.state.value.trackId)

                release.countDown()
                assertFalse(withTimeout(10_000) { result.await() }, "delayed A echo must not report success")
                publication.await()
                assertFalse(timedOut.get(), "published echo gate must be released by the test thread")
                assertEquals(0, client.state.value.rev, "delayed A echo must not mutate B's reset state")
                assertNull(client.state.value.trackId)
                assertEquals(1, broker.receivedMessages("state.put").size, "no stale state.put may be sent through B")
            } finally {
                client.onBeforePublishedEchoForTest = null
                client.close()
            }
        }
    }

    @Test
    fun samePairRequestIdAcrossReplacementRequiresOriginatingRequestIdentity() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val client = clientFor(broker, BlockingSecretStore(), MemoryPrefs(mapOf("connect.manual.unlink" to "1")))
            try {
                assertTrue(client.pair("123456").isSuccess)
                awaitSyncSession(client)
                broker.pushRaw(buildJsonObject {
                    put("t", "pair.confirm")
                    put("req_id", "shared-id")
                    put("device", buildJsonObject { put("name", "Phone A"); put("platform", "android") })
                })
                assertTrue(awaitTrue(5_000) { client.ui.value.pendingPairConfirm?.reqId == "shared-id" })
                val requestA = assertNotNull(client.ui.value.pendingPairConfirm)

                broker.nextIdentity("a2", "dev2", "tok2")
                assertTrue(client.pair("654321").isSuccess, "replacement account authentication must succeed")
                assertTrue(
                    awaitTrue(5_000) { client.ui.value.ready && client.ui.value.accountId == "a2" },
                    "replacement account must become ready",
                )
                assertNull(client.ui.value.pendingPairConfirm)

                broker.pushRaw(buildJsonObject {
                    put("t", "pair.confirm")
                    put("req_id", "shared-id")
                    put("device", buildJsonObject { put("name", "Phone B"); put("platform", "android") })
                })
                assertTrue(
                    awaitTrue(5_000) {
                        client.ui.value.pendingPairConfirm?.reqId == "shared-id" &&
                            client.ui.value.pendingPairConfirm?.deviceName == "Phone B"
                    },
                )
                val requestB = assertNotNull(client.ui.value.pendingPairConfirm)
                assertTrue(requestA !== requestB, "same req_id on the replacement session must be a distinct request identity")

                val stale = client.respondPairConfirm(requestA, true)
                assertTrue(stale.isFailure, "delayed callback carrying A's request identity must be rejected")
                assertIs<ConnectException>(stale.exceptionOrNull()).also {
                    assertEquals("stale_pair_confirm", it.code)
                }
                assertTrue(broker.receivedMessages("pair.approve").isEmpty(), "stale identity must not approve B's request")
                assertTrue(client.ui.value.pendingPairConfirm === requestB, "stale identity must not consume B's pending request")

                val accepted = client.respondPairConfirm(requestB, true)
                assertTrue(accepted.isSuccess, "current request identity must be approved: ${accepted.exceptionOrNull()}")
                val approvals = broker.receivedMessages("pair.approve")
                assertEquals(1, approvals.size, "current pair.approve must be sent on B's session")
                assertEquals("shared-id", approvals[0]["req_id"]?.jsonPrimitive?.content)
                assertEquals("true", approvals[0]["approve"]?.jsonPrimitive?.content)
                assertNull(client.ui.value.pendingPairConfirm)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun signOutInvalidatesLiveTicketBeforeRevokeCompletes() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val client = clientFor(broker, BlockingSecretStore(), MemoryPrefs(mapOf("connect.manual.unlink" to "1")))
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val timedOut = AtomicBoolean(false)
            try {
                assertTrue(client.pair("123456").isSuccess)
                val ticket = awaitSyncSession(client)
                broker.beforeReply("device.revoke") {
                    entered.countDown()
                    if (!release.await(60, TimeUnit.SECONDS)) timedOut.set(true)
                }
                val signOut = async(Dispatchers.Default) { client.signOut() }
                assertTrue(entered.await(60, TimeUnit.SECONDS), "sign-out must reach device.revoke")
                assertFalse(client.isCurrent(ticket), "ticket must be invalid at sign-out initiation while revoke is outstanding")
                assertNull(client.syncSession.value)
                assertFalse(
                    client.withSessionOwnership(ticket) { client.isCurrent(ticket) },
                    "ownership block must observe the invalidated ticket while revoke is outstanding",
                )
                release.countDown()
                withTimeout(60_000) { signOut.await() }
                assertFalse(timedOut.get(), "revoke gate must be released by the test thread")
                assertFalse(client.isCurrent(ticket))
                assertFalse(client.ui.value.linked)
            } finally {
                release.countDown()
                client.close()
            }
        }
    }

    @Test
    fun sessionOwnershipBlockSerializesSignOutInvalidationAndAllowsFinalGuard() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val client = clientFor(broker, BlockingSecretStore(), MemoryPrefs(mapOf("connect.manual.unlink" to "1")))
            val entered = CountDownLatch(1)
            val checkNow = CountDownLatch(1)
            val observed = CountDownLatch(1)
            val release = CountDownLatch(1)
            val timedOut = AtomicBoolean(false)
            val stillCurrent = AtomicBoolean(false)
            var blockThread: Thread? = null
            try {
                assertTrue(client.pair("123456").isSuccess)
                val ticket = awaitSyncSession(client)
                blockThread = thread(isDaemon = true, name = "session-ownership-gate") {
                    client.withSessionOwnership(ticket) {
                        entered.countDown()
                        if (!checkNow.await(60, TimeUnit.SECONDS)) timedOut.set(true)
                        stillCurrent.set(client.isCurrent(ticket))
                        observed.countDown()
                        if (!release.await(60, TimeUnit.SECONDS)) timedOut.set(true)
                    }
                }
                assertTrue(entered.await(60, TimeUnit.SECONDS), "ownership block must hold the shared monitor")
                val invalidationAttempted = CountDownLatch(1)
                client.onSignOutInvalidationAttempt = { invalidationAttempted.countDown() }
                val signOut = async(Dispatchers.Default) { client.signOut() }
                assertTrue(invalidationAttempted.await(60, TimeUnit.SECONDS), "sign-out must attempt invalidation")
                checkNow.countDown()
                assertTrue(observed.await(60, TimeUnit.SECONDS), "ownership block must finish its isCurrent guard")
                assertTrue(stillCurrent.get(), "ticket must remain current inside the ownership block despite sign-out attempt")
                assertFalse(signOut.isCompleted, "sign-out invalidation must wait for the ownership block")
                release.countDown()
                withTimeout(60_000) { signOut.await() }
                blockThread.join(5_000)
                assertFalse(timedOut.get(), "ownership gate latches must be released by the test thread")
                assertNotNull(ticket)
                assertFalse(client.isCurrent(ticket), "sign-out must invalidate the ticket after the ownership block exits")
                assertNull(client.syncSession.value)
            } finally {
                release.countDown()
                checkNow.countDown()
                blockThread?.join(1_000)
                client.onSignOutInvalidationAttempt = null
                client.close()
            }
        }
    }

    @Test
    fun sendRtcScopedUsesCapturedTicketAndRejectsReplacementAtAdmissionBoundary() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val client = clientFor(broker, BlockingSecretStore(), MemoryPrefs(mapOf("connect.manual.unlink" to "1")))
            val entered = CountDownLatch(1)
            val release = CountDownLatch(1)
            val timedOut = AtomicBoolean(false)
            try {
                assertTrue(client.pair("123456").isSuccess)
                val ticketA = awaitSyncSession(client)
                client.sendRtcScoped(
                    ticketA,
                    "rtc.answer",
                    "peer",
                    "sid-1",
                    buildJsonObject { put("sdp", "answer-a") },
                )
                assertTrue(awaitTrue(5_000) { broker.receivedMessages("rtc.answer").size == 1 }, "scoped RTC send must deliver")
                val answer = broker.receivedMessages("rtc.answer")[0]
                assertEquals("peer", answer["to"]?.jsonPrimitive?.content)
                assertEquals("sid-1", answer["sid"]?.jsonPrimitive?.content)
                assertEquals("answer-a", answer["sdp"]?.jsonPrimitive?.content)

                broker.nextIdentity("a2", "dev2", "tok2")
                assertTrue(client.pair("654321").isSuccess, "replacement account authentication must succeed")
                awaitSyncSession(client)
                val stale = runCatching { client.sendRtcScoped(ticketA, "rtc.ice", "peer", "sid-1") }
                assertIs<ConnectException>(stale.exceptionOrNull()).also { assertEquals("stale_session", it.code) }
                assertTrue(broker.receivedMessages("rtc.ice").isEmpty(), "stale old-ticket RTC send must not use replacement socket")

                val ticketB = awaitSyncSession(client)
                client.rtcSendAdmissionForTest = { ticket ->
                    if (ticket === ticketB) {
                        entered.countDown()
                        if (!release.await(60, TimeUnit.SECONDS)) timedOut.set(true)
                    }
                }
                val pending = async(Dispatchers.Default) {
                    runCatching { client.sendRtcScoped(ticketB, "rtc.close", "peer", "sid-2") }
                }
                assertTrue(entered.await(60, TimeUnit.SECONDS), "scoped RTC send must reach final admission boundary")
                broker.nextIdentity("a3", "dev3", "tok3")
                assertTrue(client.pair("789012").isSuccess, "second replacement authentication must succeed")
                assertTrue(
                    awaitTrue(5_000) { client.ui.value.ready && client.ui.value.accountId == "a3" },
                    "second replacement account must become ready",
                )
                release.countDown()
                val failed = pending.await()
                assertIs<ConnectException>(failed.exceptionOrNull()).also { assertEquals("stale_session", it.code) }
                assertFalse(timedOut.get(), "RTC admission gate must be released by the test thread")
                assertTrue(broker.receivedMessages("rtc.close").isEmpty(), "replacement at admission must not send on any socket")
            } finally {
                release.countDown()
                client.rtcSendAdmissionForTest = null
                client.close()
            }
        }
    }

    private fun createDiscardableFallbackClient(): Pair<WeakReference<PlainSecretStore>, WeakReference<ConnectClient>> {
        val store = PlainSecretStore("""{"device_token":"tok","account_id":"a1","device_id":"me"}""")
        val http = HttpClient { install(WebSockets) }
        val client = ConnectClient(
            http = http,
            secrets = store,
            prefs = MemoryPrefs(),
            device = { DeviceInfo("pc", "windows", "model", "1.0") },
            urlProvider = { "ws://127.0.0.1:9/never-connected" },
            userAgent = "xMusic/test",
        )
        val refs = WeakReference(store) to WeakReference(client)
        client.close()
        runCatching { http.close() }
        return refs
    }

    @Test
    fun fallbackCredentialLockSerializesByPlainStoreIdentity() = runBlocking<Unit> {
        val saved = """{"device_token":"tok","account_id":"a1","device_id":"me"}"""
        val store = PlainSecretStore(saved)
        val http = HttpClient { install(WebSockets) }
        val client = ConnectClient(
            http = http,
            secrets = store,
            prefs = MemoryPrefs(),
            device = { DeviceInfo("pc", "windows", "model", "1.0") },
            urlProvider = { "ws://127.0.0.1:9/never-connected" },
            userAgent = "xMusic/test",
        )
        val held = CountDownLatch(1)
        val release = CountDownLatch(1)
        val holderTimedOut = AtomicBoolean(false)
        val holder = thread(isDaemon = true, name = "fallback-lock-holder") {
            synchronized(store) {
                held.countDown()
                if (!release.await(60, TimeUnit.SECONDS)) holderTimedOut.set(true)
            }
        }
        try {
            assertTrue(client.ui.value.linked)
            assertTrue(held.await(60, TimeUnit.SECONDS), "test thread must hold the plain store identity monitor")
            val reachedClear = CountDownLatch(1)
            client.onBeforeCredentialClear = { reachedClear.countDown() }
            val signOut = async(Dispatchers.Default) { client.signOut() }
            assertTrue(reachedClear.await(60, TimeUnit.SECONDS), "signOut must reach the credential clear boundary")
            delay(150)
            assertFalse(signOut.isCompleted, "fallback credential lock must block on the plain store identity monitor")
            assertEquals(saved, store.value, "credential must not be cleared while the identity lock is held")
            release.countDown()
            withTimeout(15_000) { signOut.await() }
            assertFalse(holderTimedOut.get(), "identity lock holder must release cleanly")
            assertNull(store.value)
            assertFalse(client.ui.value.linked)
            assertFalse(client.ui.value.signOutPending)
        } finally {
            release.countDown()
            holder.join(1_000)
            client.onBeforeCredentialClear = null
            client.close()
            runCatching { http.close() }
        }
    }

    private fun assertWeakReferencesCollectable(vararg refs: WeakReference<*>) {
        var witnessObject: Any? = Any()
        val witness = WeakReference(witnessObject)
        witnessObject = null
        var attempts = 0
        while (attempts < 200 && (refs.any { it.get() != null } || witness.get() != null)) {
            System.gc()
            Thread.sleep(10)
            attempts++
        }
        if (refs.all { it.get() == null }) return
        if (witness.get() != null) {
            println("skipping explicit-GC collection assertion after $attempts attempts: independent witness was not collected")
            return
        }
        assertTrue(
            refs.all { it.get() == null },
            "discarded objects must be collectable once explicit GC demonstrably collected the independent witness",
        )
    }

    @Test
    fun fallbackCredentialLockRegistryDoesNotRetainDiscardedStoresOrClients() {
        val (storeRef, clientRef) = createDiscardableFallbackClient()
        assertWeakReferencesCollectable(storeRef, clientRef)
    }

    @Test
    fun credentialReadFailureDuringSignOutAndRevokedTokenPathsInvalidatesLocallyAndRecoversSafely() = runBlocking<Unit> {
        val saved = """{"device_token":"tok-saved","account_id":"a1","device_id":"me"}"""
        val replacement = """{"device_token":"tok-replacement","account_id":"a2","device_id":"me2"}"""
        fun offlineClient(secrets: SecretStore, prefs: Prefs): ConnectClient = ConnectClient(
            http = HttpClient { install(WebSockets) },
            secrets = secrets,
            prefs = prefs,
            device = { DeviceInfo("pc", "windows", "model", "1.0") },
            urlProvider = { "ws://127.0.0.1:9/never-connected" },
            userAgent = "xMusic/test",
        )

        // Offline sign-out with an unreadable ownership check must still unlink locally and recover safely.
        for (outcome in listOf("delete", "preserve")) {
            val prefs = MemoryPrefs()
            val secrets = BlockingSecretStore(saved)
            val client = offlineClient(secrets, prefs)
            try {
                assertTrue(client.ui.value.linked)
                secrets.failGet = true
                withTimeout(15_000) { client.signOut() }
                assertFalse(client.ui.value.linked, "offline sign-out must unlink locally despite unreadable storage")
                assertFalse(client.ui.value.connected)
                assertFalse(client.ui.value.ready)
                assertTrue(client.ui.value.signOutPending, "unreadable sign-out must surface pending persistence honestly")
                assertNull(client.syncSession.value)
                assertEquals("1", prefs.get("connect.signout.pending"))
            } finally {
                secrets.failGet = false
                client.close()
            }
            assertEquals(saved, secrets.get(), "unreadable ownership must not delete shared storage")
            if (outcome == "preserve") secrets.put(replacement)
            val fresh = offlineClient(secrets, prefs)
            try {
                if (outcome == "delete") {
                    assertFalse(fresh.ui.value.linked, "restart recovery must delete the recorded credential")
                    assertFalse(fresh.ui.value.signOutPending)
                    assertNull(secrets.get())
                    assertNull(prefs.get("connect.signout.pending"))
                    assertEquals("1", prefs.get("connect.manual.unlink"), "recovery completes explicit sign-out unlink")
                } else {
                    assertTrue(fresh.ui.value.linked, "restart recovery must not delete a replacement credential")
                    assertEquals("a2", fresh.ui.value.accountId)
                    assertEquals("me2", fresh.ui.value.deviceId)
                    assertFalse(fresh.ui.value.signOutPending)
                    assertEquals(replacement, secrets.get())
                    assertNull(prefs.get("connect.signout.pending"))
                    assertNull(prefs.get("connect.manual.unlink"), "replacement must not inherit the stale sign-out flag")
                }
            } finally {
                fresh.close()
            }
        }

        // Each revoked-token path must locally invalidate, settle without tight-loop reconnect, and recover safely.
        for (mode in listOf("close4001", "close4002", "bad_token")) {
            for (outcome in listOf("delete", "preserve")) {
                DesktopTestBroker().use { broker ->
                    val prefs = MemoryPrefs()
                    val secrets = BlockingSecretStore(saved)
                    val client = clientFor(broker, secrets, prefs)
                    val idle = CountDownLatch(1)
                    client.onLoopWaitingForWork = { idle.countDown() }
                    try {
                        assertTrue(client.ui.value.linked)
                        broker.nextIdentity("a1", "me", "tok-saved")
                        if (mode == "bad_token") {
                            broker.failNextAuth("bad_token")
                        } else {
                            broker.closeNextReply("auth.token", if (mode == "close4001") 4001 else 4002, "revoked")
                        }
                        secrets.failGet = true
                        client.start()
                        assertTrue(
                            awaitTrue(10_000) { client.ui.value.signOutPending && !client.ui.value.linked },
                            "$mode must clear local link and surface pending recovery",
                        )
                        assertFalse(client.ui.value.connected)
                        assertFalse(client.ui.value.ready)
                        assertNull(client.syncSession.value)
                        assertTrue(
                            idle.await(10_000, TimeUnit.MILLISECONDS),
                            "$mode loop must settle idle after fatal cleanup",
                        )
                        val connectionsAfterIdle = broker.connections.get()
                        val attemptsAfterIdle = broker.receivedMessages("auth.token").size
                        assertEquals(1, attemptsAfterIdle, "$mode must attempt the saved token only once")
                        delay(800)
                        assertEquals(connectionsAfterIdle, broker.connections.get(), "$mode must not tight-loop reconnect")
                        assertEquals(attemptsAfterIdle, broker.receivedMessages("auth.token").size)
                        assertEquals("1", prefs.get("connect.signout.pending"))
                        assertNull(client.ui.value.error, "$mode cleanup failure must not leave a stale attempt error")
                    } finally {
                        secrets.failGet = false
                        client.close()
                    }
                    assertEquals(saved, secrets.get(), "$mode unreadable ownership must not delete shared storage")
                    if (outcome == "preserve") secrets.put(replacement)
                    val fresh = clientFor(broker, secrets, prefs)
                    try {
                        if (outcome == "delete") {
                            assertFalse(fresh.ui.value.linked, "$mode restart recovery must delete the recorded credential")
                            assertFalse(fresh.ui.value.signOutPending)
                            assertNull(secrets.get())
                            assertNull(prefs.get("connect.signout.pending"))
                        } else {
                            assertTrue(fresh.ui.value.linked, "$mode restart recovery must preserve a replacement credential")
                            assertEquals("a2", fresh.ui.value.accountId)
                            assertEquals("me2", fresh.ui.value.deviceId)
                            assertFalse(fresh.ui.value.signOutPending)
                            assertEquals(replacement, secrets.get())
                            assertNull(prefs.get("connect.signout.pending"))
                            assertNull(prefs.get("connect.manual.unlink"), "$mode replacement must keep shared prefs clean")
                        }
                    } finally {
                        fresh.close()
                    }
                }
            }
        }
    }

    @Test
    fun destructiveRpcsPinOriginAndRejectReplacementAtAdmission() = runBlocking<Unit> {
        for (operation in listOf("revoke", "delete", "signOut")) {
            DesktopTestBroker().use { broker ->
                val secrets = BlockingSecretStore()
                val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
                val client = clientFor(broker, secrets, prefs)
                val entered = CountDownLatch(1)
                val release = CountDownLatch(1)
                val timedOut = AtomicBoolean(false)
                val destructiveType = if (operation == "delete") "account.delete" else "device.revoke"
                try {
                    assertTrue(client.pair("123456").isSuccess)
                    assertTrue(awaitTrue(5_000) { client.ui.value.ready && client.syncSession.value != null })
                    client.onDestructiveRpcAdmissionForTest = { type ->
                        if (type == destructiveType) {
                            entered.countDown()
                            if (!release.await(60, TimeUnit.SECONDS)) timedOut.set(true)
                        }
                    }
                    val action = async<Result<Unit>?>(Dispatchers.Default) {
                        when (operation) {
                            "revoke" -> {
                                client.revoke("peer-device")
                                null
                            }
                            "delete" -> client.deleteAccount("id-token", "challenge-delete")
                            else -> {
                                client.signOut()
                                null
                            }
                        }
                    }
                    assertTrue(entered.await(60, TimeUnit.SECONDS), "$operation must reach destructive RPC admission")
                    broker.nextIdentity("a2", "dev2", "tok-b")
                    assertTrue(
                        withTimeout(15_000) { client.pair("654321") }.isSuccess,
                        "$operation replacement login must succeed while the old operation is gated",
                    )
                    assertTrue(
                        awaitTrue(5_000) {
                            client.ui.value.ready && client.ui.value.accountId == "a2" &&
                                client.ui.value.deviceId == "dev2"
                        },
                        "$operation replacement must become ready",
                    )
                    val ticketB = assertNotNull(client.syncSession.value)
                    release.countDown()
                    val result = withTimeout(15_000) { action.await() }
                    if (operation == "delete") {
                        assertTrue(result?.isFailure == true, "deleteAccount must fail when its origin is replaced")
                        assertEquals("stale_session", (result.exceptionOrNull() as? ConnectException)?.code)
                    }
                    assertFalse(timedOut.get(), "$operation admission gate must release cleanly")
                    assertTrue(
                        broker.receivedMessages(destructiveType).isEmpty(),
                        "$operation destructive request must not reach replacement session B",
                    )
                    assertTrue(client.ui.value.linked && client.ui.value.ready, "$operation must preserve B's session")
                    assertTrue(client.isCurrent(ticketB))
                    val stored = assertNotNull(secrets.get())
                    assertTrue("\"account_id\":\"a2\"" in stored && "\"device_token\":\"tok-b\"" in stored)
                    assertNull(prefs.get("connect.signout.pending"), "$operation must not write a pending marker for B")
                    assertNull(client.ui.value.error, "$operation stale failure must not pollute B's UI")
                } finally {
                    release.countDown()
                    client.onDestructiveRpcAdmissionForTest = null
                    client.close()
                }
            }
        }
    }

    @Test
    fun identicalConsecutivePairConfirmPromptsDeliverNewIdentityAndRequireFreshApproval() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val client = clientFor(broker, BlockingSecretStore(), MemoryPrefs(mapOf("connect.manual.unlink" to "1")))
            try {
                assertTrue(client.pair("123456").isSuccess)
                awaitSyncSession(client)
                val payload = buildJsonObject {
                    put("t", "pair.confirm")
                    put("req_id", "same-prompt")
                    put("ip", "10.0.0.7")
                    put("device", buildJsonObject { put("name", "Same Phone"); put("platform", "android") })
                }
                broker.pushRaw(payload)
                assertTrue(awaitTrue(5_000) { client.ui.value.pendingPairConfirm?.reqId == "same-prompt" })
                val first = assertNotNull(client.ui.value.pendingPairConfirm)
                assertEquals("Same Phone", first.deviceName)
                assertEquals("android", first.platform)
                assertEquals("10.0.0.7", first.ip)

                broker.pushRaw(payload)
                assertTrue(
                    awaitTrue(5_000) { client.ui.value.pendingPairConfirm?.let { it !== first } == true },
                    "identical repeated pairing prompt must update the observable request identity",
                )
                val second = assertNotNull(client.ui.value.pendingPairConfirm)
                assertEquals(first.reqId, second.reqId)
                assertEquals(first.deviceName, second.deviceName)
                assertEquals(first.platform, second.platform)
                assertEquals(first.ip, second.ip)
                assertTrue(first !== second)

                val stale = client.respondPairConfirm(first, true)
                assertTrue(stale.isFailure, "old identical prompt identity must be stale")
                assertEquals("stale_pair_confirm", (stale.exceptionOrNull() as? ConnectException)?.code)
                assertTrue(broker.receivedMessages("pair.approve").isEmpty())
                assertTrue(client.ui.value.pendingPairConfirm === second)

                val accepted = client.respondPairConfirm(second, true)
                assertTrue(accepted.isSuccess, "current identical prompt identity must be accepted: ${accepted.exceptionOrNull()}")
                assertEquals(1, broker.receivedMessages("pair.approve").size)
                assertNull(client.ui.value.pendingPairConfirm)
            } finally {
                client.close()
            }
        }
    }

    @Test
    fun repeatedSignOutDuringUnreadableStoragePreservesRecordedCredentialOwnership() = runBlocking<Unit> {
        val saved = """{"device_token":"tok-saved","account_id":"a1","device_id":"me"}"""
        val prefs = MemoryPrefs()
        val secrets = BlockingSecretStore(saved)
        val client = offlineClient(secrets, prefs)
        try {
            assertTrue(client.ui.value.linked)
            secrets.failGet = true
            withTimeout(15_000) { client.signOut() }
            assertTrue(client.ui.value.signOutPending)
            assertTrue(client.ui.value.signOutPendingDurable)
            val ownerBefore = assertNotNull(prefs.get("connect.signout.pending.owner"))
            assertFalse("none" in ownerBefore, "sign-out must record the credential fingerprint: $ownerBefore")
            withTimeout(15_000) { client.signOut() }
            assertTrue(client.ui.value.signOutPending)
            assertEquals(ownerBefore, prefs.get("connect.signout.pending.owner"), "repeated sign-out must not overwrite recorded ownership")
            assertEquals("1", prefs.get("connect.signout.pending"))
        } finally {
            client.close()
        }
        secrets.failGet = false
        assertEquals(saved, secrets.get())
        val fresh = offlineClient(secrets, prefs)
        try {
            assertFalse(fresh.ui.value.linked, "recorded credential must not be restored as a replacement")
            assertFalse(fresh.ui.value.signOutPending)
            assertNull(secrets.get())
            assertNull(prefs.get("connect.signout.pending"))
            assertNull(prefs.get("connect.signout.pending.owner"))
            assertEquals("1", prefs.get("connect.manual.unlink"))
        } finally {
            fresh.close()
        }
    }

    @Test
    fun overlappingPendingCredentialsAreMergedAndNeverDowngradedToAbsence() = runBlocking<Unit> {
        val savedA = """{"device_token":"tok-a","account_id":"a1","device_id":"me"}"""
        val savedB = """{"device_token":"tok-b","account_id":"b2","device_id":"me2"}"""
        val savedC = """{"device_token":"tok-c","account_id":"c3","device_id":"me3"}"""
        for (storedChoice in 0..2) {
            val prefs = MemoryPrefs()
            val backing = BlockingSecretStore(savedA)
            val endpointLock = Any()
            val clientA = offlineClient(SharedEndpointSecretStore(backing, endpointLock), prefs)
            backing.put(savedB)
            val clientB = offlineClient(SharedEndpointSecretStore(backing, endpointLock), prefs)
            try {
                assertEquals("a1", clientA.ui.value.accountId)
                assertEquals("b2", clientB.ui.value.accountId)
                backing.failGet = true
                val signOutA = async(Dispatchers.Default) { clientA.signOut() }
                val signOutB = async(Dispatchers.Default) { clientB.signOut() }
                withTimeout(15_000) { signOutA.await() }
                withTimeout(15_000) { signOutB.await() }
                val owner = assertNotNull(prefs.get("connect.signout.pending.owner"))
                assertEquals(
                    2,
                    owner.substringAfterLast(':').split(',').filter { it.isNotEmpty() }.size,
                    "overlapping independently pending credentials must retain both targets: $owner",
                )
                assertFalse("none" in owner, "absence must not replace pending credential targets: $owner")
            } finally {
                backing.failGet = false
                clientA.close()
                clientB.close()
            }
            when (storedChoice) {
                0 -> backing.put(savedA)
                1 -> backing.put(savedB)
                else -> backing.put(savedC)
            }
            val fresh = offlineClient(SharedEndpointSecretStore(backing, endpointLock), prefs)
            try {
                if (storedChoice == 2) {
                    assertTrue(fresh.ui.value.linked, "unrelated replacement credential must be preserved")
                    assertEquals("c3", fresh.ui.value.accountId)
                    assertEquals(savedC, backing.get())
                    assertNull(prefs.get("connect.signout.pending"))
                    assertNull(prefs.get("connect.signout.pending.owner"))
                } else {
                    assertFalse(fresh.ui.value.linked, "any pending credential target must be deleted, not restored")
                    assertFalse(fresh.ui.value.signOutPending)
                    assertNull(backing.get())
                    assertNull(prefs.get("connect.signout.pending"))
                    assertNull(prefs.get("connect.signout.pending.owner"))
                }
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun interruptedPendingSignOutMetadataWriteIsRecoveredFromSurvivingEvidence() = runBlocking<Unit> {
        val saved = """{"device_token":"tok-saved","account_id":"a1","device_id":"me"}"""
        for (outcome in listOf("ownerOnly", "markerOnly")) {
            val prefs = MemoryPrefs()
            val secrets = BlockingSecretStore(saved)
            val client = offlineClient(secrets, prefs)
            try {
                assertTrue(client.ui.value.linked)
                secrets.failGet = true
                var injected = false
                prefs.failDurableWrite = { key, value ->
                    if (!injected && outcome == "ownerOnly" && key == "connect.signout.pending" && value == "1") {
                        injected = true
                        true
                    } else if (!injected && outcome == "markerOnly" && key == "connect.signout.pending.owner" && value != null) {
                        injected = true
                        true
                    } else {
                        false
                    }
                }
                withTimeout(15_000) { client.signOut() }
                assertTrue(injected, "$outcome must inject a partial metadata write failure")
                assertTrue(client.ui.value.signOutPending)
                assertTrue(client.ui.value.signOutPendingDurable)
                if (outcome == "ownerOnly") {
                    assertNull(prefs.get("connect.signout.pending"), "marker write was interrupted")
                    assertNotNull(prefs.get("connect.signout.pending.owner"), "owner metadata survived")
                } else {
                    assertEquals("1", prefs.get("connect.signout.pending"), "marker write survived")
                    assertNull(prefs.get("connect.signout.pending.owner"), "owner write was interrupted")
                }
            } finally {
                prefs.failDurableWrite = null
                secrets.failGet = false
                client.close()
            }
            val fresh = offlineClient(secrets, prefs)
            try {
                assertFalse(fresh.ui.value.linked, "$outcome: credential A must never be restored after interrupted marker persistence")
                if (outcome == "ownerOnly") {
                    assertFalse(fresh.ui.value.signOutPending)
                    assertNull(secrets.get(), "surviving owner metadata must drive deletion of A")
                    assertNull(prefs.get("connect.signout.pending"))
                    assertNull(prefs.get("connect.signout.pending.owner"))
                    assertEquals("1", prefs.get("connect.manual.unlink"))
                } else {
                    // Marker without owner metadata is fail-closed legacy/incomplete evidence: keep A suppressed.
                    assertTrue(fresh.ui.value.signOutPending)
                    assertEquals(saved, secrets.get(), "unknown-target marker must not delete an unidentifiable credential")
                    assertEquals("1", prefs.get("connect.signout.pending"))
                }
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun unsuccessfulPendingRecoveryPersistenceIsReportedHonestlyAndRetryKeepsCredentialTarget() = runBlocking<Unit> {
        val saved = """{"device_token":"tok-saved","account_id":"a1","device_id":"me"}"""
        val prefs = MemoryPrefs()
        val secrets = BlockingSecretStore(saved)
        val client = offlineClient(secrets, prefs)
        try {
            assertTrue(client.ui.value.linked)
            secrets.failGet = true
            secrets.failClear = true
            secrets.failTombstone = true
            prefs.failDurableWrite = { _, _ -> true }
            withTimeout(15_000) { client.signOut() }
            assertTrue(client.ui.value.signOutPending)
            assertFalse(client.ui.value.signOutPendingDurable, "no durable evidence or invalidation must surface honest failure")
            assertNull(prefs.get("connect.signout.pending"))
            assertNull(prefs.get("connect.signout.pending.owner"))
            secrets.failGet = false
            assertEquals(saved, secrets.get(), "A remains until retry can persist recovery")
            secrets.failGet = true

            // Once prefs can persist again, a retry still knows the original credential target from RAM.
            prefs.failDurableWrite = null
            withTimeout(15_000) { client.signOut() }
            assertTrue(client.ui.value.signOutPending)
            assertTrue(client.ui.value.signOutPendingDurable)
            assertNotNull(prefs.get("connect.signout.pending"))
            val owner = assertNotNull(prefs.get("connect.signout.pending.owner"))
            assertFalse("none" in owner, "retry must persist the original credential fingerprint: $owner")
        } finally {
            prefs.failDurableWrite = null
            client.close()
        }
        secrets.failGet = false
        secrets.failClear = false
        secrets.failTombstone = false
        val fresh = offlineClient(secrets, prefs)
        try {
            assertFalse(fresh.ui.value.linked)
            assertFalse(fresh.ui.value.signOutPending)
            assertNull(secrets.get())
            assertNull(prefs.get("connect.signout.pending"))
            assertNull(prefs.get("connect.signout.pending.owner"))
        } finally {
            fresh.close()
        }
    }

    @Test
    fun pendingSignOutMarkerSurvivesRamOnlyFallbackLaunchAndHealthyPersistentLaunchNeverRestores() = runBlocking<Unit> {
        val saved = """{"device_token":"tok-saved","account_id":"a1","device_id":"me"}"""
        val prefs = MemoryPrefs()
        val backing = BlockingSecretStore(saved)
        val first = offlineClient(backing, prefs)
        try {
            assertTrue(first.ui.value.linked)
            backing.failClear = true
            backing.failTombstone = true
            withTimeout(15_000) { first.signOut() }
            assertTrue(first.ui.value.signOutPending)
            assertTrue(first.ui.value.signOutPendingDurable)
            assertEquals(saved, backing.get())
            assertEquals("1", prefs.get("connect.signout.pending"))
            assertNotNull(prefs.get("connect.signout.pending.owner"))
        } finally {
            first.close()
        }
        val fallback = offlineClient(InMemorySecretStore(), prefs)
        try {
            assertFalse(fallback.ui.value.linked, "RAM-only fallback must not resolve the persistent marker as absence")
            assertTrue(fallback.ui.value.signOutPending)
            assertTrue(fallback.ui.value.signOutPendingDurable)
            assertEquals("1", prefs.get("connect.signout.pending"), "fallback launch must keep durable marker")
            assertNotNull(prefs.get("connect.signout.pending.owner"), "fallback launch must keep owner metadata")
            // Production signOutAll may call signOut on this unlinked RAM-only fallback: it must clear only RAM and
            // never erase durable pending evidence that still protects persistent credential A.
            withTimeout(15_000) { fallback.signOut() }
            assertTrue(fallback.ui.value.signOutPending, "fallback signOut must stay pending")
            assertTrue(fallback.ui.value.signOutPendingDurable, "durable pending evidence remains authoritative")
            assertEquals("1", prefs.get("connect.signout.pending"), "fallback signOut must not clear durable marker")
            assertNotNull(prefs.get("connect.signout.pending.owner"), "fallback signOut must not clear durable owner metadata")
            assertEquals(saved, backing.get(), "fallback signOut must not touch persistent backing")
        } finally {
            fallback.close()
        }
        backing.failClear = false
        backing.failTombstone = false
        val healthy = offlineClient(backing, prefs)
        try {
            assertFalse(healthy.ui.value.linked, "original persistent credential A must never restore")
            assertFalse(healthy.ui.value.signOutPending)
            assertNull(backing.get())
            assertNull(prefs.get("connect.signout.pending"))
            assertNull(prefs.get("connect.signout.pending.owner"))
            assertEquals("1", prefs.get("connect.manual.unlink"))
        } finally {
            healthy.close()
        }
    }

    @Test
    fun initMarkerDecisionIsSerializedWithOtherClientSignOutAndAutoTokenAuthRespectsPendingInvalidation() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val saved = """{"device_token":"tok-saved","account_id":"a1","device_id":"me"}"""
            val sharedPrefs = MemoryPrefs()
            val backing = BlockingSecretStore(saved)
            val endpointLock = Any()
            val other = clientFor(broker, SharedEndpointSecretStore(backing, endpointLock), sharedPrefs)
            assertTrue(other.ui.value.linked)
            val inspected = CountDownLatch(1)
            val release = CountDownLatch(1)
            val hookTimedOut = AtomicBoolean(false)
            val http = HttpClient { install(WebSockets) }
            val initClient = async(Dispatchers.Default) {
                ConnectClient(
                    http = http,
                    secrets = SharedEndpointSecretStore(backing, endpointLock),
                    prefs = sharedPrefs,
                    device = { DeviceInfo("pc", "windows", "model", "1.0") },
                    urlProvider = { broker.url() },
                    userAgent = "xMusic/test",
                    onInitMarkerInspectedForTest = {
                        inspected.countDown()
                        if (!release.await(60, TimeUnit.SECONDS)) hookTimedOut.set(true)
                    },
                )
            }
            val clearEntered = CountDownLatch(1)
            other.onBeforeCredentialClear = { clearEntered.countDown() }
            var signOut: kotlinx.coroutines.Deferred<Unit>? = null
            var startedInit: ConnectClient? = null
            try {
                assertTrue(inspected.await(60, TimeUnit.SECONDS), "init must reach marker inspection gate")
                backing.failClear = true
                backing.failTombstone = true
                signOut = async(Dispatchers.Default) { other.signOut() }
                assertTrue(clearEntered.await(60, TimeUnit.SECONDS), "other client must reach its credential clear boundary")
                delay(150)
                assertFalse(signOut.isCompleted, "sign-out transaction must serialize behind gated initialization")
                assertNull(sharedPrefs.get("connect.signout.pending"), "sign-out must not insert marker between init marker check and snapshot read")
                release.countDown()
                val initialized = withTimeout(15_000) { initClient.await() }
                startedInit = initialized
                assertFalse(hookTimedOut.get(), "init marker inspection gate must be released")
                assertTrue(initialized.ui.value.linked, "init snapshot taken before concurrent sign-out still restores its captured credential")
                assertEquals("a1", initialized.ui.value.accountId)
                withTimeout(15_000) { signOut.await() }
                assertTrue(other.ui.value.signOutPending)
                assertEquals("1", sharedPrefs.get("connect.signout.pending"))
                assertNotNull(sharedPrefs.get("connect.signout.pending.owner"))

                broker.nextIdentity("a1", "me", "tok-saved")
                initialized.start()
                assertTrue(
                    awaitTrue(10_000) { !initialized.ui.value.linked && initialized.ui.value.signOutPending },
                    "automatic token auth must fail closed after another client established pending sign-out",
                )
                assertEquals("1", sharedPrefs.get("connect.signout.pending"), "automatic token auth must not clear another client's pending marker")
                assertNotNull(sharedPrefs.get("connect.signout.pending.owner"))
                assertTrue(initialized.ui.value.signOutPendingDurable)
                assertNull(initialized.ui.value.error)
            } finally {
                release.countDown()
                if (!initClient.isCompleted) runCatching { withTimeoutOrNull(5_000) { initClient.await() }?.close() }
                startedInit?.close()
                runCatching { withTimeoutOrNull(5_000) { signOut?.await() } }
                other.onBeforeCredentialClear = null
                other.close()
                runCatching { http.close() }
            }
            backing.failClear = false
            backing.failTombstone = false
            val healthy = offlineClient(SharedEndpointSecretStore(backing, endpointLock), sharedPrefs)
            try {
                assertFalse(healthy.ui.value.linked, "pending invalidation must still retire A on the next healthy launch")
                assertFalse(healthy.ui.value.signOutPending)
                assertNull(backing.get())
                assertNull(sharedPrefs.get("connect.signout.pending"))
                assertEquals("1", sharedPrefs.get("connect.manual.unlink"))
            } finally {
                healthy.close()
            }
        }
    }

    @Test
    fun accountDeletionPinsPrePickerOriginAndRejectsReplacementBeforeChallengeOrDelete() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val client = clientFor(broker, BlockingSecretStore(), MemoryPrefs(mapOf("connect.manual.unlink" to "1")))
            try {
                assertTrue(client.pair("123456").isSuccess)
                awaitSyncSession(client)
                // Captured before the deletion challenge/picker; then the same client signs in replacement B.
                val deletion = client.beginAccountDeletion().getOrThrow()
                assertFalse(deletion.toString().contains("tok-"))
                broker.nextIdentity("a2", "dev2", "tok-b")
                assertTrue(withTimeout(15_000) { client.pair("654321") }.isSuccess)
                assertTrue(
                    awaitTrue(5_000) {
                        client.ui.value.ready && client.ui.value.accountId == "a2" && client.ui.value.deviceId == "dev2"
                    },
                )
                val ticketB = assertNotNull(client.syncSession.value)
                val challenge = client.requestAuthChallenge("delete", deletion)
                assertTrue(challenge.isFailure, "stale deletion origin must reject challenge request")
                assertEquals("stale_session", (challenge.exceptionOrNull() as? ConnectException)?.code)
                val deleted = client.deleteAccount("id-token", "challenge-delete", deletion)
                assertTrue(deleted.isFailure, "stale deletion origin must reject account.delete")
                assertEquals("stale_session", (deleted.exceptionOrNull() as? ConnectException)?.code)
                assertTrue(broker.receivedMessages("auth.challenge").isEmpty(), "stale origin must not send challenge through B")
                assertTrue(broker.receivedMessages("account.delete").isEmpty(), "account.delete must never reach replacement B")
                assertTrue(client.ui.value.linked && client.ui.value.ready)
                assertTrue(client.isCurrent(ticketB))
                assertTrue(broker.receivedMessages("auth.pair").isNotEmpty())
            } finally {
                client.close()
            }
        }
    }


    @Test
    fun promotionReevaluatesPendingSignOutAfterStagingAndAutoTokenNeverResurrectsRotatedCredential() = runBlocking<Unit> {
        DesktopTestBroker().use { broker ->
            val saved = """{"device_token":"tok-saved","account_id":"a1","device_id":"me"}"""
            val prefs = MemoryPrefs()
            val backing = BlockingSecretStore(saved)
            val endpointLock = Any()
            val other = clientFor(broker, SharedEndpointSecretStore(backing, endpointLock), prefs)
            val client = clientFor(broker, SharedEndpointSecretStore(backing, endpointLock), prefs)
            try {
                assertTrue(other.ui.value.linked)
                assertTrue(client.ui.value.linked)
                broker.nextIdentity("a1", "me", "tok-rotated")
                var hookRan = false
                client.onStagedCredentialWritten = {
                    hookRan = true
                    backing.failClear = true
                    backing.failTombstone = true
                    // Client 2 establishes durable pending sign-out while Client 1 is between staging and promotion.
                    runBlocking { other.signOut() }
                }
                client.start()
                assertTrue(
                    awaitTrue(10_000) { hookRan && !client.ui.value.linked && client.ui.value.signOutPending },
                    "automatic token auth must reject promotion after another client establishes pending sign-out",
                )
                assertTrue(other.ui.value.signOutPending)
                assertEquals("1", prefs.get("connect.signout.pending"), "Client 1 must preserve Client 2's durable marker")
                val owner = assertNotNull(prefs.get("connect.signout.pending.owner"))
                assertFalse("none" in owner, "pending marker must keep credential ownership")
                assertTrue(client.ui.value.signOutPendingDurable)
                assertTrue(client.syncSession.value == null)
            } finally {
                client.onStagedCredentialWritten = null
                client.close()
                other.close()
            }
            backing.failClear = false
            backing.failTombstone = false
            val fresh = offlineClient(SharedEndpointSecretStore(backing, endpointLock), prefs)
            try {
                assertFalse(fresh.ui.value.linked, "neither original A nor rotated token may restore after pending sign-out")
                assertFalse(fresh.ui.value.signOutPending)
                assertNull(backing.get())
                assertNull(prefs.get("connect.signout.pending"))
                assertNull(prefs.get("connect.signout.pending.owner"))
                assertEquals("1", prefs.get("connect.manual.unlink"))
            } finally {
                fresh.close()
            }
        }
    }

    @Test
    fun unprovenPendingPersistenceMergesUnknownIntoPriorMetadataAndFailsClosed() = runBlocking<Unit> {
        val savedB = """{"device_token":"tok-b","account_id":"b2","device_id":"me2"}"""
        for (initialOwner in listOf("v2:0:none", "v2:1:0123456789abcdef")) {
            DesktopTestBroker().use { broker ->
                val secrets = BlockingSecretStore().apply {
                    failClear = true
                    failTombstone = true
                    failPutAfterWriteNumber = 1
                    failGetAfterPutNumber = 1
                }
                val prefs = MemoryPrefs(mapOf("connect.manual.unlink" to "1"))
                val client = clientFor(broker, secrets, prefs)
                try {
                    prefs.put("connect.signout.pending", "1")
                    prefs.put("connect.signout.pending.owner", initialOwner)
                    val result = withTimeout(15_000) { client.pair("123456") }
                    assertTrue(result.isFailure, "failed staged write must abort replacement auth")
                    val merged = assertNotNull(prefs.get("connect.signout.pending.owner"))
                    assertTrue(
                        "unknown" in merged,
                        "unproven pending persistence must merge Unknown into prior $initialOwner, got $merged",
                    )
                    assertTrue(client.ui.value.signOutPending)
                } finally {
                    secrets.failGet = false
                    secrets.failClear = false
                    secrets.failTombstone = false
                    client.close()
                }
                secrets.put(savedB)
                val fresh = offlineClient(secrets, prefs)
                try {
                    assertFalse(
                        fresh.ui.value.linked,
                        "fail-closed unknown metadata ($initialOwner) must not restore replacement B",
                    )
                    assertTrue(fresh.ui.value.signOutPending)
                    assertEquals(savedB, secrets.get(), "unidentifiable replacement must not be deleted")
                } finally {
                    fresh.close()
                }
            }
        }
    }

    @Test
    fun unprovenAndUnlinkedSignOutNeverTombstonesReplacementCredentialWhenMarkerPersistenceFails() = runBlocking<Unit> {
        val savedB = """{"device_token":"tok-b","account_id":"b2","device_id":"me2"}"""
        // Case 1: unlinked/retired client while the shared slot read fails and durable writes fail.
        val prefs1 = MemoryPrefs()
        val backing1 = BlockingSecretStore()
        val endpointLock1 = Any()
        val unlinked = offlineClient(SharedEndpointSecretStore(backing1, endpointLock1), prefs1)
        try {
            assertFalse(unlinked.ui.value.linked)
            backing1.put(savedB)
            prefs1.failDurableWrite = { _, _ -> true }
            backing1.failGet = true
            withTimeout(15_000) { unlinked.signOut() }
            assertTrue(unlinked.ui.value.signOutPending)
            assertFalse(unlinked.ui.value.signOutPendingDurable, "unproven durability must surface manual cleanup")
            backing1.failGet = false
            assertEquals(savedB, backing1.get(), "unlinked sign-out must not tombstone replacement credential B")
            assertEquals(0, backing1.tombstoneCalls.get(), "no destructive tombstone without ownership proof")
        } finally {
            prefs1.failDurableWrite = null
            backing1.failGet = false
            unlinked.close()
        }

        // Case 2: client with a token but unproven durable ownership while the store is readable.
        val prefs2 = MemoryPrefs()
        val backing2 = BlockingSecretStore(savedB)
        val unproven = offlineClient(SharedEndpointSecretStore(backing2, Any()), prefs2)
        try {
            assertTrue(unproven.ui.value.linked)
            val ownedField = ConnectClient::class.java.getDeclaredField("ownedCredential")
            ownedField.isAccessible = true
            ownedField.set(unproven, null)
            prefs2.failDurableWrite = { _, _ -> true }
            withTimeout(15_000) { unproven.signOut() }
            assertTrue(unproven.ui.value.signOutPending)
            assertFalse(unproven.ui.value.signOutPendingDurable, "unproven durability must surface manual cleanup")
            assertEquals(savedB, backing2.get(), "Unproven sign-out must not tombstone readable credential B")
            assertEquals(0, backing2.tombstoneCalls.get(), "no destructive tombstone without ownership proof")
        } finally {
            prefs2.failDurableWrite = null
            unproven.close()
        }
    }

}
