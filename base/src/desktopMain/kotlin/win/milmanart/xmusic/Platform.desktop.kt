package win.milmanart.xmusic

import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import okhttp3.OkHttpClient
import java.util.Locale
import java.util.concurrent.TimeUnit

private class DesktopHttpHolder(val client: HttpClient, val okHttp: OkHttpClient)

private val desktopHttpLock = Any()
@Volatile private var desktopHttpHolder: DesktopHttpHolder? = null

private fun newOkHttpClient(): OkHttpClient = OkHttpClient.Builder()
    // No OkHttp disk cache is configured: responses (audio included) live only in memory.
    .connectTimeout(10, TimeUnit.SECONDS)
    .readTimeout(20, TimeUnit.SECONDS)
    .retryOnConnectionFailure(true)
    .followRedirects(true)
    .build()

private fun newHttpClient(ok: OkHttpClient): HttpClient = HttpClient(OkHttp) {
    engine {
        preconfigured = ok
    }
    install(HttpTimeout) {
        connectTimeoutMillis = 10_000
        socketTimeoutMillis = 20_000
    }
    expectSuccess = false
}

actual object Platform {
    actual fun nowMs(): Long = System.currentTimeMillis()
    actual fun monoMs(): Long = System.nanoTime() / 1_000_000
    // One decision point (AppLanguage / Lang): UI strings and YouTube texts (hl) never mix languages.
    actual fun language(): String = Lang.current
    actual fun region(): String = Locale.getDefault().country.orEmpty()
    actual fun localHour(): Int = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
    actual val name: String = "desktop " + System.getProperty("os.name").orEmpty()

    actual fun httpClient(): HttpClient {
        desktopHttpHolder?.let { return it.client }
        synchronized(desktopHttpLock) {
            desktopHttpHolder?.let { return it.client }
            val ok = newOkHttpClient()
            val holder = DesktopHttpHolder(newHttpClient(ok), ok)
            desktopHttpHolder = holder
            return holder.client
        }
    }
}

/**
 * Releases the process-wide HTTP client and its OkHttp dispatcher/connection pool. Thread-safe and idempotent;
 * a later [Platform.httpClient] call would lazily create a fresh client (not expected after app shutdown).
 */
fun closeHttpClient() {
    val holder = synchronized(desktopHttpLock) {
        val h = desktopHttpHolder
        desktopHttpHolder = null
        h
    } ?: return
    runCatching { holder.okHttp.dispatcher.cancelAll() }
    runCatching { holder.client.close() }
    runCatching { holder.okHttp.connectionPool.evictAll() }
    runCatching {
        val executor = holder.okHttp.dispatcher.executorService
        executor.shutdown()
        executor.awaitTermination(1, TimeUnit.SECONDS)
    }
}

actual fun xlog(msg: String) {
    System.err.println("xmusic: $msg")
}

actual fun <T> platformLocked(lock: Any, block: () -> T): T = synchronized(lock, block)
