package win.milmanart.xmusic.app

import android.webkit.CookieManager

/**
 * Outcome of one asynchronous WebView cookie cleanup request.
 * [completed] means the removeAllCookies callback fired; [removedAny] distinguishes `true` (cookies existed and
 * were removed) from `false` (the jar was already empty, which is still successful cleanup).
 */
internal data class CookieCleanupReport(
    val requested: Boolean,
    val completed: Boolean,
    val flushed: Boolean,
    val removedAny: Boolean? = null,
) {
    val ok: Boolean get() = requested && completed && flushed
}

/** Testable seam around [CookieManager]'s asynchronous `removeAllCookies` callback and `flush`. */
internal interface CookieCleanupTarget {
    fun removeAllCookies(onComplete: (Boolean?) -> Unit): Boolean
    fun flush(): Boolean
}

/**
 * Android target that obtains [CookieManager] lazily through [managerProvider] inside the guarded cleanup call, so a
 * missing/updating WebView package throws inside [WebViewCleanup] rather than crashing sign-out or onDestroy.
 */
internal class AndroidCookieCleanupTarget(private val managerProvider: () -> CookieManager) : CookieCleanupTarget {
    private var manager: CookieManager? = null

    override fun removeAllCookies(onComplete: (Boolean?) -> Unit): Boolean {
        val cm = managerProvider()
        manager = cm
        cm.removeAllCookies { success -> onComplete(success) }
        return true
    }

    override fun flush(): Boolean {
        val cm = manager ?: managerProvider().also { manager = it }
        cm.flush()
        return true
    }
}

/**
 * Centralized WebView cookie cleanup. `removeAllCookies` is asynchronous, so `flush()` is only called after its
 * callback completes when the request was accepted; the report records cleanup/flush failures independently from
 * Keystore secret deletion.
 */
internal object WebViewCleanup {
    private val lock = Any()

    @Volatile
    var lastCookieCleanupReport: CookieCleanupReport? = null
        private set

    fun clearAllCookies(target: CookieCleanupTarget, onComplete: (CookieCleanupReport) -> Unit = {}) {
        var finished = false
        fun finish(requested: Boolean, completed: Boolean, removedAny: Boolean? = null) {
            synchronized(lock) {
                if (finished) return
                finished = true
            }
            val flushed = if (requested && completed) {
                runCatching { target.flush() }.getOrDefault(false)
            } else {
                false
            }
            val report = CookieCleanupReport(
                requested = requested,
                completed = completed,
                flushed = flushed,
                removedAny = removedAny,
            )
            lastCookieCleanupReport = report
            onComplete(report)
        }
        val requested = runCatching {
            target.removeAllCookies { success ->
                // Callback invocation means removal completed. `false` means the jar had zero cookies (success),
                // not that cleanup failed; `removedAny` records whether any cookie was present.
                finish(requested = true, completed = true, removedAny = success == true)
            }
        }.getOrDefault(false)
        if (!requested) finish(requested = false, completed = false)
    }

    internal fun resetForTest() {
        synchronized(lock) { lastCookieCleanupReport = null }
    }
}
