package win.milmanart.xmusic.connect

import io.ktor.client.HttpClient
import io.ktor.client.plugins.websocket.WebSockets
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.innertube.Prefs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectLifecycleTest {
    private class MemorySecrets : SecretStore {
        private var value: String? = null
        override fun get(): String? = value
        override fun put(json: String) { value = json }
        override fun clear() { value = null }
    }

    private class FailingClearSecrets(initial: String? = null) : SecretStore {
        var value: String? = initial
        var failClear = true
        override fun get(): String? = value
        override fun put(json: String) { value = json }
        override fun clear() {
            if (failClear) throw IllegalStateException("store busy")
            value = null
        }
    }

    private fun clientWith(secrets: SecretStore, prefs: Prefs): ConnectClient = ConnectClient(
        http = HttpClient { install(WebSockets) },
        secrets = secrets,
        prefs = prefs,
        device = { DeviceInfo(name = "test", platform = "desktop", model = "test", appVersion = "test") },
        urlProvider = { "ws://192.0.2.1:81/" },
        userAgent = "xMusic/test",
    )

    @Test
    fun failedSecretClearKeepsSignOutPendingAndSuppressesAutoRestore() = runBlocking {
        val prefs = MemoryPrefs()
        val secrets = FailingClearSecrets("""{"device_token":"old","account_id":"a1","device_id":"me"}""")
        val c = clientWith(secrets, prefs)
        assertTrue(c.ui.value.linked, "saved token should load on a clean start")
        c.signOut()
        assertFalse(c.ui.value.linked)
        assertTrue(c.ui.value.signOutPending, "a failed durable clear must be reported")
        assertEquals("1", prefs.get("connect.signout.pending"))
        c.close()

        // Restart while the store still cannot delete: the old token must NOT be restored.
        val c2 = clientWith(secrets, prefs)
        assertFalse(c2.ui.value.linked, "old token was restored after a failed sign-out")
        assertTrue(c2.ui.value.signOutPending)
        assertEquals("1", prefs.get("connect.signout.pending"))
        c2.close()

        // The transient lock is gone on the next start: the pending deletion succeeds and the flag clears.
        secrets.failClear = false
        val c3 = clientWith(secrets, prefs)
        assertFalse(c3.ui.value.linked)
        assertFalse(c3.ui.value.signOutPending)
        assertEquals(null, prefs.get("connect.signout.pending"))
        assertEquals(null, secrets.value)
        c3.close()
    }

    @Test
    fun failedDurableSignOutMarkerFallsBackToTombstoneAndSuppressesRestore() = runBlocking {
        val prefs = NonDurablePrefs()
        val secrets = FailingClearSecrets("""{"device_token":"old","account_id":"a1","device_id":"me"}""")
        val c = clientWith(secrets, prefs)
        assertTrue(c.ui.value.linked)
        c.signOut()
        assertFalse(c.ui.value.linked)
        assertTrue(c.ui.value.signOutPending)
        assertNull(prefs.get("connect.signout.pending"), "failed durable marker must not look persisted")
        assertEquals(SECRET_STORE_TOMBSTONE, secrets.value, "tombstone fallback must invalidate the token")
        c.close()

        // Restart with the marker absent: tombstone must still prevent restoring the old token.
        val c2 = clientWith(secrets, prefs)
        assertFalse(c2.ui.value.linked)
        assertFalse(c2.ui.value.ready)
        assertEquals(SECRET_STORE_TOMBSTONE, secrets.value)
        c2.close()
    }

    @Test
    fun signOutCancelsInFlightPairingAndNeverPersistsCredentials() = runBlocking {
        val prefs = MemoryPrefs()
        val secrets = MemorySecrets()
        val c = clientWith(secrets, prefs)
        val auth = async(Dispatchers.Default) { c.pair("123456") }
        delay(150)
        assertFalse(auth.isCompleted, "pair() should be waiting on the broker before sign-out")
        withTimeout(2_000) { c.signOut() }
        val res = withTimeout(2_000) { auth.await() }
        assertTrue(res.isFailure, "pending pairing must fail after sign-out")
        assertFalse(c.ui.value.linked)
        assertEquals(null, secrets.get())
        c.close()
    }

    @Test
    fun secretReadFailureDoesNotCrashOrRestoreAnything() = runBlocking {
        val prefs = MemoryPrefs()
        val secrets = object : SecretStore {
            override fun get(): String? = throw IllegalStateException("cannot read")
            override fun put(json: String) = Unit
            override fun clear() = Unit
        }
        val c = clientWith(secrets, prefs)
        assertFalse(c.ui.value.linked)
        assertFalse(c.ui.value.ready)
        c.close()
    }

    private class MemoryPrefs : Prefs {
        private val map = LinkedHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    /** Simulates a preference store whose writes silently fail (e.g. FilePrefs with a failed disk snapshot). */
    private class NonDurablePrefs : Prefs {
        private val map = LinkedHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
        override fun putDurable(key: String, value: String?): Boolean = false
    }

    private fun client(): ConnectClient = ConnectClient(
        http = HttpClient { install(WebSockets) },
        secrets = MemorySecrets(),
        prefs = MemoryPrefs(),
        device = { DeviceInfo(name = "test", platform = "desktop", model = "test", appVersion = "test") },
        // TEST-NET-1 blackhole: the TCP/WebSocket handshake does not complete, so pair() really waits on auth.
        urlProvider = { "ws://192.0.2.1:81/" },
        userAgent = "xMusic/test",
    )

    @Test
    fun authAfterCloseFailsImmediatelyInsteadOfWaitingForTimeout() = runBlocking {
        val c = client()
        c.start()
        c.close()
        val started = Platform.monoMs()
        val res = withTimeout(2_000) { c.pair("123456") }
        val elapsed = Platform.monoMs() - started
        assertTrue(res.isFailure, "pair after close must fail")
        assertEquals("disconnected", (res.exceptionOrNull() as? ConnectException)?.code)
        assertTrue(elapsed < 1_500, "auth after close waited ${elapsed} ms")
    }

    @Test
    fun closeDuringPendingAuthCompletesTheWaitingCaller() = runBlocking {
        val c = client()
        // A broker URL that is syntactically valid but unreachable keeps pair() waiting on auth.
        val auth = async(Dispatchers.Default) { c.pair("123456") }
        delay(150)
        assertFalse(auth.isCompleted, "pair() should still be waiting on the broker before close")
        val started = Platform.monoMs()
        c.close()
        val res = withTimeout(2_000) { auth.await() }
        val elapsed = Platform.monoMs() - started
        assertTrue(res.isFailure, "pair must fail after close")
        assertTrue(elapsed < 1_500, "close did not wake pending auth (${elapsed} ms)")
    }

    @Test
    fun stopAndStartAreSerializedAndCloseIsIdempotent() = runBlocking {
        val c = client()
        c.start()
        c.stop()
        c.start()
        delay(50)
        c.close()
        c.close()
        val res = withTimeout(1_500) { c.signInGoogle("a.b.c", "challenge") }
        assertTrue(res.isFailure)
    }
}
