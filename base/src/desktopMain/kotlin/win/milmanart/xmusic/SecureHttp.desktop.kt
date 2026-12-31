package win.milmanart.xmusic

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.OkHttpClient
import okhttp3.Response
import java.io.IOException
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit

/**
 * Enforces a single physical HTTP exchange per consent-bound call. OkHttp's RetryAndFollowUpInterceptor can still
 * issue automatic follow-ups (503 Retry-After:0, 421, etc.) even with redirects/connection retries disabled; blocking
 * any second network-interceptor pass guarantees every wire exchange was explicitly authorized by the caller.
 */
internal class SingleExchangeNetworkInterceptor : Interceptor {
    private val seen: MutableMap<Call, Boolean> = Collections.synchronizedMap(WeakHashMap())

    override fun intercept(chain: Interceptor.Chain): Response {
        val call = chain.call()
        val first = synchronized(seen) { seen.put(call, true) == null }
        if (!first) throw IOException("consent-bound transport blocked an automatic follow-up request")
        return chain.proceed(chain.request())
    }
}

private val desktopNoRedirectClient: HttpClient by lazy {
    val ok = OkHttpClient.Builder()
        .connectTimeout(10, TimeUnit.SECONDS)
        .readTimeout(20, TimeUnit.SECONDS)
        // Consent-bound resolver/CDN requests must not follow redirects or retry transport attempts internally;
        // every attempt is authorized explicitly by the caller. Ordinary Platform.httpClient keeps its behavior.
        .retryOnConnectionFailure(false)
        .followRedirects(false)
        .followSslRedirects(false)
        .addNetworkInterceptor(SingleExchangeNetworkInterceptor())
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
