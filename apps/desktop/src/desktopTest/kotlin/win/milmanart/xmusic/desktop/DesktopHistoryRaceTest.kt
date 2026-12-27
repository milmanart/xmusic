package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withTimeout
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.personalization.AnalyticsEvent
import win.milmanart.xmusic.personalization.CandidateKind
import win.milmanart.xmusic.personalization.ChoiceOrigin
import win.milmanart.xmusic.personalization.ChoiceSource
import win.milmanart.xmusic.personalization.ImportResult
import win.milmanart.xmusic.personalization.InMemoryPersonalizationStore
import win.milmanart.xmusic.personalization.RecommendationCandidate
import win.milmanart.xmusic.personalization.SelectionMeta
import win.milmanart.xmusic.personalization.Telemetry
import win.milmanart.xmusic.personalization.ThemeClass
import java.io.ByteArrayOutputStream
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DesktopHistoryRaceTest {
    private fun tempDir(): Path = Files.createTempDirectory("xmusic-history-race-")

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

    private fun event(id: String, ts: Long) = AnalyticsEvent(
        eventId = id,
        sessionId = "s1",
        createdUtcMs = ts,
        type = "play",
    )

    private suspend fun openHarness(
        dir: Path,
        prefs: FilePrefs,
        broker: DesktopTestBroker?,
        endpointId: String,
        start: Boolean = true,
    ): Pair<DesktopPersonalizationService, DesktopConnectSession?> {
        if (broker == null) {
            val svc = DesktopPersonalizationService(dir, prefs) { null }
            if (start) svc.start()
            return svc to null
        }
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
        client: ConnectClient,
        timeoutMs: Long = 6_000,
    ): ConnectClient.SyncSession {
        assertTrue(client.pair("123456").isSuccess, "pair must succeed")
        assertTrue(
            awaitTrue(timeoutMs) { client.syncSession.value != null && svc.status.value.bound },
            "ticket must bind: ui=${client.ui.value} status=${svc.status.value}",
        )
        return assertNotNull(client.syncSession.value)
    }

    private fun remoteState(epoch: Long, rev: Long, devicesJson: kotlinx.serialization.json.JsonObject = buildJsonObject {}): kotlinx.serialization.json.JsonObject =
        buildJsonObject {
            put("t", "prefs.state")
            put("schema_version", 1)
            put("erase_epoch", epoch)
            put("state_rev", rev)
            put("devices", devicesJson)
        }

    private fun peerBucket(seq: Long, epoch: Long, mood: String = "relax"): kotlinx.serialization.json.JsonObject =
        buildJsonObject {
            put("schema_version", 1)
            put("seq", seq)
            put("erase_epoch", epoch)
            put("device_kind", "mobile")
            put("ref_utc_ms", Platform.nowMs())
            put("global", buildJsonObject { put(mood, 0.7) })
            put("hours", buildJsonObject {})
            put("months", buildJsonObject {})
            put("impressions", buildJsonObject {})
        }

    @Test
    fun failedReopenAfterOptOutCannotRecordSyncOrErase() = runBlocking<Unit> {
        val dir = tempDir()
        val broker = DesktopTestBroker()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val dbFile = dir.resolve(DesktopPersonalizationStore.DB_NAME)
            // Establish a healthy profile with persisted opt-out and local data, then close cleanly.
            val svc1 = DesktopPersonalizationService(dir, prefs) { null }
            try {
                svc1.start()
                val gen = svc1.dataGeneration()
                svc1.store.appendEvent(event("before-optout", Platform.nowMs()), gen)
                svc1.setHistoryEnabled(false)
                assertFalse(svc1.historyEnabled())
            } finally {
                assertTrue(svc1.closeAndDrain())
            }
            // Corrupt the DB so the next open fails; the file must never be replaced or overwritten.
            Files.deleteIfExists(dir.resolve("${DesktopPersonalizationStore.DB_NAME}-wal"))
            Files.deleteIfExists(dir.resolve("${DesktopPersonalizationStore.DB_NAME}-shm"))
            val corrupt = ByteArray(8192) { 0x5A }
            Files.write(dbFile, corrupt)
            val legacyCursor = "legacy|keep"
            prefs.put(DesktopPersonalizationService.PREF_ANALYTICS_CURSOR, legacyCursor)

            val (svc2, session2) = openHarness(dir, prefs, broker, "ep-failed")
            try {
                assertFalse(svc2.isPersistent)
                val st = svc2.status.value
                assertTrue(st.failed)
                assertFalse(st.persistent)
                assertFalse(st.enabled)
                assertFalse(st.bound)
                assertFalse(svc2.historyEnabled())
                assertFalse(svc2.dataGeneration() == 0L)
                assertIs<InMemoryPersonalizationStore>(svc2.store)
                assertFalse((svc2.store as InMemoryPersonalizationStore).historyEnabled())
                assertEquals(legacyCursor, prefs.get(DesktopPersonalizationService.PREF_ANALYTICS_CURSOR), "failed open must not touch prefs")

                // No telemetry writer, no Home start, no candidate cache.
                assertFailsWith<IllegalStateException> {
                    svc2.setHistoryEnabled(true)
                }.also { assertEquals("storage_unavailable", it.message) }
                assertFailsWith<IllegalStateException> {
                    svc2.flushTelemetry(200L)
                }.also { assertEquals("storage_unavailable", it.message) }
                Telemetry.log("failed_reopen_event", source = "TEST")
                val rTelemetry = svc2.recordMoodImpressions("sess", listOf("focus" to 1))
                svc2.recordCuratedTracks("focus", "pl", listOf("t1"))
                svc2.recordCandidates(
                    listOf(RecommendationCandidate("c1", CandidateKind.OWN_PLAYLIST, "pl", "Title")),
                )
                val launched = CompletableDeferred<Unit>()
                svc2.launch { launched.complete(Unit) }
                svc2.onHomeForeground()
                svc2.onBackground()
                assertFalse(launched.isCompleted, "failed state must not run recording work")
                assertTrue(svc2.cachedCandidates().isEmpty())
                assertFalse(svc2.home.value.isSessionActive())
                assertNull(svc2.home.value.ui.value.predictionId)
                assertTrue(svc2.store.allEvents(100).isEmpty())

                // Result APIs fail closed; owner erase/import/export never claim success.
                val history = svc2.requestHistory(true).await()
                assertTrue(history.isFailure)
                assertEquals("storage_unavailable", history.exceptionOrNull()?.message)
                val erase = svc2.requestErase().await()
                assertTrue(erase.isFailure)
                assertEquals("storage_unavailable", erase.exceptionOrNull()?.message)
                assertFailsWith<IllegalStateException> { svc2.eraseHistoryAndServer() }
                assertTrue(svc2.exportBackup("pass".toCharArray()).isFailure)
                assertTrue(svc2.importBackup(ByteArray(200), "pass".toCharArray()).isFailure)
                assertFailsWith<IllegalStateException> { svc2.exportActionLog(ByteArrayOutputStream()) }

                // No RPC, Home session, cursor or durable side effect is allowed.
                svc2.syncPrefsOnce()
                svc2.uploadAnalyticsOnce()
                svc2.clearServerAnalytics()
                svc2.pushPrefsNow()
                assertEquals(0, broker.connections.get())
                assertEquals(0, broker.prefsGetCount.get())
                assertEquals(0, broker.prefsPutCount.get())
                assertEquals(0, broker.prefsClearCount.get())
                assertEquals(0, broker.analyticsBatches.get())
                assertEquals(0, broker.analyticsClears.get())
                assertTrue(broker.trace().isEmpty())
                assertTrue(svc2.closeAndDrain())
            } finally {
                runCatching { svc2.closeAndDrain() }
                runCatching { session2?.close() }
            }
            assertTrue(Files.readAllBytes(dbFile).contentEquals(corrupt), "failed reopen must not overwrite or replace the DB")
            assertEquals(legacyCursor, prefs.get(DesktopPersonalizationService.PREF_ANALYTICS_CURSOR))
        } finally {
            runCatching { broker.close() }
            deleteRecursively(dir)
        }
    }

    @Test
    fun rapidOffOnCommitsInSubmissionOrder() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val svc = DesktopPersonalizationService(dir, prefs) { null }
            try {
                svc.start()
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                svc.launch {
                    entered.complete(Unit)
                    release.await()
                }
                withTimeout(5_000) { entered.await() }
                val off1 = svc.requestHistory(false)
                val on = svc.requestHistory(true)
                val off2 = svc.requestHistory(false)
                release.complete(Unit)
                assertFalse(withTimeout(5_000) { off1.await() }.getOrThrow())
                assertTrue(withTimeout(5_000) { on.await() }.getOrThrow())
                assertFalse(withTimeout(5_000) { off2.await() }.getOrThrow())
                svc.awaitIdle()
                assertFalse(svc.historyEnabled())
                assertFalse(svc.status.value.enabled)
                assertFalse(svc.sqliteStore!!.historyEnabled())
                val labels = svc.store.allEvents(100)
                    .filter { it.type == "setting_history_enabled" }
                    .mapNotNull { it.label }
                assertEquals(listOf("off", "on", "off"), labels, "commits must follow submission order")

                // Blocking wrapper commits and returns the committed value.
                svc.setHistoryEnabled(true)
                assertTrue(svc.historyEnabled())
                assertTrue(svc.status.value.enabled)
                assertTrue(svc.sqliteStore!!.historyEnabled())
                assertTrue(svc.closeAndDrain())
            } finally {
                runCatching { svc.closeAndDrain() }
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun queuedTelemetryLabelsImpressionsAndOldTrackerCannotCrossErase() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val svc = DesktopPersonalizationService(dir, prefs) { null }
            val release = CompletableDeferred<Unit>()
            try {
                svc.start()
                val oldTracker = svc.choiceTracker
                val entered = CompletableDeferred<Unit>()
                svc.launch {
                    entered.complete(Unit)
                    release.await()
                }
                withTimeout(5_000) { entered.await() }
                val baselineEvents = svc.store.allEvents(100).size

                // Queue erase first, then submit old-generation work before it commits.
                val erase = svc.requestErase()
                Telemetry.log("queued_telemetry", source = "TEST")
                svc.recordMoodImpressions("sess-q", listOf("focus" to 1))
                svc.recordCuratedTracks("focus", "pl-q", listOf("track-q"))
                svc.recordCandidates(
                    listOf(RecommendationCandidate("cand-q", CandidateKind.OWN_PLAYLIST, "pl-q", "Queued")),
                )
                var extraLaunched = false
                svc.launch { extraLaunched = true }
                oldTracker.onChoice(
                    trackId = "track-q",
                    trackTitle = "Queued Track",
                    trackDurationMs = 180_000L,
                    origin = ChoiceOrigin.PHONE_LOCAL,
                    meta = SelectionMeta(source = ChoiceSource.PLAYLIST, moodCategoryId = "focus"),
                )
                assertEquals(baselineEvents, svc.store.allEvents(100).size, "no queued work may run while the consumer is blocked")

                release.complete(Unit)
                val newGen = withTimeout(5_000) { erase.await() }.getOrThrow()
                svc.awaitIdle()
                assertTrue(newGen > 1L)
                assertEquals(newGen, svc.status.value.generation)
                assertTrue(svc.store.allEvents(200).isEmpty(), "queued telemetry/old tracker events must not cross erase")
                assertTrue(svc.store.recentChoices(100).isEmpty())
                val snap = svc.store.exportSnapshot(Platform.nowMs())
                assertTrue(snap.snapshots.isEmpty())
                assertTrue(snap.predictions.isEmpty())
                assertTrue(snap.choices.isEmpty())
                assertTrue(snap.events.isEmpty())
                assertTrue(snap.trainingExamples.isEmpty())
                assertTrue(snap.curatedLabels.isEmpty())
                assertTrue(snap.moodImpressions.isEmpty())
                assertTrue(svc.cachedCandidates().isEmpty())
                assertFalse(extraLaunched, "stale launch must not execute after erase")

                // The retired old tracker still cannot write even if the player holds it.
                oldTracker.onChoice(
                    trackId = "track-after",
                    trackTitle = "After Erase",
                    trackDurationMs = 180_000L,
                    origin = ChoiceOrigin.PHONE_LOCAL,
                    meta = SelectionMeta(source = ChoiceSource.PLAYLIST, moodCategoryId = "focus"),
                )
                svc.awaitIdle()
                assertTrue(svc.store.recentChoices(100).isEmpty())
                assertTrue(svc.store.allEvents(200).isEmpty())
                assertTrue(svc.closeAndDrain())
            } finally {
                release.complete(Unit)
                runCatching { svc.closeAndDrain() }
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    @Test
    fun oldOwnerCloseCannotUninstallSuccessor() = runBlocking<Unit> {
        val dirA = tempDir()
        val dirB = tempDir()
        try {
            val prefsA = FilePrefs(dirA.resolve("prefs.json"))
            val prefsB = FilePrefs(dirB.resolve("prefs.json"))
            val a = DesktopPersonalizationService(dirA, prefsA) { null }
            val b = DesktopPersonalizationService(dirB, prefsB) { null }
            try {
                a.start()
                val hookEntered = CompletableDeferred<Unit>()
                val hookRelease = CompletableDeferred<Unit>()
                a.beforeTelemetryUninstall = {
                    hookEntered.complete(Unit)
                    hookRelease.await()
                }
                val closeA = async(Dispatchers.Default) { a.closeAndDrain() }
                withTimeout(5_000) { hookEntered.await() }

                // Successor installs while old owner A is blocked before its uninstall.
                b.start()
                Telemetry.log("successor_marker", source = "TEST")
                b.flushTelemetry(3_000L)
                assertTrue(b.store.allEvents(100).any { it.type == "successor_marker" })

                hookRelease.complete(Unit)
                assertTrue(withTimeout(6_000) { closeA.await() }, "A close must complete")

                // A's late uninstall(tokenA) must not detach B's global writer.
                Telemetry.log("after_a_close_marker", source = "TEST")
                b.flushTelemetry(3_000L)
                val bEvents = b.store.allEvents(200).map { it.type }
                assertTrue("successor_marker" in bEvents)
                assertTrue("after_a_close_marker" in bEvents, "successor telemetry must remain installed after A closes")
                assertTrue(b.closeAndDrain())

                DesktopPersonalizationStore(dirA.resolve(DesktopPersonalizationStore.DB_NAME)).use { reopened ->
                    val aTypes = reopened.allEvents(200).map { it.type }
                    assertFalse("successor_marker" in aTypes, "A writer must not see B markers")
                    assertFalse("after_a_close_marker" in aTypes)
                }
            } finally {
                runCatching { a.closeAndDrain() }
                runCatching { b.closeAndDrain() }
            }
        } finally {
            deleteRecursively(dirA)
            deleteRecursively(dirB)
        }
    }

    private class BlockingOutputStream(
        private val entered: CompletableDeferred<Unit>,
        private val release: CompletableDeferred<Unit>,
    ) : OutputStream() {
        private fun blockOnce() {
            entered.complete(Unit)
            runBlocking { release.await() }
        }

        override fun write(b: Int) {
            blockOnce()
        }

        override fun write(b: ByteArray, off: Int, len: Int) {
            blockOnce()
        }

        override fun flush() = Unit
    }

    @Test
    fun closeDrainsAcceptedWritesAndWaitsForReader() = runBlocking<Unit> {
        val dir = tempDir()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val svc = DesktopPersonalizationService(dir, prefs) { null }
            try {
                svc.start()
                svc.store.appendEvent(event("seed-event", Platform.nowMs() - 10L), svc.dataGeneration())
                // Accepted telemetry write queued before close.
                Telemetry.log("close_marker", source = "TEST")

                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                val exportJob = async(Dispatchers.IO) {
                    svc.exportActionLog(BlockingOutputStream(entered, release))
                }
                withTimeout(5_000) { entered.await() }

                val closeJob = async(Dispatchers.Default) { svc.closeAndDrain() }
                // Reader holds the lease beyond old one-second deadlines; DB must stay open and close must wait.
                assertNull(
                    withTimeoutOrNull(1_200) { closeJob.await() },
                    "close must wait for the admitted reader instead of timing out or closing SQLite",
                )
                assertFalse(closeJob.isCompleted)
                release.complete(Unit)
                assertEquals(3, withTimeout(5_000) { exportJob.await() })
                assertTrue(withTimeout(6_000) { closeJob.await() }, "close drains and succeeds after reader exits")
                Telemetry.log("after_close", source = "TEST")
            } finally {
                runCatching { svc.closeAndDrain() }
            }
            DesktopPersonalizationStore(dir.resolve(DesktopPersonalizationStore.DB_NAME)).use { reopened ->
                val events = reopened.allEvents(200)
                assertTrue(events.any { it.eventId == "seed-event" })
                assertTrue(events.any { it.type == "close_marker" }, "accepted write must be durable on reopen")
                assertFalse(events.any { it.type == "after_close" })
            }
        } finally {
            deleteRecursively(dir)
        }
    }

    private suspend fun withTimeoutOrNull(ms: Long, block: suspend () -> Boolean): Boolean? =
        kotlinx.coroutines.withTimeoutOrNull(ms) { block() }

    @Test
    fun returnStartsOneSessionAndRemoteEraseInvalidatesVisibleCard() = runBlocking<Unit> {
        val dir = tempDir()
        val broker = DesktopTestBroker()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val (svc, session) = openHarness(dir, prefs, broker, "ep-home")
            try {
                val ticket = pairAndBind(svc, session!!.client)
                val scope = assertNotNull(desktopScope("ep-home", ticket.accountId, ticket.deviceId))
                svc.recordCandidates(
                    listOf(RecommendationCandidate("cand-home", CandidateKind.OWN_PLAYLIST, "pl-home", "Home Mix")),
                )
                svc.awaitIdle()

                svc.onHomeForeground()
                svc.awaitIdle()
                val home1 = svc.home.value
                val pid1 = assertNotNull(home1.ui.value.predictionId, "foreground must start a Home session")
                assertTrue(home1.isSessionActive())
                val predCount1 = svc.store.recentPredictions(20).size

                // Stable ordinary foreground: same coordinator and same shown prediction.
                svc.onHomeForeground()
                svc.awaitIdle()
                assertTrue(svc.home.value === home1)
                assertEquals(pid1, home1.ui.value.predictionId)
                assertEquals(predCount1, svc.store.recentPredictions(20).size, "ordinary foreground must not start another session")

                // Background stops the session; real return starts one fresh session.
                svc.onBackground()
                svc.awaitIdle()
                assertFalse(home1.isSessionActive())
                svc.onHomeForeground()
                svc.awaitIdle()
                assertTrue(home1.isSessionActive())
                val pid2 = assertNotNull(home1.ui.value.predictionId)
                assertTrue(pid2 != pid1, "return must generate a fresh prediction")
                assertEquals(predCount1 + 1, svc.store.recentPredictions(20).size)

                // Remote wipe while visible: old coordinator retired, blank/new coordinator published, fresh session.
                val genBefore = svc.dataGeneration()
                assertNotNull(session.client.onSessionPrefsState)?.invoke(
                    ticket,
                    remoteState(epoch = 1, rev = 1),
                )
                assertTrue(
                    awaitTrue(6_000) {
                        val h = svc.home.value
                        h !== home1 && h.isSessionActive() && h.ui.value.predictionId != null && svc.dataGeneration() > genBefore
                    },
                    "remote wipe must invalidate the visible card and start one fresh session",
                )
                val home2 = svc.home.value
                val pid3 = assertNotNull(home2.ui.value.predictionId)
                assertTrue(pid3 != pid2)
                assertFalse(home1.isSessionActive(), "old coordinator must be stopped")
                assertTrue(svc.store.recentPredictions(20).none { it.predictionId == pid1 || it.predictionId == pid2 })

                // Remote wipe while backgrounded stays blank until the next real foreground.
                svc.onBackground()
                svc.awaitIdle()
                val genBefore2 = svc.dataGeneration()
                val currentTicket = assertNotNull(session.client.syncSession.value)
                assertNotNull(session.client.onSessionPrefsState)?.invoke(
                    currentTicket,
                    remoteState(epoch = 2, rev = 2),
                )
                assertTrue(
                    awaitTrue(6_000) { svc.home.value !== home2 && svc.dataGeneration() > genBefore2 },
                    "background remote wipe must publish a blank coordinator",
                )
                val home3 = svc.home.value
                assertNull(home3.ui.value.predictionId, "background wipe must leave Home blank")
                assertFalse(home3.isSessionActive())

                // Explicit foreground starts a fresh card; ordinary peer update must not replace it.
                svc.onHomeForeground()
                svc.awaitIdle()
                assertTrue(home3.isSessionActive())
                val pid4 = assertNotNull(home3.ui.value.predictionId)
                val currentTicket2 = assertNotNull(session.client.syncSession.value)
                val peerDevices = buildJsonObject { put("peer-1", peerBucket(seq = 1, epoch = 2)) }
                assertNotNull(session.client.onSessionPrefsState)?.invoke(
                    currentTicket2,
                    remoteState(epoch = 2, rev = 5, devicesJson = peerDevices),
                )
                assertTrue(
                    awaitTrue(6_000) {
                        svc.store.mergedPreferenceBuckets(Platform.nowMs(), currentTicket2.deviceId).containsKey("peer-1")
                    },
                    "ordinary peer update must be applied",
                )
                assertEquals(pid4, svc.home.value.ui.value.predictionId, "peer update must never replace a shown card")
                assertTrue(svc.home.value === home3)
                assertTrue(svc.status.value.bound)
                assertEquals(scope, svc.sqliteStore!!.activeScope())
                assertNull(svc.confirmedErase.value)
                assertTrue(svc.closeAndDrain())
            } finally {
                runCatching { svc.closeAndDrain() }
                runCatching { session?.close() }
            }
        } finally {
            runCatching { broker.close() }
            deleteRecursively(dir)
        }
    }

    @Test
    fun unlinkedQueuedWriteDoesNotBecomeEligibleOnSameOwnerReconnect() = runBlocking<Unit> {
        val dir = tempDir()
        val broker = DesktopTestBroker()
        try {
            val prefs = FilePrefs(dir.resolve("prefs.json"))
            val (svc, session) = openHarness(dir, prefs, broker, "ep-unlinked")
            try {
                val ticket = pairAndBind(svc, session!!.client)
                val scope = assertNotNull(desktopScope("ep-unlinked", ticket.accountId, ticket.deviceId))
                assertEquals(scope, svc.sqliteStore!!.activeScope())
                assertEquals(0, svc.sqliteStore!!.pendingRows(scope, 50).size)

                // Block the writer, then unlink while the persisted owner scope remains in SQLite.
                val entered = CompletableDeferred<Unit>()
                val release = CompletableDeferred<Unit>()
                svc.launch {
                    entered.complete(Unit)
                    release.await()
                }
                withTimeout(5_000) { entered.await() }
                session.client.signOut()
                assertTrue(
                    awaitTrue(5_000) { session.client.syncSession.value == null && !session.client.ui.value.linked },
                    "client must be unlinked",
                )
                assertTrue(awaitTrue(4_000) { !svc.status.value.bound })
                assertEquals(scope, svc.sqliteStore!!.activeScope(), "unlink never retags stored rows")

                // Submit work while unlinked; these commands queue behind the blocked writer.
                Telemetry.log("unlinked_queued_event", source = "TEST")
                svc.recordMoodImpressions("sess-u", listOf("focus" to 1))
                svc.choiceTracker.onChoice(
                    trackId = "track-u",
                    trackTitle = "Unlinked Track",
                    trackDurationMs = 180_000L,
                    origin = ChoiceOrigin.PHONE_LOCAL,
                    meta = SelectionMeta(source = ChoiceSource.PLAYLIST, moodCategoryId = "focus"),
                )

                // Reconnect the same owner identity while the unlinked writes are still queued.
                assertTrue(session.client.pair("123456").isSuccess)
                assertTrue(awaitTrue(5_000) { session.client.syncSession.value != null })
                release.complete(Unit)
                assertTrue(awaitTrue(5_000) { svc.status.value.bound })
                svc.awaitIdle()
                val ticket2 = assertNotNull(session.client.syncSession.value)
                assertEquals(scope, assertNotNull(desktopScope("ep-unlinked", ticket2.accountId, ticket2.deviceId)))
                assertEquals(scope, svc.sqliteStore!!.activeScope())

                // Rows persist locally but acquire no outbox row and no upload/source marker.
                assertTrue(svc.store.allEvents(300).any { it.type == "unlinked_queued_event" })
                val snap = svc.store.exportSnapshot(Platform.nowMs())
                assertTrue(snap.choices.any { it.trackId == "track-u" })
                assertTrue(snap.moodImpressions.any { it.categoryId == "focus" })
                assertEquals(0, svc.sqliteStore!!.pendingRows(scope, 100).size, "unlinked queued event/choice must not enter the outbox")
                assertEquals(0L, svc.sqliteStore!!.cursor(scope))
                val bucket = svc.sqliteStore!!.buildUploadBucket(Platform.nowMs(), ticket2.deviceId, scope)
                assertTrue(bucket.global.isEmpty(), "unlinked queued choice/impression must not contribute to upload bucket: ${bucket.global}")
                assertTrue(bucket.impressions.isEmpty())
                // Subsequent eligible writes still work for the same owner.
                svc.store.appendEvent(event("linked-later", Platform.nowMs()), svc.dataGeneration())
                assertEquals(listOf("linked-later"), svc.sqliteStore!!.pendingRows(scope, 100).map { it.eventId })
                assertTrue(svc.closeAndDrain())
            } finally {
                runCatching { svc.closeAndDrain() }
                runCatching { session?.close() }
            }
        } finally {
            runCatching { broker.close() }
            deleteRecursively(dir)
        }
    }
}
