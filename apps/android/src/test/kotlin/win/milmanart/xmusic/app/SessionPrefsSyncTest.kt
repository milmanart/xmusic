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
import kotlin.concurrent.withLock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import win.milmanart.xmusic.app.personalization.PREFS_BROKER_OWNER_ID_KEY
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
        override fun transaction(block: (PrefsMetadataTx) -> Boolean, commitGuard: () -> Boolean): Boolean {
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
            if (!ok) {
                restore(metaSnapshot, historySnapshot)
                return false
            }
            val committed = try {
                commitGuard()
            } catch (t: Throwable) {
                restore(metaSnapshot, historySnapshot)
                throw t
            }
            if (!committed) restore(metaSnapshot, historySnapshot)
            return committed
        }

        private fun restore(metaSnapshot: Map<String, String>, historySnapshot: List<String>) {
            meta.clear()
            meta.putAll(metaSnapshot)
            history = historySnapshot.toMutableList()
        }
    }

    private class FakeSessionStore(val backend: FakeBackend = FakeBackend()) : PrefsSyncStore {
        private val tx = SessionPrefsTransactions(backend)
        private val lock = Any()
        val events = mutableListOf<AnalyticsEvent>()
        var historyConsent = true
        var confirmCalls = 0
        var onBuildBucket: (() -> Unit)? = null

        override fun historyEnabled(): Boolean = historyConsent
        override fun dataGeneration(): Long = backend.read("data_generation")?.toLongOrNull() ?: 1L
        override fun eventsAfter(ts: Long, eventId: String, limit: Int): List<AnalyticsEvent> =
            events.filter { it.createdUtcMs > ts || (it.createdUtcMs == ts && it.eventId > eventId) }.take(limit)

        private fun eventsAfterLocked(ts: Long, eventId: String, limit: Int): List<AnalyticsEvent> =
            events.filter { it.createdUtcMs > ts || (it.createdUtcMs == ts && it.eventId > eventId) }
                .sortedWith(compareBy({ it.createdUtcMs }, { it.eventId }))
                .take(limit)

        override fun pendingClearEpoch(): Long = backend.read("prefs_pending_clear_epoch")?.toLongOrNull() ?: 0L
        override fun prefsEraseEpoch(): Long = backend.read("prefs_erase_epoch")?.toLongOrNull() ?: 0L

        private fun ownerMatchesLocked(accountId: String, brokerOwnerId: String): Boolean =
            (backend.read("prefs_account_id") ?: "") == accountId.trim() &&
                (backend.read(PREFS_BROKER_OWNER_ID_KEY) ?: "") == brokerOwnerId.trim()

        override fun historyOwnerCurrentForSession(
            accountId: String,
            brokerOwnerId: String,
            guard: () -> Boolean,
        ): Boolean = synchronized(lock) { guard() && ownerMatchesLocked(accountId, brokerOwnerId) }

        override fun eventsAfterForSession(
            accountId: String,
            brokerOwnerId: String,
            ts: Long,
            eventId: String,
            limit: Int,
            guard: () -> Boolean,
        ): List<AnalyticsEvent> = synchronized(lock) {
            if (!guard() || !ownerMatchesLocked(accountId, brokerOwnerId)) emptyList()
            else eventsAfterLocked(ts, eventId, limit)
        }

        override fun commitAnalyticsCursorForSession(
            accountId: String,
            brokerOwnerId: String,
            cursor: String,
            guard: () -> Boolean,
            write: () -> Unit,
        ): Boolean = synchronized(lock) {
            if (!guard() || !ownerMatchesLocked(accountId, brokerOwnerId)) return@synchronized false
            write()
            true
        }

        override fun setAccountIdForSession(
            accountId: String,
            brokerOwnerId: String,
            guard: () -> Boolean,
            withOwnership: (() -> Boolean) -> Boolean,
        ): Boolean = withOwnership {
            synchronized(lock) {
                tx.setAccountId(
                    accountId = accountId,
                    guard = guard,
                    brokerOwnerId = brokerOwnerId,
                    withOwnership = { it() },
                )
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
            confirmCalls++
            synchronized(lock) {
                tx.confirmPrefsClear(
                    accountId = accountId,
                    serverEpoch = serverEpoch,
                    serverRev = serverRev,
                    guard = guard,
                    brokerOwnerId = brokerOwnerId,
                    withOwnership = { it() },
                )
            }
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
            brokerOwnerId: String?,
            guard: () -> Boolean,
        ): DevicePreferenceBucket? = synchronized(lock) {
            if (!guard()) return@synchronized null
            val expected = accountId.trim()
            val stored = backend.read("prefs_account_id") ?: ""
            if (stored.isNotEmpty() && stored != expected) return@synchronized null
            val expectedBroker = brokerOwnerId?.trim()
            if (expectedBroker != null) {
                val storedBroker = backend.read(PREFS_BROKER_OWNER_ID_KEY) ?: ""
                if (storedBroker.isNotEmpty() && storedBroker != expectedBroker) return@synchronized null
            }
            val bucket = buildLocalPreferenceBucket(nowUtcMs, deviceId)
            onBuildBucket?.invoke()
            if (!guard()) return@synchronized null
            val storedAfter = backend.read("prefs_account_id") ?: ""
            if (storedAfter.isNotEmpty() && storedAfter != expected) return@synchronized null
            if (expectedBroker != null) {
                val storedBrokerAfter = backend.read(PREFS_BROKER_OWNER_ID_KEY) ?: ""
                if (storedBrokerAfter.isNotEmpty() && storedBrokerAfter != expectedBroker) return@synchronized null
            }
            bucket
        }

        override fun applyRemotePreferenceStateForSession(
            state: AccountPreferenceState,
            accountId: String,
            brokerOwnerId: String?,
            guard: () -> Boolean,
            withOwnership: (() -> Boolean) -> Boolean,
        ): Boolean = withOwnership {
            synchronized(lock) {
                tx.applyRemotePreferenceState(
                    state = state,
                    accountId = accountId,
                    guard = guard,
                    brokerOwnerId = brokerOwnerId,
                    withOwnership = { it() },
                )
            }
        }

        fun seedAccount(accountId: String, vararg historyRows: String) {
            backend.meta["prefs_account_id"] = accountId
            backend.meta[PREFS_BROKER_OWNER_ID_KEY] = "broker-$accountId"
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
        override val brokerOwnerId: String = "broker-$accountId",
    ) : PrefsSyncSession {
        @Volatile var active = true
        @Volatile var signOutInitiated = false
        @Volatile var revokeOutstanding = false
        @Volatile override var isReady: Boolean = true
        private val ownershipLock = java.util.concurrent.locks.ReentrantLock()
        var onGetPrefs: suspend (FakeSession) -> JsonObject = { prefsState() }
        var onPutPrefs: suspend (FakeSession, JsonObject) -> JsonObject = { _, _ -> prefsState(stateRev = 1L) }
        var onClearPrefs: suspend (FakeSession, Long) -> JsonObject = { _, epoch -> clearedReply(epoch, 1L) }
        var onUploadAnalytics: suspend (FakeSession, List<JsonObject>) -> Int = { _, events -> events.size }
        var onClearAnalytics: suspend (FakeSession) -> Unit = {}

        override fun isCurrent(): Boolean = active && !signOutInitiated && isReady

        override fun <T> withOwnership(block: () -> T): T = ownershipLock.withLock(block)

        /** Models ConnectClient sign-out initiation: the ticket epoch is invalidated while device.revoke is pending. */
        fun initiateSignOut(revokePending: Boolean = true) {
            signOutInitiated = true
            revokeOutstanding = revokePending
        }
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
        assertFalse(store.setAccountIdForSession("A", sessionA.brokerOwnerId, { sessionA.isCurrent() }) { it() })
        assertTrue(store.setAccountIdForSession("B", sessionB.brokerOwnerId, { sessionB.isCurrent() }) { it() })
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
            assertTrue(store.setAccountIdForSession("B", sessionB.brokerOwnerId, { sessionB.isCurrent() }) { it() })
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
        assertTrue(store.setAccountIdForSession("B", sessionB.brokerOwnerId, { sessionB.isCurrent() }) { it() })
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
        assertTrue(store.setAccountIdForSession("B", sessionB.brokerOwnerId, { sessionB.isCurrent() }) { it() })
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
        assertTrue(store.setAccountIdForSession("B", sessionB.brokerOwnerId, { sessionB.isCurrent() }) { it() })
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
        assertTrue(store.setAccountIdForSession("B", sessionB.brokerOwnerId, { sessionB.isCurrent() }) { it() })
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

    @Test
    fun analyticsUploadRejectsHistoryOwnedByAnotherAccountWithoutPreferenceSync() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        store.events += analyticsEvent("a-event", 10L)
        val prefs = MapPrefs()
        val broker = FakeBroker()
        val sessionB = FakeSession(broker, "B")

        coordinator(store, prefs).uploadAnalyticsOnce(sessionB, flushTelemetry = {})

        assertTrue(broker.calls.isEmpty(), "B's session must never upload A-owned events: ${broker.calls}")
        assertEquals(null, prefs.get(ANALYTICS_UPLOAD_CURSOR_KEY), "rejected upload must not advance the cursor")
        assertEquals("A", store.backend.meta["prefs_account_id"])
        assertEquals("broker-A", store.backend.meta[PREFS_BROKER_OWNER_ID_KEY])
        assertEquals(listOf("A-history"), store.backend.history)
    }

    @Test
    fun analyticsUploadRejectsEqualAccountIdOnDifferentBrokerOwner() = runBlocking {
        val store = FakeSessionStore()
        store.backend.meta["prefs_account_id"] = "A"
        store.backend.meta[PREFS_BROKER_OWNER_ID_KEY] = "endpoint-one"
        store.backend.history = mutableListOf("A-history")
        store.events += analyticsEvent("a-event", 10L)
        val prefs = MapPrefs()
        val broker = FakeBroker()
        val sameAccountOtherEndpoint = FakeSession(
            broker,
            accountId = "A",
            brokerOwnerId = "endpoint-two",
        )

        coordinator(store, prefs).uploadAnalyticsOnce(sameAccountOtherEndpoint, flushTelemetry = {})

        assertTrue(broker.calls.isEmpty(), "equal account IDs on different endpoints must not share history")
        assertEquals(null, prefs.get(ANALYTICS_UPLOAD_CURSOR_KEY))
        assertEquals("endpoint-one", store.backend.meta[PREFS_BROKER_OWNER_ID_KEY])

        // Establishing the new endpoint owner clears the old endpoint's history and bumps the generation.
        assertTrue(
            store.setAccountIdForSession(
                accountId = "A",
                brokerOwnerId = "endpoint-two",
                guard = { true },
            ) { it() },
        )
        assertEquals("endpoint-two", store.backend.meta[PREFS_BROKER_OWNER_ID_KEY])
        assertEquals("2", store.backend.meta["data_generation"])
        assertTrue(store.backend.history.isEmpty())
    }

    @Test
    fun analyticsUploadAdvancesCursorOnlyForMatchingOwner() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        store.events += analyticsEvent("e1", 10L)
        val prefs = MapPrefs()
        val broker = FakeBroker()
        val sessionA = FakeSession(broker, "A")

        coordinator(store, prefs).uploadAnalyticsOnce(sessionA, flushTelemetry = {})

        assertEquals(listOf("A:analytics"), broker.calls)
        assertEquals("10|e1", prefs.get(ANALYTICS_UPLOAD_CURSOR_KEY))
    }

    @Test
    fun transactionGateAfterFinalGuardBeforeCommitRollsBackWhenOwnershipIsInvalidated() {
        val backend = FakeBackend()
        backend.meta["prefs_account_id"] = "A"
        backend.meta[PREFS_BROKER_OWNER_ID_KEY] = "broker-A"
        backend.meta["prefs_erase_epoch"] = "0"
        backend.meta["prefs_state_rev"] = "0"
        backend.meta["data_generation"] = "1"
        backend.history = mutableListOf("A-history")
        var owner = "A"
        var ownershipHeld = false
        val tx = SessionPrefsTransactions(backend) {
            assertTrue(ownershipHeld, "final guard and commit decision must run inside the ownership wrapper")
            // Simulated invalidation immediately after the final successful guard, before commitment.
            owner = "B"
        }
        val applied = tx.applyRemotePreferenceState(
            state = AccountPreferenceState(eraseEpoch = 2L, stateRev = 3L, devices = emptyMap()),
            accountId = "A",
            guard = { owner == "A" },
            brokerOwnerId = "broker-A",
            withOwnership = { block ->
                ownershipHeld = true
                try {
                    block()
                } finally {
                    ownershipHeld = false
                }
            },
        )

        assertFalse(applied, "ownership loss after the final guard must roll back before commitment")
        assertEquals("0", backend.meta["prefs_erase_epoch"])
        assertEquals("0", backend.meta["prefs_state_rev"])
        assertEquals("1", backend.meta["data_generation"])
        assertEquals(listOf("A-history"), backend.history)
        assertFalse(ownershipHeld)
    }

    @Test
    fun accountSwitchGateAfterFinalGuardWithoutOwnershipLossCommitsInsideWrapper() {
        val backend = FakeBackend()
        backend.meta["prefs_account_id"] = "A"
        backend.meta[PREFS_BROKER_OWNER_ID_KEY] = "broker-A"
        backend.meta["data_generation"] = "1"
        backend.history = mutableListOf("A-history")
        var hookRan = false
        var ownershipHeld = false
        val tx = SessionPrefsTransactions(backend) {
            assertTrue(ownershipHeld)
            hookRan = true
        }
        val switched = tx.setAccountId(
            accountId = "B",
            guard = { true },
            brokerOwnerId = "broker-B",
            withOwnership = { block ->
                ownershipHeld = true
                try {
                    block()
                } finally {
                    ownershipHeld = false
                }
            },
        )
        assertTrue(switched)
        assertTrue(hookRan)
        assertEquals("B", backend.meta["prefs_account_id"])
        assertEquals("broker-B", backend.meta[PREFS_BROKER_OWNER_ID_KEY])
        assertEquals("2", backend.meta["data_generation"])
        assertTrue(backend.history.isEmpty())
    }

    @Test
    fun preferenceHandlerApplyRollsBackWhenSignOutEpochInvalidatedWithRevokeOutstanding() {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        store.backend.meta["prefs_erase_epoch"] = "0"
        store.backend.meta["prefs_state_rev"] = "0"
        store.backend.meta["data_generation"] = "1"
        val broker = FakeBroker()
        val sessionA = FakeSession(broker, "A")
        var ownershipHeld = false
        val tx = SessionPrefsTransactions(store.backend) {
            assertTrue(ownershipHeld, "preference handler commit must be inside session ownership")
            // Sign-out initiation invalidates the ticket epoch while device.revoke remains outstanding.
            sessionA.initiateSignOut(revokePending = true)
        }
        val applied = tx.applyRemotePreferenceState(
            state = AccountPreferenceState(eraseEpoch = 2L, stateRev = 3L, devices = emptyMap()),
            accountId = "A",
            guard = { sessionA.isCurrent() },
            brokerOwnerId = sessionA.brokerOwnerId,
            withOwnership = { block ->
                sessionA.withOwnership {
                    ownershipHeld = true
                    try {
                        block()
                    } finally {
                        ownershipHeld = false
                    }
                }
            },
        )
        assertFalse(applied)
        assertTrue(sessionA.revokeOutstanding)
        assertFalse(sessionA.isCurrent())
        assertFalse(ownershipHeld)
        assertEquals("0", store.backend.meta["prefs_erase_epoch"])
        assertEquals("0", store.backend.meta["prefs_state_rev"])
        assertEquals("1", store.backend.meta["data_generation"])
        assertEquals(listOf("A-history"), store.backend.history)
    }

    @Test
    fun existingPreferenceHandlerRollsBackWhenSignOutInitiatedWithRevokeOutstanding() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        store.backend.meta["data_generation"] = "3"
        store.backend.meta["prefs_pending_clear_epoch"] = "2"
        store.backend.meta["prefs_erase_epoch"] = "2"
        store.backend.meta["prefs_state_rev"] = "4"
        val broker = FakeBroker()
        val sessionA = FakeSession(broker, "A")
        val entered = CompletableDeferred<Unit>()
        val release = CompletableDeferred<Unit>()
        sessionA.onClearPrefs = { _, epoch ->
            entered.complete(Unit)
            release.await()
            FakeSession.clearedReply(epoch, stateRev = 9L)
        }
        val job = async(Dispatchers.Default) { coordinator(store).syncPrefsOnce(sessionA) }
        withTimeout(5_000) { entered.await() }

        // Sign-out initiation invalidates the ticket epoch immediately while device.revoke is still outstanding.
        sessionA.initiateSignOut(revokePending = true)
        assertTrue(sessionA.revokeOutstanding)
        assertFalse(sessionA.isCurrent())
        val metaDuringSignOut = LinkedHashMap(store.backend.meta)

        release.complete(Unit)
        withTimeout(5_000) { job.await() }

        assertEquals(listOf("A:prefs.clear"), broker.calls)
        assertEquals(0, store.confirmCalls, "resumed preference handler must not commit after sign-out initiation")
        assertEquals(metaDuringSignOut, store.backend.meta)
        assertEquals("2", store.backend.meta["prefs_pending_clear_epoch"])
        assertEquals("2", store.backend.meta["prefs_erase_epoch"])
        assertEquals("4", store.backend.meta["prefs_state_rev"])
        assertEquals("3", store.backend.meta["data_generation"])
        assertEquals(listOf("A-history"), store.backend.history)
    }
}
