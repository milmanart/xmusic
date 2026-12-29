package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.builtins.ListSerializer
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.connect.RemoteQueue
import win.milmanart.xmusic.connect.RemoteState
import win.milmanart.xmusic.connect.SecretStore
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlayerMetadataRepairTest {
    private class MemoryPrefs : Prefs {
        private val map = LinkedHashMap<String, String>()
        override fun get(key: String): String? = map[key]
        override fun put(key: String, value: String?) {
            if (value == null) map.remove(key) else map[key] = value
        }
    }

    private class MemorySecrets : SecretStore {
        private var value: String? = null
        override fun get(): String? = value
        override fun put(json: String) { value = json }
        override fun clear() { value = null }
    }

    private fun catalogPatch(videoId: String, title: String = "Catalog Title"): Song = Song(
        videoId = videoId,
        title = title,
        artists = listOf("Catalog Artist"),
        artistIds = listOf("UC123"),
        durationMs = 200_000L,
        thumb = "https://i.ytimg.com/vi/$videoId/hq.jpg",
        album = "Catalog Album",
        albumId = "MPRE123",
    )

    private fun completeSong(videoId: String): Song = Song(
        videoId = videoId,
        title = "My Title",
        artists = listOf("My Artist"),
        artistIds = listOf("UCmine"),
        durationMs = 180_000L,
        thumb = "https://i.ytimg.com/vi/$videoId/hq.jpg",
        album = "My Album",
        albumId = "MPmine",
    )

    private fun newConnectClient(http: HttpClient, prefs: Prefs): ConnectClient = ConnectClient(
        http = http,
        secrets = MemorySecrets(),
        prefs = prefs,
        device = { DeviceInfo("test", "desktop", "test", "1.0") },
        urlProvider = { "ws://127.0.0.1:9/" },
        userAgent = "xMusic/test",
    )

    @Test
    fun restoredHistoryRepairsNeutralPatchPreservingGoodFieldsWithoutReopen() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = WaveDownloads()
        val id = "aaaaaaaaaaa"
        val calls = ArrayList<Song>()
        val enricher = object : win.milmanart.xmusic.innertube.TrackMetadataEnricher {
            override suspend fun enrich(song: Song): Song? {
                calls.add(song)
                return catalogPatch(id)
            }
            override suspend fun preview(artistId: String) = null
        }
        player.metadataEnricher = enricher
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        try {
            val row = Song(videoId = id, title = id, durationMs = 180_000L, album = "My Own Album")
            player.restore(ResumePoint(listOf(row), 0, 0L, playing = true))
            awaitRecovery { player.ui.value.queue.getOrNull(0)?.title == "Catalog Title" }
            assertEquals(1, calls.size)
            assertEquals(Song(videoId = id, title = id), calls.single(), "enricher receives the neutral catalog-only row")
            val repaired = player.ui.value.queue[0]
            assertEquals("Catalog Artist", repaired.artists.single())
            assertEquals(180_000L, repaired.durationMs, "existing known duration preserved")
            assertEquals("My Own Album", repaired.album, "caller-only album stays local, not overwritten")
            assertTrue(repaired.thumb?.startsWith("https://i.ytimg.com/vi/$id/") == true)
            assertEquals(1, engine.createdCount(), "repair must not reopen the track")
            assertEquals(1, engine.setTrackCalls().size)
            assertEquals(0, player.ui.value.index)
            assertEquals(id, player.ui.value.current?.videoId)
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun completeRowStaysUntouchedWhileIncompleteDuplicatesMergeIndependently() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = WaveDownloads()
        val id = "bbbbbbbbbbb"
        val complete = completeSong(id)
        val incomplete = Song(videoId = id, title = id, durationMs = 0L)
        val custom = Song(videoId = id, title = "Custom C", durationMs = 0L)
        val enricher = WaveEnricher()
        enricher.handler = { _, _ -> catalogPatch(id) }
        player.metadataEnricher = enricher
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        try {
            player.playQueue(listOf(complete, incomplete, custom), 0)
            awaitRecovery {
                val q = player.ui.value.queue
                q.getOrNull(1)?.title == "Catalog Title" && q.getOrNull(2)?.artists == listOf("Catalog Artist")
            }
            assertEquals(1, enricher.callCount())
            assertEquals(Song(videoId = id, title = id), enricher.callList().single())
            val q = player.ui.value.queue
            assertEquals(complete, q[0], "complete row must not be rewritten by a caller-merged duplicate")
            assertEquals("Catalog Title", q[1].title)
            assertEquals(listOf("Catalog Artist"), q[1].artists)
            assertEquals(listOf("UC123"), q[1].artistIds)
            assertEquals("Catalog Album", q[1].album)
            assertEquals("MPRE123", q[1].albumId)
            assertEquals(200_000L, q[1].durationMs)
            assertEquals("Custom C", q[2].title, "good custom title preserved")
            assertEquals(listOf("Catalog Artist"), q[2].artists)
            assertEquals(200_000L, q[2].durationMs)
            assertEquals(1, engine.createdCount())
            assertEquals(1, engine.setTrackCalls().size)
            assertEquals(listOf(id, id, id), q.map { it.videoId })
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun parkedPointWaitsUntilOpenedAndPreloadRepairsOnLanding() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = WaveDownloads()
        val id = "ccccccccccc"
        val enricher = WaveEnricher()
        enricher.handler = { _, _ -> catalogPatch(id) }
        player.metadataEnricher = enricher
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        try {
            player.restore(ResumePoint(listOf(Song(id, id, durationMs = 180_000L)), 0, 5_000L, playing = false))
            awaitRecovery { player.ui.value.current?.videoId == id }
            delay(300)
            assertEquals(0, enricher.callCount(), "a parked point must not trigger repair")
            assertEquals(0, engine.createdCount())

            player.play()
            awaitRecovery { player.ui.value.queue.getOrNull(0)?.title == "Catalog Title" }
            assertEquals(1, enricher.callCount())
            assertEquals(Song(id, id), enricher.callList()[0])
            assertEquals(5_000L * 48L, engine.setTrackCalls().first().second)
        } finally {
            player.shutdown()
            http.close()
        }

        val http2 = HttpClient()
        val engine2 = WaveEngine()
        val player2 = Player(InnerTube(http2), http2, engine2, hostDeviceKind = HostDeviceKind.PC)
        player2.downloads = WaveDownloads()
        val a = "ddddddddddd"
        val b = "eeeeeeeeeee"
        val enricher2 = WaveEnricher()
        enricher2.handler = { song, _ -> catalogPatch(song.videoId, "Repaired B") }
        player2.metadataEnricher = enricher2
        player2.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        try {
            val completeA = completeSong(a)
            val incompleteB = Song(videoId = b, title = b, durationMs = 180_000L)
            engine2.trackDurationMs = 180_000L
            player2.playQueue(listOf(completeA, incompleteB), 0)
            awaitRecovery { engine2.createdCount() == 1 && player2.ui.value.load == Load.Idle }
            engine2.cursorMs = 170_000L
            awaitRecovery { engine2.next() != null }
            delay(350)
            assertEquals(0, enricher2.callCount(), "mere preload must not repair")
            assertEquals(0, player2.ui.value.index)
            engine2.promoteNext()
            awaitRecovery { player2.ui.value.index == 1 && player2.ui.value.queue.getOrNull(1)?.title == "Repaired B" }
            assertEquals(1, enricher2.callCount())
            assertEquals(Song(videoId = b, title = b), enricher2.callList()[0])
            assertEquals(b, player2.ui.value.current?.videoId)
            assertEquals("Repaired B", player2.ui.value.current?.title)
        } finally {
            player2.shutdown()
            http2.close()
        }
    }

    @Test
    fun staleSameIdReselectionAndClosedGenerationDoNotApply() = runBlocking {
        val http = HttpClient()
        val yt = InnerTube(http)
        val engine = WaveEngine()
        val player = Player(yt, http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = WaveDownloads()
        val id = "fffffffffff"
        val firstGate = CompletableDeferred<Unit>()
        val nextGate = CompletableDeferred<Unit>()
        val id2 = "ggggggggggg"
        val enricher = WaveEnricher()
        enricher.handler = { song, index ->
            when (index) {
                1 -> {
                    withContext(NonCancellable) { firstGate.await() }
                    catalogPatch(id, "Old Title")
                }
                2 -> catalogPatch(id, "New Title")
                3 -> {
                    withContext(NonCancellable) { nextGate.await() }
                    catalogPatch(song.videoId, "Wrong Generation Title")
                }
                else -> catalogPatch(song.videoId, "Fresh Generation Title")
            }
        }
        player.metadataEnricher = enricher
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        try {
            val row = Song(videoId = id, title = id, durationMs = 180_000L)
            player.playQueue(listOf(row), 0)
            awaitRecovery { enricher.callCount() == 1 }
            // Same-id reselection: the old pending repair is retired; only the new selection's patch applies.
            player.playQueue(listOf(row), 0)
            awaitRecovery { player.ui.value.queue.getOrNull(0)?.title == "New Title" }
            firstGate.complete(Unit)
            delay(250)
            assertEquals("New Title", player.ui.value.queue[0].title)
            assertEquals(2, enricher.callCount())

            // Old account/catalog generation: a pending completion must be rejected.
            player.playQueue(listOf(Song(id2, id2, durationMs = 180_000L)), 0)
            awaitRecovery { enricher.callCount() == 3 }
            yt.setCookie("SAPISID=test")
            nextGate.complete(Unit)
            delay(300)
            assertEquals(id2, player.ui.value.queue[0].title, "old catalog generation completion must not apply")

            player.onCatalogSessionChanged()
            player.playQueue(listOf(Song(id2, id2, durationMs = 180_000L)), 0)
            awaitRecovery { player.ui.value.queue.getOrNull(0)?.title == "Fresh Generation Title" }
            assertEquals(4, enricher.callCount())
            assertEquals(4, engine.createdCount(), "each selection opens once; repair itself never reopens")
        } finally {
            firstGate.complete(Unit)
            nextGate.complete(Unit)
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun pausedTakeOpensTrackAndRepairsWhileRemainingPaused() = runBlocking {
        val http = HttpClient()
        val prefs = MemoryPrefs()
        val engine = WaveEngine()
        val downloads = WaveDownloads()
        val id = "haaaaaaaaa1"
        downloads.files[id] = WaveOfflineFile(length = 512L)
        val player = Player(InnerTube(http, prefs), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        val enricher = WaveEnricher()
        enricher.handler = { _, _ -> catalogPatch(id) }
        player.metadataEnricher = enricher
        val connect = newConnectClient(http, prefs)
        try {
            player.attachConnect(connect)
            val song = Song(videoId = id, title = id, durationMs = 180_000L)
            val took = requireNotNull(connect.onTake)(
                RemoteState(rev = 1, activeDeviceId = "other", trackId = id, queueVer = 1, index = 0),
                RemoteQueue(ver = 1, context = null, items = listOf(song)),
                false,
            )
            assertTrue(took)
            awaitRecovery { player.ui.value.queue.getOrNull(0)?.title == "Catalog Title" }
            assertEquals(1, enricher.callCount())
            assertEquals(Song(id, id), enricher.callList().single())
            assertFalse(player.ui.value.wantPlay)
            assertFalse(engine.playing)
            assertEquals(0, player.ui.value.index)
            assertEquals(id, player.ui.value.current?.videoId)
        } finally {
            player.shutdown()
            connect.close()
            http.close()
        }
    }

    @Test
    fun downloadsContextNeverRepairsAndWarmIsSuppressed() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val downloads = WaveDownloads()
        val id = "iaaaaaaaaa1"
        downloads.files[id] = WaveOfflineFile(length = 512L)
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        val enricher = WaveEnricher()
        enricher.handler = { _, _ -> catalogPatch(id) }
        player.metadataEnricher = enricher
        var warmCalls = 0
        player.streamWarmer = { _, _, _ -> warmCalls++ }
        var resolverCalls = 0
        player.streamResolverDetailed = { _, _, _, _, _, _, _ ->
            resolverCalls++
            error("downloads playback must be local-only")
        }
        var radioCalls = 0
        player.radioProvider = { radioCalls++; emptyList() }
        try {
            player.playQueue(listOf(Song(id, id, durationMs = 180_000L)), 0, context = "downloads")
            awaitRecovery { engine.createdCount() == 1 && player.ui.value.load == Load.Idle }
            delay(350)
            assertEquals(0, enricher.callCount())
            assertEquals(0, warmCalls)
            assertEquals(0, resolverCalls)
            assertEquals(0, radioCalls)
            player.warmTrack(id)
            delay(150)
            assertEquals(0, warmCalls, "downloads context must not warm streams")
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun unknownDurationRefreshesOnlyWhileStillUnknownAndEngineDurationWins() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        engine.trackDurationMs = 0L
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = WaveDownloads()
        val id = "jaaaaaaaaa1"
        val enricher = WaveEnricher()
        enricher.handler = { _, _ -> catalogPatch(id) }
        player.metadataEnricher = enricher
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1", durationMs = 0L)
        }
        engine.configureTrack = { track, _ ->
            track.headerReady = false
            track.durationSamples = 0L
        }
        try {
            player.playQueue(listOf(Song(id, id, durationMs = 0L)), 0)
            awaitRecovery { player.ui.value.queue.getOrNull(0)?.durationMs == 200_000L }
            awaitRecovery { player.progress.value.durationMs == 200_000L }
        } finally {
            player.shutdown()
            http.close()
        }

        val http2 = HttpClient()
        val engine2 = WaveEngine()
        engine2.trackDurationMs = 200_000L
        val player2 = Player(InnerTube(http2), http2, engine2, hostDeviceKind = HostDeviceKind.PC)
        player2.downloads = WaveDownloads()
        val enricher2 = WaveEnricher()
        enricher2.handler = { _, _ -> catalogPatch(id, "Title") }
        player2.metadataEnricher = enricher2
        player2.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1", durationMs = 180_000L)
        }
        try {
            player2.playQueue(listOf(Song(id, id, durationMs = 0L)), 0)
            awaitRecovery { player2.ui.value.queue.getOrNull(0)?.title == "Title" }
            awaitRecovery { player2.progress.value.durationMs == 200_000L }
            assertEquals(200_000L, player2.progress.value.durationMs, "known engine duration is authoritative")
        } finally {
            player2.shutdown()
            http2.close()
        }
    }

    @Test
    fun repairChangesSameIdMetadataOnceAndNeverReopens() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = WaveDownloads()
        val id = "kaaaaaaaaa1"
        val enricher = WaveEnricher()
        enricher.handler = { _, _ -> catalogPatch(id) }
        player.metadataEnricher = enricher
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        try {
            val row = Song(videoId = id, title = id, durationMs = 180_000L)
            player.playQueue(listOf(row), 0)
            awaitRecovery { player.ui.value.queue.getOrNull(0)?.title == "Catalog Title" }
            val before = row
            val after = player.ui.value.queue[0]
            assertEquals(before.videoId, after.videoId)
            assertNotEquals(before, after)

            val ledger = QueuePublishLedger()
            fun windowKey(items: List<Song>) = connectQueueJson
                .encodeToJsonElement(ListSerializer(Song.serializer()), items).toString()
            val t0 = ledger.nextRevision(listOf(id), null, windowKey(listOf(before)), 0)
            assertNotNull(t0)
            assertNull(ledger.nextRevision(listOf(id), null, windowKey(listOf(before)), 0))
            // Repaired metadata keeps the same videoId but changes the serialized window -> one republication.
            val t1 = ledger.nextRevision(listOf(id), null, windowKey(listOf(after)), 0)
            assertNotNull(t1)
            assertNotEquals(t0, t1)
            assertNull(ledger.nextRevision(listOf(id), null, windowKey(listOf(after)), 0))
            assertEquals(2, ledger.publishCount)

            assertEquals(1, engine.createdCount(), "repair must not reopen the track")
            assertEquals(1, engine.setTrackCalls().size)
            assertEquals(0, player.ui.value.index)
            assertEquals(after, player.ui.value.queue[0])
        } finally {
            player.shutdown()
            http.close()
        }
    }
}
