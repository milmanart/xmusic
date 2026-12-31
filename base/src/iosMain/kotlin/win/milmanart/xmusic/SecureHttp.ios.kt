package win.milmanart.xmusic

import io.ktor.client.HttpClient
import io.ktor.client.engine.darwin.Darwin

private val iosNoRedirectClient: HttpClient by lazy {
    HttpClient(Darwin) {
        expectSuccess = false
        followRedirects = false
    }
}

actual fun noRedirectHttpClient(): HttpClient = iosNoRedirectClient
