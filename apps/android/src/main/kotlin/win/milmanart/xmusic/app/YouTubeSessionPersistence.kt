package win.milmanart.xmusic.app

import win.milmanart.xmusic.connect.DurableSecretStore
import win.milmanart.xmusic.connect.SecretReadResult
import win.milmanart.xmusic.connect.isSecretStoreTombstone
import win.milmanart.xmusic.connect.readStrict
import win.milmanart.xmusic.innertube.Prefs

/**
 * Serialized Android YouTube cookie persistence with durable pending-clear marker handling.
 *
 * A previously failed logout may leave [PREF_YOUTUBE_CLEAR_PENDING] = "1" on disk. A new login must durably remove
 * that marker after writing the new secret; if marker removal fails the newly written blob is invalidated and
 * [recoveryRequired] is set so the app reports failure instead of claiming a login that would be deleted on restart.
 */
internal class YouTubeSessionPersistence(
    private val prefs: Prefs,
    private val secrets: DurableSecretStore,
) {
    @Volatile
    var recoveryRequired: Boolean = false
        private set

    /**
     * SharedPreferences.commit() can update the in-memory map even when disk persistence fails. Once a durable
     * marker removal has failed, never trust a null in-memory marker again until a checked durable removal succeeds.
     */
    private var pendingClearMarkerLatched: Boolean = false

    @Synchronized
    fun restore(): String? {
        recoveryRequired = false
        if (pendingClearMarkerPresent()) {
            val cleared = runCatching { secrets.clear() }
            if (cleared.isSuccess) {
                if (!clearPendingMarkerIfPresent()) {
                    recoveryRequired = true
                    return null
                }
            } else {
                runCatching { secrets.tombstone() }
                recoveryRequired = true
                return null
            }
        }
        val stored = storedSecretOrNull() ?: return null
        if (isSecretStoreTombstone(stored)) {
            runCatching { secrets.clear() }
            return null
        }
        val sanitized = sanitizeYouTubeCookieHeader(stored) ?: return null
        return sanitized.takeIf(::hasYouTubeSessionCookie)
    }

    @Synchronized
    fun current(): String? {
        if (recoveryRequired) return null
        if (pendingClearMarkerPresent()) return null
        val stored = storedSecretOrNull() ?: return null
        if (isSecretStoreTombstone(stored)) return null
        return sanitizeYouTubeCookieHeader(stored)?.takeIf(::hasYouTubeSessionCookie)
    }

    @Synchronized
    fun save(rawCookie: String): Boolean {
        val sanitized = sanitizeYouTubeCookieHeader(rawCookie)
        if (sanitized == null || !hasYouTubeSessionCookie(sanitized)) {
            // A previously failed cleanup marker still requires recovery even if this save is invalid.
            recoveryRequired = pendingClearMarkerPresent()
            return false
        }
        val previous = readStrictResult()
        val persisted = runCatching { secrets.put(sanitized) }
        if (persisted.isFailure) {
            // SharedPreferences/Keystore commit may update the in-memory map before reporting failure. Restore the
            // previously committed secret (or absence) and fail closed if that cannot be verified.
            val restored = restorePrevious(previous)
            recoveryRequired = !restored || pendingClearMarkerPresent()
            return false
        }
        if (!clearPendingMarkerIfPresent()) {
            // The old clear marker still shadows this credential on the next restore: fail closed and invalidate it.
            val cleared = runCatching { secrets.clear() }.isSuccess
            if (!cleared) runCatching { secrets.tombstone() }
            recoveryRequired = true
            return false
        }
        recoveryRequired = false
        return true
    }

    @Synchronized
    fun clear(): Boolean {
        val cleared = runCatching { secrets.clear() }
        if (cleared.isSuccess) {
            if (!clearPendingMarkerIfPresent()) {
                recoveryRequired = true
                return false
            }
            recoveryRequired = false
            return true
        }
        val marker = runCatching { prefs.putDurable(PREF_YOUTUBE_CLEAR_PENDING, "1") }.getOrDefault(false)
        val tombstoned = runCatching { secrets.tombstone() }.getOrDefault(false)
        // Keep recoveryRequired true while cleanup is still pending or the old secret remains restorable.
        recoveryRequired = pendingClearMarkerPresent() || marker || !tombstoned
        return false
    }

    /** Only a genuine present value is returned; transient/decrypt/I/O failures are treated as unavailable, never absent. */
    private fun storedSecretOrNull(): String? = when (val read = readStrictResult()) {
        is SecretReadResult.Present -> read.value
        SecretReadResult.Missing -> null
        is SecretReadResult.Unreadable -> null
    }

    private fun readStrictResult(): SecretReadResult =
        runCatching { secrets.readStrict() }.getOrElse { SecretReadResult.Unreadable(it) }

    /**
     * Best-effort rollback after an ambiguous failed put. The read-back verification distinguishes a restored
     * previous value from a store that still exposes the failed replacement in RAM.
     */
    private fun restorePrevious(previous: SecretReadResult): Boolean = when (previous) {
        is SecretReadResult.Present -> {
            runCatching { secrets.put(previous.value) }
            val now = readStrictResult()
            now is SecretReadResult.Present && now.value == previous.value
        }
        SecretReadResult.Missing -> {
            runCatching { secrets.clear() }
            readStrictResult() is SecretReadResult.Missing
        }
        is SecretReadResult.Unreadable -> false
    }

    private fun pendingClearMarkerPresent(): Boolean {
        if (pendingClearMarkerLatched) return true
        return runCatching { prefs.get(PREF_YOUTUBE_CLEAR_PENDING) == "1" }.getOrDefault(true)
    }

    private fun clearPendingMarkerIfPresent(): Boolean {
        val markerPresent = pendingClearMarkerLatched ||
            runCatching { prefs.get(PREF_YOUTUBE_CLEAR_PENDING) == "1" }.getOrDefault(true)
        if (!markerPresent) return true
        val removed = runCatching { prefs.putDurable(PREF_YOUTUBE_CLEAR_PENDING, null) }.getOrDefault(false)
        if (removed) {
            pendingClearMarkerLatched = false
            return true
        }
        pendingClearMarkerLatched = true
        return false
    }
}
