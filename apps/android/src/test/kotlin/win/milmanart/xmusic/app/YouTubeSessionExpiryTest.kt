package win.milmanart.xmusic.app

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class YouTubeSessionExpiryTest {
    @Test
    fun unauthorizedClearsYoutubeSessionAndPostsOneLocalizedNotice() {
        var clears = 0
        val notices = ArrayList<String>()
        val logs = ArrayList<String>()
        val notifier = YouTubeSessionExpiryNotifier(
            clearSession = { clears++; true },
            postCleanup = { it() },
            showNotice = { notices += it },
            log = { logs += it },
        )
        assertFalse(notifier.sessionExpiredNotice)
        notifier.onUnauthorized()
        assertEquals(1, clears)
        assertEquals(1, notices.size)
        assertTrue(notices.single().isNotBlank())
        assertTrue(notifier.sessionExpiredNotice)
        assertTrue(logs.isEmpty())

        notifier.onSessionStateChangedExplicitly()
        assertFalse(notifier.sessionExpiredNotice, "a fresh explicit login/sign-out clears the notice state")
    }

    @Test
    fun failedCookieClearStillPostsNoticeAndLogsFixedCategory() {
        val notices = ArrayList<String>()
        val logs = ArrayList<String>()
        val notifier = YouTubeSessionExpiryNotifier(
            clearSession = { false },
            postCleanup = { it() },
            showNotice = { notices += it },
            log = { logs += it },
        )
        notifier.onUnauthorized()
        assertEquals(1, notices.size)
        assertTrue(logs.single().contains("retry"), "failure must be logged with stable text: $logs")
        assertTrue(notifier.sessionExpiredNotice)
    }
}
