package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.ChoiceOrigin
import win.milmanart.xmusic.personalization.ChoiceRecord
import win.milmanart.xmusic.personalization.ChoiceSource
import win.milmanart.xmusic.personalization.MoodSource
import win.milmanart.xmusic.personalization.QualificationStatus
import win.milmanart.xmusic.personalization.ThemeClass
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopSyncRaceTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-sync-race-")

    private fun deleteRecursively(dir: Path) {
        if (!Files.exists(dir)) return
        Files.walk(dir).use { s -> s.sorted(Comparator.reverseOrder()).forEach { runCatching { Files.deleteIfExists(it) } } }
    }

    private suspend fun awaitTrue(timeoutMs: Long = 6_000, condition: () -> Boolean): Boolean {
        val deadline = System.nanoTime() + timeoutMs * 1_000_000L
        while (System.nanoTime() < deadline) {
            if (runCatching { condition() }.getOrDefault(false)) return true
            delay(20)
        }
        return runCatching { condition() }.getOrDefault(false)
    }

    private suspend fun <T> awaitWithTimeout(deferred: kotlinx.coroutines.Deferred<T>, timeoutMs: Long = 6_000): T =
        withTimeout(timeoutMs) { deferred.await() }

    private fun event(id: String, ts: Long, payload: String? = null) = AnalyticsEvent(
        eventId = id,
        sessionId = "s1",
        createdUtcMs = ts,
        type = "play",
        payloadJson = payload,
    )

    private fun choice(id: String, ts: Long, mood: String? = "focus") = ChoiceRecord(
        choiceId = id,
        sessionId = "s-$id",
        playbackSessionId = "p-$id",
        playbackEpoch = 1L,
        snapshotId = null,
        createdUtcMs = ts,
        origin = ChoiceOrigin.PHONE_LOCAL,
        source = ChoiceSource.HOME_CHIP,
        trackId = "t-$id",
        playlistId = "pl-1",
        candidateId = "cand-$id",
        moodCategoryId = mood,
        qualificationStatus = QualificationStatus.QUALIFIED,
        qualifiedUtcMs = ts,
        effectiveWeight = 1.0,
        resolvedTheme = ThemeClass.ENERGY,
        moodSource = MoodSource.CURATED,
    )

    private suspend fun openHarness(
        dir: Path,
        prefs: FilePrefs,
        broker: DesktopTestBroker,
        endpointId: String,
        start: Boolean = true,
    ): Pair<DesktopPersonalizationService, DesktopConnectSession> {
        val config = DesktopConnectConfig.Configured(broker.url(), endpointId)
        val session = createDesktopConnectSession(
            config = config,
            profileDir = dir,
            prefs = prefs,
            version = "test",
            capsProvider = { desktopDeviceCaps(false) },
            attach = {},
            secretsFactory = { _, _ -> InMemorySecretStore() },
        )
        val svc = DesktopPersonalizationService(dir, prefs) { session.client }
        svc.configureEndpoint(config.endpointId)
        svc.attachSession(session.client)
        if (start) svc.start()
        return svc to session
    }

    private suspend fun pairAndBind(
        svc: DesktopPersonalizationService,
        client: win.milmanart.xmusic.connect.ConnectClient,
        timeoutMs: Long = 6_000,
    ): win.milmanart.xmusic.connect.ConnectClient.SyncSession {
        assertTrue(client.pair("123456").isSuccess, "pair must succeed")
        assertTrue(
            awaitTrue(timeoutMs) { client.syncSession.value != null && svc.status.value.bound },
            "ticket must bind: ui=${client.ui.value} status=${svc.status.value}",
        )
        return assertNotNull(client.syncSession.value)
    }

    private fun remoteState(epoch: Long, rev: Long, devices: JsonObject = buildJsonObject {}): JsonObject =
        buildJsonObject {
            put("t", "prefs.state")
            put("schema_version", 1)
            put("erase_epoch", epoch)
            put("state_rev", rev)
            put("devices", devices)
        }

    private fun bucket(seq: Long, epoch: Long, mood: String = "relax", weight: Double = 0.8): JsonObject =
        buildJsonObject {
            put("schema_version", 1)
            put("seq", seq)
            put("erase_epoch", epoch)
            put("device_kind", "mobile")
            put("ref_utc_ms", Platform.nowMs())
            put("global", buildJsonObject { put(mood, weight) })
            put("hours", buildJsonObject {})
            put("months", buildJsonObject {})
            put("impressions", buildJsonObject {})
        }

    @Test
    fun offlinePrefsTickThenPairBThenAnalyticsTickNeverSendsA() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val broker = DesktopTestBroker()
            var svcA: DesktopPersonalizationService? = null
            var sessionA: DesktopConnectSession? = null
            var svcB: DesktopPersonalizationService? = null
            var sessionB: DesktopConnectSession? = null
            try {
                val (s1, sess1) = openHarness(dir, prefs, broker, "ep-same")
                svcA = s1; sessionA = sess1
                val ticketA = pairAndBind(s1, sess1.client)
                val scopeA = assertNotNull(desktopScope("ep-same", ticketA.accountId, ticketA.deviceId))
                assertEquals(scopeA, s1.sqliteStore!!.activeScope())

                // Record A rows (event + mood choice) while connected.
                val now = Platform.nowMs()
                val genA = s1.dataGeneration()
                s1.store.saveChoice(choice("ch-a", now - 10_000L, "focus"), genA)
                s1.store.appendEvent(event("ev-a", now - 5_000L), genA)
                s1.awaitIdle()
                assertEquals(listOf("ev-a"), s1.sqliteStore!!.pendingRows(scopeA, 50).map { it.eventId })
                assertTrue(s1.sqliteStore!!.buildUploadBucket(now, ticketA.deviceId, scopeA).global.getOrElse("focus") { 0.0 } > 0.0)
                assertEquals(0, broker.analyticsBatches.get())

                // Shutdown A offline without uploading: rows + scope persist durably.
                assertTrue(s1.closeAndDrain())
                sess1.close()
                svcA = null; sessionA = null

                // Restart offline (unlinked client) and run the 15s prefs tick path: nothing may be sent or purged.
                val (s2, sess2) = openHarness(dir, prefs, broker, "ep-same")
                svcB = s2; sessionB = sess2
                assertEquals(scopeA, s2.sqliteStore!!.activeScope())
                assertEquals(listOf("ev-a"), s2.sqliteStore!!.pendingRows(scopeA, 50).map { it.eventId })
                assertTrue(s2.sqliteStore!!.buildUploadBucket(Platform.nowMs(), "me", scopeA).global.getOrElse("focus") { 0.0 } > 0.0)
                s2.syncPrefsOnce()
                assertEquals(0, broker.prefsGetCount.get())
                assertEquals(0, broker.prefsPutCount.get())
                assertEquals(0, broker.prefsClearCount.get())
                assertEquals(0, broker.analyticsBatches.get())
                assertEquals(scopeA, s2.sqliteStore!!.activeScope(), "unlinked 15s tick must not rebind or purge")

                // Pair B (different account/device on the same endpoint). The bind purges old-scope local rows.
                broker.nextIdentity("a2", "me-b")
                val ticketB = pairAndBind(s2, sess2.client)
                val scopeB = assertNotNull(desktopScope("ep-same", ticketB.accountId, ticketB.deviceId))
                assertTrue(scopeB != scopeA)
                assertEquals(scopeB, s2.sqliteStore!!.activeScope())
                assertTrue(s2.store.allEvents().none { it.eventId == "ev-a" }, "old-scope rows must not survive bind B")
                assertTrue(s2.store.recentChoices().none { it.choiceId == "ch-a" })

                // Add a B sentinel and invoke the 25s upload path before any normal B prefs tick.
                s2.store.appendEvent(event("ev-b", Platform.nowMs()), s2.dataGeneration())
                s2.uploadAnalyticsOnce()
                assertEquals(listOf("ev-b"), broker.receivedIds("a2", "me-b"), "only B sentinel may be uploaded")
                assertTrue(broker.receivedIds("a1", "me").isEmpty(), "no A row may reach broker under A or B")
                assertTrue(broker.receivedIds("a2", "me-b").none { it == "ev-a" })
                assertTrue(s2.closeAndDrain())
            } finally {
                runCatching { svcA?.closeAndDrain() }
                runCatching { sessionA?.close() }
                runCatching { svcB?.closeAndDrain() }
                runCatching { sessionB?.close() }
                runCatching { broker.close() }
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun sameIdsDifferentBrokerAndNewDeviceCannotInheritCursor() = runBlocking<Unit> {
        val dir = tempDir()
        val broker1 = DesktopTestBroker()
        val broker2 = DesktopTestBroker()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            // Phase 1: endpoint one, account a1 / device me uploads events and advances its own cursor.
            val (s1, sess1) = openHarness(dir, prefs, broker1, "ep-one")
            try {
                val t1 = pairAndBind(s1, sess1.client)
                val scope1 = assertNotNull(desktopScope("ep-one", t1.accountId, t1.deviceId))
                val now = Platform.nowMs()
                s1.store.appendEvent(event("ev-one-a", now), s1.dataGeneration())
                s1.store.appendEvent(event("ev-one-b", now + 1), s1.dataGeneration())
                s1.uploadAnalyticsOnce()
                assertEquals(listOf("ev-one-a", "ev-one-b"), broker1.receivedIds("a1", "me"))
                val cursor1 = s1.sqliteStore!!.cursor(scope1)
                assertTrue(cursor1 > 0L)
                assertTrue(s1.sqliteStore!!.pendingRows(scope1, 50).isEmpty())
            } finally {
                assertTrue(s1.closeAndDrain())
                sess1.close()
            }
            val receivedBroker1 = broker1.receivedIds("a1", "me")

            // Phase 2: another endpoint (same account/device ids) must start with cursor 0 and not inherit.
            val (s2, sess2) = openHarness(dir, prefs, broker2, "ep-two")
            try {
                val t2 = pairAndBind(s2, sess2.client)
                val scope2 = assertNotNull(desktopScope("ep-two", t2.accountId, t2.deviceId))
                assertEquals("a1", t2.accountId)
                assertEquals("me", t2.deviceId)
                assertEquals(scope2, s2.sqliteStore!!.activeScope())
                assertEquals(0L, s2.sqliteStore!!.cursor(scope2), "new endpoint scope has its own cursor")
                assertTrue(s2.sqliteStore!!.pendingRows(scope2, 50).isEmpty())
                s2.store.appendEvent(event("ev-two-a", Platform.nowMs()), s2.dataGeneration())
                s2.uploadAnalyticsOnce()
                assertEquals(listOf("ev-two-a"), broker2.receivedIds("a1", "me"), "old endpoint events must never be sent here")
                assertTrue(s2.sqliteStore!!.cursor(scope2) > 0L)
                // Old scope cursor is gone (scope replaced) and cannot leak into the new scope.
                assertTrue(s2.store.allEvents().none { it.eventId == "ev-one-a" })
            } finally {
                assertTrue(s2.closeAndDrain())
                sess2.close()
            }
            assertEquals(receivedBroker1, broker1.receivedIds("a1", "me"), "broker one never sees endpoint two events")

            // Phase 3: same endpoint two with a new device (a1/me2) must also start at cursor 0.
            broker2.nextIdentity("a1", "me2")
            val (s3, sess3) = openHarness(dir, prefs, broker2, "ep-two")
            try {
                val t3 = pairAndBind(s3, sess3.client)
                assertEquals("me2", t3.deviceId)
                val scope3 = assertNotNull(desktopScope("ep-two", t3.accountId, t3.deviceId))
                assertEquals(scope3, s3.sqliteStore!!.activeScope())
                assertEquals(0L, s3.sqliteStore!!.cursor(scope3), "new device scope must not inherit another device's cursor")
                s3.store.appendEvent(event("ev-two-me2", Platform.nowMs()), s3.dataGeneration())
                s3.uploadAnalyticsOnce()
                assertEquals(listOf("ev-two-me2"), broker2.receivedIds("a1", "me2"))
                assertTrue(broker2.receivedIds("a1", "me").none { it == "ev-two-me2" })
                assertTrue(broker2.receivedIds("a1", "me").contains("ev-two-a"))
            } finally {
                assertTrue(s3.closeAndDrain())
                sess3.close()
            }
        } finally {
            runCatching { broker1.close() }
            runCatching { broker2.close() }
            deleteRecursively(dir)
        }
    }

    @Test
    fun oldSessionReplyCannotBindOrAdvanceNewScope() = runBlocking<Unit> {
        val dir = tempDir()
        val broker = DesktopTestBroker()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val (svc, session) = openHarness(dir, prefs, broker, "ep-race")
            val hookEntered = CompletableDeferred<Unit>()
            val hookRelease = CompletableDeferred<Unit>()
            try {
                val ticketA = pairAndBind(svc, session.client)
                val scopeA = assertNotNull(desktopScope("ep-race", ticketA.accountId, ticketA.deviceId))
                svc.store.appendEvent(event("ev-a", Platform.nowMs()), svc.dataGeneration())

                // Gate the broker's reply to the old session's in-flight analytics batch.
                broker.beforeReply("analytics") {
                    runBlocking {
                        hookEntered.complete(Unit)
                        hookRelease.await()
                    }
                }
                val uploadJob = async(Dispatchers.Default) { svc.uploadAnalyticsOnce() }
                assertTrue(awaitTrue(5_000) { hookEntered.isCompleted }, "analytics request must reach the gate")
                assertEquals(listOf("ev-a"), broker.receivedIds("a1", "me"))

                // Reconnect as a new account/device while the old server-side reply is still gated.
                broker.nextIdentity("a2", "me-b")
                broker.disconnectAll()
                val ticketB = pairAndBind(svc, session.client)
                val scopeB = assertNotNull(desktopScope("ep-race", ticketB.accountId, ticketB.deviceId))
                assertTrue(scopeB != scopeA)
                assertEquals(scopeB, svc.sqliteStore!!.activeScope())
                assertEquals(0L, svc.sqliteStore!!.cursor(scopeB))
                assertTrue(svc.store.allEvents().none { it.eventId == "ev-a" }, "old scope rows purged on bind B")

                // Release the old reply; the old upload must be discarded and never advance B.
                hookRelease.complete(Unit)
                awaitWithTimeout(uploadJob, 6_000)
                svc.awaitIdle()
                assertEquals(scopeB, svc.sqliteStore!!.activeScope(), "late reply must not rebind old scope")
                assertEquals(0L, svc.sqliteStore!!.cursor(scopeB), "late reply must not advance new cursor")
                assertTrue(broker.receivedIds("a2", "me-b").isEmpty(), "late old reply must not deliver old payload to B")

                // New scope B works normally afterwards.
                svc.store.appendEvent(event("ev-b", Platform.nowMs()), svc.dataGeneration())
                svc.uploadAnalyticsOnce()
                assertEquals(listOf("ev-b"), broker.receivedIds("a2", "me-b"))
                assertEquals(listOf("ev-a"), broker.receivedIds("a1", "me"))
                assertTrue(svc.sqliteStore!!.cursor(scopeB) > 0L)
                assertEquals(scopeB, svc.sqliteStore!!.activeScope())
            } finally {
                hookRelease.complete(Unit)
                runCatching { svc.closeAndDrain() }
                runCatching { session.close() }
            }
        } finally {
            runCatching { broker.close() }
            deleteRecursively(dir)
        }
    }

    @Test
    fun offlineEraseRetriesBothAfterRestartWithHistoryOff() = runBlocking<Unit> {
        val dir = tempDir()
        val broker = DesktopTestBroker()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            var gen: Long
            var scope: String
            var svc1: DesktopPersonalizationService? = null
            var sess1: DesktopConnectSession? = null
            var svc2: DesktopPersonalizationService? = null
            var sess2: DesktopConnectSession? = null
            try {
                val (s1, se1) = openHarness(dir, prefs, broker, "ep-erase")
                svc1 = s1; sess1 = se1
                val t1 = pairAndBind(s1, se1.client)
                scope = assertNotNull(desktopScope("ep-erase", t1.accountId, t1.deviceId))
                s1.store.appendEvent(event("ev-before-erase", Platform.nowMs()), s1.dataGeneration())
                s1.uploadAnalyticsOnce()
                assertEquals(listOf("ev-before-erase"), broker.receivedIds(t1.accountId, t1.deviceId))
                assertTrue(broker.analyticsBatches.get() >= 1)

                // Persist opt-out, go offline and erase locally: both deletion intents must be durable.
                assertTrue(s1.requestHistory(false).await().getOrThrow().not())
                assertFalse(s1.status.value.enabled)
                se1.close() // offline: no ticket available for RPC
                assertTrue(awaitTrue(4_000) { s1.status.value.bound.not() })
                gen = s1.requestErase().await().getOrThrow()
                val pending = assertNotNull(s1.sqliteStore!!.pending(scope))
                assertTrue(pending.analyticsPending)
                assertTrue(pending.prefsTarget > 0L)
                assertTrue(s1.status.value.pending)
                assertEquals(gen, pending.eraseGen)
                val clearsBefore = broker.analyticsClears.get()
                val prefsClearsBefore = broker.prefsClearCount.get()
                assertTrue(s1.closeAndDrain())
                svc1 = null; sess1 = null
                // Broker saw no clear while offline.
                assertEquals(clearsBefore, broker.analyticsClears.get())
                assertEquals(prefsClearsBefore, broker.prefsClearCount.get())
            } finally {
                runCatching { svc1?.closeAndDrain() }
                runCatching { sess1?.close() }
            }

            // Restart with persisted history off; reconnect same identity and let the pending pass run.
            val (s2, se2) = openHarness(dir, prefs, broker, "ep-erase")
            svc2 = s2; sess2 = se2
            try {
                assertTrue(s2.isPersistent)
                assertFalse(s2.historyEnabled(), "persisted opt-out survives restart")
                assertFalse(s2.status.value.enabled)
                assertEquals(scope, s2.sqliteStore!!.activeScope())
                // Capture the trace before reconnecting: the service automatically runs the erase reconciler
                // when the session becomes ready, so it can complete before an explicit syncPrefsOnce() call.
                val traceBefore = broker.trace().size
                val t2 = pairAndBind(s2, se2.client)
                assertEquals(scope, assertNotNull(desktopScope("ep-erase", t2.accountId, t2.deviceId)))
                s2.syncPrefsOnce()
                assertTrue(
                    awaitTrue(4_000) { s2.sqliteStore!!.pending(scope) == null && s2.confirmedErase.value == gen },
                    "pending clear row must be reconciled while off",
                )
                assertFalse(s2.status.value.pending)
                assertEquals(gen, s2.confirmedErase.value)
                assertFalse(s2.historyEnabled(), "reconciliation must not turn history on")
                assertEquals(1, broker.analyticsClears.get(), "analytics clear once")
                assertEquals(1, broker.prefsClearCount.get(), "prefs clear once")
                assertTrue(broker.prefsGetCount.get() >= 1, "prefs reconciliation must read state first")
                val newTrace = broker.trace().drop(traceBefore)
                assertTrue("prefs.get" in newTrace, "trace=$newTrace")
                assertTrue(newTrace.indexOf("prefs.get") < newTrace.indexOf("prefs.clear"), "get must precede clear: $newTrace")
                assertTrue("analytics" !in newTrace, "no upload is allowed while off")
                assertTrue(broker.receivedIds(t2.accountId, t2.deviceId) == listOf("ev-before-erase"), "no upload after clear")
                assertTrue(s2.store.allEvents().isEmpty())
                assertTrue(s2.closeAndDrain())
            } finally {
                runCatching { svc2?.closeAndDrain() }
                runCatching { sess2?.close() }
            }
        } finally {
            runCatching { broker.close() }
            deleteRecursively(dir)
        }
    }

    @Test
    fun analyticsFailureLeavesOnlyAnalyticsPending() = runBlocking<Unit> {
        val dir = tempDir()
        val broker = DesktopTestBroker()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val (svc, session) = openHarness(dir, prefs, broker, "ep-analytics-fail")
            try {
                val ticket = pairAndBind(svc, session.client)
                val scope = assertNotNull(desktopScope("ep-analytics-fail", ticket.accountId, ticket.deviceId))
                broker.failNextAnalyticsClear()
                val gen = svc.eraseHistoryAndServer()
                val pending = assertNotNull(svc.sqliteStore!!.pending(scope))
                assertEquals(gen, pending.eraseGen)
                assertTrue(pending.analyticsPending, "failed analytics.clear must remain pending")
                assertEquals(0L, pending.prefsTarget, "prefs clear succeeded independently")
                assertTrue(svc.status.value.pending)
                assertNull(svc.confirmedErase.value)
                assertEquals(1, broker.analyticsClears.get())
                assertEquals(1, broker.prefsClearCount.get())
                assertTrue(svc.store.allEvents().isEmpty())

                // A later pass retries only analytics and confirms the erase.
                svc.uploadAnalyticsOnce()
                assertNull(svc.sqliteStore!!.pending(scope))
                assertFalse(svc.status.value.pending)
                assertEquals(gen, svc.confirmedErase.value)
                assertEquals(2, broker.analyticsClears.get())
                assertEquals(1, broker.prefsClearCount.get(), "prefs clear is not replayed")
                assertTrue(svc.closeAndDrain())
            } finally {
                runCatching { svc.closeAndDrain() }
                runCatching { session.close() }
            }
        } finally {
            runCatching { broker.close() }
            deleteRecursively(dir)
        }
    }

    @Test
    fun eraseWaitsForPriorBatchBeforeRemoteClear() = runBlocking<Unit> {
        val dir = tempDir()
        val broker = DesktopTestBroker()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val (svc, session) = openHarness(dir, prefs, broker, "ep-order")
            val gateEntered = CompletableDeferred<Unit>()
            val gateRelease = CompletableDeferred<Unit>()
            try {
                val ticket = pairAndBind(svc, session.client)
                val scope = assertNotNull(desktopScope("ep-order", ticket.accountId, ticket.deviceId))
                val now = Platform.nowMs()
                svc.store.appendEvent(event("ev-1", now), svc.dataGeneration())
                svc.store.appendEvent(event("ev-2", now + 1), svc.dataGeneration())
                broker.beforeReply("analytics") {
                    runBlocking {
                        gateEntered.complete(Unit)
                        gateRelease.await()
                    }
                }
                val uploadJob = async(Dispatchers.Default) { svc.uploadAnalyticsOnce() }
                assertTrue(awaitTrue(5_000) { gateEntered.isCompleted })

                // Commit local erase while the old analytics batch is still awaiting its reply.
                val eraseLocal = svc.requestErase()
                val newGen = awaitWithTimeout(eraseLocal, 5_000).getOrThrow()
                assertTrue(svc.status.value.pending)
                assertEquals(0, broker.analyticsClears.get(), "clear must not overtake the in-flight batch")

                gateRelease.complete(Unit)
                awaitWithTimeout(uploadJob, 6_000)
                assertTrue(
                    awaitTrue(6_000) { broker.analyticsClears.get() >= 1 && !svc.status.value.pending },
                    "erase pump must run clear after batch finishes: trace=${broker.trace()} status=${svc.status.value}",
                )
                val trace = broker.trace()
                val firstAnalytics = trace.indexOf("analytics")
                val clearIndex = trace.indexOf("analytics.clear")
                assertTrue(firstAnalytics >= 0 && clearIndex > firstAnalytics, "batch must precede clear: $trace")
                assertTrue(trace.drop(clearIndex + 1).none { it == "analytics" }, "no upload after clear: $trace")
                assertEquals(1, broker.prefsClearCount.get())
                assertNull(svc.sqliteStore!!.pending(scope))
                assertEquals(0L, svc.sqliteStore!!.cursor(scope), "stale batch reply must not advance cursor")
                assertEquals(newGen, svc.status.value.generation)
                assertTrue(svc.store.allEvents().isEmpty())
                assertTrue(svc.closeAndDrain())
            } finally {
                gateRelease.complete(Unit)
                runCatching { svc.closeAndDrain() }
                runCatching { session.close() }
            }
        } finally {
            runCatching { broker.close() }
            deleteRecursively(dir)
        }
    }

    @Test
    fun lostClearAckThenPeerWriteIsReconciledByGet() = runBlocking<Unit> {
        val dir = tempDir()
        val broker = DesktopTestBroker()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val (svc, session) = openHarness(dir, prefs, broker, "ep-lost-ack")
            try {
                val ticket = pairAndBind(svc, session.client)
                val scope = assertNotNull(desktopScope("ep-lost-ack", ticket.accountId, ticket.deviceId))
                broker.dropNextPrefsClearReply()
                val newGen = svc.requestErase().await().getOrThrow()
                assertTrue(
                    awaitTrue(5_000) { broker.prefsClearCount.get() == 1 },
                    "clear must have been applied by the broker",
                )
                assertTrue(svc.status.value.pending, "lost clear acknowledgement keeps prefs pending")
                assertEquals(newGen, svc.status.value.generation)
                assertNotNull(svc.sqliteStore!!.pending(scope))

                // Peer writes at the cleared epoch after the dropped acknowledgement.
                broker.peerPut("a1", "peer-1", bucket(seq = 1, epoch = 1))
                // Wait for reconnect/bind on the new ticket.
                assertTrue(
                    awaitTrue(6_000) {
                        val t = session.client.syncSession.value
                        t != null && t !== ticket && session.client.isCurrent(t) && svc.status.value.bound
                    },
                    "client must reconnect and bind",
                )
                val newTicket = assertNotNull(session.client.syncSession.value)
                // Race timer, clear/manual and push paths.
                coroutineScope {
                    val jobs = listOf(
                        async(Dispatchers.Default) { svc.syncPrefsOnce() },
                        async(Dispatchers.Default) { svc.syncPrefsOnce() },
                        async(Dispatchers.Default) { svc.uploadAnalyticsOnce() },
                        async(Dispatchers.Default) { svc.clearServerAnalytics() },
                        async(Dispatchers.Default) { svc.pushPrefsNow() },
                    )
                    jobs.forEach { it.await() }
                }
                // Also deliver a scoped push of the current peer state (races with the pass above).
                val peerBucket = bucket(seq = 1, epoch = 1)
                (session.client.onSessionPrefsState)?.invoke(
                    newTicket,
                    remoteState(1, 2, buildJsonObject { put("peer-1", peerBucket) }),
                )
                assertTrue(
                    awaitTrue(6_000) {
                        svc.sqliteStore!!.pending(scope) == null &&
                            svc.store.mergedPreferenceBuckets(Platform.nowMs(), newTicket.deviceId).containsKey("peer-1")
                    },
                    "peer state must be reconciled and retained: pending=${svc.sqliteStore!!.pending(scope)} merged=${svc.store.mergedPreferenceBuckets(Platform.nowMs(), newTicket.deviceId).keys}",
                )
                svc.awaitIdle()
                assertFalse(svc.status.value.pending)
                assertNull(svc.sqliteStore!!.pending(scope))
                assertEquals(newGen, svc.confirmedErase.value)
                assertEquals(1, broker.prefsClearCount.get(), "reconciliation must not replay prefs.clear")
                assertEquals(1, broker.analyticsClears.get())
                assertTrue(broker.prefsDevices.containsKey("peer-1"), "peer bucket survives clear: ${broker.prefsDevices}")
                val merged = svc.store.mergedPreferenceBuckets(Platform.nowMs(), newTicket.deviceId)
                assertTrue(merged.containsKey("peer-1"))
                assertTrue(merged["peer-1"]!!.global.getOrElse("relax") { 0.0 } > 0.0)
                assertEquals(0, broker.prefsPutCount.get(), "no redundant put after reconciliation")
                assertTrue(svc.closeAndDrain())
            } finally {
                runCatching { svc.closeAndDrain() }
                runCatching { session.close() }
            }
        } finally {
            runCatching { broker.close() }
            deleteRecursively(dir)
        }
    }

    @Test
    fun futureThenLateEventAndShortAckSurviveRestart() = runBlocking<Unit> {
        val dir = tempDir()
        val broker = DesktopTestBroker()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val now = Platform.nowMs()
            var accessToken: String? = null
            val (s1, se1) = openHarness(dir, prefs, broker, "ep-outbox")
            try {
                val t1 = pairAndBind(s1, se1.client)
                accessToken = t1.accountId
                val scope = assertNotNull(desktopScope("ep-outbox", t1.accountId, t1.deviceId))
                // Insertion order: future timestamp first, ordinary (lower) timestamp second.
                s1.store.appendEvent(event("ev-future", now + 5_000_000L), s1.dataGeneration())
                s1.store.appendEvent(event("ev-late", now + 1_000L), s1.dataGeneration())
                val rows = s1.sqliteStore!!.pendingRows(scope, 10)
                assertEquals(listOf("ev-future", "ev-late"), rows.map { it.eventId })

                broker.ackNextAnalytics(1) // short ack: batch has two events, broker acknowledges only the first
                s1.uploadAnalyticsOnce()
                assertEquals(listOf("ev-future", "ev-late"), broker.receivedIds(t1.accountId, t1.deviceId))
                val cursorAfterShort = s1.sqliteStore!!.cursor(scope)
                assertTrue(cursorAfterShort > 0L)
                assertEquals(listOf("ev-late"), s1.sqliteStore!!.pendingRows(scope, 10).map { it.eventId }, "short ack advances only the prefix")
                assertTrue(s1.closeAndDrain())
            } finally {
                runCatching { s1.closeAndDrain() }
                runCatching { se1.close() }
            }

            // Restart same profile/scope; cursor and remaining outbox survive.
            val (s2, se2) = openHarness(dir, prefs, broker, "ep-outbox")
            try {
                val t2 = pairAndBind(s2, se2.client)
                assertEquals(accessToken, t2.accountId)
                val scope = assertNotNull(desktopScope("ep-outbox", t2.accountId, t2.deviceId))
                assertEquals(scope, s2.sqliteStore!!.activeScope())
                assertTrue(s2.sqliteStore!!.cursor(scope) > 0L, "cursor survives restart")
                assertEquals(listOf("ev-late"), s2.sqliteStore!!.pendingRows(scope, 10).map { it.eventId })

                // Oversized head + invalid eventId/type are quarantined in place without skipping valid rows.
                s2.store.appendEvent(event("ev-oversize", now + 2_000L, payload = "x".repeat(150_000)), s2.dataGeneration())
                s2.store.appendEvent(event("ev-" + "b".repeat(90), now + 3_000L), s2.dataGeneration())
                s2.store.appendEvent(
                    AnalyticsEvent(eventId = "ev-badtype", sessionId = "s1", createdUtcMs = now + 4_000L, type = "t".repeat(81)),
                    s2.dataGeneration(),
                )
                s2.store.appendEvent(event("ev-after", now + 5_000L), s2.dataGeneration())

                s2.uploadAnalyticsOnce()
                val received = broker.receivedIds(t2.accountId, t2.deviceId)
                assertEquals(
                    listOf("ev-future", "ev-late", "ev-late", "ev-after"),
                    received,
                    "late event retried and valid row after malformed/oversize heads uploaded",
                )
                assertTrue(s2.sqliteStore!!.cursor(scope) > 0L)
                assertTrue(s2.sqliteStore!!.pendingRows(scope, 10).isEmpty(), "all quarantined/acked rows leave pending")
                assertTrue(s2.store.allEvents().any { it.eventId == "ev-oversize" }, "local export keeps oversized event")
                assertTrue(s2.closeAndDrain())
            } finally {
                runCatching { s2.closeAndDrain() }
                runCatching { se2.close() }
            }
        } finally {
            runCatching { broker.close() }
            deleteRecursively(dir)
        }
    }
}
