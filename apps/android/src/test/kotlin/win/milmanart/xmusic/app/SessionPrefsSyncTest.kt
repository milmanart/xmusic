package win.milmanart.xmusic.app

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import kotlin.concurrent.thread
import kotlin.concurrent.withLock
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import win.milmanart.xmusic.app.personalization.PREFS_ANALYTICS_CURSOR_ACCOUNT_KEY
import win.milmanart.xmusic.app.personalization.PREFS_ANALYTICS_CURSOR_BROKER_KEY
import win.milmanart.xmusic.app.personalization.PREFS_ANALYTICS_CURSOR_GENERATION_KEY
import win.milmanart.xmusic.app.personalization.PREFS_ANALYTICS_CURSOR_KEY
import win.milmanart.xmusic.app.personalization.PREFS_BROKER_OWNER_ID_KEY
import win.milmanart.xmusic.app.personalization.PREFS_PENDING_ANALYTICS_CLEAR_EPOCH_KEY
import win.milmanart.xmusic.app.personalization.PREFS_PENDING_ANALYTICS_CLEAR_OWNER_ACCOUNT_KEY
import win.milmanart.xmusic.app.personalization.PREFS_PENDING_ANALYTICS_CLEAR_OWNER_BROKER_KEY
import win.milmanart.xmusic.app.personalization.PREFS_PENDING_CLEAR_OWNER_ACCOUNT_KEY
import win.milmanart.xmusic.app.personalization.PREFS_PENDING_CLEAR_OWNER_BROKER_KEY
import win.milmanart.xmusic.app.personalization.PrefsMetadataBackend
import win.milmanart.xmusic.app.personalization.PrefsMetadataTx
import win.milmanart.xmusic.app.personalization.SessionPrefsTransactions
import win.milmanart.xmusic.connect.CONNECT_SIGNOUT_PENDING_KEY_PREFIX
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
        var onHistoryCleared: (() -> Unit)? = null
        var onMetaSet: ((String) -> Unit)? = null
        var beforeCommit: (() -> Unit)? = null
        var afterCommitGuard: (() -> Unit)? = null
        var commitGuardCalls = 0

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
                    onHistoryCleared?.invoke()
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
                beforeCommit?.invoke()
                commitGuardCalls++
                commitGuard()
            } catch (t: Throwable) {
                restore(metaSnapshot, historySnapshot)
                throw t
            }
            if (!committed) {
                restore(metaSnapshot, historySnapshot)
                return false
            }
            try {
                afterCommitGuard?.invoke()
            } catch (t: Throwable) {
                restore(metaSnapshot, historySnapshot)
                throw t
            }
            return true
        }

        private fun restore(metaSnapshot: Map<String, String>, historySnapshot: List<String>) {
            meta.clear()
            meta.putAll(metaSnapshot)
            history = historySnapshot.toMutableList()
        }
    }

    private class FakeSessionStore(val backend: FakeBackend = FakeBackend()) : PrefsSyncStore, TelemetryAcceptanceStore {
        private val tx = SessionPrefsTransactions(backend)
        private val lock = Any()
        val events = mutableListOf<AnalyticsEvent>()
        val moodImpressions = mutableListOf<String>()
        var historyConsent = true
        var confirmCalls = 0
        var analyticsConfirmCalls = 0
        var onBuildBucket: (() -> Unit)? = null

        init {
            backend.onHistoryCleared = {
                synchronized(lock) {
                    events.clear()
                    moodImpressions.clear()
                }
            }
        }

        override fun historyEnabled(): Boolean = historyConsent
        override fun dataGeneration(): Long = backend.read("data_generation")?.toLongOrNull() ?: 1L
        override fun eventsAfter(ts: Long, eventId: String, limit: Int): List<AnalyticsEvent> =
            synchronized(lock) { eventsAfterLocked(ts, eventId, limit) }

        private fun eventsAfterLocked(ts: Long, eventId: String, limit: Int): List<AnalyticsEvent> =
            events.filter { it.createdUtcMs > ts || (it.createdUtcMs == ts && it.eventId > eventId) }
                .sortedWith(compareBy({ it.createdUtcMs }, { it.eventId }))
                .take(limit)

        override fun pendingClearEpoch(): Long = backend.read("prefs_pending_clear_epoch")?.toLongOrNull() ?: 0L

        override fun pendingClearEpochForSession(
            accountId: String,
            brokerOwnerId: String,
            guard: () -> Boolean,
        ): Long = synchronized(lock) {
            tx.pendingClearEpochForSession(accountId, brokerOwnerId, guard)
        }

        override fun pendingAnalyticsClearEpochForSession(
            accountId: String,
            brokerOwnerId: String,
            guard: () -> Boolean,
        ): Long = synchronized(lock) {
            tx.pendingAnalyticsClearEpochForSession(accountId, brokerOwnerId, guard)
        }

        override fun confirmAnalyticsClearForSession(
            accountId: String,
            brokerOwnerId: String,
            epoch: Long,
            guard: () -> Boolean,
            withOwnership: (() -> Boolean) -> Boolean,
        ): Boolean = withOwnership {
            analyticsConfirmCalls++
            synchronized(lock) {
                tx.confirmAnalyticsClear(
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
            guard() &&
                historyConsent &&
                ownerMatchesLocked(accountId, brokerOwnerId) &&
                dataGeneration() == expectedGeneration &&
                tx.pendingAnalyticsClearEpochForSession(accountId, brokerOwnerId, guard) == 0L
        }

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

        override fun analyticsCursorForSession(
            accountId: String,
            brokerOwnerId: String,
            guard: () -> Boolean,
        ): String? = synchronized(lock) {
            tx.analyticsCursorForSession(accountId, brokerOwnerId, guard)
        }

        override fun commitAnalyticsCursorForSession(
            accountId: String,
            brokerOwnerId: String,
            expectedGeneration: Long,
            cursor: String,
            guard: () -> Boolean,
        ): Boolean = synchronized(lock) {
            tx.commitAnalyticsCursor(accountId, brokerOwnerId, expectedGeneration, cursor, guard)
        }

        override fun captureTelemetryAcceptance(origin: TelemetryOrigin): TelemetryAcceptance = synchronized(lock) {
            TelemetryAcceptance(
                generation = dataGeneration(),
                accountId = backend.read("prefs_account_id") ?: "",
                brokerOwnerId = backend.read(PREFS_BROKER_OWNER_ID_KEY) ?: "",
                historyEnabled = historyConsent,
                origin = origin,
            )
        }

        override fun appendEventIfAccepted(event: AnalyticsEvent, acceptance: TelemetryAcceptance): Boolean =
            synchronized(lock) {
                if (!acceptance.stillValid(
                        currentGeneration = dataGeneration(),
                        currentAccountId = backend.read("prefs_account_id") ?: "",
                        currentBrokerOwnerId = backend.read(PREFS_BROKER_OWNER_ID_KEY) ?: "",
                        currentHistoryEnabled = historyConsent,
                    )
                ) {
                    return@synchronized false
                }
                if (events.any { it.eventId == event.eventId }) return@synchronized false
                events += event.copy(dataGeneration = acceptance.generation)
                true
            }

        override fun recordMoodImpressionIfAccepted(
            sessionId: String,
            canonicalKey: String,
            rank: Int,
            tsUtcMs: Long,
            acceptance: TelemetryAcceptance,
        ): Boolean = synchronized(lock) {
            if (!acceptance.stillValid(
                    currentGeneration = dataGeneration(),
                    currentAccountId = backend.read("prefs_account_id") ?: "",
                    currentBrokerOwnerId = backend.read(PREFS_BROKER_OWNER_ID_KEY) ?: "",
                    currentHistoryEnabled = historyConsent,
                )
            ) {
                return@synchronized false
            }
            if (!historyConsent || canonicalKey == "podcasts") return@synchronized false
            val key = "$sessionId|$canonicalKey"
            if (key in moodImpressions) return@synchronized false
            moodImpressions += key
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

        fun eraseHistory(
            sessionAccountId: String?,
            sessionBrokerOwnerId: String?,
            guard: () -> Boolean = { true },
        ): EraseOutcome = eraseHistoryLinked(sessionAccountId, sessionBrokerOwnerId, guard, sessionLinked = false)

        fun eraseHistoryLinked(
            sessionAccountId: String?,
            sessionBrokerOwnerId: String?,
            guard: () -> Boolean = { true },
            sessionLinked: Boolean = false,
        ): EraseOutcome = synchronized(lock) {
            tx.eraseHistoryLinked(sessionAccountId, sessionBrokerOwnerId, guard, sessionLinked = sessionLinked)
        }

        fun buildLocalPreferenceBucket(nowUtcMs: Long, deviceId: String): DevicePreferenceBucket =
            DevicePreferenceBucket(
                seq = backend.read("prefs_seq")?.toLongOrNull() ?: 0L,
                eraseEpoch = prefsEraseEpoch(),
                global = mapOf("focus" to 1.0),
                impressions = synchronized(lock) {
                    moodImpressions.map { it.substringAfter('|') }.distinct().associateWith { 1.0 }
                },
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
            if (expected.isEmpty()) return@synchronized null
            if ((backend.read("prefs_account_id") ?: "") != expected) return@synchronized null
            val expectedBroker = brokerOwnerId?.trim()
            if (expectedBroker != null) {
                if (expectedBroker.isEmpty()) return@synchronized null
                if ((backend.read(PREFS_BROKER_OWNER_ID_KEY) ?: "") != expectedBroker) return@synchronized null
            }
            val bucket = buildLocalPreferenceBucket(nowUtcMs, deviceId)
            onBuildBucket?.invoke()
            if (!guard()) return@synchronized null
            if ((backend.read("prefs_account_id") ?: "") != expected) return@synchronized null
            if (expectedBroker != null &&
                (backend.read(PREFS_BROKER_OWNER_ID_KEY) ?: "") != expectedBroker
            ) return@synchronized null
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

        fun seedPendingClear(accountId: String, brokerOwnerId: String, epoch: Long) {
            backend.meta["prefs_pending_clear_epoch"] = epoch.toString()
            backend.meta["prefs_erase_epoch"] = epoch.toString()
            backend.meta[PREFS_PENDING_CLEAR_OWNER_ACCOUNT_KEY] = accountId
            backend.meta[PREFS_PENDING_CLEAR_OWNER_BROKER_KEY] = brokerOwnerId
        }

        fun seedPendingAnalyticsClear(accountId: String, brokerOwnerId: String, epoch: Long) {
            backend.meta["prefs_erase_epoch"] = epoch.toString()
            backend.meta[PREFS_PENDING_ANALYTICS_CLEAR_EPOCH_KEY] = epoch.toString()
            backend.meta[PREFS_PENDING_ANALYTICS_CLEAR_OWNER_ACCOUNT_KEY] = accountId
            backend.meta[PREFS_PENDING_ANALYTICS_CLEAR_OWNER_BROKER_KEY] = brokerOwnerId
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

        /** Models production invalidation, which mutates the ticket under the shared session ownership lock. */
        fun initiateSignOutUnderOwnership(revokePending: Boolean = true) {
            ownershipLock.withLock { initiateSignOut(revokePending) }
        }

        fun hasQueuedInvalidation(): Boolean = ownershipLock.hasQueuedThreads()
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

    private fun coordinator(
        store: FakeSessionStore,
        prefs: Prefs = MapPrefs(),
        gate: Mutex = Mutex(),
        beforeUploadRpcAdmission: suspend () -> Unit = {},
    ): PrefsSyncCoordinator =
        PrefsSyncCoordinator(
            store = store,
            prefs = prefs,
            nowMs = { 1_000L },
            onMetricsChanged = {},
            log = {},
            serverErasureGate = gate,
            beforeUploadRpcAdmission = beforeUploadRpcAdmission,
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
        store.seedPendingClear("A", "broker-A", 1L)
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
        store.seedPendingClear("A", "broker-A", 2L)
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
            coordinator(store, prefs).uploadAnalyticsOnce(sessionA, flushTelemetry = { true })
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

        coordinator(store, prefs).uploadAnalyticsOnce(sessionB, flushTelemetry = { true })

        assertTrue(broker.calls.isEmpty(), "B's session must never upload A-owned events: ${broker.calls}")
        assertEquals(null, prefs.get(ANALYTICS_UPLOAD_CURSOR_KEY), "rejected upload must not advance the cursor")
        assertEquals(null, store.analyticsCursorForSession("B", sessionB.brokerOwnerId) { true })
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

        coordinator(store, prefs).uploadAnalyticsOnce(sameAccountOtherEndpoint, flushTelemetry = { true })

        assertTrue(broker.calls.isEmpty(), "equal account IDs on different endpoints must not share history")
        assertEquals(null, prefs.get(ANALYTICS_UPLOAD_CURSOR_KEY))
        assertEquals(null, store.analyticsCursorForSession("A", "endpoint-two") { true })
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

        coordinator(store, prefs).uploadAnalyticsOnce(sessionA, flushTelemetry = { true })

        assertEquals(listOf("A:analytics"), broker.calls)
        assertEquals("10|e1", store.analyticsCursorForSession("A", sessionA.brokerOwnerId) { true })
        assertEquals(null, prefs.get(ANALYTICS_UPLOAD_CURSOR_KEY))
    }

    @Test
    fun ownershipWrapperSerializesCompetingSignOutInvalidationThroughStoreCommit() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        store.backend.meta["prefs_erase_epoch"] = "0"
        store.backend.meta["prefs_state_rev"] = "0"
        store.backend.meta["data_generation"] = "1"
        val broker = FakeBroker()
        val sessionA = FakeSession(broker, "A")
        val commitEntered = CountDownLatch(1)
        val releaseCommit = CountDownLatch(1)
        // Gate after the successful final ownership guard, inside the actual commit interval.
        store.backend.afterCommitGuard = {
            commitEntered.countDown()
            assertTrue(releaseCommit.await(5, TimeUnit.SECONDS), "commit gate must be released")
        }
        val state = AccountPreferenceState(eraseEpoch = 2L, stateRev = 3L, devices = emptyMap())
        val applyJob = async(Dispatchers.Default) {
            store.applyRemotePreferenceStateForSession(
                state = state,
                accountId = "A",
                brokerOwnerId = sessionA.brokerOwnerId,
                guard = { sessionA.isCurrent() },
            ) { block -> sessionA.withOwnership(block) }
        }
        assertTrue(commitEntered.await(5, TimeUnit.SECONDS))

        val invalidationStarted = CountDownLatch(1)
        val invalidationDone = CountDownLatch(1)
        val invalidationThread = thread(name = "invalidate-session-a") {
            invalidationStarted.countDown()
            sessionA.initiateSignOutUnderOwnership(revokePending = true)
            invalidationDone.countDown()
        }
        assertTrue(invalidationStarted.await(5, TimeUnit.SECONDS))
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(5)
        while (!sessionA.hasQueuedInvalidation() && invalidationDone.count > 0L) {
            assertTrue(System.nanoTime() < deadline, "invalidation thread never queued on ownership lock")
            Thread.sleep(5)
        }
        assertTrue(sessionA.hasQueuedInvalidation(), "sign-out invalidation must be waiting for ownership")
        assertFalse(
            invalidationDone.await(100, TimeUnit.MILLISECONDS),
            "sign-out invalidation must not interleave with a commit holding session ownership",
        )
        assertTrue(sessionA.isCurrent(), "session remains current until the ownership-serialized commit finishes")

        releaseCommit.countDown()
        val applied = withTimeout(5_000) { applyJob.await() }
        assertTrue(applied, "preference apply commits while its ownership guard is still current")
        assertEquals(1, store.backend.commitGuardCalls, "final production ownership guard must run exactly once")
        assertTrue(invalidationDone.await(5, TimeUnit.SECONDS))
        invalidationThread.join(5_000)
        assertFalse(sessionA.isCurrent())
        assertTrue(sessionA.revokeOutstanding)
        assertEquals("2", store.backend.meta["prefs_erase_epoch"])
        assertEquals("3", store.backend.meta["prefs_state_rev"])
        assertEquals("2", store.backend.meta["data_generation"])
        assertTrue(store.backend.history.isEmpty())
    }

    @Test
    fun preferenceHandlerApplyRollsBackWhenInvalidationWinsBeforeTransaction() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        store.backend.meta["prefs_erase_epoch"] = "0"
        store.backend.meta["prefs_state_rev"] = "0"
        store.backend.meta["data_generation"] = "1"
        val broker = FakeBroker()
        val sessionA = FakeSession(broker, "A")
        sessionA.initiateSignOut(revokePending = true)
        val applied = store.applyRemotePreferenceStateForSession(
            state = AccountPreferenceState(eraseEpoch = 2L, stateRev = 3L, devices = emptyMap()),
            accountId = "A",
            brokerOwnerId = sessionA.brokerOwnerId,
            guard = { sessionA.isCurrent() },
        ) { block -> sessionA.withOwnership(block) }
        assertFalse(applied)
        assertTrue(sessionA.revokeOutstanding)
        assertFalse(sessionA.isCurrent())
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
        store.seedPendingClear("A", "broker-A", 2L)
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
    @Test
    fun eraseUnderAWithoutPrefsSyncPreservesBOwnedHistoryCursorAndServerPrefs() {
        val store = FakeSessionStore()
        store.seedAccount("B", "B-history")
        store.backend.meta["data_generation"] = "2"
        store.backend.meta["prefs_remote_state"] = "{\"server\":\"prefs-B\"}"
        store.backend.meta["prefs_state_rev"] = "7"
        assertTrue(store.commitAnalyticsCursorForSession("B", "broker-B", 2L, "10|b-event") { true })
        val broker = FakeBroker()
        val sessionA = FakeSession(broker, "A")
        val ownerA = object : HistoryEraseOwner {
            override val session: PrefsSyncSession = sessionA
            override fun isCurrent(): Boolean = sessionA.isCurrent()
            override fun <T> withOwnership(block: () -> T): T = sessionA.withOwnership(block)
        }
        val serverCalls = mutableListOf<Pair<String, Long>>()
        val coordinator = HistoryEraseCoordinator(
            flushTelemetry = { true },
            eraseLocal = { _, guard -> store.eraseHistory("A", sessionA.brokerOwnerId, guard) },
            clearServerAnalytics = { session, epoch -> serverCalls += session.accountId to epoch },
        )

        assertFalse(coordinator.execute(HistoryEraseRequest(ownerA)), "A does not own B's durable history")
        assertEquals(listOf("B-history"), store.backend.history)
        assertEquals("B", store.backend.meta["prefs_account_id"])
        assertEquals("broker-B", store.backend.meta[PREFS_BROKER_OWNER_ID_KEY])
        assertEquals("2", store.backend.meta["data_generation"])
        assertEquals("{\"server\":\"prefs-B\"}", store.backend.meta["prefs_remote_state"])
        assertEquals("7", store.backend.meta["prefs_state_rev"])
        assertEquals(null, store.backend.meta["prefs_pending_clear_epoch"])
        assertEquals("10|b-event", store.analyticsCursorForSession("B", "broker-B") { true })
        assertTrue(serverCalls.isEmpty(), "no A-originated server prefs clear may run")

        // Restoring B must see its history, cursor and server prefs untouched.
        val sessionB = FakeSession(broker, "B")
        assertFalse(store.setAccountIdForSession("B", sessionB.brokerOwnerId, { sessionB.isCurrent() }) { it() })
        assertEquals(listOf("B-history"), store.backend.history)
        assertEquals("10|b-event", store.analyticsCursorForSession("B", sessionB.brokerOwnerId) { true })
        assertEquals("{\"server\":\"prefs-B\"}", store.backend.meta["prefs_remote_state"])
    }

    @Test
    fun ownedEraseAssociatesPendingClearWithExactOwnerAndUnownedEraseIsLocalOnly() {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        store.backend.meta["data_generation"] = "2"
        assertTrue(store.commitAnalyticsCursorForSession("A", "broker-A", 2L, "10|a-event") { true })
        val outcome = store.eraseHistory("A", "broker-A") { true }
        assertTrue(outcome is EraseOutcome.Owned)
        val owned = outcome as EraseOutcome.Owned
        assertEquals(1L, owned.pendingClearEpoch)
        assertEquals("A", owned.ownerAccountId)
        assertEquals("broker-A", owned.ownerBrokerOwnerId)
        assertTrue(store.backend.history.isEmpty())
        assertEquals("3", store.backend.meta["data_generation"])
        assertEquals(null, store.analyticsCursorForSession("A", "broker-A") { true })

        assertEquals(0L, store.pendingClearEpochForSession("B", "broker-B") { true })
        assertEquals(1L, store.pendingClearEpochForSession("A", "broker-A") { true })
        assertFalse(
            store.confirmPrefsClearForSession("B", "broker-B", 1L, 5L, { true }) { it() },
            "another owner cannot confirm A's pending clear",
        )
        assertTrue(store.confirmPrefsClearForSession("A", "broker-A", 1L, 5L, { true }) { it() })
        assertEquals(0L, store.pendingClearEpochForSession("A", "broker-A") { true })
        assertEquals("5", store.backend.meta["prefs_state_rev"])

        // Untrusted legacy provenance (account without broker) is erased locally without a pending server clear.
        val legacy = FakeSessionStore()
        legacy.backend.meta["prefs_account_id"] = "B"
        legacy.backend.meta["data_generation"] = "4"
        legacy.backend.history = mutableListOf("legacy-B-history")
        val legacyOutcome = legacy.eraseHistory("A", "broker-A") { true }
        assertTrue(legacyOutcome is EraseOutcome.LocalOnly)
        assertTrue(legacy.backend.history.isEmpty())
        assertEquals("5", legacy.backend.meta["data_generation"])
        assertEquals("0", legacy.backend.meta["prefs_pending_clear_epoch"])
        assertEquals("", legacy.backend.meta[PREFS_PENDING_CLEAR_OWNER_ACCOUNT_KEY].orEmpty())
        assertEquals("", legacy.backend.meta[PREFS_PENDING_CLEAR_OWNER_BROKER_KEY].orEmpty())
        assertTrue((legacy.backend.meta["prefs_erase_epoch"] ?: "0") == "0")
    }

    @Test
    fun queuedTelemetryFromACannotBecomeReplacementAccountBHistory() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        store.backend.meta["data_generation"] = "1"
        val broker = FakeBroker()
        val sessionA = FakeSession(broker, "A")
        val executor = Executors.newSingleThreadExecutor()
        val blockerStarted = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        executor.execute {
            blockerStarted.countDown()
            releaseBlocker.await(5, TimeUnit.SECONDS)
        }
        assertTrue(blockerStarted.await(5, TimeUnit.SECONDS))
        val writer = TelemetryQueueWriter(store, executor) { TelemetryOrigin.Linked("A", "broker-A") }
        writer.enqueue(analyticsEvent("a-event", 10L))

        // B claims durable ownership while A's accepted event is still queued behind the blocked telemetry executor.
        val sessionB = FakeSession(broker, "B")
        assertTrue(store.setAccountIdForSession("B", sessionB.brokerOwnerId, { sessionB.isCurrent() }) { it() })
        store.events += analyticsEvent("b-event", 20L)

        releaseBlocker.countDown()
        executor.shutdown()
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))

        val uploaded = mutableListOf<String>()
        sessionB.onUploadAnalytics = { _, events ->
            uploaded += events.map { it.toString() }
            events.size
        }
        coordinator(store).uploadAnalyticsOnce(sessionB, flushTelemetry = { true })

        assertEquals(listOf("b-event"), store.events.map { it.eventId })
        assertTrue(uploaded.none { "a-event" in it }, "queued A telemetry must never transmit through B: $uploaded")
        assertTrue(uploaded.any { "b-event" in it })
        assertEquals(listOf("B:analytics"), broker.calls)
    }

    @Test
    fun queuedTelemetryCannotRepopulateOwnedHistoryAfterErasure() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("B", "B-history")
        store.backend.meta["data_generation"] = "1"
        val broker = FakeBroker()
        val executor = Executors.newSingleThreadExecutor()
        val blockerStarted = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        executor.execute {
            blockerStarted.countDown()
            releaseBlocker.await(5, TimeUnit.SECONDS)
        }
        assertTrue(blockerStarted.await(5, TimeUnit.SECONDS))
        TelemetryQueueWriter(store, executor) { TelemetryOrigin.Linked("B", "broker-B") }
            .enqueue(analyticsEvent("queued-before-erase", 10L))

        val outcome = store.eraseHistory("B", "broker-B") { true }
        assertTrue(outcome is EraseOutcome.Owned)
        releaseBlocker.countDown()
        executor.shutdown()
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))

        val sessionB = FakeSession(broker, "B")
        coordinator(store).uploadAnalyticsOnce(sessionB, flushTelemetry = { true })
        assertTrue(store.events.isEmpty(), "pre-erase queued event must not repopulate erased history")
        assertTrue(broker.calls.isEmpty(), "erased history must not be uploaded")
    }

    @Test
    fun flushExecutorReportsTimeoutAndDrainSuccess() {
        val executor = Executors.newSingleThreadExecutor()
        val blockerStarted = CountDownLatch(1)
        val releaseBlocker = CountDownLatch(1)
        executor.execute {
            blockerStarted.countDown()
            releaseBlocker.await(5, TimeUnit.SECONDS)
        }
        assertTrue(blockerStarted.await(5, TimeUnit.SECONDS))
        assertFalse(flushExecutor(executor, 50L), "an executor that did not drain must report failure")
        releaseBlocker.countDown()
        assertTrue(flushExecutor(executor, 5_000L), "a drained executor must report success")
        executor.shutdown()
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))
    }

    @Test
    fun legacyDatabaseWithoutBrokerIdentityIsQuarantinedInsteadOfAdoptedByEqualAccountOnEndpoint() = runBlocking {
        val backend = FakeBackend()
        backend.meta["prefs_account_id"] = "A"
        backend.meta["data_generation"] = "3"
        backend.meta["prefs_erase_epoch"] = "2"
        backend.meta["prefs_state_rev"] = "5"
        backend.meta["prefs_remote_state"] = "{\"server\":\"legacy\"}"
        backend.history = mutableListOf("legacy-A-history")
        val store = FakeSessionStore(backend)
        store.events += analyticsEvent("legacy-event", 10L)
        val broker = FakeBroker()
        val endpointTwo = FakeSession(broker, accountId = "A", brokerOwnerId = "endpoint-two")

        coordinator(store).uploadAnalyticsOnce(endpointTwo, flushTelemetry = { true })
        assertTrue(broker.calls.isEmpty(), "legacy history without broker provenance must not be uploaded")
        assertTrue(backend.meta[PREFS_BROKER_OWNER_ID_KEY].isNullOrEmpty())

        assertTrue(store.setAccountIdForSession("A", "endpoint-two", { endpointTwo.isCurrent() }) { it() })
        assertEquals("endpoint-two", backend.meta[PREFS_BROKER_OWNER_ID_KEY])
        assertEquals("4", backend.meta["data_generation"])
        assertTrue(backend.history.isEmpty(), "quarantined legacy history must not be adopted")
        assertTrue(store.events.isEmpty())
        assertEquals("{}", backend.meta["prefs_remote_state"])
        assertEquals("0", backend.meta["prefs_erase_epoch"])
        assertEquals("0", backend.meta["prefs_pending_clear_epoch"])
        assertEquals("0", backend.meta["prefs_state_rev"])

        // History established by endpoint-two must likewise be cleared, not adopted, by endpoint-one for equal account.
        backend.history = mutableListOf("endpoint-two-history")
        val endpointOne = FakeSession(broker, accountId = "A", brokerOwnerId = "endpoint-one")
        assertTrue(store.setAccountIdForSession("A", "endpoint-one", { endpointOne.isCurrent() }) { it() })
        assertEquals("endpoint-one", backend.meta[PREFS_BROKER_OWNER_ID_KEY])
        assertEquals("5", backend.meta["data_generation"])
        assertTrue(backend.history.isEmpty())
    }

    @Test
    fun restartOnSameEndpointAndAccountPreservesHistoryPendingClearAndCursor() {
        val endpointUrl = "wss://broker.example/v1/ws"
        val endpointId = AndroidConnectConfig.endpointId(endpointUrl)
        val ownerBeforeRestart = encodeBrokerOwnerId(endpointId, endpointUrl)
        val ownerAfterRestart = encodeBrokerOwnerId(endpointId, endpointUrl)
        assertEquals(ownerBeforeRestart, ownerAfterRestart)
        assertTrue(ownerBeforeRestart.startsWith("v2."))

        val backend = FakeBackend()
        backend.meta["prefs_account_id"] = "A"
        backend.meta[PREFS_BROKER_OWNER_ID_KEY] = ownerBeforeRestart
        backend.meta["data_generation"] = "4"
        backend.history = mutableListOf("A-history")
        val first = FakeSessionStore(backend)
        first.seedPendingClear("A", ownerBeforeRestart, 2L)
        assertTrue(first.commitAnalyticsCursorForSession("A", ownerBeforeRestart, 4L, "10|e1") { true })
        val metaBeforeRestart = LinkedHashMap(backend.meta)

        val broker = FakeBroker()
        val sessionBefore = FakeSession(broker, accountId = "A", brokerOwnerId = ownerBeforeRestart)
        assertFalse(
            first.setAccountIdForSession("A", ownerBeforeRestart, { sessionBefore.isCurrent() }) { it() },
            "same durable endpoint owner is not a broker switch",
        )
        assertEquals(metaBeforeRestart, backend.meta)
        assertEquals(listOf("A-history"), backend.history)

        // Process restart: a new binding/store sees the same stable endpoint owner.
        val restarted = FakeSessionStore(backend)
        val sessionAfter = FakeSession(broker, accountId = "A", brokerOwnerId = ownerAfterRestart)
        assertFalse(restarted.setAccountIdForSession("A", ownerAfterRestart, { sessionAfter.isCurrent() }) { it() })
        assertEquals(metaBeforeRestart, backend.meta)
        assertEquals(listOf("A-history"), backend.history)
        assertEquals(2L, restarted.pendingClearEpochForSession("A", ownerAfterRestart) { true })
        assertEquals("10|e1", restarted.analyticsCursorForSession("A", ownerAfterRestart) { true })
    }

    @Test
    fun ownershipTransitionClearsCursorAtomicallyAndReplacementUploadsAllEligibleEvents() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        store.backend.meta["data_generation"] = "1"
        store.events += analyticsEvent("a-event", 10L)
        val prefs = MapPrefs()
        val broker = FakeBroker()
        val sessionA = FakeSession(broker, "A")
        coordinator(store, prefs).uploadAnalyticsOnce(sessionA, flushTelemetry = { true })
        assertEquals("10|a-event", store.analyticsCursorForSession("A", sessionA.brokerOwnerId) { true })
        // Simulate the old unscoped preference cursor left behind by a previously interrupted build.
        prefs.put(ANALYTICS_UPLOAD_CURSOR_KEY, "99|previous-owner-event")

        // Ownership commit transitions A -> B. No separate cursor write is needed or allowed to interleave with it.
        val sessionB = FakeSession(broker, "B")
        assertTrue(store.setAccountIdForSession("B", sessionB.brokerOwnerId, { sessionB.isCurrent() }) { it() })
        assertEquals(null, store.analyticsCursorForSession("B", sessionB.brokerOwnerId) { true })
        assertEquals(null, store.analyticsCursorForSession("A", sessionA.brokerOwnerId) { true })
        // Process death can happen here; recovery constructs a fresh coordinator/store state over the same backend.
        val recovered = FakeSessionStore(store.backend)
        recovered.events += analyticsEvent("b-early", 5L)
        recovered.events += analyticsEvent("b-late", 25L)
        val uploaded = mutableListOf<String>()
        sessionB.onUploadAnalytics = { _, events ->
            uploaded += events.map { it.toString() }
            events.size
        }
        coordinator(recovered, prefs).uploadAnalyticsOnce(sessionB, flushTelemetry = { true })
        assertEquals(2, uploaded.size)
        assertTrue(uploaded.any { "b-early" in it })
        assertTrue(uploaded.any { "b-late" in it })
        assertTrue(uploaded.none { "a-event" in it })
        assertEquals("25|b-late", recovered.analyticsCursorForSession("B", sessionB.brokerOwnerId) { true })
        assertEquals(null, prefs.get(ANALYTICS_UPLOAD_CURSOR_KEY), "legacy preference cursor is discarded")
    }

    @Test
    fun analyticsCursorAdvancementValidatesGenerationInsideFinalStoreLock() {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        store.backend.meta["data_generation"] = "1"
        store.backend.beforeCommit = { store.backend.meta["data_generation"] = "2" }
        assertFalse(
            store.commitAnalyticsCursorForSession("A", "broker-A", 1L, "10|stale") { true },
            "generation change before commit must reject cursor advancement",
        )
        store.backend.beforeCommit = null
        assertEquals(null, store.analyticsCursorForSession("A", "broker-A") { true })
        assertEquals("1", store.backend.meta["data_generation"])

        assertTrue(store.commitAnalyticsCursorForSession("A", "broker-A", 1L, "10|e1") { true })
        val outcome = store.eraseHistory("A", "broker-A") { true }
        assertTrue(outcome is EraseOutcome.Owned)
        assertEquals("2", store.backend.meta["data_generation"])
        assertEquals(null, store.analyticsCursorForSession("A", "broker-A") { true })
        assertFalse(store.commitAnalyticsCursorForSession("A", "broker-A", 1L, "10|e1") { true })
        assertEquals(null, store.analyticsCursorForSession("A", "broker-A") { true })
        assertTrue(store.commitAnalyticsCursorForSession("A", "broker-A", 2L, "30|e2") { true })
        assertEquals("30|e2", store.analyticsCursorForSession("A", "broker-A") { true })
        // Even a stale hand-written cursor row scoped to the wrong generation cannot skip replacement events.
        store.backend.meta["data_generation"] = "3"
        store.backend.meta[PREFS_ANALYTICS_CURSOR_KEY] = "30|e2"
        store.backend.meta[PREFS_ANALYTICS_CURSOR_ACCOUNT_KEY] = "A"
        store.backend.meta[PREFS_ANALYTICS_CURSOR_BROKER_KEY] = "broker-A"
        store.backend.meta[PREFS_ANALYTICS_CURSOR_GENERATION_KEY] = "2"
        assertEquals(null, store.analyticsCursorForSession("A", "broker-A") { true })
    }


    private class CapturedOfflineOwner(
        override val ownerAccountId: String?,
        override val ownerBrokerOwnerId: String?,
        override val ownerLinked: Boolean,
    ) : HistoryEraseOwner {
        override val session: PrefsSyncSession? = null
        override fun isCurrent(): Boolean = true
        override fun <T> withOwnership(block: () -> T): T = block()
    }

    @Test
    fun offlineLinkedAccountAErasePreservesBOwnedHistoryCursorAndServerPrefs() {
        val store = FakeSessionStore()
        store.seedAccount("B", "B-history")
        store.backend.meta["data_generation"] = "2"
        store.backend.meta["prefs_remote_state"] = "{\"server\":\"prefs-B\"}"
        store.backend.meta["prefs_state_rev"] = "7"
        assertTrue(store.commitAnalyticsCursorForSession("B", "broker-B", 2L, "10|b-event") { true })
        val metaB = LinkedHashMap(store.backend.meta)
        val captured = capturedHistoryEraseIdentity(
            linked = true,
            uiAccountId = "A",
            endpointId = "endpoint-A",
            endpointUrl = "wss://broker-a.example/v1/ws",
        )
        assertTrue(captured.linked)
        assertEquals("A", captured.accountId)
        assertEquals(
            encodeBrokerOwnerId("endpoint-A", "wss://broker-a.example/v1/ws"),
            captured.brokerOwnerId,
        )
        val serverCalls = mutableListOf<Pair<String, Long>>()
        val coordinator = HistoryEraseCoordinator(
            flushTelemetry = { true },
            eraseLocal = { owner, guard ->
                store.eraseHistoryLinked(
                    owner.ownerAccountId,
                    owner.ownerBrokerOwnerId,
                    guard,
                    sessionLinked = owner.ownerLinked,
                )
            },
            clearServerAnalytics = { session, epoch -> serverCalls += session.accountId to epoch },
        )

        assertFalse(
            coordinator.execute(
                HistoryEraseRequest(
                    CapturedOfflineOwner(
                        captured.accountId,
                        captured.brokerOwnerId,
                        captured.linked,
                    ),
                ),
            ),
            "offline linked A must not erase B-owned durable history",
        )
        assertEquals(listOf("B-history"), store.backend.history)
        assertEquals(metaB, store.backend.meta)
        assertEquals("2", store.backend.meta["data_generation"])
        assertEquals("B", store.backend.meta["prefs_account_id"])
        assertTrue(serverCalls.isEmpty())
    }

    @Test
    fun offlineLinkedMatchingOwnerEraseKeepsPendingObligationsAcrossRestartAndReplays() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("B", "B-history")
        store.backend.meta["data_generation"] = "2"
        assertTrue(store.commitAnalyticsCursorForSession("B", "broker-B", 2L, "10|b-event") { true })
        val serverCalls = mutableListOf<Pair<String, Long>>()
        val coordinator = HistoryEraseCoordinator(
            flushTelemetry = { true },
            eraseLocal = { owner, guard ->
                store.eraseHistoryLinked(
                    owner.ownerAccountId,
                    owner.ownerBrokerOwnerId,
                    guard,
                    sessionLinked = owner.ownerLinked,
                )
            },
            clearServerAnalytics = { session, epoch -> serverCalls += session.accountId to epoch },
        )

        assertTrue(
            coordinator.execute(
                HistoryEraseRequest(CapturedOfflineOwner("B", "broker-B", ownerLinked = true)),
            ),
        )
        assertTrue(store.backend.history.isEmpty())
        assertEquals("3", store.backend.meta["data_generation"])
        assertEquals(1L, store.pendingClearEpochForSession("B", "broker-B") { true })
        assertEquals(1L, store.pendingAnalyticsClearEpochForSession("B", "broker-B") { true })
        assertEquals("B", store.backend.meta[PREFS_PENDING_CLEAR_OWNER_ACCOUNT_KEY])
        assertEquals("broker-B", store.backend.meta[PREFS_PENDING_CLEAR_OWNER_BROKER_KEY])
        assertEquals("B", store.backend.meta[PREFS_PENDING_ANALYTICS_CLEAR_OWNER_ACCOUNT_KEY])
        assertEquals("broker-B", store.backend.meta[PREFS_PENDING_ANALYTICS_CLEAR_OWNER_BROKER_KEY])
        assertTrue(serverCalls.isEmpty(), "offline owner cannot run server clears yet")

        // Process restart: both owner-scoped obligations survive and replay once B is online.
        val restarted = FakeSessionStore(store.backend)
        assertEquals(1L, restarted.pendingClearEpochForSession("B", "broker-B") { true })
        assertEquals(1L, restarted.pendingAnalyticsClearEpochForSession("B", "broker-B") { true })
        val broker = FakeBroker()
        val sessionB = FakeSession(broker, "B")
        coordinator(restarted).syncPrefsOnce(sessionB)
        assertEquals(listOf("B:analytics.clear", "B:prefs.clear"), broker.calls)
        assertEquals(0L, restarted.pendingClearEpochForSession("B", "broker-B") { true })
        assertEquals(0L, restarted.pendingAnalyticsClearEpochForSession("B", "broker-B") { true })
        assertEquals(0L, restarted.pendingAnalyticsClearEpochForSession("A", "broker-A") { true })
    }

    @Test
    fun telemetryAndMoodOriginAMismatchOverBOwnedSqliteAreRejected() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("B", "B-history")
        store.backend.meta["data_generation"] = "1"
        store.events += analyticsEvent("b-event", 5L)
        val executor = Executors.newSingleThreadExecutor()
        val writer = TelemetryQueueWriter(store, executor) { TelemetryOrigin.Linked("A", "broker-A") }
        writer.enqueue(analyticsEvent("a-search-event", 10L))
        executor.shutdown()
        assertTrue(executor.awaitTermination(5, TimeUnit.SECONDS))

        // A is authenticated live over B-owned SQLite before preference synchronization.
        val acceptance = store.captureTelemetryAcceptance(TelemetryOrigin.Linked("A", "broker-A"))
        assertFalse(
            store.recordMoodImpressionIfAccepted("s1", "relax", 1, 20L, acceptance),
            "A-origin mood impression must not enter B-owned preference history",
        )
        assertTrue(store.moodImpressions.isEmpty())
        assertEquals(listOf("b-event"), store.events.map { it.eventId })

        // A signs out and B returns before durable ownership ever switched: B uploads only its own activity.
        val broker = FakeBroker()
        val sessionB = FakeSession(broker, "B")
        val uploaded = mutableListOf<String>()
        sessionB.onUploadAnalytics = { _, events ->
            uploaded += events.map { it.toString() }
            events.size
        }
        coordinator(store).uploadAnalyticsOnce(sessionB, flushTelemetry = { true })
        assertEquals(listOf("B:analytics"), broker.calls)
        assertEquals(1, uploaded.size)
        assertTrue(uploaded.none { "a-search-event" in it })
        assertTrue(uploaded.any { "b-event" in it })
        val bucket = store.buildLocalPreferenceBucketForSession(
            1_000L,
            "device-B",
            "B",
            "broker-B",
        ) { true }
        assertTrue(bucket?.impressions?.isEmpty() == true, "B preference bucket must not contain A impressions")
    }

    @Test
    fun queuedMoodImpressionCapturedBeforeOwnershipTransitionIsRejected() {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        val acceptance = store.captureTelemetryAcceptance(TelemetryOrigin.Linked("A", "broker-A"))
        val sessionB = FakeSession(FakeBroker(), "B")
        assertTrue(store.setAccountIdForSession("B", sessionB.brokerOwnerId, { sessionB.isCurrent() }) { it() })
        store.seedHistory("B-history")
        assertFalse(
            store.recordMoodImpressionIfAccepted("s2", "focus", 1, 20L, acceptance),
            "queued A impression must not enter B history after ownership transition",
        )
        assertTrue(store.moodImpressions.isEmpty())
        assertEquals(listOf("B-history"), store.backend.history)
    }

    @Test
    fun analyticsClearFailureRetainsAnalyticsObligationWhilePrefsClearAcknowledgesSeparately() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("A", "A-history")
        store.backend.meta["data_generation"] = "1"
        val outcome = store.eraseHistory("A", "broker-A") { true }
        assertTrue(outcome is EraseOutcome.Owned)
        val epoch = (outcome as EraseOutcome.Owned).pendingClearEpoch
        assertEquals(epoch, store.pendingClearEpochForSession("A", "broker-A") { true })
        assertEquals(epoch, store.pendingAnalyticsClearEpochForSession("A", "broker-A") { true })

        val broker = FakeBroker()
        val sessionA = FakeSession(broker, "A")
        sessionA.onClearAnalytics = { throw IllegalStateException("analytics clear unavailable") }
        sessionA.onClearPrefs = { _, e -> FakeSession.clearedReply(e, stateRev = 4L) }
        coordinator(store).clearServerAnalytics(sessionA, epoch)

        assertEquals(listOf("A:analytics.clear", "A:prefs.clear"), broker.calls)
        assertEquals(0, store.analyticsConfirmCalls)
        assertEquals(1, store.confirmCalls)
        assertEquals(0L, store.pendingClearEpochForSession("A", "broker-A") { true })
        assertEquals(epoch, store.pendingAnalyticsClearEpochForSession("A", "broker-A") { true })
        assertEquals("4", store.backend.meta["prefs_state_rev"])

        // Restart: analytics deletion obligation remains and retries; preference obligation is already cleared.
        val restarted = FakeSessionStore(store.backend)
        val broker2 = FakeBroker()
        val sessionA2 = FakeSession(broker2, "A")
        var analyticsAttempts = 0
        sessionA2.onClearAnalytics = { analyticsAttempts++ }
        coordinator(restarted).syncPrefsOnce(sessionA2)
        assertEquals(1, analyticsAttempts)
        assertEquals(1, restarted.analyticsConfirmCalls)
        assertEquals(0L, restarted.pendingAnalyticsClearEpochForSession("A", "broker-A") { true })
        assertEquals(0L, restarted.pendingClearEpochForSession("A", "broker-A") { true })
        assertTrue(broker2.calls.contains("A:analytics.clear"))
        assertTrue(broker2.calls.none { it == "A:prefs.clear" }, "pref obligation must not replay: ${broker2.calls}")
    }

    @Test
    fun uploadSuspendedBeforeAdmissionCannotTransmitStaleBatchAfterServerErasure() = runBlocking {
        val store = FakeSessionStore()
        store.seedAccount("B", "B-history")
        store.backend.meta["data_generation"] = "1"
        store.events += analyticsEvent("b-stale", 10L)
        val broker = FakeBroker()
        val sessionB = FakeSession(broker, "B")
        val uploadedEvents = mutableListOf<String>()
        sessionB.onUploadAnalytics = { _, events ->
            uploadedEvents += events.map { it.toString() }
            events.size
        }
        val uploadSuspended = CompletableDeferred<Unit>()
        val releaseUpload = CompletableDeferred<Unit>()
        val gate = Mutex()
        val coordinator = coordinator(store, gate = gate) {
            uploadSuspended.complete(Unit)
            releaseUpload.await()
        }
        val uploadJob = async(Dispatchers.Default) {
            coordinator.uploadAnalyticsOnce(sessionB, flushTelemetry = { true })
        }
        withTimeout(5_000) { uploadSuspended.await() }

        // Erasure and its server clears complete while the upload is still before RPC admission.
        val outcome = store.eraseHistory("B", "broker-B") { true }
        assertTrue(outcome is EraseOutcome.Owned)
        coordinator.clearServerAnalytics(sessionB, (outcome as EraseOutcome.Owned).pendingClearEpoch)
        assertEquals(listOf("B:analytics.clear", "B:prefs.clear"), broker.calls)
        assertEquals(0L, store.pendingAnalyticsClearEpochForSession("B", "broker-B") { true })
        assertEquals(0L, store.pendingClearEpochForSession("B", "broker-B") { true })

        releaseUpload.complete(Unit)
        withTimeout(5_000) { uploadJob.await() }

        assertTrue(uploadedEvents.isEmpty(), "pre-erasure batch must not transmit after server clear")
        assertEquals(listOf("B:analytics.clear", "B:prefs.clear"), broker.calls)
        assertTrue(store.events.isEmpty())
        assertEquals(null, store.analyticsCursorForSession("B", "broker-B") { true })
    }

    @Test
    fun ownerOnlySignOutMarkerCountsAsPendingAndSuppressesLegacyConnectMigrationGate() {
        val prefs = MapPrefs()
        val scopedKey = "$CONNECT_SIGNOUT_PENDING_KEY_PREFIX.0123456789abcdef0123456789abcdef"
        assertFalse(connectSignOutPendingPresent(prefs, scopedKey))
        assertFalse(connectSignOutPendingPresent(prefs, CONNECT_SIGNOUT_PENDING_KEY_PREFIX))

        // An interrupted owner-only write (no "1" marker) must still fail closed for migration.
        prefs.put("$scopedKey.owner", "v1:none:0")
        assertTrue(
            connectSignOutPendingPresent(prefs, scopedKey),
            "scoped owner-only marker must suppress legacy credential migration",
        )
        prefs.put("$scopedKey.owner", null)
        assertFalse(connectSignOutPendingPresent(prefs, scopedKey))

        prefs.put("$scopedKey", "1")
        assertTrue(connectSignOutPendingPresent(prefs, scopedKey))
        prefs.put("$scopedKey", null)
        assertFalse(connectSignOutPendingPresent(prefs, scopedKey))

        prefs.put("${CONNECT_SIGNOUT_PENDING_KEY_PREFIX}.owner", "v1:none:0")
        assertTrue(
            connectSignOutPendingPresent(prefs, CONNECT_SIGNOUT_PENDING_KEY_PREFIX),
            "legacy global owner-only marker must also suppress migration",
        )
    }
}
