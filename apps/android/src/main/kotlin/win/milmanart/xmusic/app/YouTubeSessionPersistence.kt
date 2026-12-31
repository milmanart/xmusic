package win.milmanart.xmusic.app

import java.util.Base64
import win.milmanart.xmusic.connect.DurableSecretStore
import win.milmanart.xmusic.connect.SecretReadResult
import win.milmanart.xmusic.connect.isSecretStoreTombstone
import win.milmanart.xmusic.connect.readStrict
import win.milmanart.xmusic.innertube.Prefs

/**
 * Serialized Android YouTube cookie persistence with durable pending-clear and replacement-recovery marker handling.
 *
 * A previously failed logout may leave [PREF_YOUTUBE_CLEAR_PENDING] = "1" on disk. A new login must durably remove
 * that marker after writing the new secret; if marker removal fails the newly written blob is invalidated and
 * [recoveryRequired] is set so the app reports failure instead of claiming a login that would be deleted on restart.
 *
 * A failed replacement write can leave the rejected value in SharedPreferences' in-memory map, and a later
 * successful commit flushes that whole map to disk. If rollback cannot be confirmed, a durable recovery marker
 * records the previous ciphertext snapshot (or that it was absent); restart restores that exact snapshot and clears
 * the marker before any credential may be accepted again.
 *
 * When a replacement login is saved while a pending logout marker is still present, durable recovery evidence is
 * established BEFORE the replacement secret commits. That evidence is discarded only after pending-marker removal
 * is durably verified; otherwise the replacement is invalidated and restart rejects it even if an unrelated whole-map
 * preferences flush drops the pending marker from disk.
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
    private var recoveryMarkerLatched: Boolean = false
    private var pendingRecoverySnapshot: RecoverySnapshot? = null

    private sealed interface RecoverySnapshot {
        data class Known(val raw: String?) : RecoverySnapshot
        data object Unknown : RecoverySnapshot
    }

    @Synchronized
    fun restore(): String? {
        if (hasRecoveryMarker()) {
            if (!resolveRecoveryMarker()) {
                recoveryRequired = true
                return null
            }
        }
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
        val stored = storedSecretOrNull()
        if (stored == null) {
            recoveryRequired = pendingClearMarkerPresent() || hasRecoveryMarker()
            return null
        }
        if (isSecretStoreTombstone(stored)) {
            runCatching { secrets.clear() }
            recoveryRequired = pendingClearMarkerPresent() || hasRecoveryMarker()
            return null
        }
        val sanitized = sanitizeYouTubeCookieHeader(stored)
        if (sanitized == null || !hasYouTubeSessionCookie(sanitized)) {
            recoveryRequired = pendingClearMarkerPresent() || hasRecoveryMarker()
            return null
        }
        recoveryRequired = false
        return sanitized
    }

    @Synchronized
    fun current(): String? {
        if (recoveryRequired) return null
        if (hasRecoveryMarker()) return null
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
            recoveryRequired = recoveryRequired || pendingClearMarkerPresent() || hasRecoveryMarker()
            return false
        }
        if (hasRecoveryMarker()) {
            // Resolve prior ambiguous state before capturing the rollback baseline for this login.
            if (!resolveRecoveryMarker()) {
                recoveryRequired = true
                return false
            }
        }
        val pendingLogout = pendingClearMarkerPresent()
        val previous = readStrictResult()
        var previousRawAvailable = false
        var previousRawValue: String? = null
        (secrets as? RawSecretRecoveryStore)?.let { store ->
            runCatching { store.readRawSnapshot() }.onSuccess {
                previousRawAvailable = true
                previousRawValue = it
            }
        }
        var pendingLogoutEvidence = false
        if (pendingLogout) {
            // A replacement login under an unresolved pending logout must be guarded BEFORE its ciphertext commits.
            // If marker finalization later fails (even if an unrelated whole-map flush drops the pending marker from
            // disk), restart resolves this durable evidence and clears the replacement instead of accepting it.
            if (!persistRecoveryEvidence(RecoverySnapshot.Unknown)) {
                recoveryRequired = true
                return false
            }
            pendingLogoutEvidence = true
        }
        val persisted = runCatching { secrets.put(sanitized) }
        if (persisted.isFailure) {
            // SharedPreferences/Keystore commit may update the in-memory map before reporting failure. Restore the
            // previously committed secret (or absence) and fail closed with durable evidence if that cannot be verified.
            val restored = restorePrevious(previous)
            if (!restored) {
                if (pendingLogoutEvidence) {
                    // Keep the pre-established fail-closed evidence; never replace it with a possibly stale snapshot.
                    persistRecoveryEvidence(RecoverySnapshot.Unknown)
                } else {
                    val snapshot = if (previousRawAvailable) {
                        RecoverySnapshot.Known(previousRawValue)
                    } else {
                        RecoverySnapshot.Unknown
                    }
                    persistRecoveryEvidence(snapshot)
                }
                recoveryRequired = true
                return false
            }
            if (pendingLogoutEvidence) {
                // Rollback is verified, but the pending logout is still unresolved; keep the evidence until logout.
                recoveryRequired = true
                return false
            }
            recoveryRequired = pendingClearMarkerPresent() || hasRecoveryMarker()
            return false
        }
        if (pendingLogoutEvidence) {
            if (!clearPendingMarkerIfPresent() || pendingClearMarkerPresent()) {
                // The old clear marker still shadows this credential on the next restore: keep the durable recovery
                // evidence and invalidate the replacement so it cannot be accepted on restart.
                val cleared = runCatching { secrets.clear() }.isSuccess
                if (!cleared) runCatching { secrets.tombstone() }
                recoveryRequired = true
                return false
            }
            // Pending-marker removal is durably verified; only now may the recovery evidence be discarded.
            if (!discardRecoveryEvidenceDurably()) {
                val cleared = runCatching { secrets.clear() }.isSuccess
                if (!cleared) runCatching { secrets.tombstone() }
                recoveryRequired = true
                return false
            }
            recoveryRequired = false
            return true
        }
        if (!clearPendingMarkerIfPresent()) {
            // The old clear marker still shadows this credential on the next restore: fail closed and invalidate it.
            val cleared = runCatching { secrets.clear() }.isSuccess
            if (!cleared) {
                runCatching { secrets.tombstone() }
                persistRecoveryEvidence(RecoverySnapshot.Known(null))
            }
            recoveryRequired = true
            return false
        }
        if (hasRecoveryMarker()) {
            // Never report success while a durable marker could later reject or roll back this login.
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
        if (hasRecoveryMarker()) {
            // Logout must never let recovery resurrect a previously rejected/ambiguous credential.
            persistRecoveryEvidence(RecoverySnapshot.Unknown)
        }
        val cleared = runCatching { secrets.clear() }
        if (cleared.isSuccess) {
            if (!clearPendingMarkerIfPresent()) {
                recoveryRequired = true
                return false
            }
            if (hasRecoveryMarker()) {
                if (!resolveRecoveryMarker()) {
                    recoveryRequired = true
                    return false
                }
            }
            recoveryRequired = false
            return true
        }
        val marker = runCatching { prefs.putDurable(PREF_YOUTUBE_CLEAR_PENDING, "1") }.getOrDefault(false)
        val tombstoned = runCatching { secrets.tombstone() }.getOrDefault(false)
        // Keep recoveryRequired true while cleanup is still pending or the old secret remains restorable.
        recoveryRequired = pendingClearMarkerPresent() || marker || !tombstoned || hasRecoveryMarker()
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
     * Best-effort rollback after an ambiguous failed put. Both the rollback write result and the read-back must
     * confirm the previous value; an in-memory read alone is not enough because a failed commit may leave RAM and
     * disk divergent.
     */
    private fun restorePrevious(previous: SecretReadResult): Boolean = when (previous) {
        is SecretReadResult.Present -> {
            val rewritten = runCatching { secrets.put(previous.value) }.isSuccess
            if (!rewritten) {
                false
            } else {
                val now = readStrictResult()
                now is SecretReadResult.Present && now.value == previous.value
            }
        }
        SecretReadResult.Missing -> {
            val cleared = runCatching { secrets.clear() }.isSuccess
            cleared && readStrictResult() is SecretReadResult.Missing
        }
        is SecretReadResult.Unreadable -> false
    }

    private fun markerStore(): SecretRecoveryMarker? = secrets as? SecretRecoveryMarker

    private fun hasRecoveryMarker(): Boolean {
        if (recoveryMarkerLatched) return true
        val marker = markerStore() ?: return false
        return runCatching { marker.readRawMarker() != null }.getOrDefault(true)
    }

    private fun persistRecoveryEvidence(snapshot: RecoverySnapshot): Boolean {
        pendingRecoverySnapshot = snapshot
        recoveryMarkerLatched = true
        val marker = markerStore() ?: return false
        return runCatching { marker.writeRawMarker(encodeRecoverySnapshot(snapshot)) }.getOrDefault(false)
    }

    /** Removes recovery evidence only after finalization is durably verified; latches fail closed otherwise. */
    private fun discardRecoveryEvidenceDurably(): Boolean {
        val marker = markerStore()
        if (marker == null) return !recoveryMarkerLatched && pendingRecoverySnapshot == null
        val cleared = runCatching { marker.clearRawMarker() }.getOrDefault(false)
        if (!cleared) {
            restoreRecoveryEvidenceAfterFailedClear(marker)
            return false
        }
        if (runCatching { marker.readRawMarker() != null }.getOrDefault(true)) {
            restoreRecoveryEvidenceAfterFailedClear(marker)
            return false
        }
        pendingRecoverySnapshot = null
        recoveryMarkerLatched = false
        return true
    }

    /**
     * A failed marker removal may have deleted the evidence from the backing store's RAM map. Put the evidence back
     * before any intermediate commit can flush the isolated preferences file without its recovery marker.
     */
    private fun restoreRecoveryEvidenceAfterFailedClear(marker: SecretRecoveryMarker) {
        val snapshot = pendingRecoverySnapshot ?: RecoverySnapshot.Unknown
        recoveryMarkerLatched = true
        runCatching { marker.writeRawMarker(encodeRecoverySnapshot(snapshot)) }
    }

    private fun resolveRecoveryMarker(): Boolean {
        val marker = markerStore()
        val snapshot = pendingRecoverySnapshot ?: run {
            val markerValue: String? = try {
                marker?.readRawMarker()
            } catch (t: Throwable) {
                return false
            }
            if (markerValue == null) {
                pendingRecoverySnapshot = null
                recoveryMarkerLatched = false
                return true
            }
            decodeRecoverySnapshot(markerValue)
        }
        val rawStore = secrets as? RawSecretRecoveryStore
        val applied = when (snapshot) {
            is RecoverySnapshot.Known -> if (rawStore != null) {
                rawStore.restoreRawSnapshot(snapshot.raw)
            } else {
                restoreWithoutRawStore(snapshot.raw)
            }
            RecoverySnapshot.Unknown -> if (rawStore != null) {
                rawStore.restoreRawSnapshot(null)
            } else {
                restoreWithoutRawStore(null)
            }
        }
        if (!applied) return false
        if (marker != null) {
            val cleared = runCatching { marker.clearRawMarker() }.getOrDefault(false)
            if (!cleared) return false
        }
        pendingRecoverySnapshot = null
        recoveryMarkerLatched = false
        return true
    }

    /** Fail-closed fallback for stores without raw ciphertext access: clear rather than accept an unverified value. */
    private fun restoreWithoutRawStore(raw: String?): Boolean {
        val cleared = runCatching { secrets.clear() }.isSuccess
        if (!cleared) return false
        return raw != null || readStrictResult() is SecretReadResult.Missing
    }

    private fun encodeRecoverySnapshot(snapshot: RecoverySnapshot): String = when (snapshot) {
        is RecoverySnapshot.Known -> snapshot.raw?.let { raw ->
            MARKER_RAW_PREFIX + Base64.getEncoder().encodeToString(raw.toByteArray(Charsets.UTF_8))
        } ?: MARKER_MISSING
        RecoverySnapshot.Unknown -> MARKER_UNKNOWN
    }

    private fun decodeRecoverySnapshot(value: String): RecoverySnapshot = when {
        value == MARKER_MISSING -> RecoverySnapshot.Known(null)
        value == MARKER_UNKNOWN -> RecoverySnapshot.Unknown
        value.startsWith(MARKER_RAW_PREFIX) -> runCatching {
            val decoded = Base64.getDecoder().decode(value.substring(MARKER_RAW_PREFIX.length))
            RecoverySnapshot.Known(decoded.toString(Charsets.UTF_8)) as RecoverySnapshot
        }.getOrElse { RecoverySnapshot.Unknown }
        else -> RecoverySnapshot.Unknown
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

    private companion object {
        const val MARKER_MISSING = "missing"
        const val MARKER_UNKNOWN = "unknown"
        const val MARKER_RAW_PREFIX = "raw:"
    }
}
