package win.milmanart.xmusic.app

import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.HomeSessionCoordinator
import win.milmanart.xmusic.personalization.InMemoryModelRegistry
import win.milmanart.xmusic.personalization.InMemoryPersonalizationStore

class HistoryOwnershipTest {
    private class MapPrefs : Prefs {
        private val map = LinkedHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private class FakeEraseOwner(
        override var session: PrefsSyncSession?,
        @Volatile var current: Boolean = true,
    ) : HistoryEraseOwner {
        private val ownership = Any()

        override fun isCurrent(): Boolean = current

        override fun <T> withOwnership(block: () -> T): T = synchronized(ownership) { block() }
    }

    private class FakePrefsSession(
        override val accountId: String,
        override val deviceId: String = "device-$accountId",
    ) : PrefsSyncSession {
        @Volatile var active = true
        override val brokerOwnerId: String = "broker-$accountId"
        override val isReady: Boolean get() = true
        override fun isCurrent(): Boolean = active
        override fun <T> withOwnership(block: () -> T): T = synchronized(this) { block() }
        override suspend fun getPrefs(): JsonObject = error("not used")
        override suspend fun putPrefs(bucket: JsonObject): JsonObject = error("not used")
        override suspend fun clearPrefs(eraseEpoch: Long): JsonObject = error("not used")
        override suspend fun uploadAnalytics(events: List<JsonObject>): Int = error("not used")
        override suspend fun clearAnalytics() {
            error("not used")
        }
    }

    @Test
    fun eraseAcceptedForAIsRejectedWhenBReplacesItWhileDispatcherIsOccupied() = runBlocking {
        val lane = Dispatchers.Default.limitedParallelism(1)
        val blockerStarted = java.util.concurrent.CountDownLatch(1)
        val releaseBlocker = java.util.concurrent.CountDownLatch(1)
        val blocker = launch(lane) {
            blockerStarted.countDown()
            // Block the single lane synchronously so no queued erase can start before B replaces A.
            releaseBlocker.await()
        }
        assertTrue(blockerStarted.await(5, java.util.concurrent.TimeUnit.SECONDS))

        val sessionA = FakePrefsSession("A")
        val ownerA = FakeEraseOwner(sessionA)
        // UI acceptance happens synchronously before the queued dispatcher work runs.
        val request = HistoryEraseRequest(ownerA)

        var history = "A-history"
        var cursor: String? = "A-cursor"
        val serverCalls = mutableListOf<Pair<String, Long>>()
        var flushes = 0
        val coordinator = HistoryEraseCoordinator(
            flushTelemetry = { flushes++ },
            eraseLocal = { guard ->
                if (guard()) {
                    history = ""
                    true
                } else {
                    false
                }
            },
            clearAnalyticsCursor = { cursor = null },
            readClearEpoch = { 7L },
            clearServerAnalytics = { session, epoch -> serverCalls += session.accountId to epoch },
        )

        val eraseJob = async(lane) { coordinator.execute(request) }

        // Account B becomes the replacement owner while A's erase is still queued behind the dispatcher.
        ownerA.current = false
        sessionA.active = false
        history = "B-history"
        cursor = "B-cursor"

        releaseBlocker.countDown()
        blocker.join()
        val erased = withTimeout(5_000) { eraseJob.await() }

        assertFalse(erased, "queued erase must be rejected after ownership changed to B")
        assertEquals("B-history", history, "replacement history must be preserved")
        assertEquals("B-cursor", cursor, "replacement cursor must be preserved")
        assertTrue(serverCalls.isEmpty(), "zero A-originated server operations may run")
        assertEquals(0, flushes, "rejected erase must not run telemetry/local work")
    }

    @Test
    fun ownerEraseCarriesCapturedSessionThroughLocalCursorAndServerErasure() = runBlocking {
        val store = InMemoryPersonalizationStore()
        store.appendEvent(
            AnalyticsEvent(
                eventId = "a-event",
                sessionId = "s1",
                createdUtcMs = 100L,
                type = "impression",
            ),
        )
        val originalGeneration = store.dataGeneration()
        val guardedStore = OwnershipGuardedPersonalizationStore(store)
        val home = HomeSessionCoordinator(
            store = guardedStore,
            registry = InMemoryModelRegistry(),
            snapshotProvider = { error("not used by erase") },
            candidateProvider = { emptyList() },
            nowUtcMs = { 200L },
        )
        val prefs = MapPrefs()
        prefs.put(ANALYTICS_UPLOAD_CURSOR_KEY, "10|e1")
        val sessionA = FakePrefsSession("A")
        val ownerA = FakeEraseOwner(sessionA)
        val serverCalls = mutableListOf<Pair<String, Long>>()
        val coordinator = HistoryEraseCoordinator(
            flushTelemetry = {},
            eraseLocal = { guard ->
                if (!guard()) {
                    false
                } else {
                    try {
                        guardedStore.withOwnershipGuard(guard) { home.eraseHistoryAndModels() }
                        true
                    } catch (_: EraseOwnershipLostException) {
                        false
                    }
                }
            },
            clearAnalyticsCursor = { prefs.put(ANALYTICS_UPLOAD_CURSOR_KEY, null) },
            readClearEpoch = {
                store.pendingClearEpoch().takeIf { it > 0L } ?: store.prefsEraseEpoch()
            },
            clearServerAnalytics = { session, epoch -> serverCalls += session.accountId to epoch },
        )

        assertTrue(coordinator.execute(HistoryEraseRequest(ownerA)))
        assertTrue(store.allEvents(100).isEmpty(), "local history must be erased")
        assertTrue(store.dataGeneration() > originalGeneration)
        assertNull(prefs.get(ANALYTICS_UPLOAD_CURSOR_KEY), "owner cursor must be removed")
        assertEquals(listOf("A" to 1L), serverCalls, "server clear must use A's captured session and new epoch")
    }

    @Test
    fun homeSessionEraseRejectsWithoutMutationWhenOwnershipGuardFails() {
        val store = InMemoryPersonalizationStore()
        store.appendEvent(
            AnalyticsEvent(
                eventId = "keep-me",
                sessionId = "s1",
                createdUtcMs = 100L,
                type = "impression",
            ),
        )
        val generation = store.dataGeneration()
        val guarded = OwnershipGuardedPersonalizationStore(store)
        val home = HomeSessionCoordinator(
            store = guarded,
            registry = InMemoryModelRegistry(),
            snapshotProvider = { error("not used by erase") },
            candidateProvider = { emptyList() },
            nowUtcMs = { 200L },
        )
        var checks = 0
        val erased = try {
            guarded.withOwnershipGuard({
                checks++
                false
            }) {
                home.eraseHistoryAndModels()
            }
            true
        } catch (_: EraseOwnershipLostException) {
            false
        }
        assertFalse(erased)
        assertTrue(checks >= 1)
        assertEquals(listOf("keep-me"), store.allEvents(10).map { it.eventId })
        assertEquals(generation, store.dataGeneration())
    }
}
