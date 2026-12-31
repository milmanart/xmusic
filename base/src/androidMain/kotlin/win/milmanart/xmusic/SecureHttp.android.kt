package win.milmanart.xmusic

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import okhttp3.Call
import okhttp3.Interceptor
import okhttp3.Response
import java.io.IOException
import java.util.Collections
import java.util.WeakHashMap
import java.util.concurrent.TimeUnit

/** Single physical exchange per consent-bound call; blocks OkHttp automatic 503/421 follow-ups. */
internal class SingleExchangeNetworkInterceptor : Interceptor {
    private val seen: MutableMap<Call, Boolean> = Collections.synchronizedMap(WeakHashMap())

    override fun intercept(chain: Interceptor.Chain): Response {
        val call = chain.call()
        val first = synchronized(seen) { seen.put(call, true) == null }
        if (!first) throw IOException("consent-bound transport blocked an automatic follow-up request")
        return chain.proceed(chain.request())
    }
}

private val androidNoRedirectClient by lazy {
    HttpClient(OkHttp) {
        engine {
            config {
                connectTimeout(10, TimeUnit.SECONDS)
                readTimeout(20, TimeUnit.SECONDS)
                retryOnConnectionFailure(false)
                followRedirects(false)
                followSslRedirects(false)
                addNetworkInterceptor(SingleExchangeNetworkInterceptor())
            }
        }
        followRedirects = false
        install(HttpTimeout) {
            connectTimeoutMillis = 10_000
            socketTimeoutMillis = 20_000
        }
        expectSuccess = false
    }
}

actual fun noRedirectHttpClient(): HttpClient = androidNoRedirectClient
