package win.milmanart.xmusic.app

import win.milmanart.xmusic.tr

/**
 * Handles an authorized InnerTube 401 on Android: clears the YouTube session and raises the localized expiry notice
 * once, independently from Connect (Connect link stays intact). State changes are thread-safe and notice delivery is
 * delegated to a platform cleanup/main-thread hook.
 */
internal class YouTubeSessionExpiryNotifier(
    private val clearSession: () -> Boolean,
    private val postCleanup: (() -> Unit) -> Unit,
    private val showNotice: (String) -> Unit,
    private val log: (String) -> Unit = {},
) {
    @Volatile
    var sessionExpiredNotice: Boolean = false
        private set

    fun onUnauthorized() {
        val cleared = runCatching { clearSession() }.getOrDefault(false)
        onUnauthorizedOutcome(cleared)
    }

    /** Records the outcome of a generation-checked clear performed by the host under its publication lock. */
    fun onUnauthorizedOutcome(cleared: Boolean) {
        sessionExpiredNotice = true
        if (!cleared) log("yt: session expired; cookie clear will retry on restart")
        runCatching {
            postCleanup {
                showNotice(tr("Сессия YouTube Music истекла — войдите снова", "YouTube Music session expired — sign in again"))
            }
        }.onFailure { log("yt: expired notice could not be posted") }
    }

    /** A new explicit login (or explicit sign-out) clears the stale expiry notice. */
    fun onSessionStateChangedExplicitly() {
        sessionExpiredNotice = false
    }
}
