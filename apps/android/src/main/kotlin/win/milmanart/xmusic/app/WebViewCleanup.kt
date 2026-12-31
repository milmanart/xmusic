package win.milmanart.xmusic.app

import android.webkit.CookieManager
import android.webkit.WebStorage

/**
 * Outcome of one asynchronous WebView cleanup request.
 * [completed] means the removeAllCookies callback fired; [removedAny] distinguishes `true` (cookies existed and
 * were removed) from `false` (the jar was already empty, which is still successful cleanup).
 * [webStorageCleared] records the independent `WebStorage.deleteAllData()` call.
 */
internal data class CookieCleanupReport(
    val requested: Boolean,
    val completed: Boolean,
    val flushed: Boolean,
    val removedAny: Boolean? = null,
    val webStorageCleared: Boolean = false,
) {
    val ok: Boolean get() = requested && completed && flushed && webStorageCleared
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

/** Testable seam around [WebStorage.deleteAllData] (localStorage/IndexedDB/WebSQL) with lazy acquisition. */
internal interface WebStorageCleanupTarget {
    fun deleteAllData(): Boolean
}

internal class AndroidWebStorageCleanupTarget(private val provider: () -> WebStorage) : WebStorageCleanupTarget {
    override fun deleteAllData(): Boolean {
        provider().deleteAllData()
        return true
    }
}

/**
 * Centralized WebView cleanup: removes all cookies (awaiting the asynchronous callback before flushing) and wipes
 * WebStorage. Failures are tracked in [CookieCleanupReport] independently from Keystore/marker deletion.
 */
internal object WebViewCleanup {
    private val lock = Any()

    @Volatile
    var lastCookieCleanupReport: CookieCleanupReport? = null
        private set

    fun clearAllCookies(
        target: CookieCleanupTarget,
        storageTarget: WebStorageCleanupTarget = AndroidWebStorageCleanupTarget { WebStorage.getInstance() },
        onComplete: (CookieCleanupReport) -> Unit = {},
    ) {
        val webStorageCleared = runCatching { storageTarget.deleteAllData() }.getOrDefault(false)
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
                webStorageCleared = webStorageCleared,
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
