package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.YouTubeAccountInfo
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog

/** YouTube Music session state shown separately from the Connect profile. */
data class YouTubeAuthState(
    val signedIn: Boolean = false,
    val account: YouTubeAccountInfo? = null,
    val premium: Boolean = false,
    val loading: Boolean = false,
    val sessionExpiredNotice: Boolean = false,
)

internal const val MAX_YOUTUBE_COOKIE_BYTES = 32 * 1024

/** Removes control characters, trims and enforces the 32 KiB cookie-header limit. Returns null when unusable. */
internal fun sanitizeCookieHeader(raw: String): String? {
    val cleaned = buildString(raw.length) {
        for (ch in raw) {
            when {
                ch == '\r' || ch == '\n' || ch == '\t' -> append(' ')
                ch.code < 0x20 || ch.code == 0x7F -> Unit
                else -> append(ch)
            }
        }
    }.trim()
    if (cleaned.isEmpty()) return null
    if (cleaned.toByteArray(Charsets.UTF_8).size > MAX_YOUTUBE_COOKIE_BYTES) return null
    return cleaned
}

/** True when [cookie] carries a non-empty `__Secure-3PAPISID` or `SAPISID` cookie value. */
internal fun hasSapisidCookie(cookie: String?): Boolean {
    if (cookie.isNullOrBlank()) return false
    for (part in cookie.split(';')) {
        val eq = part.indexOf('=')
        if (eq <= 0) continue
        val name = part.substring(0, eq).trim()
        val value = part.substring(eq + 1).trim()
        if ((name == "__Secure-3PAPISID" || name == "SAPISID") && value.isNotEmpty()) return true
    }
    return false
}

/**
 * Orchestrates the YouTube Music session on desktop:
 * - cookies persist only through the dedicated DPAPI store (`DesktopSecretStores.youtubeSession`, purpose `youtube`);
 * - a 401 from an authorized call clears only YouTube credentials and raises a localized notice;
 * - [signOutAll] clears both YouTube and (when configured) the Connect account.
 */
class DesktopYouTubeAuth(
    private val yt: InnerTube,
    private val secrets: DesktopSecretStore,
    private val solver: DesktopJsSolver,
    private val scope: CoroutineScope,
    private val connect: ConnectClient? = null,
) {
    private val _state = MutableStateFlow(YouTubeAuthState())
    val state: StateFlow<YouTubeAuthState> = _state.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    /** Latest localized user-facing notice (session expired, cookies incomplete, QR synced), if any. */
    val notice: StateFlow<String?> = _notice.asStateFlow()
    var onNotice: ((String) -> Unit)? = null

    init {
        yt.onUnauthorized = { onSessionUnauthorized() }
    }

    /** Loads persisted YouTube cookies (if valid) and refreshes account + Premium in the background. */
    suspend fun restore() {
        val stored = secrets.get()
        val sanitized = stored?.let(::sanitizeCookieHeader)
        if (sanitized == null || !hasSapisidCookie(sanitized)) {
            if (stored != null) runCatching { secrets.clear() }
            yt.setCookie(null)
            _state.value = YouTubeAuthState()
            return
        }
        yt.setCookie(sanitized)
        _state.update {
            YouTubeAuthState(
                signedIn = true,
                account = it.account,
                premium = it.premium,
                loading = true,
                sessionExpiredNotice = false,
            )
        }
        scope.launch { refreshAccountAndPremium() }
    }

    /** Alias used by the desktop startup wiring. */
    suspend fun restoreOnStart() = restore()

    private suspend fun refreshAccountAndPremium() {
        val info = try {
            yt.accountInfo()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        if (!_state.value.signedIn) return
        if (info == null) {
            _state.update { it.copy(loading = false) }
            return
        }
        val premium = try {
            yt.probePremium()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        if (!_state.value.signedIn) return
        _state.update { it.copy(account = info, premium = premium, loading = false) }
    }

    /**
     * Validates, persists and applies a YouTube Music cookie header. The account is verified through
     * `account/account_menu`; on rejection the previous credentials are rolled back.
     */
    suspend fun applyCookies(rawCookieHeader: String): Result<YouTubeAccountInfo?> {
        val sanitized = sanitizeCookieHeader(rawCookieHeader)
        if (sanitized == null || !hasSapisidCookie(sanitized)) {
            return Result.failure(
                IllegalArgumentException(
                    tr("Куки YouTube Music не найдены или неполные", "YouTube Music cookies are missing or incomplete"),
                ),
            )
        }
        _state.update { it.copy(loading = true) }
        val persisted = runCatching { secrets.put(sanitized) }
        if (persisted.isFailure) {
            _state.update { it.copy(loading = false) }
            return Result.failure(persisted.exceptionOrNull() ?: IllegalStateException("secret store failed"))
        }
        yt.setCookie(sanitized)
        val info = try {
            yt.accountInfo()
        } catch (e: CancellationException) {
            rollbackVerification()
            throw e
        } catch (_: Exception) {
            null
        }
        if (info == null) {
            rollbackVerification()
            return Result.failure(
                IllegalStateException(
                    tr("Не удалось подтвердить вход в YouTube Music", "Could not confirm YouTube Music sign-in"),
                ),
            )
        }
        val premium = try {
            yt.probePremium()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        _state.value = YouTubeAuthState(
            signedIn = true,
            account = info,
            premium = premium,
            loading = false,
            sessionExpiredNotice = false,
        )
        publishNotice(tr("YouTube Music синхронизирован", "YouTube Music synced"))
        return Result.success(info)
    }

    private fun rollbackVerification() {
        yt.setCookie(null)
        runCatching { secrets.clear() }
        _state.update {
            YouTubeAuthState(sessionExpiredNotice = it.sessionExpiredNotice)
        }
    }

    /** Cookie header currently stored for YouTube Music (QR sender source), or null when signed out. */
    fun currentCookieHeader(): String? {
        val sanitized = secrets.get()?.let(::sanitizeCookieHeader) ?: return null
        return sanitized.takeIf(::hasSapisidCookie)
    }

    /** Applies cookies received through E2E QR sync (`yt.sync.res`); true when verified and persisted. */
    suspend fun applySyncedCookies(rawCookieHeader: String): Boolean = applyCookies(rawCookieHeader).isSuccess

    /** Clears only the YouTube Music session; Connect (if any) stays linked. */
    suspend fun signOut() {
        clearYouTubeSession(notice = false)
    }

    /** Full sign-out: clears YouTube cookies and (when configured) unlinks the Connect account. */
    suspend fun signOutAll() {
        signOut()
        val c = connect ?: return
        runCatching { c.signOut() }.onFailure {
            xlog("desktop: Connect sign-out failed (${it::class.simpleName})")
        }
    }

    /**
     * Called from `yt.onUnauthorized` (HTTP 401 on an authorized call): clears only YouTube cookies and raises a
     * localized "session expired" notice.
     */
    fun onSessionUnauthorized() {
        clearYouTubeSession(notice = true)
        publishNotice(tr("Сессия YouTube Music истекла — войдите снова", "YouTube Music session expired — sign in again"))
    }

    /** Alias matching the earlier audit contract. */
    fun onSessionExpired() = onSessionUnauthorized()

    private fun clearYouTubeSession(notice: Boolean) {
        yt.setCookie(null)
        runCatching { secrets.clear() }
        _state.value = YouTubeAuthState(sessionExpiredNotice = notice)
        if (!notice) _notice.value = null
    }

    private fun publishNotice(message: String) {
        _notice.value = message
        runCatching { onNotice?.invoke(message) }
    }

    fun clearNotice() {
        _notice.value = null
    }

    /**
     * Honest capability state:
     * - no Deno -> `Degraded(RUNTIME_MISSING)` (only basic/non-auth playback works);
     * - persistent store + Deno -> `Ready("youtube-auth")`;
     * - RAM-only secret store -> `Degraded` (session works, but does not survive restart).
     */
    fun capabilityState(): FeatureState = when {
        !solver.isAvailable -> FeatureState.Degraded(
            reasonCode = ReasonCode.RUNTIME_MISSING,
            message = denoSolverUnavailableMessage(),
            fallbackDetail = "basic",
        )
        !secrets.isPersistent -> FeatureState.Degraded(
            reasonCode = ReasonCode.PLATFORM_UNSUPPORTED,
            message = tr(
                "Учётные данные YouTube Music не сохраняются на этой системе",
                "YouTube Music credentials are session-only on this system",
            ),
            fallbackDetail = "session-only",
        )
        else -> FeatureState.Ready("youtube-auth")
    }
}
