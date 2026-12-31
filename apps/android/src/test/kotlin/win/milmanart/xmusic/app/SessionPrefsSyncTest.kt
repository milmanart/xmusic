package win.milmanart.xmusic.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import win.milmanart.xmusic.app.personalization.PrefsMetadataBackend
import win.milmanart.xmusic.app.personalization.PrefsMetadataTx
import win.milmanart.xmusic.app.personalization.SessionPrefsTransactions
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.personalization.AccountPreferenceState
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.DevicePreferenceBucket

class SessionPrefsSyncTest {
    private class MapPrefs : Prefs {
        private val map = LinkedHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private class FakeBackend : PrefsMetadataBackend {
        val meta = LinkedHashMap<String, String>()
        var history = mutableListOf<String>()
        var onTxBegin: (() -> Unit)? = null
        var onDeleteHistory: (() -> Unit)? = null
        var onMetaSet: ((String) -> Unit)? = null

        @Synchronized
        override fun read(key: String): String? = meta[key]

        @Synchronized
        override fun transaction(block: (PrefsMetadataTx) -> Boolean): Boolean {
            val metaSnapshot = LinkedHashMap(meta)
            val historySnapshot = history.toList()
            onTxBegin?.invoke()
            val tx = object : PrefsMetadataTx {
                override fun get(key: String): String? = meta[key]
                override fun set(key: String, value: String) {
                    meta[key] = value
                    onMetaSet?.invoke(key)
                }

                override fun clearHistoryTables() {
                    history = mutableListOf()
                    onDeleteHistory?.invoke()
                }
            }
            val ok = try {
                block(tx)
            } catch (t: Throwable) {
                restore(metaSnapshot, historySnapshot)
                throw t
            }
            if (!ok) restore(metaSnapshot, historySnapshot)
            return ok
        }

        private fun restore(metaSnapshot: Map<String, String>, historySnapshot: List<String>) {
            meta.clear()
            meta.putAll(metaSnapshot)
            history = historySnapshot.toMutableList()
        }
    }

    private class FakeSessionStore(val backend: FakeBackend = FakeBackend()) : PrefsSyncStore {
        private val tx = SessionPrefsTransactions(backend)
        val events = mutableListOf<AnalyticsEvent>()
        var historyConsent = true
        var confirmCalls = 0
        var onBuildBucket: (() -> Unit)? = null

        override fun historyEnabled(): Boolean = historyConsent
        override fun dataGeneration(): Long = backend.read("data_generation")?.toLongOrNull() ?: 1L
        override fun eventsAfter(ts: Long, eventId: String, limit: Int): List<AnalyticsEvent> =
            events.filter { it.createdUtcMs > ts || (it.createdUtcMs == ts && it.eventId > eventId) }.take(limit)

        override fun pendingClearEpoch(): Long = backend.read("prefs_pending_clear_epoch")?.toLongOrNull() ?: 0L
        override fun prefsEraseEpoch(): Long = backend.read("prefs_erase_epoch")?.toLongOrNull() ?: 0L

        override fun setAccountIdForSession(accountId: String, guard: () -> Boolean): Boolean =
            tx.setAccountId(accountId, guard)

        override fun confirmPrefsClearForSession(
            accountId: String,
            serverEpoch: Long,
            serverRev: Long,
            guard: () -> Boolean,
        ): Boolean {
            confirmCalls++
            return tx.confirmPrefsClear(accountId, serverEpoch, serverRev, guard)
        }

        fun buildLocalPreferenceBucket(nowUtcMs: Long, deviceId: String): DevicePreferenceBucket =
            DevicePreferenceBucket(
                seq = backend.read("prefs_seq")?.toLongOrNull() ?: 0L,
                eraseEpoch = prefsEraseEpoch(),
                global = mapOf("focus" to 1.0),
            )

        override fun buildLocalPreferenceBucketForSession(
            nowUtcMs: Long,
            deviceId: String,
            accountId: String,
            guard: () -> Boolean,
        ): DevicePreferenceBucket? {
            if (!guard()) return null
            val stored = backend.read("prefs_account_id") ?: ""
            if (stored.isNotEmpty() && stored != accountId.trim()) return null
            val bucket = buildLocalPreferenceBucket(nowUtcMs, deviceId)
            onBuildBucket?.invoke()
            if (!guard()) return null
            val storedAfter = backend.read("prefs_account_id") ?: ""
            if (storedAfter.isNotEmpty() && storedAfter != accountId.trim()) return null
            return bucket
        }

        override fun applyRemotePreferenceStateForSession(
            state: AccountPreferenceState,
            accountId: String,
            guard: () -> Boolean,
        ): Boolean = tx.applyRemotePreferenceState(state, accountId, guard)

        fun seedAccount(accountId: String, vararg historyRows: String) {
            backend.meta["prefs_account_id"] = accountId
            backend.history = historyRows.toMutableList()
        }

        fun seedHistory(vararg historyRows: String) {
            backend.history = historyRows.toMutableList()
        }
    }

    private class FakeBroker {
        val calls = mutableListOf<String>()

        fun record(account: String, method: String) {
            synchronized(calls) { calls.add("$account:$method") }
        }
    }

    private class FakeSession(
        private val broker: FakeBroker,
        override val accountId: String,
        override val deviceId: String = "device-$accountId",
    ) : PrefsSyncSession {
        @Volatile var active = true
        @Volatile override var isReady: Boolean = true
        var onGetPrefs: suspend (FakeSession) -> JsonObject = { prefsState() }
        var onPutPrefs: suspend (FakeSession, JsonObject) -> JsonObject = { _, _ -> prefsState(stateRev = 1L) }
        var onClearPrefs: suspend (FakeSession, Long) -> JsonObject = { _, epoch -> clearedReply(epoch, 1L) }
        var onUploadAnalytics: suspend (FakeSession, List<JsonObject>) -> Int = { _, events -> events.size }
        var onClearAnalytics: suspend (FakeSession) -> Unit = {}

        override fun isCurrent(): Boolean = active && isReady
        override suspend fun getPrefs(): JsonObject {
            broker.record(accountId, "prefs.get")
            return onGetPrefs(this)
        }

        override suspend fun putPrefs(bucket: JsonObject): JsonObject {
            broker.record(accountId, "prefs.put")
            return onPutPrefs(this, bucket)
        }

        override suspend fun clearPrefs(eraseEpoch: Long): JsonObject {
            broker.record(accountId, "prefs.clear")
            return onClearPrefs(this, eraseEpoch)
        }

        override suspend fun uploadAnalytics(events: List<JsonObject>): Int {
            broker.record(accountId, "analytics")
            return onUploadAnalytics(this, events)
        }

        override suspend fun clearAnalytics() {
            broker.record(accountId, "analytics.clear")
            onClearAnalytics(this)
        }

        companion object {
            fun prefsState(stateRev: Long = 1L, eraseEpoch: Long = 0L): JsonObject = buildJsonObject {
                put("t", "prefs.state")
                put("schema_version", 1)
                put("erase_epoch", eraseEpoch)
                put("state_rev", stateRev)
                put("devices", JsonObject(emptyMap()))
            }

            fun clearedReply(eraseEpoch: Long, stateRev: Long = 1L): JsonObject = buildJsonObject {
                put("t", "prefs.cleared")
                put("erase_epoch", eraseEpoch)
                put("state_rev", stateRev)
            }
        }
    }

    private fun coordinator(store: FakeSessionStore, prefs: Prefs = MapPrefs()): PrefsSyncCoordinator =
        PrefsSyncCoordinator(
            store = store,
            prefs = prefs,
            nowMs = { 1_000L },
            onMetricsChanged = {},
            log = {},
        )

    private fun analyticsEvent(id: String, ts: Long): AnalyticsEvent = AnalyticsEvent(
        eventId = id,
        sessionId = "s1",
        createdUtcMs = ts,
        type = "impression",
    )

    @Test
    fun replacementDuringGetPrefsPreventsStaleMetadataAndReplacementRpc() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        val broker = FakeBroker()
        val sessionA = FakeSession(broker, "A")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        sessionA.onGetPrefs = {
            entered.complete(Unit)
            release.await()
            // Even if a stale reply arrives after replacement, ownership must reject its application and next RPCs.
            FakeSession.prefsState(stateRev = 9L, eraseEpoch = 7L)
        }
        val job = async(Dispatchers.Default) { coordinator(store).syncPrefsOnce(sessionA) }
        withTimeout(5_000) { entered.await() }

        sessionA.active = false
        val sessionB = FakeSession(broker, "B")
        // A's stale operation cannot switch metadata/history after ownership was lost.
        assertFalse(store.setAccountIdForSession("A", { sessionA.isCurrent() }))
        assertTrue(store.setAccountIdForSession("B", { sessionB.isCurrent() }))
        store.seedHistory("B-history")
        val metaB = LinkedHashMap(store.backend.meta)

        release.complete(Unit)
        withTimeout(5_000) { job.await() }

        assertEquals(listOf("A:prefs.get"), broker.calls, "only the already-issued A pull may exist")
        assertEquals(metaB, store.backend.meta, "B metadata must not be modified by A's resumed sync")
        assertEquals(listOf("B-history"), store.backend.history, "B history must survive A's resumed sync")
        assertEquals("B", store.backend.meta["prefs_account_id"])
    }

    @Test
    fun replacementAfterGetPrefsBeforePushDoesNotSendAStateOrTouchBMetadata() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        val broker = FakeBroker()
        val sessionA = FakeSession(broker, "A")
        sessionA.onGetPrefs = { FakeSession.prefsState(stateRev = 2L, eraseEpoch = 1L) }
        // The store's session read revalidation sees replacement after getPrefs and before putPrefs.
        var metaB: Map<String, String>? = null
        store.onBuildBucket = {
            store.onBuildBucket = null
            sessionA.active = false
            val sessionB = FakeSession(broker, "B")
            assertTrue(store.setAccountIdForSession("B", { sessionB.isCurrent() }))
            store.seedHistory("B-history")
            metaB = LinkedHashMap(store.backend.meta)
        }
        coordinator(store).syncPrefsOnce(sessionA)

        assertEquals(listOf("A:prefs.get"), broker.calls, "stale sync must not push through replacement")
        assertEquals(metaB ?: error("replacement hook did not run"), store.backend.meta)
        assertEquals(listOf("B-history"), store.backend.history)
    }

    @Test
    fun stalePendingClearReplyCannotConfirmMetadataForReplacementAccount() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        store.backend.meta["prefs_pending_clear_epoch"] = "1"
        store.backend.meta["prefs_erase_epoch"] = "1"
        val broker = FakeBroker()
        val sessionA = FakeSession(broker, "A")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        sessionA.onClearPrefs = { _, epoch ->
            entered.complete(Unit)
            release.await()
            FakeSession.clearedReply(epoch, stateRev = 77L)
        }
        val job = async(Dispatchers.Default) { coordinator(store).syncPrefsOnce(sessionA) }
        withTimeout(5_000) { entered.await() }

        sessionA.active = false
        val sessionB = FakeSession(broker, "B")
        assertTrue(store.setAccountIdForSession("B", { sessionB.isCurrent() }))
        store.seedHistory("B-history")
        val metaB = LinkedHashMap(store.backend.meta)

        release.complete(Unit)
        withTimeout(5_000) { job.await() }

        assertEquals(listOf("A:prefs.clear"), broker.calls)
        assertEquals(0, store.confirmCalls, "stale clear reply must not reach confirmPrefsClear")
        assertEquals(metaB, store.backend.meta)
        assertEquals("B", store.backend.meta["prefs_account_id"])
        assertEquals("0", store.backend.meta["prefs_erase_epoch"])
        assertEquals(listOf("B-history"), store.backend.history)
    }

    @Test
    fun clearServerAnalyticsBetweenRpcsDoesNotSendOnOrMutateReplacement() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        store.backend.meta["prefs_pending_clear_epoch"] = "2"
        store.backend.meta["prefs_erase_epoch"] = "2"
        val broker = FakeBroker()
        val sessionA = FakeSession(broker, "A")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        sessionA.onClearAnalytics = {
            entered.complete(Unit)
            release.await()
        }
        val job = async(Dispatchers.Default) { coordinator(store).clearServerAnalytics(sessionA, epoch = 2L) }
        withTimeout(5_000) { entered.await() }

        sessionA.active = false
        val sessionB = FakeSession(broker, "B")
        assertTrue(store.setAccountIdForSession("B", { sessionB.isCurrent() }))
        store.seedHistory("B-history")
        val metaB = LinkedHashMap(store.backend.meta)

        release.complete(Unit)
        withTimeout(5_000) { job.await() }

        assertEquals(listOf("A:analytics.clear"), broker.calls)
        assertEquals(0, store.confirmCalls)
        assertEquals(metaB, store.backend.meta)
        assertEquals(listOf("B-history"), store.backend.history)
    }

    @Test
    fun pushPrefsReplacementDuringPutDoesNotApplyStaleStateOrMutateReplacement() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        val broker = FakeBroker()
        val sessionA = FakeSession(broker, "A")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        sessionA.onPutPrefs = { _, _ ->
            entered.complete(Unit)
            release.await()
            FakeSession.prefsState(stateRev = 9L, eraseEpoch = 5L)
        }
        val job = async(Dispatchers.Default) { coordinator(store).pushPrefsNow(sessionA) }
        withTimeout(5_000) { entered.await() }

        sessionA.active = false
        val sessionB = FakeSession(broker, "B")
        assertTrue(store.setAccountIdForSession("B", { sessionB.isCurrent() }))
        store.seedHistory("B-history")
        val metaB = LinkedHashMap(store.backend.meta)

        release.complete(Unit)
        withTimeout(5_000) { job.await() }

        assertEquals(listOf("A:prefs.put"), broker.calls)
        assertEquals(metaB, store.backend.meta)
        assertEquals(listOf("B-history"), store.backend.history)
    }

    @Test
    fun analyticsUploadDoesNotWriteCursorAfterSessionReplacement() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        store.events += analyticsEvent("e1", 10L)
        val prefs = MapPrefs()
        val broker = FakeBroker()
        val sessionA = FakeSession(broker, "A")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        sessionA.onUploadAnalytics = { _, _ ->
            entered.complete(Unit)
            release.await()
            1
        }
        val job = async(Dispatchers.Default) {
            coordinator(store, prefs).uploadAnalyticsOnce(sessionA, flushTelemetry = {})
        }
        withTimeout(5_000) { entered.await() }

        sessionA.active = false
        val sessionB = FakeSession(broker, "B")
        assertTrue(store.setAccountIdForSession("B", { sessionB.isCurrent() }))
        store.seedHistory("B-history")
        val metaB = LinkedHashMap(store.backend.meta)

        release.complete(Unit)
        withTimeout(5_000) { job.await() }

        assertEquals(listOf("A:analytics"), broker.calls)
        assertEquals(null, prefs.get(ANALYTICS_UPLOAD_CURSOR_KEY), "stale upload must not advance the cursor")
        assertEquals(metaB, store.backend.meta)
        assertEquals(listOf("B-history"), store.backend.history)
    }

    @Test
    fun eraseTransactionRollsBackWhenSessionIsReplacedInsideTransaction() {
        val backend = FakeBackend()
        backend.meta["prefs_account_id"] = "A"
        backend.meta["prefs_erase_epoch"] = "0"
        backend.meta["prefs_state_rev"] = "0"
        backend.meta["data_generation"] = "1"
        backend.history = mutableListOf("A-history")
        val tx = SessionPrefsTransactions(backend)
        var owner = "A"
        backend.onDeleteHistory = {
            // Account replacement occurs after the erase mutations ran but before transaction commit.
            owner = "B"
        }
        val applied = tx.applyRemotePreferenceState(
            AccountPreferenceState(eraseEpoch = 2L, stateRev = 3L, devices = emptyMap()),
            accountId = "A",
            guard = { owner == "A" },
        )
        assertFalse(applied, "stale erase transaction must roll back")
        assertEquals("0", backend.meta["prefs_erase_epoch"])
        assertEquals("0", backend.meta["prefs_state_rev"])
        assertEquals("1", backend.meta["data_generation"])
        assertEquals(listOf("A-history"), backend.history, "transaction rollback must preserve history")

        // After the transaction rolls back, B becomes active and later A-resumed lifecycle calls cannot touch B.
        backend.onDeleteHistory = null
        assertTrue(tx.setAccountId("B", { owner == "B" }))
        backend.history = mutableListOf("B-history")
        val metaB = LinkedHashMap(backend.meta)
        assertFalse(tx.setAccountId("A", { owner == "A" }))
        assertFalse(tx.confirmPrefsClear("A", 5L, 8L, { owner == "A" }))
        assertFalse(
            tx.applyRemotePreferenceState(
                AccountPreferenceState(eraseEpoch = 9L, stateRev = 9L, devices = emptyMap()),
                accountId = "A",
                guard = { owner == "A" },
            ),
        )
        assertEquals(metaB, backend.meta)
        assertEquals(listOf("B-history"), backend.history)
    }

    @Test
    fun accountSwitchRollsBackWhenOwnershipLostInsideTransaction() {
        val backend = FakeBackend()
        backend.meta["prefs_account_id"] = "A"
        backend.meta["prefs_erase_epoch"] = "3"
        backend.meta["prefs_pending_clear_epoch"] = "3"
        backend.meta["prefs_state_rev"] = "4"
        backend.meta["data_generation"] = "5"
        backend.history = mutableListOf("A-history")
        val tx = SessionPrefsTransactions(backend)
        var owner = "A"
        backend.onDeleteHistory = { owner = "B" }
        assertFalse(tx.setAccountId("B", { owner == "A" }))
        assertEquals("A", backend.meta["prefs_account_id"])
        assertEquals("3", backend.meta["prefs_erase_epoch"])
        assertEquals("3", backend.meta["prefs_pending_clear_epoch"])
        assertEquals("4", backend.meta["prefs_state_rev"])
        assertEquals("5", backend.meta["data_generation"])
        assertEquals(listOf("A-history"), backend.history)
    }
}
