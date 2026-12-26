package win.milmanart.xmusic.innertube

import io.ktor.client.HttpClient
import io.ktor.client.engine.mock.MockEngine
import io.ktor.client.engine.mock.respond
import io.ktor.http.HttpHeaders
import io.ktor.http.HttpStatusCode
import io.ktor.http.headersOf
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlin.test.Test
import kotlin.test.assertTrue

/** Regression: ensureVisitor() must acquire visitorMutex once (kotlinx Mutex is not reentrant). */
class InnerTubeVisitorTest {
    private class MemoryPrefs : Prefs {
        private val values = mutableMapOf<String, String?>()
        override fun get(key: String): String? = values[key]
        override fun put(key: String, value: String?) {
            if (value == null) values.remove(key) else values[key] = value
        }
    }

    @Test
    fun coldStartStreamResolutionDoesNotDeadlockEnsuringVisitor() = runBlocking {
        val engine = MockEngine {
            respond(
                content = "{}",
                status = HttpStatusCode.OK,
                headers = headersOf(HttpHeaders.ContentType, "application/json"),
            )
        }
        val http = HttpClient(engine)
        try {
            val yt = InnerTube(http, MemoryPrefs())
            val result = withTimeout(5_000) {
                runCatching { yt.stream("dQw4w9WgXcQ", Quality.AUTO, AudioTier.NORMAL) }
            }
            // The mocked empty responses cannot resolve a stream, but the call must return instead of hanging.
            assertTrue(result.isFailure, "empty mocked player responses must not resolve a stream")
        } finally {
            http.close()
        }
    }
}
