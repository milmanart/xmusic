package win.milmanart.xmusic.connect

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.websocket.WebSockets
import java.util.concurrent.TimeUnit

/** OkHttp with WebSockets: one socket to the broker, no HTTP cache, nothing on disk (same as Android). */
actual fun connectHttpClient(): HttpClient = HttpClient(OkHttp) {
    engine {
        config {
            connectTimeout(12, TimeUnit.SECONDS)
            readTimeout(0, TimeUnit.MILLISECONDS)     // a WebSocket is idle between messages
            writeTimeout(20, TimeUnit.SECONDS)
            retryOnConnectionFailure(true)
            // Cloudflare closes an idle socket after ~100 s; 25 s keeps it alive on the transport level too.
            pingInterval(25, TimeUnit.SECONDS)
        }
    }
    install(WebSockets)
    expectSuccess = false
}
