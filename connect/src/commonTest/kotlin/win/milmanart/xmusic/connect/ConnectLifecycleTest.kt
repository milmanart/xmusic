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
import kotlin.test.assertTrue

class ConnectLifecycleTest {
    private class MemorySecrets : SecretStore {
        private var value: String? = null
        override fun get(): String? = value
        override fun put(json: String) { value = json }
        override fun clear() { value = null }
    }

    private class MemoryPrefs : Prefs {
        private val map = LinkedHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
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
