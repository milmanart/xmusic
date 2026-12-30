package win.milmanart.xmusic.app

import android.webkit.CookieManager

/** Outcome of one asynchronous WebView cookie cleanup request. */
internal data class CookieCleanupReport(
    val requested: Boolean,
    val completed: Boolean,
    val flushed: Boolean,
) {
    val ok: Boolean get() = requested && completed && flushed
}

/** Testable seam around [CookieManager]'s asynchronous `removeAllCookies` callback and `flush`. */
internal interface CookieCleanupTarget {
    fun removeAllCookies(onComplete: (Boolean?) -> Unit): Boolean
    fun flush(): Boolean
}

internal class AndroidCookieCleanupTarget(private val manager: CookieManager) : CookieCleanupTarget {
    override fun removeAllCookies(onComplete: (Boolean?) -> Unit): Boolean {
        manager.removeAllCookies { success -> onComplete(success) }
        return true
    }

    override fun flush(): Boolean = runCatching { manager.flush() }.isSuccess
}

/**
 * Centralized WebView cookie cleanup. `removeAllCookies` is asynchronous, so `flush()` is only called after its
 * callback completes, and the report records removal/flush failures independently from Keystore secret deletion.
 */
internal object WebViewCleanup {
    private val lock = Any()

    @Volatile
    var lastCookieCleanupReport: CookieCleanupReport? = null
        private set

    fun clearAllCookies(target: CookieCleanupTarget, onComplete: (CookieCleanupReport) -> Unit = {}) {
        var finished = false
        fun finish(requested: Boolean, completed: Boolean) {
            synchronized(lock) {
                if (finished) return
                finished = true
            }
            val flushed = runCatching { target.flush() }.getOrDefault(false)
            val report = CookieCleanupReport(requested = requested, completed = completed, flushed = flushed)
            lastCookieCleanupReport = report
            onComplete(report)
        }
        val requested = runCatching {
            target.removeAllCookies { success -> finish(requested = true, completed = success == true) }
        }.getOrDefault(false)
        if (!requested) finish(requested = false, completed = false)
    }

    internal fun resetForTest() {
        synchronized(lock) { lastCookieCleanupReport = null }
    }
}
