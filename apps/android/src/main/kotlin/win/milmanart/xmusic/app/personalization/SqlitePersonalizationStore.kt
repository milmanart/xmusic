package win.milmanart.xmusic.app.personalization

import android.content.ContentValues
import android.content.Context
import android.database.sqlite.SQLiteDatabase
import android.database.sqlite.SQLiteOpenHelper
import java.io.OutputStream
import kotlin.math.exp
import kotlin.math.ln
import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.builtins.MapSerializer
import kotlinx.serialization.builtins.serializer
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.app.PrefsSyncStore
import win.milmanart.xmusic.personalization.AccountPreferenceState
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.AnalyticsSnapshot
import win.milmanart.xmusic.personalization.ChoiceOrigin
import win.milmanart.xmusic.personalization.ChoiceRecord
import win.milmanart.xmusic.personalization.ChoiceSource
import win.milmanart.xmusic.personalization.ContextSnapshot
import win.milmanart.xmusic.personalization.DevicePreferenceBucket
import win.milmanart.xmusic.app.EraseGuardedPersonalizationStore
import win.milmanart.xmusic.app.EraseOutcome
import win.milmanart.xmusic.app.TelemetryAcceptance
import win.milmanart.xmusic.app.TelemetryAcceptanceStore
import win.milmanart.xmusic.app.TelemetryOrigin
import win.milmanart.xmusic.personalization.FeatureSchemaV2
import win.milmanart.xmusic.personalization.HabitSnapshot
import win.milmanart.xmusic.personalization.HomeFilterRanker
import win.milmanart.xmusic.personalization.ImportResult
import win.milmanart.xmusic.personalization.MoodImpressionRecord
import win.milmanart.xmusic.personalization.MoodPriorV2
import win.milmanart.xmusic.personalization.MoodSource
import win.milmanart.xmusic.personalization.PersonalizationStore
import win.milmanart.xmusic.personalization.PredictionRecord
import win.milmanart.xmusic.personalization.QualificationStatus
import win.milmanart.xmusic.personalization.ThemeClass
import win.milmanart.xmusic.personalization.TrackAudioFeatureRecord
import win.milmanart.xmusic.personalization.TrackCorrectionRecord
import win.milmanart.xmusic.personalization.TrackCuratedLabel
import win.milmanart.xmusic.personalization.TrackMoodRecord
import win.milmanart.xmusic.personalization.TrainingExample
import win.milmanart.xmusic.personalization.candidateHistoryKey
import win.milmanart.xmusic.personalization.cellBucketOf
import win.milmanart.xmusic.personalization.localCalendarOf

internal const val PREFS_BROKER_OWNER_ID_KEY = "prefs_broker_owner_id"
internal const val PREFS_PENDING_CLEAR_OWNER_ACCOUNT_KEY = "prefs_pending_clear_owner_account"
internal const val PREFS_PENDING_CLEAR_OWNER_BROKER_KEY = "prefs_pending_clear_owner_broker"
internal const val PREFS_PENDING_ANALYTICS_CLEAR_EPOCH_KEY = "prefs_pending_analytics_clear_epoch"
internal const val PREFS_PENDING_ANALYTICS_CLEAR_OWNER_ACCOUNT_KEY = "prefs_pending_analytics_clear_owner_account"
internal const val PREFS_PENDING_ANALYTICS_CLEAR_OWNER_BROKER_KEY = "prefs_pending_analytics_clear_owner_broker"
internal const val PREFS_ANALYTICS_CURSOR_KEY = "prefs_analytics_cursor"
internal const val PREFS_ANALYTICS_CURSOR_ACCOUNT_KEY = "prefs_analytics_cursor_account"
internal const val PREFS_ANALYTICS_CURSOR_BROKER_KEY = "prefs_analytics_cursor_broker"
internal const val PREFS_ANALYTICS_CURSOR_GENERATION_KEY = "prefs_analytics_cursor_generation"

/** Minimal transactional metadata view used by session-owned preference/account transitions. */
internal interface PrefsMetadataTx {
    fun get(key: String): String?
    fun set(key: String, value: String)
    fun clearHistoryTables()
    /** Clears every analytics/cache table for an explicit user erasure; defaults to the history tables. */
    fun clearEraseTables() = clearHistoryTables()
}

internal interface PrefsMetadataBackend {
    fun read(key: String): String?
    /**
     * Runs [block] atomically; commits only when [block] and [commitGuard] both return true, otherwise rolls back.
     * [commitGuard] is evaluated once after all mutations while the transaction is still open, immediately before
     * setTransactionSuccessful/endTransaction. Callers serialize the whole call with ownership invalidation.
     */
    fun transaction(block: (PrefsMetadataTx) -> Boolean, commitGuard: () -> Boolean = { true }): Boolean
}

/**
 * Pure session-owned preference metadata transitions shared by [SqlitePersonalizationStore] and unit tests.
 * Every transition wraps the transaction in [withOwnership] and revalidates the live session ownership guard and
 * durable owner inside that wrapper immediately before commit, so binding replacement, ticket invalidation or a
 * sign-out resuming mid-transaction rolls back instead of mutating durable metadata/history.
 */
internal class SessionPrefsTransactions(
    private val backend: PrefsMetadataBackend,
) {
    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }

    private fun guardedCommit(
        guard: (() -> Boolean)?,
        ownerMatches: () -> Boolean,
    ): () -> Boolean = {
        val guardOk = guard == null || guard()
        guardOk && ownerMatches()
    }

    private fun ownerMatches(
        tx: PrefsMetadataTx,
        expectedAccount: String?,
        expectedBroker: String?,
    ): Boolean {
        if (expectedAccount != null && (tx.get("prefs_account_id") ?: "") != expectedAccount) return false
        if (expectedBroker != null && (tx.get(PREFS_BROKER_OWNER_ID_KEY) ?: "") != expectedBroker) return false
        return true
    }

    private fun pendingOriginMatches(
        tx: PrefsMetadataTx,
        expectedAccount: String?,
        expectedBroker: String?,
    ): Boolean {
        val pending = tx.get("prefs_pending_clear_epoch")?.toLongOrNull() ?: 0L
        if (pending <= 0L) return true
        if (expectedAccount != null &&
            (tx.get(PREFS_PENDING_CLEAR_OWNER_ACCOUNT_KEY) ?: "") != expectedAccount
        ) return false
        if (expectedBroker != null &&
            (tx.get(PREFS_PENDING_CLEAR_OWNER_BROKER_KEY) ?: "") != expectedBroker
        ) return false
        return true
    }

    private fun pendingAnalyticsOriginMatches(
        tx: PrefsMetadataTx,
        expectedAccount: String?,
        expectedBroker: String?,
    ): Boolean {
        val pending = tx.get(PREFS_PENDING_ANALYTICS_CLEAR_EPOCH_KEY)?.toLongOrNull() ?: 0L
        if (pending <= 0L) return true
        if (expectedAccount != null &&
            (tx.get(PREFS_PENDING_ANALYTICS_CLEAR_OWNER_ACCOUNT_KEY) ?: "") != expectedAccount
        ) return false
        if (expectedBroker != null &&
            (tx.get(PREFS_PENDING_ANALYTICS_CLEAR_OWNER_BROKER_KEY) ?: "") != expectedBroker
        ) return false
        return true
    }

    private fun clearPendingClear(tx: PrefsMetadataTx) {
        tx.set("prefs_pending_clear_epoch", "0")
        tx.set(PREFS_PENDING_CLEAR_OWNER_ACCOUNT_KEY, "")
        tx.set(PREFS_PENDING_CLEAR_OWNER_BROKER_KEY, "")
    }

    private fun clearPendingAnalyticsClear(tx: PrefsMetadataTx) {
        tx.set(PREFS_PENDING_ANALYTICS_CLEAR_EPOCH_KEY, "0")
        tx.set(PREFS_PENDING_ANALYTICS_CLEAR_OWNER_ACCOUNT_KEY, "")
        tx.set(PREFS_PENDING_ANALYTICS_CLEAR_OWNER_BROKER_KEY, "")
    }

    private fun clearAnalyticsCursor(tx: PrefsMetadataTx) {
        tx.set(PREFS_ANALYTICS_CURSOR_KEY, "")
        tx.set(PREFS_ANALYTICS_CURSOR_ACCOUNT_KEY, "")
        tx.set(PREFS_ANALYTICS_CURSOR_BROKER_KEY, "")
        tx.set(PREFS_ANALYTICS_CURSOR_GENERATION_KEY, "")
    }

    fun setAccountId(
        accountId: String?,
        guard: (() -> Boolean)? = null,
        brokerOwnerId: String? = null,
        withOwnership: (() -> Boolean) -> Boolean = { it() },
    ): Boolean {
        val aid = accountId?.trim().orEmpty()
        val expectedBroker = brokerOwnerId?.trim()
        var switched = false
        var txRef: PrefsMetadataTx? = null
        val committed = withOwnership {
            backend.transaction(
                block = { tx ->
                    txRef = tx
                    if (guard != null && !guard()) return@transaction false
                    val prev = tx.get("prefs_account_id") ?: ""
                    val prevBroker = tx.get(PREFS_BROKER_OWNER_ID_KEY) ?: ""
                    val accountChanged = prev != aid
                    val brokerChanged = expectedBroker != null && prevBroker != expectedBroker
                    val legacyQuarantine = expectedBroker != null && prev.isNotEmpty() && prevBroker.isEmpty()
                    val pending = tx.get("prefs_pending_clear_epoch")?.toLongOrNull() ?: 0L
                    val pendingUntrusted = expectedBroker != null && pending > 0L && (
                        prev.isEmpty() || prevBroker.isEmpty() ||
                            (tx.get(PREFS_PENDING_CLEAR_OWNER_ACCOUNT_KEY) ?: "") != prev ||
                            (tx.get(PREFS_PENDING_CLEAR_OWNER_BROKER_KEY) ?: "") != prevBroker
                        )
                    val pendingAnalytics = tx.get(PREFS_PENDING_ANALYTICS_CLEAR_EPOCH_KEY)?.toLongOrNull() ?: 0L
                    val pendingAnalyticsUntrusted = expectedBroker != null && pendingAnalytics > 0L && (
                        prev.isEmpty() || prevBroker.isEmpty() ||
                            (tx.get(PREFS_PENDING_ANALYTICS_CLEAR_OWNER_ACCOUNT_KEY) ?: "") != prev ||
                            (tx.get(PREFS_PENDING_ANALYTICS_CLEAR_OWNER_BROKER_KEY) ?: "") != prevBroker
                        )
                    if (!accountChanged && !brokerChanged && !legacyQuarantine && !pendingUntrusted &&
                        !pendingAnalyticsUntrusted
                    ) {
                        return@transaction false
                    }
                    val accountSwitched = prev.isNotEmpty() && aid.isNotEmpty() && prev != aid
                    val brokerSwitched =
                        expectedBroker != null && prevBroker.isNotEmpty() && prevBroker != expectedBroker
                    val resetPrefsMetadata =
                        (prev.isNotEmpty() && aid != prev) || brokerSwitched || legacyQuarantine || pendingUntrusted ||
                            pendingAnalyticsUntrusted
                    if (resetPrefsMetadata) {
                        tx.set("prefs_remote_state", "{}")
                        tx.set("prefs_state_rev", "0")
                        tx.set("prefs_erase_epoch", "0")
                        clearPendingClear(tx)
                        clearPendingAnalyticsClear(tx)
                    }
                    val ownershipChanged = accountChanged || brokerChanged || legacyQuarantine
                    if (ownershipChanged) clearAnalyticsCursor(tx)
                    val curSwitched = accountSwitched || brokerSwitched || legacyQuarantine
                    if (curSwitched) {
                        val nextGen = (tx.get("data_generation")?.toLongOrNull() ?: 1L) + 1L
                        tx.clearHistoryTables()
                        tx.set("data_generation", nextGen.toString())
                        tx.set("prefs_seq", "0")
                    }
                    tx.set("prefs_account_id", aid)
                    if (expectedBroker != null) tx.set(PREFS_BROKER_OWNER_ID_KEY, expectedBroker)
                    switched = curSwitched
                    true
                },
                commitGuard = guardedCommit(guard) {
                    val tx = txRef
                    tx != null &&
                        (tx.get("prefs_account_id") ?: "") == aid &&
                        (expectedBroker == null ||
                            (tx.get(PREFS_BROKER_OWNER_ID_KEY) ?: "") == expectedBroker)
                },
            )
        }
        return committed && switched
    }

    fun confirmPrefsClear(
        accountId: String?,
        serverEpoch: Long,
        serverRev: Long,
        guard: (() -> Boolean)? = null,
        brokerOwnerId: String? = null,
        withOwnership: (() -> Boolean) -> Boolean = { it() },
    ): Boolean {
        val expected = accountId?.trim()
        if (accountId != null && expected.isNullOrEmpty()) return false
        val expectedBroker = brokerOwnerId?.trim()
        var applied = false
        var txRef: PrefsMetadataTx? = null
        val committed = withOwnership {
            backend.transaction(
                block = { tx ->
                    txRef = tx
                    if (guard != null && !guard()) return@transaction false
                    if (!ownerMatches(tx, expected, expectedBroker)) return@transaction false
                    if (!pendingOriginMatches(tx, expected, expectedBroker)) return@transaction false
                    val pending = tx.get("prefs_pending_clear_epoch")?.toLongOrNull() ?: 0L
                    val localEpoch = tx.get("prefs_erase_epoch")?.toLongOrNull() ?: 0L
                    var changed = false
                    if (serverEpoch >= pending && pending > 0L) {
                        clearPendingClear(tx)
                        changed = true
                    }
                    if (serverEpoch > localEpoch) {
                        tx.set("prefs_erase_epoch", serverEpoch.toString())
                        changed = true
                    }
                    if (serverRev > 0L && serverEpoch >= localEpoch) {
                        tx.set("prefs_state_rev", serverRev.toString())
                        changed = true
                    }
                    if (!changed) return@transaction false
                    applied = true
                    true
                },
                commitGuard = guardedCommit(guard) {
                    val tx = txRef
                    tx != null && ownerMatches(tx, expected, expectedBroker)
                },
            )
        }
        return committed && applied
    }

    fun applyRemotePreferenceState(
        state: AccountPreferenceState,
        accountId: String?,
        guard: (() -> Boolean)? = null,
        brokerOwnerId: String? = null,
        withOwnership: (() -> Boolean) -> Boolean = { it() },
    ): Boolean {
        val expected = accountId?.trim()
        if (accountId != null && expected.isNullOrEmpty()) return false
        val expectedBroker = brokerOwnerId?.trim()
        var wiped = false
        var txRef: PrefsMetadataTx? = null
        val committed = withOwnership {
            backend.transaction(
                block = { tx ->
                    txRef = tx
                    if (guard != null && !guard()) return@transaction false
                    if (!ownerMatches(tx, expected, expectedBroker)) return@transaction false
                    if (!pendingOriginMatches(tx, expected, expectedBroker)) return@transaction false
                    val pendingClear = tx.get("prefs_pending_clear_epoch")?.toLongOrNull() ?: 0L
                    if (pendingClear > 0L && state.eraseEpoch < pendingClear) return@transaction false
                    val localEpoch = tx.get("prefs_erase_epoch")?.toLongOrNull() ?: 0L
                    val localRev = tx.get("prefs_state_rev")?.toLongOrNull() ?: 0L
                    if (state.eraseEpoch < localEpoch) return@transaction false
                    if (state.eraseEpoch == localEpoch && state.stateRev > 0L && state.stateRev < localRev) {
                        return@transaction false
                    }
                    var curWiped = false
                    if (state.eraseEpoch > localEpoch) {
                        val nextGen = (tx.get("data_generation")?.toLongOrNull() ?: 1L) + 1L
                        tx.clearHistoryTables()
                        tx.set("data_generation", nextGen.toString())
                        tx.set("prefs_seq", "0")
                        tx.set("prefs_erase_epoch", state.eraseEpoch.toString())
                        if (state.eraseEpoch >= pendingClear) clearPendingClear(tx)
                        clearAnalyticsCursor(tx)
                        curWiped = true
                    }
                    val ser = MapSerializer(String.serializer(), DevicePreferenceBucket.serializer())
                    tx.set("prefs_remote_state", json.encodeToString(ser, state.devices))
                    if (state.stateRev > 0L) tx.set("prefs_state_rev", state.stateRev.toString())
                    else if (curWiped) tx.set("prefs_state_rev", "0")
                    wiped = curWiped
                    true
                },
                commitGuard = guardedCommit(guard) {
                    val tx = txRef
                    tx != null && ownerMatches(tx, expected, expectedBroker)
                },
            )
        }
        return committed && wiped
    }

    /**
     * Session-scoped erase evaluated inside one transaction. Exact durable account + broker ownership is required
     * before creating a pending server clear; trusted history owned by another account/broker is preserved and the
     * erase is rejected. Untrusted/unowned or signed-out history follows a local-only policy that never creates a
     * server pending clear.
     */
    fun eraseHistory(
        sessionAccountId: String?,
        sessionBrokerOwnerId: String?,
        guard: (() -> Boolean)? = null,
        withOwnership: (() -> Boolean) -> Boolean = { it() },
    ): EraseOutcome = eraseHistoryLinked(
        sessionAccountId = sessionAccountId,
        sessionBrokerOwnerId = sessionBrokerOwnerId,
        guard = guard,
        withOwnership = withOwnership,
        sessionLinked = false,
    )

    fun eraseHistoryLinked(
        sessionAccountId: String?,
        sessionBrokerOwnerId: String?,
        guard: (() -> Boolean)? = null,
        withOwnership: (() -> Boolean) -> Boolean = { it() },
        sessionLinked: Boolean = false,
    ): EraseOutcome {
        val expectedAccount = sessionAccountId?.trim().orEmpty()
        val expectedBroker = sessionBrokerOwnerId?.trim().orEmpty()
        val hasIdentity = expectedAccount.isNotEmpty() || expectedBroker.isNotEmpty()
        val sessionPresent = hasIdentity || sessionLinked
        val trustedSession = expectedAccount.isNotEmpty() && expectedBroker.isNotEmpty()
        val initialGeneration = runCatching { backend.read("data_generation")?.toLongOrNull() }.getOrNull() ?: 1L
        var startGeneration = initialGeneration
        var ownedMode = false
        var outcome: EraseOutcome? = null
        var txRef: PrefsMetadataTx? = null
        val committed = withOwnership {
            backend.transaction(
                block = { tx ->
                    txRef = tx
                    if (guard != null && !guard()) return@transaction false
                    val generation = tx.get("data_generation")?.toLongOrNull() ?: 1L
                    startGeneration = generation
                    val storedAccount = tx.get("prefs_account_id") ?: ""
                    val storedBroker = tx.get(PREFS_BROKER_OWNER_ID_KEY) ?: ""
                    val durableTrusted = storedAccount.isNotEmpty() && storedBroker.isNotEmpty()
                    val durableExact = trustedSession && durableTrusted &&
                        storedAccount == expectedAccount && storedBroker == expectedBroker
                    if (sessionPresent && !durableExact && durableTrusted) {
                        return@transaction false
                    }
                    ownedMode = durableExact
                    val nextGen = generation + 1L
                    tx.clearEraseTables()
                    tx.set("data_generation", nextGen.toString())
                    tx.set("prefs_seq", "0")
                    clearAnalyticsCursor(tx)
                    tx.set("prefs_remote_state", "{}")
                    tx.set("prefs_state_rev", "0")
                    if (ownedMode) {
                        val nextEpoch = (tx.get("prefs_erase_epoch")?.toLongOrNull() ?: 0L) + 1L
                        tx.set("prefs_erase_epoch", nextEpoch.toString())
                        tx.set("prefs_pending_clear_epoch", nextEpoch.toString())
                        tx.set(PREFS_PENDING_CLEAR_OWNER_ACCOUNT_KEY, expectedAccount)
                        tx.set(PREFS_PENDING_CLEAR_OWNER_BROKER_KEY, expectedBroker)
                        tx.set(PREFS_PENDING_ANALYTICS_CLEAR_EPOCH_KEY, nextEpoch.toString())
                        tx.set(PREFS_PENDING_ANALYTICS_CLEAR_OWNER_ACCOUNT_KEY, expectedAccount)
                        tx.set(PREFS_PENDING_ANALYTICS_CLEAR_OWNER_BROKER_KEY, expectedBroker)
                        outcome = EraseOutcome.Owned(nextGen, nextEpoch, expectedAccount, expectedBroker)
                    } else {
                        if (sessionPresent) {
                            clearPendingClear(tx)
                            clearPendingAnalyticsClear(tx)
                        }
                        outcome = EraseOutcome.LocalOnly(nextGen)
                    }
                    true
                },
                commitGuard = guardedCommit(guard) {
                    val tx = txRef
                    if (tx == null) {
                        false
                    } else {
                        val accountNow = tx.get("prefs_account_id") ?: ""
                        val brokerNow = tx.get(PREFS_BROKER_OWNER_ID_KEY) ?: ""
                        val trustedNow = accountNow.isNotEmpty() && brokerNow.isNotEmpty()
                        if (ownedMode) {
                            accountNow == expectedAccount && brokerNow == expectedBroker
                        } else if (sessionPresent && trustedNow) {
                            false
                        } else {
                            true
                        }
                    }
                },
            )
        }
        if (!committed) return EraseOutcome.Preserved(startGeneration)
        return outcome ?: EraseOutcome.Preserved(startGeneration)
    }

    fun pendingAnalyticsClearEpochForSession(
        accountId: String,
        brokerOwnerId: String,
        guard: () -> Boolean,
    ): Long {
        val expected = accountId.trim()
        val broker = brokerOwnerId.trim()
        if (expected.isEmpty() || broker.isEmpty()) return 0L
        if (!guard()) return 0L
        if ((backend.read("prefs_account_id") ?: "") != expected) return 0L
        if ((backend.read(PREFS_BROKER_OWNER_ID_KEY) ?: "") != broker) return 0L
        val pending = backend.read(PREFS_PENDING_ANALYTICS_CLEAR_EPOCH_KEY)?.toLongOrNull() ?: 0L
        if (pending <= 0L) return 0L
        if ((backend.read(PREFS_PENDING_ANALYTICS_CLEAR_OWNER_ACCOUNT_KEY) ?: "") != expected) return 0L
        if ((backend.read(PREFS_PENDING_ANALYTICS_CLEAR_OWNER_BROKER_KEY) ?: "") != broker) return 0L
        return pending
    }

    fun confirmAnalyticsClear(
        accountId: String,
        brokerOwnerId: String,
        expectedEpoch: Long,
        guard: (() -> Boolean)? = null,
        withOwnership: (() -> Boolean) -> Boolean = { it() },
    ): Boolean {
        val expected = accountId.trim()
        val expectedBroker = brokerOwnerId.trim()
        if (expected.isEmpty() || expectedBroker.isEmpty() || expectedEpoch <= 0L) return false
        var applied = false
        var txRef: PrefsMetadataTx? = null
        val committed = withOwnership {
            backend.transaction(
                block = { tx ->
                    txRef = tx
                    if (guard != null && !guard()) return@transaction false
                    if (!ownerMatches(tx, expected, expectedBroker)) return@transaction false
                    if (!pendingAnalyticsOriginMatches(tx, expected, expectedBroker)) return@transaction false
                    val pending = tx.get(PREFS_PENDING_ANALYTICS_CLEAR_EPOCH_KEY)?.toLongOrNull() ?: 0L
                    if (pending <= 0L || pending != expectedEpoch) return@transaction false
                    clearPendingAnalyticsClear(tx)
                    applied = true
                    true
                },
                commitGuard = guardedCommit(guard) {
                    val tx = txRef
                    tx != null && ownerMatches(tx, expected, expectedBroker)
                },
            )
        }
        return committed && applied
    }

    fun pendingClearEpochForSession(
        accountId: String,
        brokerOwnerId: String,
        guard: () -> Boolean,
    ): Long {
        val expected = accountId.trim()
        val broker = brokerOwnerId.trim()
        if (expected.isEmpty() || broker.isEmpty()) return 0L
        if (!guard()) return 0L
        if ((backend.read("prefs_account_id") ?: "") != expected) return 0L
        if ((backend.read(PREFS_BROKER_OWNER_ID_KEY) ?: "") != broker) return 0L
        val pending = backend.read("prefs_pending_clear_epoch")?.toLongOrNull() ?: 0L
        if (pending <= 0L) return 0L
        if ((backend.read(PREFS_PENDING_CLEAR_OWNER_ACCOUNT_KEY) ?: "") != expected) return 0L
        if ((backend.read(PREFS_PENDING_CLEAR_OWNER_BROKER_KEY) ?: "") != broker) return 0L
        return pending
    }

    fun analyticsCursorForSession(
        accountId: String,
        brokerOwnerId: String,
        guard: () -> Boolean,
    ): String? {
        val expected = accountId.trim()
        val broker = brokerOwnerId.trim()
        if (expected.isEmpty() || broker.isEmpty()) return null
        if (!guard()) return null
        if ((backend.read("prefs_account_id") ?: "") != expected) return null
        if ((backend.read(PREFS_BROKER_OWNER_ID_KEY) ?: "") != broker) return null
        val generation = backend.read("data_generation")?.toLongOrNull() ?: 1L
        val cursor = backend.read(PREFS_ANALYTICS_CURSOR_KEY) ?: return null
        if (cursor.isEmpty()) return null
        if ((backend.read(PREFS_ANALYTICS_CURSOR_ACCOUNT_KEY) ?: "") != expected) return null
        if ((backend.read(PREFS_ANALYTICS_CURSOR_BROKER_KEY) ?: "") != broker) return null
        if (backend.read(PREFS_ANALYTICS_CURSOR_GENERATION_KEY)?.toLongOrNull() != generation) return null
        return cursor
    }

    fun commitAnalyticsCursor(
        accountId: String,
        brokerOwnerId: String,
        expectedGeneration: Long,
        cursor: String,
        guard: (() -> Boolean)? = null,
        withOwnership: (() -> Boolean) -> Boolean = { it() },
    ): Boolean {
        val expected = accountId.trim()
        val broker = brokerOwnerId.trim()
        if (expected.isEmpty() || broker.isEmpty()) return false
        var wrote = false
        var txRef: PrefsMetadataTx? = null
        val committed = withOwnership {
            backend.transaction(
                block = { tx ->
                    txRef = tx
                    if (guard != null && !guard()) return@transaction false
                    if ((tx.get("history_enabled") ?: "1") != "1") return@transaction false
                    val generation = tx.get("data_generation")?.toLongOrNull() ?: 1L
                    if (generation != expectedGeneration) return@transaction false
                    if ((tx.get("prefs_account_id") ?: "") != expected) return@transaction false
                    if ((tx.get(PREFS_BROKER_OWNER_ID_KEY) ?: "") != broker) return@transaction false
                    tx.set(PREFS_ANALYTICS_CURSOR_KEY, cursor)
                    tx.set(PREFS_ANALYTICS_CURSOR_ACCOUNT_KEY, expected)
                    tx.set(PREFS_ANALYTICS_CURSOR_BROKER_KEY, broker)
                    tx.set(PREFS_ANALYTICS_CURSOR_GENERATION_KEY, generation.toString())
                    wrote = true
                    true
                },
                commitGuard = guardedCommit(guard) {
                    val tx = txRef
                    tx != null &&
                        (tx.get("history_enabled") ?: "1") == "1" &&
                        (tx.get("data_generation")?.toLongOrNull() ?: 1L) == expectedGeneration &&
                        (tx.get("prefs_account_id") ?: "") == expected &&
                        (tx.get(PREFS_BROKER_OWNER_ID_KEY) ?: "") == broker
                },
            )
        }
        return committed && wrote
    }
}

/**
 * Local SQLite analytics & personalization store (`SQLiteOpenHelper`, zero extra dependencies).
 * Separate from auth/Connect storage and excluded from OS backup via `data_extraction_rules.xml`.
 * Enforces `history_enabled` and `data_generation` on every write so late workers cannot resurrect erased data.
 */
class SqlitePersonalizationStore(context: Context) :
    SQLiteOpenHelper(context, DB_NAME, null, DB_VERSION),
    PersonalizationStore,
    PrefsSyncStore,
    EraseGuardedPersonalizationStore,
    TelemetryAcceptanceStore {

    private val json = Json { ignoreUnknownKeys = true; encodeDefaults = true; explicitNulls = false }
    private val floatListSer = ListSerializer(Float.serializer())
    private val lock = Any()

    private val prefsTx = SessionPrefsTransactions(object : PrefsMetadataBackend {
        override fun read(key: String): String? =
            readableDatabase.rawQuery("SELECT value FROM meta WHERE key = ?", arrayOf(key)).use { c ->
                if (c.moveToFirst()) c.getString(0) else null
            }

        override fun transaction(block: (PrefsMetadataTx) -> Boolean, commitGuard: () -> Boolean): Boolean {
            val db = writableDatabase
            db.beginTransaction()
            var ended = false
            try {
                val tx = object : PrefsMetadataTx {
                    override fun get(key: String): String? =
                        db.rawQuery("SELECT value FROM meta WHERE key = ?", arrayOf(key)).use { c ->
                            if (c.moveToFirst()) c.getString(0) else null
                        }

                    override fun set(key: String, value: String) = setMeta(db, key, value)

                    override fun clearHistoryTables() {
                        HISTORY_TABLES.forEach { db.delete(it, null, null) }
                    }

                    override fun clearEraseTables() {
                        ERASE_TABLES.forEach { db.delete(it, null, null) }
                    }
                }
                if (!block(tx)) return false
                val ok = commitGuard()
                if (ok) db.setTransactionSuccessful()
                try {
                    db.endTransaction()
                } finally {
                    ended = true
                }
                return ok
            } finally {
                if (!ended) runCatching { db.endTransaction() }
            }
        }
    })

    override fun onConfigure(db: SQLiteDatabase) {
        super.onConfigure(db)
        runCatching { db.enableWriteAheadLogging() }
        db.setForeignKeyConstraintsEnabled(false)
    }

    override fun onCreate(db: SQLiteDatabase) {
        db.execSQL("CREATE TABLE meta (key TEXT PRIMARY KEY, value TEXT NOT NULL)")
        db.execSQL("INSERT OR IGNORE INTO meta(key, value) VALUES('history_enabled', '1')")
        db.execSQL("INSERT OR IGNORE INTO meta(key, value) VALUES('data_generation', '1')")
        db.execSQL("CREATE TABLE sessions (session_id TEXT PRIMARY KEY, started_utc_ms INTEGER NOT NULL, entry_source TEXT NOT NULL)")
        db.execSQL("CREATE TABLE snapshots (snapshot_id TEXT PRIMARY KEY, captured_utc_ms INTEGER NOT NULL, cell_key TEXT NOT NULL, json TEXT NOT NULL)")
        db.execSQL("CREATE INDEX idx_snapshots_ts ON snapshots(captured_utc_ms)")
        db.execSQL("CREATE TABLE predictions (prediction_id TEXT PRIMARY KEY, created_utc_ms INTEGER NOT NULL, impression_logged INTEGER NOT NULL DEFAULT 0, dismissed INTEGER NOT NULL DEFAULT 0, json TEXT NOT NULL)")
        db.execSQL("CREATE INDEX idx_predictions_ts ON predictions(created_utc_ms)")
        db.execSQL("CREATE TABLE choices (choice_id TEXT PRIMARY KEY, created_utc_ms INTEGER NOT NULL, status TEXT NOT NULL, effective_weight REAL NOT NULL, resolved_theme TEXT NOT NULL, snapshot_id TEXT, session_id TEXT NOT NULL, candidate_id TEXT, json TEXT NOT NULL)")
        db.execSQL("CREATE INDEX idx_choices_ts ON choices(created_utc_ms)")
        db.execSQL("CREATE TABLE events (event_id TEXT PRIMARY KEY, choice_id TEXT, prediction_id TEXT, created_utc_ms INTEGER NOT NULL, type TEXT NOT NULL, json TEXT NOT NULL)")
        db.execSQL("CREATE INDEX idx_events_ts ON events(created_utc_ms)")
        db.execSQL("CREATE INDEX idx_events_choice ON events(choice_id)")
        db.execSQL("CREATE TABLE training_examples (example_id TEXT PRIMARY KEY, choice_id TEXT NOT NULL, created_utc_ms INTEGER NOT NULL, json TEXT NOT NULL)")
        db.execSQL("CREATE INDEX idx_examples_ts ON training_examples(created_utc_ms)")
        db.execSQL(
            "CREATE TABLE track_curated (provider TEXT NOT NULL, track_id TEXT NOT NULL, mood_category_id TEXT NOT NULL, playlist_id TEXT NOT NULL, taxonomy_version TEXT NOT NULL, theme TEXT NOT NULL, confidence REAL NOT NULL, first_seen INTEGER NOT NULL, last_seen INTEGER NOT NULL, " +
                "PRIMARY KEY(provider, track_id, mood_category_id, playlist_id, taxonomy_version))",
        )
        db.execSQL("CREATE TABLE track_audio_features (feature_id TEXT PRIMARY KEY, provider TEXT NOT NULL, track_id TEXT NOT NULL, json TEXT NOT NULL)")
        db.execSQL("CREATE INDEX idx_audio_feat_track ON track_audio_features(provider, track_id)")
        db.execSQL("CREATE TABLE track_mood (provider TEXT NOT NULL, track_id TEXT NOT NULL, json TEXT NOT NULL, PRIMARY KEY(provider, track_id))")
        db.execSQL("CREATE TABLE track_corrections (correction_id TEXT PRIMARY KEY, provider TEXT NOT NULL, track_id TEXT NOT NULL, created_utc_ms INTEGER NOT NULL, theme TEXT NOT NULL, superseded_id TEXT)")
        db.execSQL("CREATE INDEX idx_corr_track ON track_corrections(provider, track_id, created_utc_ms)")
        db.execSQL("CREATE TABLE IF NOT EXISTS mood_impressions (imp_id TEXT PRIMARY KEY, category_id TEXT NOT NULL, weight REAL NOT NULL, ts_utc_ms INTEGER NOT NULL)")
        db.execSQL("CREATE INDEX IF NOT EXISTS idx_mood_imp_ts ON mood_impressions(ts_utc_ms)")
    }

    override fun onUpgrade(db: SQLiteDatabase, oldVersion: Int, newVersion: Int) {
        if (oldVersion < 2) {
            db.execSQL("CREATE TABLE IF NOT EXISTS mood_impressions (imp_id TEXT PRIMARY KEY, category_id TEXT NOT NULL, weight REAL NOT NULL, ts_utc_ms INTEGER NOT NULL)")
            db.execSQL("CREATE INDEX IF NOT EXISTS idx_mood_imp_ts ON mood_impressions(ts_utc_ms)")
        }
    }

    private fun getMeta(key: String, default: String): String =
        readableDatabase.rawQuery("SELECT value FROM meta WHERE key = ?", arrayOf(key)).use { c ->
            if (c.moveToFirst()) c.getString(0) else default
        }

    private fun setMeta(db: SQLiteDatabase, key: String, value: String) {
        val cv = ContentValues().apply { put("key", key); put("value", value) }
        db.insertWithOnConflict("meta", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
    }

    private fun canWriteLocked(expectedGen: Long?): Boolean {
        if (getMeta("history_enabled", "1") != "1") return false
        if (expectedGen != null && expectedGen != dataGenerationLocked()) return false
        return true
    }

    private fun dataGenerationLocked(): Long = getMeta("data_generation", "1").toLongOrNull() ?: 1L

    override fun historyEnabled(): Boolean = synchronized(lock) { getMeta("history_enabled", "1") == "1" }

    override fun setHistoryEnabled(enabled: Boolean) {
        synchronized(lock) {
            setMeta(writableDatabase, "history_enabled", if (enabled) "1" else "0")
        }
    }

    override fun dataGeneration(): Long = synchronized(lock) { dataGenerationLocked() }

    override fun eraseAll(): Long = synchronized(lock) {
        // Direct/unscoped erase cannot prove a trusted server owner: local-only, never creates a pending clear.
        prefsTx.eraseHistory(null, null)
        dataGenerationLocked()
    }

    override fun eraseAllForOwner(
        guard: () -> Boolean,
        ownerAccountId: String?,
        ownerBrokerOwnerId: String?,
    ): EraseOutcome = eraseAllForOwner(guard, ownerAccountId, ownerBrokerOwnerId, false)

    override fun eraseAllForOwner(
        guard: () -> Boolean,
        ownerAccountId: String?,
        ownerBrokerOwnerId: String?,
        ownerLinked: Boolean,
    ): EraseOutcome = synchronized(lock) {
        prefsTx.eraseHistoryLinked(ownerAccountId, ownerBrokerOwnerId, guard, sessionLinked = ownerLinked)
    }

    override fun saveSession(sessionId: String, startedUtcMs: Long, entrySource: String, expectedGeneration: Long?) {
        synchronized(lock) {
            if (!canWriteLocked(expectedGeneration)) return
            val cv = ContentValues().apply {
                put("session_id", sessionId)
                put("started_utc_ms", startedUtcMs)
                put("entry_source", entrySource)
            }
            writableDatabase.insertWithOnConflict("sessions", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    override fun saveSnapshot(snapshot: ContextSnapshot, expectedGeneration: Long?) {
        synchronized(lock) {
            if (!canWriteLocked(expectedGeneration)) return
            val cv = ContentValues().apply {
                put("snapshot_id", snapshot.snapshotId)
                put("captured_utc_ms", snapshot.capturedUtcMs)
                put("cell_key", snapshot.cellKey)
                put("json", json.encodeToString(ContextSnapshot.serializer(), snapshot))
            }
            writableDatabase.insertWithOnConflict("snapshots", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    override fun getSnapshot(snapshotId: String): ContextSnapshot? = synchronized(lock) {
        readableDatabase.rawQuery("SELECT json FROM snapshots WHERE snapshot_id = ?", arrayOf(snapshotId)).use { c ->
            if (!c.moveToFirst()) return@synchronized null
            runCatching { json.decodeFromString(ContextSnapshot.serializer(), c.getString(0)) }.getOrNull()
        }
    }

    override fun savePrediction(prediction: PredictionRecord, expectedGeneration: Long?) {
        synchronized(lock) {
            if (!canWriteLocked(expectedGeneration)) return
            val withGen = prediction.copy(dataGeneration = dataGenerationLocked())
            val cv = ContentValues().apply {
                put("prediction_id", withGen.predictionId)
                put("created_utc_ms", withGen.createdUtcMs)
                put("impression_logged", if (withGen.impressionLogged) 1 else 0)
                put("dismissed", if (withGen.dismissed) 1 else 0)
                put("json", json.encodeToString(PredictionRecord.serializer(), withGen))
            }
            writableDatabase.insertWithOnConflict("predictions", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    override fun updatePredictionFlags(
        predictionId: String,
        impressionLogged: Boolean?,
        dismissed: Boolean?,
        expectedGeneration: Long?,
    ) {
        synchronized(lock) {
            if (!canWriteLocked(expectedGeneration)) return
            val cur = getPredictionLocked(predictionId) ?: return
            val updated = cur.copy(
                impressionLogged = impressionLogged ?: cur.impressionLogged,
                dismissed = dismissed ?: cur.dismissed,
            )
            val cv = ContentValues().apply {
                put("impression_logged", if (updated.impressionLogged) 1 else 0)
                put("dismissed", if (updated.dismissed) 1 else 0)
                put("json", json.encodeToString(PredictionRecord.serializer(), updated))
            }
            writableDatabase.update("predictions", cv, "prediction_id = ?", arrayOf(predictionId))
        }
    }

    private fun getPredictionLocked(predictionId: String): PredictionRecord? =
        readableDatabase.rawQuery("SELECT json FROM predictions WHERE prediction_id = ?", arrayOf(predictionId)).use { c ->
            if (!c.moveToFirst()) return null
            runCatching { json.decodeFromString(PredictionRecord.serializer(), c.getString(0)) }.getOrNull()
        }

    override fun getPrediction(predictionId: String): PredictionRecord? = synchronized(lock) { getPredictionLocked(predictionId) }

    override fun recentPredictions(limit: Int): List<PredictionRecord> = synchronized(lock) {
        readableDatabase.rawQuery(
            "SELECT json FROM predictions ORDER BY created_utc_ms DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 5000).toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    runCatching { json.decodeFromString(PredictionRecord.serializer(), c.getString(0)) }.getOrNull()?.let(::add)
                }
            }
        }
    }

    override fun saveChoice(choice: ChoiceRecord, expectedGeneration: Long?) {
        synchronized(lock) {
            if (!canWriteLocked(expectedGeneration)) return
            val withGen = choice.copy(dataGeneration = dataGenerationLocked())
            val cv = ContentValues().apply {
                put("choice_id", withGen.choiceId)
                put("created_utc_ms", withGen.createdUtcMs)
                put("status", withGen.qualificationStatus.name)
                put("effective_weight", withGen.effectiveWeight)
                put("resolved_theme", withGen.resolvedTheme.name)
                put("snapshot_id", withGen.snapshotId)
                put("session_id", withGen.sessionId)
                put("candidate_id", withGen.candidateId)
                put("json", json.encodeToString(ChoiceRecord.serializer(), withGen))
            }
            writableDatabase.insertWithOnConflict("choices", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
            if (withGen.qualificationStatus == QualificationStatus.QUALIFIED &&
                withGen.effectiveWeight > 0.0 &&
                withGen.origin != ChoiceOrigin.PC_REMOTE &&
                !withGen.moodCategoryId.isNullOrBlank()
            ) {
                val curSeq = getMeta("prefs_seq", "0").toLongOrNull() ?: 0L
                setMeta(writableDatabase, "prefs_seq", (curSeq + 1L).toString())
            }
        }
    }

    override fun getChoice(choiceId: String): ChoiceRecord? = synchronized(lock) {
        readableDatabase.rawQuery("SELECT json FROM choices WHERE choice_id = ?", arrayOf(choiceId)).use { c ->
            if (!c.moveToFirst()) return@synchronized null
            runCatching { json.decodeFromString(ChoiceRecord.serializer(), c.getString(0)) }.getOrNull()
        }
    }

    override fun recentChoices(limit: Int): List<ChoiceRecord> = synchronized(lock) {
        readableDatabase.rawQuery(
            "SELECT json FROM choices ORDER BY created_utc_ms DESC LIMIT ?",
            arrayOf(limit.coerceIn(1, 5000).toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    runCatching { json.decodeFromString(ChoiceRecord.serializer(), c.getString(0)) }.getOrNull()?.let(::add)
                }
            }
        }
    }

    private fun appendEventLocked(event: AnalyticsEvent, generation: Long) {
        val withGen = event.copy(dataGeneration = generation)
        val cv = ContentValues().apply {
            put("event_id", withGen.eventId)
            put("choice_id", withGen.choiceId)
            put("prediction_id", withGen.predictionId)
            put("created_utc_ms", withGen.createdUtcMs)
            put("type", withGen.type)
            put("json", json.encodeToString(AnalyticsEvent.serializer(), withGen))
        }
        writableDatabase.insertWithOnConflict("events", null, cv, SQLiteDatabase.CONFLICT_IGNORE)
    }

    override fun appendEvent(event: AnalyticsEvent, expectedGeneration: Long?) {
        synchronized(lock) {
            if (!canWriteLocked(expectedGeneration)) return
            appendEventLocked(event, dataGenerationLocked())
        }
    }

    override fun captureTelemetryAcceptance(origin: TelemetryOrigin): TelemetryAcceptance = synchronized(lock) {
        TelemetryAcceptance(
            generation = dataGenerationLocked(),
            accountId = getMeta("prefs_account_id", ""),
            brokerOwnerId = getMeta(PREFS_BROKER_OWNER_ID_KEY, ""),
            historyEnabled = getMeta("history_enabled", "1") == "1",
            origin = origin,
        )
    }

    override fun appendEventIfAccepted(event: AnalyticsEvent, acceptance: TelemetryAcceptance): Boolean =
        synchronized(lock) {
            val generation = dataGenerationLocked()
            val enabled = getMeta("history_enabled", "1") == "1"
            val account = getMeta("prefs_account_id", "")
            val broker = getMeta(PREFS_BROKER_OWNER_ID_KEY, "")
            if (!acceptance.stillValid(generation, account, broker, enabled)) return@synchronized false
            appendEventLocked(event, generation)
            true
        }

    override fun eventsForChoice(choiceId: String): List<AnalyticsEvent> = synchronized(lock) {
        readableDatabase.rawQuery(
            "SELECT json FROM events WHERE choice_id = ? ORDER BY created_utc_ms ASC, rowid ASC",
            arrayOf(choiceId),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    runCatching { json.decodeFromString(AnalyticsEvent.serializer(), c.getString(0)) }.getOrNull()?.let(::add)
                }
            }
        }
    }

    override fun allEvents(limit: Int): List<AnalyticsEvent> = synchronized(lock) {
        if (limit <= 0) return@synchronized emptyList<AnalyticsEvent>()
        val rows = ArrayList<AnalyticsEvent>()
        readableDatabase.rawQuery(
            "SELECT json FROM events ORDER BY created_utc_ms DESC, rowid DESC LIMIT ?",
            arrayOf(limit.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                runCatching { json.decodeFromString(AnalyticsEvent.serializer(), c.getString(0)) }
                    .getOrNull()?.let { rows.add(it) }
            }
        }
        rows.reverse()
        rows
    }

    private fun eventsAfterLocked(ts: Long, eventId: String, limit: Int): List<AnalyticsEvent> {
        val rows = ArrayList<AnalyticsEvent>()
        readableDatabase.rawQuery(
            "SELECT json FROM events WHERE created_utc_ms >= ? AND " +
                "(created_utc_ms > ? OR event_id > ?) ORDER BY created_utc_ms, event_id LIMIT ?",
            arrayOf(ts.toString(), ts.toString(), eventId, limit.toString()),
        ).use { cursor ->
            while (cursor.moveToNext()) {
                runCatching { json.decodeFromString(AnalyticsEvent.serializer(), cursor.getString(0)) }
                    .getOrNull()?.let(rows::add)
            }
        }
        return rows
    }

    /** Uses the same order as the upload cursor so a backlog or tied timestamps cannot skip rows. */
    override fun eventsAfter(ts: Long, eventId: String, limit: Int): List<AnalyticsEvent> = synchronized(lock) {
        eventsAfterLocked(ts, eventId, limit)
    }

    private fun historyOwnerMatchesLocked(accountId: String, brokerOwnerId: String): Boolean {
        val expectedAccount = accountId.trim()
        if (expectedAccount.isEmpty()) return false
        if (getMeta("prefs_account_id", "") != expectedAccount) return false
        return getMeta(PREFS_BROKER_OWNER_ID_KEY, "") == brokerOwnerId.trim()
    }

    override fun historyOwnerCurrentForSession(
        accountId: String,
        brokerOwnerId: String,
        guard: () -> Boolean,
    ): Boolean = synchronized(lock) {
        guard() && historyOwnerMatchesLocked(accountId, brokerOwnerId)
    }

    override fun eventsAfterForSession(
        accountId: String,
        brokerOwnerId: String,
        ts: Long,
        eventId: String,
        limit: Int,
        guard: () -> Boolean,
    ): List<AnalyticsEvent> = synchronized(lock) {
        if (!guard()) return@synchronized emptyList()
        if (!historyOwnerMatchesLocked(accountId, brokerOwnerId)) return@synchronized emptyList()
        eventsAfterLocked(ts, eventId, limit)
    }

    override fun analyticsCursorForSession(
        accountId: String,
        brokerOwnerId: String,
        guard: () -> Boolean,
    ): String? = synchronized(lock) {
        prefsTx.analyticsCursorForSession(accountId, brokerOwnerId, guard)
    }

    override fun commitAnalyticsCursorForSession(
        accountId: String,
        brokerOwnerId: String,
        expectedGeneration: Long,
        cursor: String,
        guard: () -> Boolean,
    ): Boolean = synchronized(lock) {
        prefsTx.commitAnalyticsCursor(
            accountId = accountId,
            brokerOwnerId = brokerOwnerId,
            expectedGeneration = expectedGeneration,
            cursor = cursor,
            guard = guard,
        )
    }

    /** Streams every stored event as one JSON object per line without loading the whole table into memory. */
    fun exportEventsJsonl(out: OutputStream): Int {
        var count = 0
        readableDatabase.rawQuery(
            "SELECT json FROM events ORDER BY created_utc_ms ASC, rowid ASC",
            emptyArray(),
        ).use { c ->
            while (c.moveToNext()) {
                val raw = c.getString(0) ?: continue
                out.write(raw.toByteArray(Charsets.UTF_8))
                out.write('\n'.code)
                count++
            }
        }
        out.flush()
        return count
    }

    override fun saveTrainingExample(example: TrainingExample, expectedGeneration: Long?) {
        synchronized(lock) {
            if (!canWriteLocked(expectedGeneration)) return
            val withGen = example.copy(dataGeneration = dataGenerationLocked())
            val cv = ContentValues().apply {
                put("example_id", withGen.exampleId)
                put("choice_id", withGen.choiceId)
                put("created_utc_ms", withGen.createdUtcMs)
                put("json", json.encodeToString(TrainingExample.serializer(), withGen))
            }
            writableDatabase.insertWithOnConflict("training_examples", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    override fun allTrainingExamples(limit: Int): List<TrainingExample> = synchronized(lock) {
        readableDatabase.rawQuery(
            "SELECT json FROM training_examples ORDER BY created_utc_ms ASC LIMIT ?",
            arrayOf(limit.coerceIn(1, 50_000).toString()),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    runCatching { json.decodeFromString(TrainingExample.serializer(), c.getString(0)) }.getOrNull()?.let(::add)
                }
            }
        }
    }

    override fun saveCuratedLabel(label: TrackCuratedLabel, expectedGeneration: Long?) {
        synchronized(lock) {
            if (!canWriteLocked(expectedGeneration)) return
            val cv = ContentValues().apply {
                put("provider", label.provider)
                put("track_id", label.trackId)
                put("mood_category_id", label.moodCategoryId)
                put("playlist_id", label.playlistId)
                put("taxonomy_version", label.taxonomyVersion)
                put("theme", label.theme.name)
                put("confidence", label.confidence)
                put("first_seen", label.firstSeenUtcMs)
                put("last_seen", label.lastSeenUtcMs)
            }
            writableDatabase.insertWithOnConflict("track_curated", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    override fun curatedLabelsForTrack(trackId: String, provider: String): List<TrackCuratedLabel> = synchronized(lock) {
        readableDatabase.rawQuery(
            "SELECT provider, track_id, mood_category_id, playlist_id, taxonomy_version, theme, confidence, first_seen, last_seen FROM track_curated WHERE provider = ? AND track_id = ?",
            arrayOf(provider, trackId),
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        TrackCuratedLabel(
                            c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4),
                            runCatching { ThemeClass.valueOf(c.getString(5)) }.getOrDefault(ThemeClass.NEUTRAL),
                            c.getDouble(6), c.getLong(7), c.getLong(8),
                        ),
                    )
                }
            }
        }
    }

    override fun saveAudioFeatures(record: TrackAudioFeatureRecord, expectedGeneration: Long?) {
        synchronized(lock) {
            if (!canWriteLocked(expectedGeneration)) return
            val cv = ContentValues().apply {
                put("feature_id", record.featureId)
                put("provider", record.provider)
                put("track_id", record.trackId)
                put("json", json.encodeToString(TrackAudioFeatureRecord.serializer(), record))
            }
            writableDatabase.insertWithOnConflict("track_audio_features", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    override fun saveTrackMood(record: TrackMoodRecord, expectedGeneration: Long?) {
        synchronized(lock) {
            if (!canWriteLocked(expectedGeneration)) return
            val cv = ContentValues().apply {
                put("provider", record.provider)
                put("track_id", record.trackId)
                put("json", json.encodeToString(TrackMoodRecord.serializer(), record))
            }
            writableDatabase.insertWithOnConflict("track_mood", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    override fun getTrackMood(trackId: String, provider: String): TrackMoodRecord? = synchronized(lock) {
        readableDatabase.rawQuery(
            "SELECT json FROM track_mood WHERE provider = ? AND track_id = ?",
            arrayOf(provider, trackId),
        ).use { c ->
            if (!c.moveToFirst()) return@synchronized null
            runCatching { json.decodeFromString(TrackMoodRecord.serializer(), c.getString(0)) }.getOrNull()
        }
    }

    override fun saveCorrection(record: TrackCorrectionRecord, expectedGeneration: Long?) {
        synchronized(lock) {
            if (!canWriteLocked(expectedGeneration)) return
            val cv = ContentValues().apply {
                put("correction_id", record.correctionId)
                put("provider", record.provider)
                put("track_id", record.trackId)
                put("created_utc_ms", record.createdAtUtcMs)
                put("theme", record.theme.name)
                put("superseded_id", record.supersededId)
            }
            writableDatabase.insertWithOnConflict("track_corrections", null, cv, SQLiteDatabase.CONFLICT_REPLACE)
        }
    }

    override fun latestCorrection(trackId: String, provider: String): TrackCorrectionRecord? = synchronized(lock) {
        readableDatabase.rawQuery(
            "SELECT correction_id, provider, track_id, theme, created_utc_ms, superseded_id FROM track_corrections WHERE provider = ? AND track_id = ? ORDER BY created_utc_ms DESC LIMIT 1",
            arrayOf(provider, trackId),
        ).use { c ->
            if (!c.moveToFirst()) return@synchronized null
            TrackCorrectionRecord(
                c.getString(0), c.getString(1), c.getString(2),
                runCatching { ThemeClass.valueOf(c.getString(3)) }.getOrDefault(ThemeClass.NEUTRAL),
                c.getLong(4), c.getString(5),
            )
        }
    }

    override fun habitSnapshotBefore(beforeUtcMs: Long, cellKey: String, halfLifeDays: Double): HabitSnapshot = synchronized(lock) {
        val global = linkedMapOf(
            ThemeClass.CALM.name to 1.0,
            ThemeClass.ENERGY.name to 1.0,
            ThemeClass.NEUTRAL.name to 1.0,
        )
        val cell = linkedMapOf(
            ThemeClass.CALM.name to 0.0,
            ThemeClass.ENERGY.name to 0.0,
            ThemeClass.NEUTRAL.name to 0.0,
        )
        val candCounts = linkedMapOf<String, Double>()
        val candCellCounts = linkedMapOf<String, Double>()
        val candCellTotals = linkedMapOf<String, Double>()
        val candLastAge = linkedMapOf<String, Int>()
        val candObs = linkedMapOf<String, Int>()
        val moodCounts = linkedMapOf<String, Double>()
        val moodCellCounts = linkedMapOf<String, Double>()
        var candTotal = 0.0
        val ln2 = ln(2.0)
        var lastTheme: ThemeClass? = null
        var lastTs = -1L
        val sessionThemeSeen = mutableSetOf<Pair<String, String>>()
        val sessionMoodSeen = mutableSetOf<Pair<String, String>>()
        val targetBucket = cellBucketOf(cellKey)

        val rows = ArrayList<Pair<ChoiceRecord, String?>>()
        readableDatabase.rawQuery(
            "SELECT c.json, s.cell_key " +
                "FROM choices c LEFT JOIN snapshots s ON c.snapshot_id = s.snapshot_id " +
                "WHERE c.created_utc_ms < ? AND c.status = 'QUALIFIED' AND c.effective_weight > 0 ORDER BY c.created_utc_ms ASC",
            arrayOf(beforeUtcMs.toString()),
        ).use { cur ->
            while (cur.moveToNext()) {
                val choice = runCatching {
                    json.decodeFromString(ChoiceRecord.serializer(), cur.getString(0))
                }.getOrNull() ?: continue
                if (choice.createdUtcMs >= beforeUtcMs) continue
                if ((choice.qualifiedUtcMs ?: choice.createdUtcMs) >= beforeUtcMs) continue
                rows += choice to (if (cur.isNull(1)) null else cur.getString(1))
            }
        }
        rows.sortedBy { it.first.qualifiedUtcMs ?: it.first.createdUtcMs }.forEach { (choice, sCell) ->
            val ts = choice.createdUtcMs
            val tName = choice.resolvedTheme.name
            val sid = choice.sessionId
            val ageDays = ((beforeUtcMs - ts).coerceAtLeast(0L)).toDouble() / 86_400_000.0
            val decay = exp(-ln2 * ageDays / halfLifeDays.coerceAtLeast(1.0))
            val w = choice.effectiveWeight * decay
            global[tName] = (global[tName] ?: 0.0) + w
            if (sCell == cellKey && sessionThemeSeen.add(sid to tName)) {
                cell[tName] = (cell[tName] ?: 0.0) + w
            }
            val cid = candidateHistoryKey(choice.playlistId, choice.candidateId)
            if (cid != null) {
                candCounts[cid] = (candCounts[cid] ?: 0.0) + w
                candTotal += w
                candObs[cid] = (candObs[cid] ?: 0) + 1
                candLastAge[cid] = ((beforeUtcMs - ts).coerceAtLeast(0L) / 60_000L).toInt()
                if (sCell != null && cellBucketOf(sCell) == targetBucket) {
                    val cellKeyCid = "$sCell|$cid"
                    candCellCounts[cellKeyCid] = (candCellCounts[cellKeyCid] ?: 0.0) + w
                    candCellTotals[sCell] = (candCellTotals[sCell] ?: 0.0) + w
                }
            }
            val moodKey = choice.moodCategoryId?.let(HomeFilterRanker::canonicalMoodKey)?.takeIf { it != "podcasts" }
            if (moodKey != null) {
                moodCounts[moodKey] = (moodCounts[moodKey] ?: 0.0) + w
                if (sCell == cellKey && sessionMoodSeen.add(sid to moodKey)) {
                    moodCellCounts[moodKey] = (moodCellCounts[moodKey] ?: 0.0) + w
                }
            }
            lastTheme = choice.resolvedTheme
            lastTs = ts
        }
        val gSum = global.values.sum().coerceAtLeast(1e-9)
        HabitSnapshot(
            globalThemeShares = global.mapValues { it.value / gSum },
            cellThemeCounts = cell,
            cellTotalWeight = cell.values.sum(),
            lastTheme = lastTheme,
            lastChoiceAgeMin = if (lastTs >= 0L) ((beforeUtcMs - lastTs).coerceAtLeast(0L) / 60_000L).toInt() else null,
            candidateCounts = candCounts,
            candidateCellCounts = candCellCounts,
            candidateCellTotals = candCellTotals,
            candidateLastChoiceAgeMin = candLastAge,
            candidateObservationCounts = candObs,
            candidateTotalWeight = candTotal,
            moodCategoryCounts = moodCounts,
            moodCategoryCellCounts = moodCellCounts,
        )
    }

    override fun pruneExpired(nowUtcMs: Long, rawEventDays: Int, exampleMonths: Int) {
        synchronized(lock) {
            val rawCut = nowUtcMs - rawEventDays.toLong() * 86_400_000L
            val exCut = nowUtcMs - exampleMonths.toLong() * 30L * 86_400_000L
            writableDatabase.delete("events", "created_utc_ms < ?", arrayOf(rawCut.toString()))
            writableDatabase.delete("training_examples", "created_utc_ms < ?", arrayOf(exCut.toString()))
        }
    }

    override fun exportSnapshot(nowUtcMs: Long): AnalyticsSnapshot = synchronized(lock) {
        val db = readableDatabase
        db.beginTransaction()
        try {
            val snap = AnalyticsSnapshot(
                formatVersion = 1,
                exportedAtUtcMs = nowUtcMs,
                schemaHash = FeatureSchemaV2.SCHEMA_HASH,
                dataGeneration = dataGenerationLocked(),
                snapshots = readAllJson(db, "snapshots", ContextSnapshot.serializer()),
                predictions = readAllJson(db, "predictions", PredictionRecord.serializer()),
                choices = readAllJson(db, "choices", ChoiceRecord.serializer()),
                events = readAllJson(db, "events", AnalyticsEvent.serializer()),
                trainingExamples = readAllJson(db, "training_examples", TrainingExample.serializer()),
                curatedLabels = readAllCurated(db),
                audioFeatures = readAllJson(db, "track_audio_features", TrackAudioFeatureRecord.serializer()),
                trackMoods = readAllJson(db, "track_mood", TrackMoodRecord.serializer()),
                corrections = readAllCorrections(db),
                moodImpressions = readAllMoodImpressions(db),
            )
            db.setTransactionSuccessful()
            snap
        } finally {
            db.endTransaction()
        }
    }

    override fun importSnapshot(snapshot: AnalyticsSnapshot): ImportResult = synchronized(lock) {
        val db = writableDatabase
        val gen = dataGenerationLocked()
        var added = 0; var skipped = 0
        db.beginTransaction()
        try {
            for (s in snapshot.snapshots) {
                val cv = ContentValues().apply {
                    put("snapshot_id", s.snapshotId); put("captured_utc_ms", s.capturedUtcMs)
                    put("cell_key", s.cellKey)
                    put("json", json.encodeToString(ContextSnapshot.serializer(), s))
                }
                if (db.insertWithOnConflict("snapshots", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) added++ else skipped++
            }
            for (p in snapshot.predictions) {
                val w = p.copy(dataGeneration = gen)
                val cv = ContentValues().apply {
                    put("prediction_id", w.predictionId); put("created_utc_ms", w.createdUtcMs)
                    put("impression_logged", if (w.impressionLogged) 1 else 0)
                    put("dismissed", if (w.dismissed) 1 else 0)
                    put("json", json.encodeToString(PredictionRecord.serializer(), w))
                }
                if (db.insertWithOnConflict("predictions", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) added++ else skipped++
            }
            for (c in snapshot.choices) {
                val w = c.copy(dataGeneration = gen)
                val cv = ContentValues().apply {
                    put("choice_id", w.choiceId); put("created_utc_ms", w.createdUtcMs)
                    put("status", w.qualificationStatus.name); put("effective_weight", w.effectiveWeight)
                    put("resolved_theme", w.resolvedTheme.name); put("snapshot_id", w.snapshotId)
                    put("session_id", w.sessionId); put("candidate_id", w.candidateId)
                    put("json", json.encodeToString(ChoiceRecord.serializer(), w))
                }
                if (db.insertWithOnConflict("choices", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) added++ else skipped++
            }
            for (e in snapshot.events) {
                val w = e.copy(dataGeneration = gen)
                val cv = ContentValues().apply {
                    put("event_id", w.eventId); put("choice_id", w.choiceId)
                    put("prediction_id", w.predictionId); put("created_utc_ms", w.createdUtcMs)
                    put("type", w.type); put("json", json.encodeToString(AnalyticsEvent.serializer(), w))
                }
                if (db.insertWithOnConflict("events", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) added++ else skipped++
            }
            for (ex in snapshot.trainingExamples) {
                val w = ex.copy(dataGeneration = gen)
                val cv = ContentValues().apply {
                    put("example_id", w.exampleId); put("choice_id", w.choiceId)
                    put("created_utc_ms", w.createdUtcMs)
                    put("json", json.encodeToString(TrainingExample.serializer(), w))
                }
                if (db.insertWithOnConflict("training_examples", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) added++ else skipped++
            }
            for (cl in snapshot.curatedLabels) {
                val cv = ContentValues().apply {
                    put("provider", cl.provider); put("track_id", cl.trackId)
                    put("mood_category_id", cl.moodCategoryId); put("playlist_id", cl.playlistId)
                    put("taxonomy_version", cl.taxonomyVersion); put("theme", cl.theme.name)
                    put("confidence", cl.confidence); put("first_seen", cl.firstSeenUtcMs); put("last_seen", cl.lastSeenUtcMs)
                }
                if (db.insertWithOnConflict("track_curated", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) added++ else skipped++
            }
            for (af in snapshot.audioFeatures) {
                val cv = ContentValues().apply {
                    put("feature_id", af.featureId); put("provider", af.provider); put("track_id", af.trackId)
                    put("json", json.encodeToString(TrackAudioFeatureRecord.serializer(), af))
                }
                if (db.insertWithOnConflict("track_audio_features", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) added++ else skipped++
            }
            for (tm in snapshot.trackMoods) {
                val cv = ContentValues().apply {
                    put("provider", tm.provider); put("track_id", tm.trackId)
                    put("json", json.encodeToString(TrackMoodRecord.serializer(), tm))
                }
                if (db.insertWithOnConflict("track_mood", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) added++ else skipped++
            }
            for (tc in snapshot.corrections) {
                val cv = ContentValues().apply {
                    put("correction_id", tc.correctionId); put("provider", tc.provider); put("track_id", tc.trackId)
                    put("created_utc_ms", tc.createdAtUtcMs); put("theme", tc.theme.name); put("superseded_id", tc.supersededId)
                }
                if (db.insertWithOnConflict("track_corrections", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) added++ else skipped++
            }
            for (imp in snapshot.moodImpressions) {
                val cv = ContentValues().apply {
                    put("imp_id", imp.impId)
                    put("category_id", imp.categoryId)
                    put("weight", imp.weight)
                    put("ts_utc_ms", imp.tsUtcMs)
                }
                if (db.insertWithOnConflict("mood_impressions", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L) added++ else skipped++
            }
            if (added > 0) {
                val curSeq = getMeta("prefs_seq", "0").toLongOrNull() ?: 0L
                setMeta(db, "prefs_seq", (curSeq + 1L).toString())
            }
            db.setTransactionSuccessful()
        } finally {
            db.endTransaction()
        }
        ImportResult(added, skipped)
    }

    private fun <T> readAllJson(db: SQLiteDatabase, table: String, ser: kotlinx.serialization.KSerializer<T>): List<T> =
        db.rawQuery("SELECT json FROM $table", null).use { c ->
            buildList {
                while (c.moveToNext()) {
                    runCatching { json.decodeFromString(ser, c.getString(0)) }.getOrNull()?.let(::add)
                }
            }
        }

    private fun readAllCurated(db: SQLiteDatabase): List<TrackCuratedLabel> =
        db.rawQuery(
            "SELECT provider, track_id, mood_category_id, playlist_id, taxonomy_version, theme, confidence, first_seen, last_seen FROM track_curated",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        TrackCuratedLabel(
                            c.getString(0), c.getString(1), c.getString(2), c.getString(3), c.getString(4),
                            runCatching { ThemeClass.valueOf(c.getString(5)) }.getOrDefault(ThemeClass.NEUTRAL),
                            c.getDouble(6), c.getLong(7), c.getLong(8),
                        ),
                    )
                }
            }
        }

    private fun readAllCorrections(db: SQLiteDatabase): List<TrackCorrectionRecord> =
        db.rawQuery(
            "SELECT correction_id, provider, track_id, theme, created_utc_ms, superseded_id FROM track_corrections",
            null,
        ).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(
                        TrackCorrectionRecord(
                            c.getString(0), c.getString(1), c.getString(2),
                            runCatching { ThemeClass.valueOf(c.getString(3)) }.getOrDefault(ThemeClass.NEUTRAL),
                            c.getLong(4), c.getString(5),
                        ),
                    )
                }
            }
        }

    private fun readAllMoodImpressions(db: SQLiteDatabase): List<MoodImpressionRecord> =
        db.rawQuery("SELECT imp_id, category_id, weight, ts_utc_ms FROM mood_impressions", null).use { c ->
            buildList {
                while (c.moveToNext()) {
                    add(MoodImpressionRecord(c.getString(0), c.getString(1), c.getDouble(2), c.getLong(3)))
                }
            }
        }

    private fun recordMoodImpressionLocked(sessionId: String, canonicalKey: String, tsUtcMs: Long): Boolean {
        if (!canWriteLocked(null) || canonicalKey == "podcasts" || canonicalKey !in MoodPriorV2.MOOD_KEYS) {
            return false
        }
        val cv = ContentValues().apply {
            put("imp_id", "${sessionId.take(80)}|$canonicalKey")
            put("category_id", canonicalKey)
            put("weight", 1.0)
            put("ts_utc_ms", tsUtcMs)
        }
        val inserted = writableDatabase.insertWithOnConflict("mood_impressions", null, cv, SQLiteDatabase.CONFLICT_IGNORE) != -1L
        if (inserted) {
            val curSeq = getMeta("prefs_seq", "0").toLongOrNull() ?: 0L
            setMeta(writableDatabase, "prefs_seq", (curSeq + 1L).toString())
        }
        return inserted
    }

    override fun recordMoodImpression(sessionId: String, canonicalKey: String, rank: Int, tsUtcMs: Long): Boolean =
        synchronized(lock) {
            recordMoodImpressionLocked(sessionId, canonicalKey, tsUtcMs)
        }

    override fun recordMoodImpressionIfAccepted(
        sessionId: String,
        canonicalKey: String,
        rank: Int,
        tsUtcMs: Long,
        acceptance: TelemetryAcceptance,
    ): Boolean = synchronized(lock) {
        val generation = dataGenerationLocked()
        val enabled = getMeta("history_enabled", "1") == "1"
        val account = getMeta("prefs_account_id", "")
        val broker = getMeta(PREFS_BROKER_OWNER_ID_KEY, "")
        if (!acceptance.stillValid(generation, account, broker, enabled)) return@synchronized false
        recordMoodImpressionLocked(sessionId, canonicalKey, tsUtcMs)
    }

    override fun prefsEraseEpoch(): Long = synchronized(lock) { getMeta("prefs_erase_epoch", "0").toLongOrNull() ?: 0L }

    override fun prefsSeq(): Long = synchronized(lock) { getMeta("prefs_seq", "0").toLongOrNull() ?: 0L }

    override fun pendingClearEpoch(): Long =
        synchronized(lock) { getMeta("prefs_pending_clear_epoch", "0").toLongOrNull() ?: 0L }

    override fun pendingClearEpochForSession(
        accountId: String,
        brokerOwnerId: String,
        guard: () -> Boolean,
    ): Long = synchronized(lock) {
        prefsTx.pendingClearEpochForSession(accountId, brokerOwnerId, guard)
    }

    override fun pendingAnalyticsClearEpochForSession(
        accountId: String,
        brokerOwnerId: String,
        guard: () -> Boolean,
    ): Long = synchronized(lock) {
        prefsTx.pendingAnalyticsClearEpochForSession(accountId, brokerOwnerId, guard)
    }

    override fun confirmAnalyticsClearForSession(
        accountId: String,
        brokerOwnerId: String,
        epoch: Long,
        guard: () -> Boolean,
        withOwnership: (() -> Boolean) -> Boolean,
    ): Boolean = withOwnership {
        synchronized(lock) {
            prefsTx.confirmAnalyticsClear(
                accountId = accountId,
                brokerOwnerId = brokerOwnerId,
                expectedEpoch = epoch,
                guard = guard,
                withOwnership = { it() },
            )
        }
    }

    override fun analyticsUploadAdmissionForSession(
        accountId: String,
        brokerOwnerId: String,
        expectedGeneration: Long,
        guard: () -> Boolean,
    ): Boolean = synchronized(lock) {
        if (!guard()) return@synchronized false
        if (getMeta("history_enabled", "1") != "1") return@synchronized false
        if (!historyOwnerMatchesLocked(accountId, brokerOwnerId)) return@synchronized false
        if (dataGenerationLocked() != expectedGeneration) return@synchronized false
        prefsTx.pendingAnalyticsClearEpochForSession(accountId, brokerOwnerId, guard) == 0L
    }

    override fun confirmPrefsClear(serverEpoch: Long, serverRev: Long) {
        synchronized(lock) {
            prefsTx.confirmPrefsClear(accountId = null, serverEpoch = serverEpoch, serverRev = serverRev, guard = null)
        }
    }

    override fun confirmPrefsClearForSession(
        accountId: String,
        brokerOwnerId: String?,
        serverEpoch: Long,
        serverRev: Long,
        guard: () -> Boolean,
        withOwnership: (() -> Boolean) -> Boolean,
    ): Boolean = withOwnership {
        synchronized(lock) {
            prefsTx.confirmPrefsClear(
                accountId = accountId,
                serverEpoch = serverEpoch,
                serverRev = serverRev,
                guard = guard,
                brokerOwnerId = brokerOwnerId,
                withOwnership = { it() },
            )
        }
    }

    override fun setAccountId(accountId: String?): Boolean = synchronized(lock) {
        prefsTx.setAccountId(accountId, guard = null)
    }

    override fun setAccountIdForSession(
        accountId: String,
        brokerOwnerId: String,
        guard: () -> Boolean,
        withOwnership: (() -> Boolean) -> Boolean,
    ): Boolean = withOwnership {
        synchronized(lock) {
            prefsTx.setAccountId(
                accountId = accountId,
                guard = guard,
                brokerOwnerId = brokerOwnerId,
                withOwnership = { it() },
            )
        }
    }

    override fun buildLocalPreferenceBucket(nowUtcMs: Long, deviceId: String): DevicePreferenceBucket = synchronized(lock) {
        val gMap = LinkedHashMap<String, Double>()
        val hMap = LinkedHashMap<String, MutableMap<String, Double>>()
        val mMap = LinkedHashMap<String, MutableMap<String, Double>>()
        val iMap = LinkedHashMap<String, Double>()
        val cutoff = nowUtcMs - (MoodPriorV2.MAX_BUCKET_AGE_DAYS * MoodPriorV2.MS_PER_DAY).toLong()
        val snapMap = HashMap<String, ContextSnapshot>()
        readableDatabase.rawQuery("SELECT snapshot_id, json FROM snapshots WHERE captured_utc_ms >= ?", arrayOf(cutoff.toString())).use { c ->
            while (c.moveToNext()) {
                runCatching { json.decodeFromString(ContextSnapshot.serializer(), c.getString(1)) }.getOrNull()?.let {
                    snapMap[c.getString(0)] = it
                }
            }
        }
        readableDatabase.rawQuery(
            "SELECT json FROM choices WHERE status = 'QUALIFIED' AND effective_weight > 0 AND created_utc_ms >= ?",
            arrayOf(cutoff.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val ch = runCatching { json.decodeFromString(ChoiceRecord.serializer(), c.getString(0)) }.getOrNull() ?: continue
                if (ch.origin == ChoiceOrigin.PC_REMOTE) continue
                val key = ch.moodCategoryId?.let(HomeFilterRanker::canonicalMoodKey) ?: continue
                if (key !in MoodPriorV2.MOOD_KEYS) continue
                val age = (nowUtcMs - ch.createdUtcMs).coerceAtLeast(0L).toDouble()
                gMap[key] = (gMap[key] ?: 0.0) + ch.effectiveWeight * MoodPriorV2.decay(age, MoodPriorV2.HALF_LIFE_GLOBAL_DAYS)
                val snap = ch.snapshotId?.let { snapMap[it] }
                val cal = if (snap != null) null else localCalendarOf(ch.createdUtcMs, 0)
                val hour = snap?.localHour ?: cal!!.localHour
                val isWe = snap?.isWeekend ?: cal!!.isWeekend
                val month = snap?.month ?: cal!!.month
                val hKey = "${if (isWe) "we" else "wd"}:$hour"
                val hSub = hMap.getOrPut(hKey) { LinkedHashMap() }
                hSub[key] = (hSub[key] ?: 0.0) + ch.effectiveWeight * MoodPriorV2.decay(age, MoodPriorV2.HALF_LIFE_HOUR_DAYS)
                val mSub = mMap.getOrPut(month.toString()) { LinkedHashMap() }
                mSub[key] = (mSub[key] ?: 0.0) + ch.effectiveWeight * MoodPriorV2.decay(age, MoodPriorV2.HALF_LIFE_MONTH_DAYS)
            }
        }
        readableDatabase.rawQuery(
            "SELECT category_id, weight, ts_utc_ms FROM mood_impressions WHERE ts_utc_ms >= ?",
            arrayOf(cutoff.toString()),
        ).use { c ->
            while (c.moveToNext()) {
                val key = c.getString(0) ?: continue
                if (key !in MoodPriorV2.MOOD_KEYS) continue
                val w = c.getDouble(1)
                val ts = c.getLong(2)
                if (!w.isFinite() || w <= 0.0) continue
                val age = (nowUtcMs - ts).coerceAtLeast(0L).toDouble()
                iMap[key] = (iMap[key] ?: 0.0) + w * MoodPriorV2.decay(age, MoodPriorV2.HALF_LIFE_IMPRESSION_DAYS)
            }
        }
        DevicePreferenceBucket(
            schemaVersion = 1,
            seq = getMeta("prefs_seq", "0").toLongOrNull() ?: 0L,
            eraseEpoch = getMeta("prefs_erase_epoch", "0").toLongOrNull() ?: 0L,
            deviceKind = "mobile",
            refUtcMs = maxOf(1L, nowUtcMs),
            global = gMap,
            hours = hMap,
            months = mMap,
            impressions = iMap,
        )
    }

    override fun applyRemotePreferenceState(state: AccountPreferenceState): Boolean = synchronized(lock) {
        prefsTx.applyRemotePreferenceState(state, accountId = null, guard = null)
    }

    /**
     * Session-scoped preference push application: [guard] (live Connect ticket/client/account) and the stored
     * [accountId] are validated inside the SQLite transaction before mutation and again immediately before commit
     * so a handler resuming after sign-out or account replacement rolls back instead of applying stale metadata or
     * deleting the new account's history.
     */
    override fun applyRemotePreferenceStateForSession(
        state: AccountPreferenceState,
        accountId: String,
        brokerOwnerId: String?,
        guard: () -> Boolean,
        withOwnership: (() -> Boolean) -> Boolean,
    ): Boolean = withOwnership {
        synchronized(lock) {
            prefsTx.applyRemotePreferenceState(
                state = state,
                accountId = accountId,
                guard = guard,
                brokerOwnerId = brokerOwnerId,
                withOwnership = { it() },
            )
        }
    }

    override fun buildLocalPreferenceBucketForSession(
        nowUtcMs: Long,
        deviceId: String,
        accountId: String,
        brokerOwnerId: String?,
        guard: () -> Boolean,
    ): DevicePreferenceBucket? = synchronized(lock) {
        val expected = accountId.trim()
        if (expected.isEmpty()) return@synchronized null
        if (!guard()) return@synchronized null
        val expectedBroker = brokerOwnerId?.trim()
        if (expectedBroker != null) {
            if (expectedBroker.isEmpty()) return@synchronized null
            if (!historyOwnerMatchesLocked(expected, expectedBroker)) return@synchronized null
        } else if (getMeta("prefs_account_id", "") != expected) {
            return@synchronized null
        }
        val bucket = buildLocalPreferenceBucket(nowUtcMs, deviceId)
        if (!guard()) return@synchronized null
        if (getMeta("prefs_account_id", "") != expected) return@synchronized null
        if (expectedBroker != null && getMeta(PREFS_BROKER_OWNER_ID_KEY, "") != expectedBroker) {
            return@synchronized null
        }
        bucket
    }

    override fun mergedPreferenceBuckets(nowUtcMs: Long, ownDeviceId: String): Map<String, DevicePreferenceBucket> =
        synchronized(lock) {
            val localEpoch = getMeta("prefs_erase_epoch", "0").toLongOrNull() ?: 0L
            val ser = MapSerializer(String.serializer(), DevicePreferenceBucket.serializer())
            val remote = runCatching {
                json.decodeFromString(ser, getMeta("prefs_remote_state", "{}"))
            }.getOrDefault(emptyMap())
            val out = LinkedHashMap<String, DevicePreferenceBucket>()
            for ((did, b) in remote) {
                if (did == ownDeviceId || b.eraseEpoch < localEpoch) continue
                out[did] = b
            }
            val local = buildLocalPreferenceBucket(nowUtcMs, ownDeviceId)
            if (local.global.isNotEmpty() || local.impressions.isNotEmpty()) {
                out[ownDeviceId] = local
            }
            out
        }

    companion object {
        const val DB_NAME = "xmusic_personalization.db"
        const val DB_VERSION = 2
        private val HISTORY_TABLES = listOf(
            "sessions", "snapshots", "predictions", "choices", "events", "training_examples", "mood_impressions",
        )
        private val ERASE_TABLES = listOf(
            "sessions", "snapshots", "predictions", "choices", "events",
            "training_examples", "track_curated", "track_audio_features", "track_mood", "track_corrections",
            "mood_impressions",
        )
    }
}
