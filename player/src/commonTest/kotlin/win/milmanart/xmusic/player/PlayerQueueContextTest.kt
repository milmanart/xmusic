package win.milmanart.xmusic.player

import io.ktor.client.HttpClient
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineStart
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.withContext
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import win.milmanart.xmusic.audio.EngineEvent
import win.milmanart.xmusic.connect.ConnectClient
import win.milmanart.xmusic.connect.DeviceInfo
import win.milmanart.xmusic.connect.RemoteQueue
import win.milmanart.xmusic.connect.RemoteState
import win.milmanart.xmusic.connect.SecretStore
import win.milmanart.xmusic.innertube.InnerTube
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.platformLocked
import win.milmanart.xmusic.tr
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class PlayerQueueContextTest {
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

    private fun newConnectClient(http: HttpClient, prefs: Prefs = MemoryPrefs()): ConnectClient = ConnectClient(
        http = http,
        secrets = MemorySecrets(),
        prefs = prefs,
        device = { DeviceInfo("test", "desktop", "test", "1.0") },
        urlProvider = { "ws://127.0.0.1:9/" },
        userAgent = "xMusic/test",
    )

    private fun song(id: String, title: String = id) = Song(id, title, durationMs = 180_000L)

    @Test
    fun playSongSetsRadioContextRequestsOnceFromCurrentAndStopsOnEmpty() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = WaveDownloads()
        val providerCalls = ArrayList<String>()
        val lock = Any()
        player.radioProvider = { id ->
            platformLocked(lock) { providerCalls.add(id) }
            emptyList()
        }
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        try {
            val a = song("aaaaaaaaaaa", "A")
            player.playSong(a)
            awaitRecovery {
                engine.createdCount() == 1 && player.ui.value.current?.videoId == a.videoId &&
                    platformLocked(lock) { providerCalls.isNotEmpty() }
            }
            awaitRecovery { player.ui.value.load == Load.Idle }
            assertEquals("radio", player.ui.value.queueContext)
            assertEquals("radio", player.remoteQueueContext())
            delay(500)
            assertEquals(listOf(a.videoId), platformLocked(lock) { providerCalls.toList() })
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun playQueueContextDefaultsOpaqueRoundTripAndClearOnEmpty() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = WaveDownloads()
        player.radioProvider = { emptyList() }
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        try {
            val a = song("aaaaaaaaaaa", "A")
            player.playQueue(listOf(a), 0)
            awaitRecovery { player.ui.value.current?.videoId == a.videoId && engine.createdCount() == 1 }
            assertNull(player.ui.value.queueContext)
            assertNull(player.resumePoint()?.context)

            player.playQueue(listOf(a), 0, context = "catalog_42-AB")
            awaitRecovery { player.ui.value.queueContext == "catalog_42-AB" && engine.createdCount() == 2 }
            assertEquals("catalog_42-AB", player.remoteQueueContext())
            assertEquals("catalog_42-AB", player.resumePoint()?.context)

            player.playQueue(listOf(a), 0, context = "bad context!")
            awaitRecovery { player.ui.value.queueContext == null && engine.createdCount() == 3 }
            assertNull(player.remoteQueueContext())

            player.playQueue(emptyList(), 0, context = "radio")
            awaitRecovery { player.ui.value.queue.isEmpty() && player.ui.value.queueContext == null }
            assertNull(player.resumePoint())
            assertNull(normalizeQueueContext("x".repeat(33)))
            assertEquals("ok_ctx-1", normalizeQueueContext("ok_ctx-1"))
            assertNull(normalizeQueueContext("with space"))
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun fourToThreeBoundaryUsesCurrentNotTailAndDuplicateSelectionRequestsAgain() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = WaveDownloads()
        val seeds = ArrayList<String>()
        val lock = Any()
        player.radioProvider = { id ->
            platformLocked(lock) { seeds.add(id) }
            emptyList()
        }
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        try {
            val a = song("aaaaaaaaaaa", "A")
            val b = song("bbbbbbbbbbb", "B")
            val c = song("ccccccccccc", "C")
            val d = song("ddddddddddd", "D")
            player.playQueue(listOf(a, b, c, d), 0)
            awaitRecovery { engine.createdCount() == 1 && player.ui.value.load == Load.Idle }
            delay(350)
            assertTrue(platformLocked(lock) { seeds.isEmpty() }, "4 remaining must not request radio")

            player.next()
            awaitRecovery { player.ui.value.index == 1 && engine.createdCount() == 2 }
            awaitRecovery { platformLocked(lock) { seeds.isNotEmpty() } }
            delay(350)
            assertEquals(listOf(b.videoId), platformLocked(lock) { seeds.toList() }, "seed is current, not the tail")
            assertEquals(b.videoId, player.ui.value.current?.videoId)

            platformLocked(lock) { seeds.clear() }
            player.playQueue(listOf(b, b, b, b), 1)
            awaitRecovery { engine.createdCount() == 3 && player.ui.value.index == 1 }
            awaitRecovery { platformLocked(lock) { seeds.size == 1 } }
            assertEquals(listOf(b.videoId), platformLocked(lock) { seeds.toList() })
            player.next()
            awaitRecovery { player.ui.value.index == 2 }
            awaitRecovery { platformLocked(lock) { seeds.size == 2 } }
            assertEquals(
                listOf(b.videoId, b.videoId),
                platformLocked(lock) { seeds.toList() },
                "a duplicate videoId at a new occurrence is a new request",
            )
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun shuffleAndRepeatOneFollowRulesWithoutRadioSpam() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = WaveDownloads()
        val seeds = ArrayList<String>()
        val lock = Any()
        player.radioProvider = { id ->
            platformLocked(lock) { seeds.add(id) }
            emptyList()
        }
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        try {
            val a = song("aaaaaaaaaaa", "A")
            val b = song("bbbbbbbbbbb", "B")
            val c = song("ccccccccccc", "C")
            player.shufflePick = { 2 }
            player.setShuffle(true)
            awaitRecovery { player.ui.value.shuffle }
            player.setRepeat("one")
            awaitRecovery { player.ui.value.repeat == "one" }
            player.playQueue(listOf(a), 0)
            awaitRecovery { engine.createdCount() == 1 && player.ui.value.load == Load.Idle }
            awaitRecovery { platformLocked(lock) { seeds.size == 1 } }
            repeat(3) { round ->
                engine.fire(EngineEvent.TrackEnded(engine.active()!!.id))
                awaitRecovery {
                    engine.createdCount() == 2 + round && player.ui.value.wantPlay &&
                        player.ui.value.load == Load.Idle
                }
            }
            delay(400)
            assertEquals(listOf(a.videoId), platformLocked(lock) { seeds.toList() }, "repeat-one must not re-request each tick")

            platformLocked(lock) { seeds.clear() }
            player.setRepeat("off")
            awaitRecovery { player.ui.value.repeat == "off" }
            player.playQueue(listOf(a, b, c, Song("ddddddddddd", "D", durationMs = 180_000L)), 0)
            awaitRecovery { player.ui.value.index == 0 && engine.createdCount() == 5 }
            delay(250)
            assertTrue(platformLocked(lock) { seeds.isEmpty() })
            player.next()
            awaitRecovery { player.ui.value.index == 3 }
            awaitRecovery { platformLocked(lock) { seeds.size == 1 } }
            assertEquals("ddddddddddd", platformLocked(lock) { seeds.toList().single() })
            assertEquals("ddddddddddd", player.ui.value.current?.videoId)
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun contextPreservedAcrossQueueMutationsResumeAndPark() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = WaveDownloads()
        player.radioProvider = { emptyList() }
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        try {
            val a = song("aaaaaaaaaaa", "A")
            val b = song("bbbbbbbbbbb", "B")
            val c = song("ccccccccccc", "C")
            val d = song("ddddddddddd", "D")
            val e = song("eeeeeeeeeee", "E")
            player.playQueue(listOf(a, b, c), 1, context = "club_42")
            awaitRecovery { player.ui.value.current?.videoId == b.videoId && engine.createdCount() == 1 }
            assertEquals("club_42", player.ui.value.queueContext)

            player.enqueue(d)
            awaitRecovery { player.ui.value.queue.size == 4 }
            assertEquals("club_42", player.ui.value.queueContext)

            player.playNext(e)
            awaitRecovery { player.ui.value.queue.map { it.videoId } == listOf(a.videoId, b.videoId, e.videoId, c.videoId, d.videoId) }
            assertEquals("club_42", player.ui.value.queueContext)

            player.removeAt(4)
            awaitRecovery { player.ui.value.queue.map { it.videoId } == listOf(a.videoId, b.videoId, e.videoId, c.videoId) }
            assertEquals("club_42", player.ui.value.queueContext)
            assertEquals("club_42", player.resumePoint()?.context)
            assertEquals("club_42", player.localResumePoint()?.context)
            assertEquals(b.videoId, player.ui.value.current?.videoId)
        } finally {
            player.shutdown()
            http.close()
        }

        val http2 = HttpClient()
        val engine2 = WaveEngine()
        val player2 = Player(InnerTube(http2), http2, engine2, hostDeviceKind = HostDeviceKind.PC)
        player2.downloads = WaveDownloads()
        try {
            val a = song("aaaaaaaaaaa", "A")
            val b = song("bbbbbbbbbbb", "B")
            val parked = player2.parkIfIdle(ResumePoint(listOf(a, b), 0, 1_234L, false, context = "radio")) { true }
            assertTrue(parked)
            awaitRecovery { player2.ui.value.current?.videoId == a.videoId }
            assertEquals("radio", player2.ui.value.queueContext)
            assertEquals("radio", player2.resumePoint()?.context)
            assertEquals(1_234L, player2.progress.value.positionMs)
            assertFalse(player2.ui.value.wantPlay)
            assertEquals(0, engine2.createdCount())
        } finally {
            player2.shutdown()
            http2.close()
        }
    }

    @Test
    fun serverResumePlanCarriesNormalizedContext() {
        val me = "me"
        val queue = listOf(song("aaaaaaaaaaa"), song("bbbbbbbbbbb"))
        val state = RemoteState(trackId = "bbbbbbbbbbb", index = 1, positionMs = 5_000L)
        assertEquals("downloads", serverResumePlan(state, queue, me, setOf(me), "downloads")?.context)
        assertEquals("safe_ctx-1", serverResumePlan(state, queue, me, setOf(me), "safe_ctx-1")?.context)
        assertNull(serverResumePlan(state, queue, me, setOf(me), "bad context")?.context)
        assertNull(serverResumePlan(state, queue, me, setOf(me))?.context)
        assertEquals(null, serverResumePlan(state.copy(activeDeviceId = "pc"), queue, me, setOf(me, "pc"))?.context)
    }

    @Test
    fun mirrorContextUsesAssociableRemoteQueueAndFallsBackLocally() {
        val shared = RemoteQueue(ver = 3, context = "mirror_ctx-2", items = listOf(song("aaaaaaaaaaa")))
        val state = RemoteState(trackId = "aaaaaaaaaaa", queueVer = 3, index = 0)
        assertEquals("mirror_ctx-2", remoteQueueContextFor(state, shared, usingShared = true, shownContext = "local_ctx"))
        assertEquals(null, remoteQueueContextFor(state.copy(queueVer = 4), shared, usingShared = true, shownContext = "local_ctx"))
        assertEquals(null, remoteQueueContextFor(state, shared.copy(context = "bad ctx"), usingShared = true, shownContext = "local_ctx"))
        assertEquals("local_ctx", remoteQueueContextFor(state, shared, usingShared = false, shownContext = "local_ctx"))
        assertEquals("radio", remoteQueueContextFor(state.copy(queueVer = 0), shared.copy(context = "radio"), true, null))
    }

    @Test
    fun remoteDownloadsQueueActionsInitializeWithContextOrRejectForeignQueue() {
        val withThumb = Song("aaaaaaaaaaa", "A", durationMs = 180_000L, thumb = "https://offline.invalid/a.jpg")
        for (action in listOf("enqueue", "play_next")) {
            val init = planRemoteDownloadsQueueAction(
                action = action,
                song = withThumb,
                remoteQueueEmpty = true,
                remoteQueueContext = null,
            )
            val initSet = assertNotNull(
                init as? RemoteDownloadsQueueAction.SetQueue,
                "empty remote queue must use context-aware set_queue",
            )
            assertEquals("downloads", initSet.context)
            assertTrue(initSet.play)
            assertEquals(listOf(withThumb.videoId), initSet.items.map { it.videoId })
            assertNull(initSet.items.single().thumb, "remote downloads initialization must sanitize artwork")
        }
        val append = planRemoteDownloadsQueueAction(
            action = "play_next",
            song = withThumb,
            remoteQueueEmpty = false,
            remoteQueueContext = "downloads",
        )
        val appendAction = assertNotNull(append as? RemoteDownloadsQueueAction.Append)
        assertEquals("play_next", appendAction.action)
        assertEquals("downloads", appendAction.context)
        assertNull(appendAction.song.thumb)
        assertEquals(
            RemoteDownloadsQueueAction.Rejected,
            planRemoteDownloadsQueueAction("enqueue", withThumb, remoteQueueEmpty = false, remoteQueueContext = "radio"),
        )
        assertEquals(
            RemoteDownloadsQueueAction.Rejected,
            planRemoteDownloadsQueueAction("play_next", withThumb, remoteQueueEmpty = false, remoteQueueContext = null),
        )
    }

    @Test
    fun downloadsInsertionsRejectedAgainstForeignQueueLocallyAndRemotely() = runBlocking {
        val http = HttpClient()
        val prefs = MemoryPrefs()
        val engine = WaveEngine()
        val player = Player(InnerTube(http, prefs), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = WaveDownloads()
        var resolverCalls = 0
        var providerCalls = 0
        player.radioProvider = { providerCalls++; emptyList() }
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            resolverCalls++
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        val connect = newConnectClient(http, prefs)
        val json = Json { encodeDefaults = true }
        try {
            val a = song("aaaaaaaaaaa", "Ordinary")
            val downloaded = Song("ddddddddddd", "Downloaded", durationMs = 180_000L, thumb = "https://offline.invalid/d.jpg")
            player.restore(ResumePoint(listOf(a), 0, 0L, playing = false, context = "radio"))
            awaitRecovery { player.ui.value.current?.videoId == a.videoId && player.ui.value.queueContext == "radio" }

            // Local enqueue/play-next with Downloads origin must reject against a nonempty ordinary queue.
            player.enqueue(downloaded, context = "downloads")
            player.playNext(downloaded, context = "downloads")
            delay(250)
            assertEquals(listOf(a.videoId), player.ui.value.queue.map { it.videoId })
            assertEquals("radio", player.ui.value.queueContext)
            assertEquals(0, resolverCalls, "rejected local Downloads insertions must not trigger resolution")
            assertEquals(0, providerCalls)

            // Incoming Connect commands with a stale Downloads-context sender snapshot must reject at the receiver.
            player.attachConnect(connect)
            val onCmd = requireNotNull(connect.onCmd)
            val args = buildJsonObject {
                put("item", json.encodeToJsonElement(Song.serializer(), downloaded))
                put("context", "downloads")
            }
            assertFalse(onCmd("enqueue", args))
            assertFalse(onCmd("play_next", args))
            delay(250)
            assertEquals(listOf(a.videoId), player.ui.value.queue.map { it.videoId })
            assertEquals("radio", player.ui.value.queueContext)
            assertEquals(0, resolverCalls, "rejected remote Downloads insertions must not trigger resolution")
            assertEquals(0, providerCalls)
        } finally {
            player.shutdown()
            connect.close()
            http.close()
        }
    }

    @Test
    fun yieldTakeFallbackAndSyntheticMarkerPreserveContext() = runBlocking {
        val http = HttpClient()
        val prefs = MemoryPrefs()
        val engine = WaveEngine()
        val downloads = WaveDownloads()
        val resolverIds = ArrayList<String>()
        val lock = Any()
        val player = Player(InnerTube(http, prefs), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        player.radioProvider = { emptyList() }
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            platformLocked(lock) { resolverIds.add(videoId) }
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        val connect = newConnectClient(http, prefs)
        try {
            player.attachConnect(connect)
            val a = song("aaaaaaaaaaa", "A")
            val b = song("bbbbbbbbbbb", "B")
            val c = song("ccccccccccc", "C")
            val d = song("ddddddddddd", "D")
            player.playQueue(listOf(a, b), 0, context = "opaque_7")
            awaitRecovery { player.ui.value.current?.videoId == a.videoId && engine.createdCount() == 1 }

            val yielded = requireNotNull(connect.onYield)()
            val queueObj = yielded["queue"] as JsonObject
            assertEquals("opaque_7", (queueObj["context"] as? JsonPrimitive)?.contentOrNull)

            val onTake = requireNotNull(connect.onTake)
            // Shared queue with matching revision carries its context.
            assertTrue(onTake(
                RemoteState(rev = 1, activeDeviceId = "other", trackId = c.videoId, queueVer = 2, index = 0),
                RemoteQueue(ver = 2, context = "my_ctx-9", items = listOf(c, d)),
                false,
            ))
            awaitRecovery { player.ui.value.current?.videoId == c.videoId && engine.createdCount() == 2 }
            assertEquals("my_ctx-9", player.ui.value.queueContext)

            // Mismatched queue revision discards the stale context.
            assertTrue(onTake(
                RemoteState(rev = 2, activeDeviceId = "other", trackId = c.videoId, queueVer = 5, index = 0),
                RemoteQueue(ver = 2, context = "radio", items = listOf(c)),
                false,
            ))
            awaitRecovery { engine.createdCount() == 3 && player.ui.value.current?.videoId == c.videoId }
            assertNull(player.ui.value.queueContext)

            // Local fallback by matching id uses the matched local context.
            player.playQueue(listOf(a, b), 0, context = "local_ctx-3")
            awaitRecovery { player.ui.value.current?.videoId == a.videoId && engine.createdCount() == 4 }
            assertEquals("local_ctx-3", player.ui.value.queueContext)
            assertTrue(onTake(
                RemoteState(rev = 3, activeDeviceId = "other", trackId = b.videoId, index = 1),
                RemoteQueue(ver = 7, context = "radio", items = emptyList()),
                false,
            ))
            awaitRecovery { player.ui.value.current?.videoId == b.videoId && engine.createdCount() == 5 }
            assertEquals("local_ctx-3", player.ui.value.queueContext)
            assertEquals(listOf(a.videoId, b.videoId), player.ui.value.queue.map { it.videoId })

            // Synthetic take keeps a downloads marker so it never touches the resolver.
            val beforeSynthetic = platformLocked(lock) { resolverIds.toList() }
            assertTrue(onTake(
                RemoteState(rev = 4, activeDeviceId = "other", trackId = "zzzzzzzzzzz", index = 0),
                RemoteQueue(ver = 8, context = "radio", items = emptyList()),
                false,
            ))
            awaitRecovery { player.ui.value.current?.videoId == "zzzzzzzzzzz" }
            assertEquals("downloads", player.ui.value.queueContext)
            assertEquals(
                Song(videoId = "zzzzzzzzzzz", title = "zzzzzzzzzzz", durationMs = 0L),
                player.ui.value.queue.single(),
            )
            awaitRecovery { downloads.attemptsFor("zzzzzzzzzzz") == 1 }
            delay(150)
            assertEquals(beforeSynthetic, platformLocked(lock) { resolverIds.toList() })
        } finally {
            player.shutdown()
            connect.close()
            http.close()
        }
    }

    @Test
    fun pausedRestoreDoesNotRequestRadioOrResolver() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = WaveDownloads()
        var providerCalls = 0
        var resolverCalls = 0
        player.radioProvider = { providerCalls++; emptyList() }
        player.streamResolverDetailed = { _, _, _, _, _, _, _ ->
            resolverCalls++
            waveStream("aaaaaaaaaaa")
        }
        try {
            val a = song("aaaaaaaaaaa", "A")
            player.restore(ResumePoint(listOf(a), 0, 0L, playing = false, context = "radio"))
            awaitRecovery { player.ui.value.current?.videoId == a.videoId && player.ui.value.queueContext == "radio" }
            delay(600)
            assertEquals(0, providerCalls, "paused restore must not request radio")
            assertEquals(0, resolverCalls)
            assertEquals(0, engine.createdCount())
            assertFalse(player.ui.value.wantPlay)
        } finally {
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun pcDownloadsMissIsLocalOnlyWithLocalizedErrorAndPreloadsDoNotSpin() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val downloads = WaveDownloads()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        var providerCalls = 0
        var resolverCalls = 0
        val enricher = WaveEnricher()
        enricher.handler = { _, _ -> song("aaaaaaaaaaa", "Catalog") }
        player.metadataEnricher = enricher
        player.radioProvider = { providerCalls++; emptyList() }
        player.streamResolverDetailed = { _, _, _, _, _, _, _ ->
            resolverCalls++
            waveStream("aaaaaaaaaaa")
        }
        try {
            val a = song("aaaaaaaaaaa", "A")
            player.playQueue(listOf(a), 0, context = "downloads")
            awaitRecovery { player.ui.value.load is Load.Error && !player.ui.value.wantPlay }
            val msg = (player.ui.value.load as Load.Error).message
            assertEquals(tr("Нет локальной копии", "No local copy"), msg)
            assertFalse(msg.contains("resolve failed"))
            assertEquals(0, resolverCalls)
            assertEquals(0, providerCalls)
            assertEquals(0, enricher.callCount())
            assertEquals(1, downloads.attemptsFor(a.videoId))
            assertNull(player.ui.value.details)
        } finally {
            player.shutdown()
            http.close()
        }

        val http2 = HttpClient()
        val engine2 = WaveEngine()
        val downloads2 = WaveDownloads()
        downloads2.files["aaaaaaaaaaa"] = WaveOfflineFile(length = 512L)
        val player2 = Player(InnerTube(http2), http2, engine2, hostDeviceKind = HostDeviceKind.PC)
        player2.downloads = downloads2
        var resolverCalls2 = 0
        var providerCalls2 = 0
        player2.radioProvider = { providerCalls2++; emptyList() }
        player2.streamResolverDetailed = { _, _, _, _, _, _, _ ->
            resolverCalls2++
            waveStream("bbbbbbbbbbb")
        }
        try {
            val a = song("aaaaaaaaaaa", "A")
            val b = song("bbbbbbbbbbb", "B")
            engine2.cursorMs = 170_000L
            player2.playQueue(listOf(a, b), 0, context = "downloads")
            awaitRecovery { engine2.createdCount() == 1 && player2.ui.value.load == Load.Idle }
            awaitRecovery { downloads2.attemptsFor(b.videoId) == 1 }
            delay(600)
            assertEquals(1, downloads2.attemptsFor(b.videoId), "missing preload must stay denied for this attempt")
            assertEquals(0, resolverCalls2)
            assertEquals(0, providerCalls2)
            assertEquals(0, player2.ui.value.index)
            assertFalse(player2.ui.value.load is Load.Error)
            assertEquals(a.videoId, player2.ui.value.current?.videoId)
        } finally {
            player2.shutdown()
            http2.close()
        }
    }

    @Test
    fun smartDownloadsPlaybackUsesBookkeepingOnlyWithoutNetwork() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        engine.trackDurationMs = 1_600L
        val downloads = WaveDownloads(smart = true)
        val file = WaveOfflineFile(length = 512L)
        downloads.files["aaaaaaaaaaa"] = file
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = downloads
        var providerCalls = 0
        var resolverCalls = 0
        player.radioProvider = { providerCalls++; emptyList() }
        player.streamResolverDetailed = { _, _, _, _, _, _, _ ->
            resolverCalls++
            waveStream("aaaaaaaaaaa")
        }
        var clock = 1_000_000L
        player.monoMsOverride = { clock }
        val advancer = launch {
            repeat(30) {
                clock += 130L
                engine.cursorMs += 130L
                delay(60)
            }
        }
        try {
            player.playQueue(listOf(Song("aaaaaaaaaaa", "A", durationMs = 1_600)), 0, context = "downloads")
            awaitRecovery { engine.createdCount() == 1 && player.ui.value.load == Load.Idle }
            awaitRecovery { downloads.heardSongs.isNotEmpty() }
            assertEquals(1, downloads.heardSongs.size)
            assertEquals(listOf(false), downloads.heardAllowNetwork, "downloads playback is bookkeeping-only")
            assertEquals(0, resolverCalls)
            assertEquals(0, providerCalls)
            delay(350)
            assertEquals(0, resolverCalls)
            assertEquals(0, providerCalls)
        } finally {
            advancer.cancel()
            player.shutdown()
            http.close()
        }
    }

    @Test
    fun incomingSetQueueRoundTripsSafeContextAndTreatsUnknownAsRegular() = runBlocking {
        val http = HttpClient()
        val prefs = MemoryPrefs()
        val engine = WaveEngine()
        val player = Player(InnerTube(http, prefs), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = WaveDownloads()
        var providerCalls = 0
        player.radioProvider = { providerCalls++; emptyList() }
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        val connect = newConnectClient(http, prefs)
        val json = Json { encodeDefaults = true }
        try {
            player.attachConnect(connect)
            val onCmd = requireNotNull(connect.onCmd)
            val items = (0 until 4).map { i -> song("track0${i}0000", "T$i") }
            assertTrue(onCmd("set_queue", buildJsonObject {
                put("queue", buildJsonObject {
                    put("context", "inbound_ctx-7")
                    put("items", json.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(Song.serializer()), items))
                })
                put("index", 0)
                put("play", true)
            }))
            awaitRecovery { player.ui.value.current?.videoId == items[0].videoId && engine.createdCount() == 1 }
            assertEquals("inbound_ctx-7", player.ui.value.queueContext)
            delay(300)
            assertEquals(0, providerCalls, "4 remaining means no radio request")

            assertTrue(onCmd("set_queue", buildJsonObject {
                put("queue", buildJsonObject {
                    put("context", "bad context!")
                    put("items", json.encodeToJsonElement(kotlinx.serialization.builtins.ListSerializer(Song.serializer()), listOf(items[0])))
                })
                put("index", 0)
                put("play", false)
            }))
            awaitRecovery { player.ui.value.queueContext == null && engine.createdCount() == 2 }
            assertNull(player.ui.value.queueContext)
        } finally {
            player.shutdown()
            connect.close()
            http.close()
        }
    }

    @Test
    fun staleSameSeedRadioResponseIsIgnored() = runBlocking {
        val http = HttpClient()
        val engine = WaveEngine()
        val player = Player(InnerTube(http), http, engine, hostDeviceKind = HostDeviceKind.PC)
        player.downloads = WaveDownloads()
        val gate = CompletableDeferred<List<Song>>()
        val lock = Any()
        var calls = 0
        player.radioProvider = { _ ->
            val n = platformLocked(lock) {
                calls++
                calls
            }
            if (n == 1) withContext(NonCancellable) { gate.await() } else emptyList()
        }
        player.streamResolverDetailed = { videoId, _, _, _, _, _, _ ->
            waveStream(videoId, itag = 251, contentLength = 1000L, lastModified = "v1")
        }
        try {
            val a = song("aaaaaaaaaaa", "A")
            val stale = song("sssssssssss", "Stale")
            player.playSong(a)
            awaitRecovery { platformLocked(lock) { calls } >= 1 && engine.createdCount() == 1 }
            val oldGen = player.radioGenerationNow()
            player.playSong(a)
            awaitRecovery { platformLocked(lock) { calls } >= 2 && player.ui.value.load == Load.Idle }
            assertTrue(player.radioGenerationNow() > oldGen)
            gate.complete(listOf(stale))
            delay(350)
            assertEquals(listOf(a.videoId), player.ui.value.queue.map { it.videoId }, "stale same-seed radio must be ignored")
        } finally {
            gate.complete(emptyList())
            player.shutdown()
            http.close()
        }
    }
}
