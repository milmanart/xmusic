package win.milmanart.xmusic.app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import win.milmanart.xmusic.personalization.AnalyticsEvent

/**
 * Account and stable broker that originated an event at acceptance time, captured independently from the durable
 * SQLite owner. Durable ownership may still lag behind a live Connect session, and a delayed writer must never let
 * one account's activity enter or upload through another account's history.
 */
sealed class TelemetryOrigin {
    data class Linked(val accountId: String, val brokerOwnerId: String) : TelemetryOrigin()

    /** No live ticket and no linked Connect account (signed out, unlinked or not configured yet). */
    object Unlinked : TelemetryOrigin()
}

/**
 * Durable-owner, originating-owner and generation snapshot captured synchronously when a telemetry event or mood
 * impression is accepted. A delayed writer may only insert the write if both durable ownership and the originating
 * owner still match inside the store lock.
 */
data class TelemetryAcceptance(
    val generation: Long,
    val accountId: String,
    val brokerOwnerId: String,
    val historyEnabled: Boolean,
    val origin: TelemetryOrigin,
) {
    fun originMatches(currentAccountId: String, currentBrokerOwnerId: String): Boolean =
        when (origin) {
            is TelemetryOrigin.Linked -> origin.accountId.isNotBlank() &&
                origin.brokerOwnerId.isNotBlank() &&
                currentAccountId == origin.accountId &&
                currentBrokerOwnerId == origin.brokerOwnerId
            TelemetryOrigin.Unlinked -> currentAccountId.isBlank() && currentBrokerOwnerId.isBlank()
        }

    fun stillValid(
        currentGeneration: Long,
        currentAccountId: String,
        currentBrokerOwnerId: String,
        currentHistoryEnabled: Boolean,
    ): Boolean = historyEnabled && currentHistoryEnabled &&
        generation == currentGeneration &&
        accountId == currentAccountId &&
        brokerOwnerId == currentBrokerOwnerId &&
        originMatches(currentAccountId, currentBrokerOwnerId)
}

interface TelemetryAcceptanceStore {
    fun captureTelemetryAcceptance(origin: TelemetryOrigin): TelemetryAcceptance
    fun appendEventIfAccepted(event: AnalyticsEvent, acceptance: TelemetryAcceptance): Boolean
    fun recordMoodImpressionIfAccepted(
        sessionId: String,
        canonicalKey: String,
        rank: Int,
        tsUtcMs: Long,
        acceptance: TelemetryAcceptance,
    ): Boolean = false
}

/**
 * Captures ownership (durable and originating) at acceptance and validates it again inside the store insertion lock.
 * [originProvider] must read the live Connect session/UI synchronously on the accepting thread, never from the worker.
 */
internal class TelemetryQueueWriter(
    private val store: TelemetryAcceptanceStore,
    private val executor: Executor,
    private val originProvider: () -> TelemetryOrigin = { TelemetryOrigin.Unlinked },
) {
    fun enqueue(event: AnalyticsEvent) {
        val origin = runCatching { originProvider() }.getOrDefault(TelemetryOrigin.Unlinked)
        val acceptance = store.captureTelemetryAcceptance(origin)
        runCatching {
            executor.execute {
                runCatching { store.appendEventIfAccepted(event, acceptance) }
            }
        }
    }
}

/**
 * Waits until every task queued on [executor] before this call has run. Returns false when queueing failed or the
 * timeout expired so callers (notably history erasure and analytics upload) can abort instead of assuming a silent
 * flush boundary.
 */
internal fun flushExecutor(executor: Executor, timeoutMs: Long): Boolean {
    val latch = CountDownLatch(1)
    if (!runCatching { executor.execute { latch.countDown() } }.isSuccess) return false
    return runCatching { latch.await(timeoutMs, TimeUnit.MILLISECONDS) }.getOrDefault(false)
}
