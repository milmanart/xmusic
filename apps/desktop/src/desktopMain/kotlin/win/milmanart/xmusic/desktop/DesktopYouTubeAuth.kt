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
import win.milmanart.xmusic.innertube.Prefs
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
    /** True when a previous pending-clear marker could not be durably finalized; sign-in/logout stays fail-closed. */
    val recoveryRequired: Boolean = false,
)

internal const val MAX_YOUTUBE_COOKIE_BYTES = 32 * 1024
internal const val PREF_YOUTUBE_CLEAR_PENDING = "youtube.clear_pending"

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
 * - [signOutAllChecked] clears both YouTube and (when configured) the Connect account and reports the real result;
 * - every refresh/apply carries an operation number so cancellation, 401, sign-out or a newer session can never
 *   let an older verification publish or leave an unverified session on disk.
 */
class DesktopYouTubeAuth(
    private val yt: InnerTube,
    private val secrets: DesktopSecretStore,
    private val solver: DesktopJsSolver,
    private val scope: CoroutineScope,
    private val connect: ConnectClient? = null,
    private val prefs: Prefs? = null,
) {
    private val _state = MutableStateFlow(YouTubeAuthState())
    val state: StateFlow<YouTubeAuthState> = _state.asStateFlow()

    private val _notice = MutableStateFlow<String?>(null)
    /** Latest localized user-facing notice (session expired, cookies incomplete, QR synced), if any. */
    val notice: StateFlow<String?> = _notice.asStateFlow()
    var onNotice: ((String) -> Unit)? = null

    /** Serializes short in-memory/secret-store state transitions; never held across HTTP or user callbacks. */
    private val stateLock = Any()
    private var opSeq = 0L
    private var activeApplyOp: Long? = null
    /** Last cookie header this owner applied to [yt] (guarded by [stateLock]); used to roll back to the prior session. */
    private var appliedCookie: String? = null

    private val _sessionEpoch = MutableStateFlow(0L)
    /** Emits on every started/cleared/replaced YouTube session, including true->true replacements. */
    val sessionEpochFlow: StateFlow<Long> = _sessionEpoch.asStateFlow()

    /** Monotonic session boundary: increases on every started/cleared YouTube session. */
    val sessionEpoch: Long get() = _sessionEpoch.value

    private fun bumpSessionEpochLocked(): Long {
        val next = _sessionEpoch.value + 1L
        _sessionEpoch.value = next
        return next
    }

    init {
        yt.onUnauthorized = { onSessionUnauthorized() }
        yt.onUnauthorizedForGeneration = { generation -> onSessionUnauthorized(generation) }
    }

    private fun nextOpLocked(): Long {
        opSeq += 1
        return opSeq
    }

    private fun invalidateOpsLocked() {
        opSeq += 1
        activeApplyOp = null
    }

    private fun isApplyCurrentLocked(op: Long): Boolean = activeApplyOp == op && opSeq == op

    private fun saveClearPendingMarkerLocked(): Boolean {
        val p = prefs ?: return false
        return runCatching { p.putDurable(PREF_YOUTUBE_CLEAR_PENDING, "1") }.getOrDefault(false)
    }

    /** Durable removal of a pre-existing pending-clear marker; true when no marker remains or none existed. */
    private fun clearPendingMarkerLocked(): Boolean {
        val p = prefs ?: return true
        if (p.get(PREF_YOUTUBE_CLEAR_PENDING) != "1") return true
        val ok = runCatching { p.putDurable(PREF_YOUTUBE_CLEAR_PENDING, null) }.getOrDefault(false)
        if (!ok) xlog("desktop: YouTube pending-clear marker removal failed")
        return ok
    }

    /**
     * Records a failed secret deletion. The pending-clear marker is persisted durably when possible and the stored
     * secret is proactively tombstoned as well, so neither a failed prefs write nor a later prefs.json deletion or
     * corruption can resurrect the signed-out session.
     */
    private fun markClearPendingOrTombstoneLocked(): Boolean {
        val markerSaved = saveClearPendingMarkerLocked()
        val tombstoned = runCatching { secrets.tombstone() }.getOrDefault(false)
        if (!markerSaved && !tombstoned) {
            xlog("desktop: YouTube logout could not persist marker or tombstone")
        }
        return markerSaved || tombstoned
    }

    private fun expiredMessage(): String =
        tr("Сессия YouTube Music истекла — войдите снова", "YouTube Music session expired — sign in again")

    private fun couldNotConfirmMessage(): String =
        tr("Не удалось подтвердить вход в YouTube Music", "Could not confirm YouTube Music sign-in")

    private fun couldNotRemoveSavedMessage(): String =
        tr(
            "Не удалось удалить сохранённую сессию — после перезапуска вход может восстановиться",
            "Could not remove the saved session — sign-in may return after restart",
        )

    private fun couldNotFinalizeLoginMessage(): String =
        tr(
            "Не удалось завершить сохранение входа — попробуйте войти снова",
            "Could not finalize the saved sign-in — please sign in again",
        )

    /** Loads persisted YouTube cookies (if valid) and refreshes account + Premium in the background. */
    suspend fun restore() {
        var launchOp: Long? = null
        synchronized(stateLock) {
            // An in-flight QR/new-session apply owns the boundary; never race it with a restore.
            if (activeApplyOp != null) return
            // A failed durable sign-out is retried before any restore: never resurrect a session marked for deletion.
            if (prefs?.get(PREF_YOUTUBE_CLEAR_PENDING) == "1") {
                val cleared = runCatching { secrets.clear() }
                if (cleared.isSuccess) {
                    if (!clearPendingMarkerLocked()) {
                        invalidateOpsLocked()
                        appliedCookie = null
                        yt.setCookie(null)
                        _state.value = YouTubeAuthState(recoveryRequired = true)
                        return
                    }
                } else {
                    // Keep failing closed even if the marker is later lost: invalidate any remaining blob.
                    runCatching { secrets.tombstone() }
                    invalidateOpsLocked()
                    appliedCookie = null
                    yt.setCookie(null)
                    _state.value = YouTubeAuthState(recoveryRequired = true)
                    return
                }
            }
            val stored = runCatching { secrets.get() }.getOrNull()
            if (stored == DESKTOP_SECRET_TOMBSTONE) {
                // A tombstoned credential is never restored; try to finish deleting it.
                runCatching { secrets.clear() }
                invalidateOpsLocked()
                appliedCookie = null
                yt.setCookie(null)
                _state.value = YouTubeAuthState()
                return
            }
            val sanitized = stored?.let(::sanitizeCookieHeader)
            if (sanitized == null || !hasSapisidCookie(sanitized)) {
                if (stored != null) runCatching { secrets.clear() }
                invalidateOpsLocked()
                appliedCookie = null
                yt.setCookie(null)
                _state.value = YouTubeAuthState()
                return
            }
            val op = nextOpLocked()
            launchOp = op
            bumpSessionEpochLocked()
            appliedCookie = sanitized
            yt.setCookie(sanitized)
            // Resetting to a fresh state drops any stale account/premium from a previous session.
            _state.value = YouTubeAuthState(signedIn = true, loading = true, sessionExpiredNotice = false)
        }
        val op = launchOp ?: return
        scope.launch {
            try {
                refreshAccountAndPremium(op)
            } catch (ce: CancellationException) {
                synchronized(stateLock) {
                    if (op == opSeq && _state.value.signedIn) {
                        _state.update { it.copy(loading = false) }
                    }
                }
                throw ce
            }
        }
    }

    /** Alias used by the desktop startup wiring. */
    suspend fun restoreOnStart() = restore()

    private suspend fun refreshAccountAndPremium(op: Long) {
        val info = try {
            yt.accountInfo()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            null
        }
        val stillCurrent = synchronized(stateLock) { op == opSeq && _state.value.signedIn }
        if (!stillCurrent) return
        if (info == null) {
            // Keep the usable session: a network failure loading the name only clears the progress flag.
            synchronized(stateLock) {
                if (op == opSeq && _state.value.signedIn) {
                    _state.update { it.copy(loading = false) }
                }
            }
            return
        }
        val premium = try {
            yt.probePremium()
        } catch (e: CancellationException) {
            throw e
        } catch (_: Exception) {
            false
        }
        synchronized(stateLock) {
            if (op != opSeq || !_state.value.signedIn) return
            // A confirmed true from the probe (or an earlier result) raises the badge; false never downgrades it.
            val mergedPremium = _state.value.premium || premium
            _state.update { it.copy(account = info, premium = mergedPremium, loading = false) }
        }
    }

    /**
     * Validates, verifies and persists a YouTube Music cookie header. The account is verified through
     * `account/account_menu` and the new session is confirmed before the cookie is written to the secret store;
     * on any failure, cancellation or 401 the attempt is rolled back without touching a newer session.
     */
    suspend fun applyCookies(rawCookieHeader: String): Result<YouTubeAccountInfo?> {
        val sanitized = sanitizeCookieHeader(rawCookieHeader)
        if (sanitized == null || !hasSapisidCookie(sanitized)) {
            return Result.failure(
                IllegalArgumentException(
                    tr("Данные YouTube Music неполные или отсутствуют", "YouTube Music cookies are missing or incomplete"),
                ),
            )
        }
        val op: Long
        var previousCookie: String? = null
        var previousState = YouTubeAuthState()
        synchronized(stateLock) {
            if (_state.value.signedIn || activeApplyOp != null) {
                // Never overwrite an active/valid session with a new unverified cookie.
                return Result.failure(
                    IllegalStateException(
                        tr("Уже выполнен вход в YouTube Music", "YouTube Music is already signed in"),
                    ),
                )
            }
            previousCookie = appliedCookie
            previousState = _state.value
            op = nextOpLocked()
            activeApplyOp = op
            appliedCookie = sanitized
            _state.value = YouTubeAuthState(loading = true, sessionExpiredNotice = false)
            yt.setCookie(sanitized)
        }
        try {
            val info = try {
                yt.accountInfo()
            } catch (e: CancellationException) {
                cleanupApply(op, previousCookie, previousState)
                throw e
            } catch (_: Exception) {
                null
            }
            if (info == null) {
                cleanupApply(op, previousCookie, previousState)
                return Result.failure(IllegalStateException(couldNotConfirmMessage()))
            }
            if (!synchronized(stateLock) { isApplyCurrentLocked(op) }) {
                cleanupApply(op, previousCookie, previousState)
                return Result.failure(IllegalStateException(tr("Вход отменён", "Sign-in cancelled")))
            }
            val premium = try {
                yt.probePremium()
            } catch (e: CancellationException) {
                // Cancellation during the probe must release loading and roll back to the previous session.
                cleanupApply(op, previousCookie, previousState)
                throw e
            } catch (_: Exception) {
                false
            }
            var putError: Throwable? = null
            val committed = synchronized(stateLock) {
                if (!isApplyCurrentLocked(op)) {
                    false
                } else {
                    val persisted = runCatching { secrets.put(sanitized) }
                    if (persisted.isFailure) {
                        putError = persisted.exceptionOrNull()
                        activeApplyOp = null
                        opSeq += 1
                        appliedCookie = previousCookie
                        yt.setCookie(previousCookie)
                        _state.value = previousState.copy(loading = false)
                        false
                    } else if (!clearPendingMarkerLocked()) {
                        // A previous failed clear left a durable pending marker that could not be removed. The new
                        // blob would be deleted on the next restore, so fail closed with explicit recovery state.
                        val clearedNew = runCatching { secrets.clear() }.isSuccess
                        if (!clearedNew) runCatching { secrets.tombstone() }
                        putError = IllegalStateException(couldNotFinalizeLoginMessage())
                        activeApplyOp = null
                        opSeq += 1
                        appliedCookie = previousCookie
                        yt.setCookie(previousCookie)
                        _state.value = previousState.copy(loading = false, recoveryRequired = true)
                        bumpSessionEpochLocked()
                        false
                    } else {
                        activeApplyOp = null
                        appliedCookie = sanitized
                        bumpSessionEpochLocked()
                        _state.value = YouTubeAuthState(
                            signedIn = true,
                            account = info,
                            premium = premium,
                            loading = false,
                            sessionExpiredNotice = false,
                        )
                        true
                    }
                }
            }
            if (!committed) {
                cleanupApply(op, previousCookie, previousState)
                return Result.failure(putError ?: IllegalStateException(couldNotConfirmMessage()))
            }
            publishNotice(tr("YouTube Music синхронизирован", "YouTube Music synced"))
            return Result.success(info)
        } catch (e: CancellationException) {
            cleanupApply(op, previousCookie, previousState)
            throw e
        } catch (t: Throwable) {
            cleanupApply(op, previousCookie, previousState)
            return Result.failure(t)
        }
    }

    /** Rolls back only this attempt to the previous cookie/state; an invalidated op (401/sign-out/newer session) is untouched. */
    private fun cleanupApply(op: Long, previousCookie: String?, previousState: YouTubeAuthState) {
        synchronized(stateLock) {
            if (!isApplyCurrentLocked(op)) return
            activeApplyOp = null
            opSeq += 1
            appliedCookie = previousCookie
            yt.setCookie(previousCookie)
            _state.value = previousState.copy(loading = false)
        }
    }

    /** Cookie header currently stored for YouTube Music (QR sender source), or null when signed out. */
    fun currentCookieHeader(): String? = synchronized(stateLock) {
        if (!_state.value.signedIn || appliedCookie == null) return null
        if (prefs?.get(PREF_YOUTUBE_CLEAR_PENDING) == "1") return null
        val sanitized = secrets.get()?.let(::sanitizeCookieHeader) ?: return null
        sanitized.takeIf(::hasSapisidCookie)
    }

    /** Applies cookies received through E2E QR sync (`yt.sync.res`); true when verified and persisted. */
    suspend fun applySyncedCookies(rawCookieHeader: String): Boolean = applyCookies(rawCookieHeader).isSuccess

    private fun clearYoutubeSession(notice: Boolean): Result<Unit> {
        var clearFailed = false
        var markerFailed = false
        synchronized(stateLock) {
            invalidateOpsLocked()
            appliedCookie = null
            yt.setCookie(null)
            bumpSessionEpochLocked()
            _state.value = YouTubeAuthState(sessionExpiredNotice = notice)
            val cleared = runCatching { secrets.clear() }
            if (cleared.isFailure) {
                clearFailed = true
                markClearPendingOrTombstoneLocked()
            } else if (!clearPendingMarkerLocked()) {
                markerFailed = true
                _state.value = YouTubeAuthState(sessionExpiredNotice = notice, recoveryRequired = true)
            }
            if (!notice) _notice.value = null
        }
        if (notice) publishNotice(expiredMessage())
        return if (clearFailed || markerFailed) {
            Result.failure(IllegalStateException(couldNotRemoveSavedMessage()))
        } else {
            Result.success(Unit)
        }
    }

    /** Clears only the YouTube Music session; Connect (if any) stays linked. Returns the checked clear result. */
    suspend fun signOut(): Result<Unit> = clearYoutubeSession(notice = false)

    /**
     * Full sign-out with an honest result: clears YouTube (marking a failed deletion for the next start) and
     * unlinks Connect when configured. Kept separate from [signOutAll] for compatibility.
     */
    internal suspend fun signOutAllChecked(): Result<Unit> {
        val youtube = clearYoutubeSession(notice = false)
        val c = connect ?: return youtube
        val connectResult = try {
            c.signOut()
            val ui = c.ui.value
            if (ui.signOutPending) {
                Result.failure(IllegalStateException("Connect sign-out pending"))
            } else if (ui.linked) {
                Result.failure(IllegalStateException("Connect is still linked"))
            } else {
                Result.success(Unit)
            }
        } catch (t: CancellationException) {
            throw t
        } catch (t: Throwable) {
            xlog("desktop: Connect sign-out failed (${t::class.simpleName})")
            Result.failure(t)
        }
        return if (youtube.isSuccess && connectResult.isSuccess) {
            Result.success(Unit)
        } else {
            Result.failure(
                youtube.exceptionOrNull() ?: connectResult.exceptionOrNull() ?: IllegalStateException("sign-out failed"),
            )
        }
    }

    /** Public compatibility entry point that reports the real outcome of the one sign-out attempt. */
    suspend fun signOutAll(): Result<Unit> = signOutAllChecked()

    /**
     * Called from `yt.onUnauthorized` (HTTP 401 on an authorized call): clears only YouTube cookies and raises a
     * localized "session expired" notice.
     */
    fun onSessionUnauthorized() = onSessionUnauthorized(null)

    private fun onSessionUnauthorized(generation: Long?) {
        val applied = synchronized(stateLock) {
            // A late 401 from a previous generation must never clear a replacement login published under stateLock.
            if (generation != null && yt.catalogGeneration != generation) return
            invalidateOpsLocked()
            appliedCookie = null
            yt.setCookie(null)
            bumpSessionEpochLocked()
            _state.value = YouTubeAuthState(sessionExpiredNotice = true)
            val cleared = runCatching { secrets.clear() }
            if (cleared.isFailure) {
                markClearPendingOrTombstoneLocked()
            } else if (!clearPendingMarkerLocked()) {
                _state.value = YouTubeAuthState(sessionExpiredNotice = true, recoveryRequired = true)
            }
            true
        }
        if (applied) publishNotice(expiredMessage())
    }


    /** Alias matching the earlier audit contract. */
    fun onSessionExpired() = onSessionUnauthorized()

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
                "Сеанс действует до закрытия приложения",
                "This session lasts until you close the app",
            ),
            fallbackDetail = "session-only",
        )
        else -> FeatureState.Ready("youtube-auth")
    }
}
