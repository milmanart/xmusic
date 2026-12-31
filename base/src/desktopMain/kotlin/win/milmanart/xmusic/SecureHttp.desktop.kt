package win.milmanart.xmusic

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import okhttp3.OkHttpClient
import java.util.concurrent.TimeUnit

private val desktopNoRedirectClient: HttpClient by lazy {
    val ok = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        // Consent-bound resolver/CDN requests must not follow redirects or retry transport attempts internally;
        // every attempt is authorized explicitly by the caller. Ordinary Platform.httpClient keeps its behavior.
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .build()
    HttpClient(OkHttp) {
        engine {
            preconfigured = ok
        }
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 20_000
        }
        expectSuccess = false
    }
}

actual fun noRedirectHttpClient(): HttpClient = desktopNoRedirectClient
