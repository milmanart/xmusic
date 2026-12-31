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
        var throwOnRemove = false
        var flushOk = true
        var flushThrows = false
        var pending: ((Boolean?) -> Unit)? = null

        override fun removeAllCookies(onComplete: (Boolean?) -> Unit): Boolean {
            removeCalls++
            order.add("remove")
            if (throwOnRemove) throw IllegalStateException("removeAllCookies threw")
            if (!accept) return false
            pending = onComplete
            return true
        }

        override fun flush(): Boolean {
            flushCalls++
            order.add("flush")
            if (flushThrows) throw IllegalStateException("flush threw")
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
        assertTrue(result.requested && result.completed && result.flushed)
        assertEquals(true, result.removedAny)
        assertEquals(1, target.flushCalls)
        assertEquals(listOf("remove", "flush"), target.order)
        assertEquals(result, WebViewCleanup.lastCookieCleanupReport)

        // A duplicate/late callback cannot flush or report twice.
        callback(true)
        assertEquals(1, target.flushCalls)
    }

    @Test
    fun emptyCookieJarCallbackFalseCompletesSuccessfullyAndStillFlushes() {
        WebViewCleanup.resetForTest()
        val target = FakeCookieTarget()
        var report: CookieCleanupReport? = null
        WebViewCleanup.clearAllCookies(target) { report = it }
        assertNotNull(target.pending).invoke(false)
        val emptyJar = assertNotNull(report)
        assertTrue(emptyJar.requested, "removal request was accepted")
        assertTrue(emptyJar.completed, "callback invocation means removal completed")
        assertEquals(false, emptyJar.removedAny, "false only means no cookies were present")
        assertTrue(emptyJar.flushed)
        assertTrue(emptyJar.ok, "an already-empty cookie jar is a successful cleanup")
        assertEquals(1, target.flushCalls)
    }

    @Test
    fun cookieManagerProviderThrowIsReportedWithoutCrashOrFlush() {
        WebViewCleanup.resetForTest()
        val providerTarget = AndroidCookieCleanupTarget { error("WebView package unavailable") }
        var report: CookieCleanupReport? = null
        WebViewCleanup.clearAllCookies(providerTarget) { report = it }
        val unavailable = assertNotNull(report)
        assertFalse(unavailable.requested)
        assertFalse(unavailable.completed)
        assertFalse(unavailable.flushed)
        assertFalse(unavailable.ok)
        assertNull(unavailable.removedAny)
        assertEquals(unavailable, WebViewCleanup.lastCookieCleanupReport)
    }

    @Test
    fun failedRemovalAndFailedFlushAreReportedIndependently() {
        WebViewCleanup.resetForTest()
        val throwing = FakeCookieTarget().apply { throwOnRemove = true }
        var throwingReport: CookieCleanupReport? = null
        WebViewCleanup.clearAllCookies(throwing) { throwingReport = it }
        val removalThrew = assertNotNull(throwingReport)
        assertFalse(removalThrew.requested)
        assertFalse(removalThrew.completed)
        assertFalse(removalThrew.flushed)
        assertFalse(removalThrew.ok)
        assertEquals(0, throwing.flushCalls, "a failed removal request must not flush")

        WebViewCleanup.resetForTest()
        val rejected = FakeCookieTarget().apply { accept = false }
        var rejectedReport: CookieCleanupReport? = null
        WebViewCleanup.clearAllCookies(rejected) { rejectedReport = it }
        val notRequested = assertNotNull(rejectedReport)
        assertFalse(notRequested.requested)
        assertFalse(notRequested.completed)
        assertFalse(notRequested.flushed)
        assertFalse(notRequested.ok)
        assertEquals(0, rejected.flushCalls)

        WebViewCleanup.resetForTest()
        val flushFail = FakeCookieTarget().apply { flushOk = false }
        var flushReport: CookieCleanupReport? = null
        WebViewCleanup.clearAllCookies(flushFail) { flushReport = it }
        assertNotNull(flushFail.pending).invoke(true)
        val failedFlush = assertNotNull(flushReport)
        assertTrue(failedFlush.requested && failedFlush.completed)
        assertFalse(failedFlush.flushed)
        assertFalse(failedFlush.ok)
        assertEquals(1, flushFail.flushCalls)

        WebViewCleanup.resetForTest()
        val flushThrow = FakeCookieTarget().apply { flushThrows = true }
        var throwReport: CookieCleanupReport? = null
        WebViewCleanup.clearAllCookies(flushThrow) { throwReport = it }
        assertNotNull(flushThrow.pending).invoke(false)
        val failedThrow = assertNotNull(throwReport)
        assertTrue(failedThrow.requested && failedThrow.completed)
        assertFalse(failedThrow.flushed)
        assertFalse(failedThrow.ok)
        assertEquals(false, failedThrow.removedAny)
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

        val target = FakeCookieTarget().apply { flushOk = false }
        var report: CookieCleanupReport? = null
        WebViewCleanup.clearAllCookies(target) { report = it }
        assertNotNull(target.pending).invoke(true)
        assertFalse(assertNotNull(report).ok, "WebView cleanup failure is recorded separately")
        assertNull(secrets.get(), "Keystore deletion result remains successful and separate")
    }
}
