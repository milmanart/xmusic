package win.milmanart.xmusic.connect

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin
import io.ktor.client.plugins.websocket.WebSockets

/** iOS (phase M5): the same socket over the Darwin engine; no app wiring exists yet. */
actual fun connectHttpClient(): HttpClient = HttpClient(Darwin) {
    install(WebSockets)
    expectSuccess = false
}
