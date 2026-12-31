package win.milmanart.xmusic.app

import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executor
import java.util.concurrent.TimeUnit
import win.milmanart.xmusic.personalization.AnalyticsEvent

/**
 * Durable-owner and generation snapshot captured synchronously when a telemetry event is accepted. A delayed writer
 * may only insert the event if both ownership and generation still match inside the store lock.
 */
data class TelemetryAcceptance(
    val generation: Long,
    val accountId: String,
    val brokerOwnerId: String,
    val historyEnabled: Boolean,
) {
    fun stillValid(
        currentGeneration: Long,
        currentAccountId: String,
        currentBrokerOwnerId: String,
        currentHistoryEnabled: Boolean,
    ): Boolean = historyEnabled && currentHistoryEnabled &&
        generation == currentGeneration &&
        accountId == currentAccountId &&
        brokerOwnerId == currentBrokerOwnerId
}

interface TelemetryAcceptanceStore {
    fun captureTelemetryAcceptance(): TelemetryAcceptance
    fun appendEventIfAccepted(event: AnalyticsEvent, acceptance: TelemetryAcceptance): Boolean
}

/** Captures ownership at acceptance and validates it again inside the store insertion lock. */
internal class TelemetryQueueWriter(
    private val store: TelemetryAcceptanceStore,
    private val executor: Executor,
) {
    fun enqueue(event: AnalyticsEvent) {
        val acceptance = store.captureTelemetryAcceptance()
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
