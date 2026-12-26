package win.milmanart.xmusic

import android.os.Build
import android.os.SystemClock
import io.ktor.client.HttpClient
import io.ktor.client.engine.okhttp.OkHttp
import io.ktor.client.plugins.HttpTimeout
import java.util.Locale
import java.util.concurrent.TimeUnit

actual object Platform {
    actual fun nowMs(): Long = System.currentTimeMillis()
    actual fun monoMs(): Long = SystemClock.elapsedRealtime()
    // One decision point (AppLanguage / Lang): UI strings and YouTube texts (hl) never mix languages.
    actual fun language(): String = Lang.current
    actual fun region(): String = Locale.getDefault().country.orEmpty()
    actual fun localHour(): Int = java.util.Calendar.getInstance().get(java.util.Calendar.HOUR_OF_DAY)
    actual val name: String = "android ${Build.VERSION.RELEASE} ${Build.MANUFACTURER} ${Build.MODEL}"

    private val client by lazy {
        HttpClient(OkHttp) {
            engine {
                config {
                    // No OkHttp disk cache is configured: responses (audio included) live only in memory.
                    connectTimeout(10, TimeUnit.SECONDS)
                    readTimeout(20, TimeUnit.SECONDS)
                    retryOnConnectionFailure(true)
                    followRedirects(true)
                }
            }
            install(HttpTimeout) {
                connectTimeoutMillis = 10_000
                socketTimeoutMillis = 20_000
            }
            expectSuccess = false
        }
    }

    actual fun httpClient(): HttpClient = client
}

actual fun xlog(msg: String) {
    android.util.Log.i("xmusic", msg)
}

actual fun <T> platformLocked(lock: Any, block: () -> T): T = synchronized(lock, block)
