package win.milmanart.xmusic.app

import win.milmanart.xmusic.innertube.Prefs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class WebViewCleanupTest {
    private class FakeCookieTarget : CookieCleanupTarget {
        val order = ArrayList<String>()
        var removeCalls = 0
        var flushCalls = 0
        var accept = true
        var flushOk = true
        var pending: ((Boolean?) -> Unit)? = null

        override fun removeAllCookies(onComplete: (Boolean?) -> Unit): Boolean {
            removeCalls++
            order.add("remove")
            if (!accept) return false
            pending = onComplete
            return true
        }

        override fun flush(): Boolean {
            flushCalls++
            order.add("flush")
            return flushOk
        }
    }

    @Test
    fun flushRunsOnlyAfterAsynchronousRemovalCallbackCompletes() {
        WebViewCleanup.resetForTest()
        val target = FakeCookieTarget()
        var report: CookieCleanupReport? = null
        WebViewCleanup.clearAllCookies(target) { report = it }
        assertEquals(1, target.removeCalls)
        assertEquals(0, target.flushCalls, "flush must wait for removeAllCookies callback")
        assertNull(report)
        assertNull(WebViewCleanup.lastCookieCleanupReport)

        val callback = assertNotNull(target.pending)
        callback(true)
        val result = assertNotNull(report)
        assertTrue(result.ok)
        assertEquals(1, target.flushCalls)
        assertEquals(listOf("remove", "flush"), target.order)
        assertEquals(result, WebViewCleanup.lastCookieCleanupReport)

        // A duplicate/late callback cannot flush or report twice.
        callback(true)
        assertEquals(1, target.flushCalls)
    }

    @Test
    fun failedRemovalAndFailedFlushAreReportedIndependently() {
        WebViewCleanup.resetForTest()
        val target = FakeCookieTarget()
        var report: CookieCleanupReport? = null
        WebViewCleanup.clearAllCookies(target) { report = it }
        assertNotNull(target.pending).invoke(false)
        val failedRemoval = assertNotNull(report)
        assertTrue(failedRemoval.requested)
        assertFalse(failedRemoval.completed)
        assertTrue(failedRemoval.flushed)
        assertFalse(failedRemoval.ok)
        assertEquals(failedRemoval, WebViewCleanup.lastCookieCleanupReport)

        WebViewCleanup.resetForTest()
        val flushFail = FakeCookieTarget().apply { flushOk = false }
        var flushReport: CookieCleanupReport? = null
        WebViewCleanup.clearAllCookies(flushFail) { flushReport = it }
        assertNotNull(flushFail.pending).invoke(true)
        val failedFlush = assertNotNull(flushReport)
        assertTrue(failedFlush.requested && failedFlush.completed)
        assertFalse(failedFlush.flushed)
        assertFalse(failedFlush.ok)

        WebViewCleanup.resetForTest()
        val rejected = FakeCookieTarget().apply { accept = false }
        var rejectedReport: CookieCleanupReport? = null
        WebViewCleanup.clearAllCookies(rejected) { rejectedReport = it }
        val notRequested = assertNotNull(rejectedReport)
        assertFalse(notRequested.requested)
        assertFalse(notRequested.ok)
        assertFalse(notRequested.completed)
    }

    @Test
    fun cookieCleanupFailureIsTrackedIndependentlyFromKeystoreDeletion() {
        WebViewCleanup.resetForTest()
        val prefs = object : Prefs {
            val map = LinkedHashMap<String, String>()
            override fun get(key: String): String? = map[key]
            override fun put(key: String, value: String?) {
                if (value == null) map.remove(key) else map[key] = value
            }
        }
        val secrets = object : win.milmanart.xmusic.connect.DurableSecretStore {
            var value: String? = "SAPISID=marker; __Secure-3PAPISID=marker"
            override fun get(): String? = value
            override fun put(json: String) { value = json }
            override fun clear() { value = null }
        }
        val persistence = YouTubeSessionPersistence(prefs, secrets)
        assertTrue(persistence.clear(), "Keystore deletion succeeds independently")

        val target = FakeCookieTarget()
        var report: CookieCleanupReport? = null
        WebViewCleanup.clearAllCookies(target) { report = it }
        assertNotNull(target.pending).invoke(false)
        assertFalse(assertNotNull(report).ok, "WebView cleanup failure is recorded separately")
        assertNull(secrets.get(), "Keystore deletion result remains successful and separate")
    }
}
