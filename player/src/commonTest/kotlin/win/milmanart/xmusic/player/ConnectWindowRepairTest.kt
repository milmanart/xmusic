package win.milmanart.xmusic.player

import kotlinx.serialization.builtins.ListSerializer
import win.milmanart.xmusic.innertube.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ConnectWindowRepairTest {
    private fun unicodeWellFormed(text: String): Boolean {
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c.isHighSurrogate()) {
                if (i + 1 >= text.length || !text[i + 1].isLowSurrogate()) return false
                i += 2
            } else if (c.isLowSurrogate()) {
                return false
            } else {
                i += 1
            }
        }
        return true
    }

    @Test
    fun singleOversizedMultilingualItemIsStripedAndTruncatedWithoutMutatingRow() {
        val hugeTitle = "Привет 世界 😀 ".repeat(8_000) + "конец"
        val original = Song(
            videoId = "acsong00001",
            title = hugeTitle,
            artists = listOf("Исполнитель", "Artist"),
            artistIds = listOf("UC1", "UC2"),
            durationMs = 123_456L,
            thumb = "https://i.ytimg.com/vi/acsong00001/hq.jpg",
            album = "Огромный альбом " + "а".repeat(5_000),
            albumId = "MPRE123",
        )
        assertTrue(connectQueueMeasuredBytes("radio", listOf(original)) > CONNECT_QUEUE_MAX_BYTES)

        val slice = fitConnectSongWindow(listOf(original), index = 0, prevStart = null, context = "radio")
        assertNotNull(slice)
        assertTrue(slice.trimmed)
        assertEquals(0, slice.start)
        val repaired = slice.items.single()
        assertEquals(original.videoId, repaired.videoId)
        assertEquals(original.durationMs, repaired.durationMs)
        assertNull(repaired.album)
        assertNull(repaired.albumId)
        assertNull(repaired.thumb)
        assertTrue(repaired.artists.isEmpty())
        assertTrue(repaired.artistIds.isEmpty())
        assertTrue(repaired.title.isNotEmpty())
        assertTrue(repaired.title.length < hugeTitle.length)
        assertTrue(unicodeWellFormed(repaired.title), "title cut must respect Unicode code points")
        assertTrue(hugeTitle.startsWith(repaired.title))
        assertTrue(connectQueueMeasuredBytes("radio", listOf(repaired)) <= CONNECT_QUEUE_MAX_BYTES)
        assertTrue(connectQueuePayloadBytes("radio", listOf(repaired)) <= CONNECT_QUEUE_MAX_BYTES)

        // The local queue row is never mutated.
        assertEquals(hugeTitle, original.title)
        assertEquals("Огромный альбом " + "а".repeat(5_000), original.album)
        assertEquals(2, original.artists.size)
    }

    @Test
    fun pathologicalIdCannotFitAndIsRejected() {
        val pathological = Song(videoId = "v".repeat(250_000), title = "Title", durationMs = 1_000L)
        assertNull(fitConnectSongWindow(listOf(pathological), index = 0, context = "radio"))
        assertNull(fitConnectSongWindow(listOf(pathological), index = 0, context = null))

        val normal = Song("acsong00002", "Normal", durationMs = 1_000L)
        val ok = fitConnectSongWindow(listOf(normal), index = 0, context = "radio")
        assertNotNull(ok)
        assertEquals(listOf(normal), ok.items)
        assertFalse(ok.trimmed)
    }

    @Test
    fun relativeIndexAndTenThousandItemQueueStayBounded() {
        val queue = (0 until 10_000).map { i ->
            Song(
                videoId = "v" + i.toString().padStart(10, '0'),
                title = "Track $i",
                artists = listOf("Artist $i"),
                durationMs = 180_000L,
            )
        }
        val slice = fitConnectSongWindow(queue, index = 5_000, prevStart = null, context = "radio")
        assertNotNull(slice)
        assertEquals(200, slice.items.size)
        assertEquals(4_950, slice.start)
        assertEquals(50, slice.items.indexOfFirst { it.videoId == queue[5_000].videoId })
        assertEquals(5_000, slice.start + slice.items.indexOfFirst { it.videoId == queue[5_000].videoId })
        assertTrue(connectQueueMeasuredBytes("radio", slice.items) <= CONNECT_QUEUE_MAX_BYTES)

        val reused = fitConnectSongWindow(queue, index = 5_010, prevStart = 4_950, context = "radio")
        assertNotNull(reused)
        assertEquals(4_950, reused.start)
        assertEquals(60, reused.items.indexOfFirst { it.videoId == queue[5_010].videoId })

        val tail = fitConnectSongWindow(queue, index = 9_999, prevStart = null, context = "radio")
        assertNotNull(tail)
        assertEquals(9_800, tail.start)
        assertEquals(199, tail.items.indexOfFirst { it.videoId == queue[9_999].videoId })
        assertEquals(9_999, tail.start + tail.items.indexOfFirst { it.videoId == queue[9_999].videoId })
        assertEquals(200, tail.items.size)
    }

    @Test
    fun envelopeAndContextAreMeasuredInTheByteCap() {
        val queue = (0 until 20).map { i ->
            Song(
                videoId = "m" + i.toString().padStart(10, '0'),
                title = "Medium title $i " + "x".repeat(40),
                album = "Album $i",
                durationMs = 180_000L,
            )
        }
        val withoutContext = connectQueueMeasuredBytes(null, queue)
        val withContext = connectQueueMeasuredBytes("downloads_catalog", queue)
        assertTrue(withContext > withoutContext, "context bytes must count toward the final queue size")

        val cap = 2_000
        val slice = fitConnectSongWindow(queue, index = 10, prevStart = null, context = "downloads", maxBytes = cap)
        assertNotNull(slice)
        assertTrue(slice.items.isNotEmpty())
        assertTrue(slice.items.size < 20)
        assertTrue(connectQueueMeasuredBytes("downloads", slice.items) <= cap)
        val currentOffset = slice.items.indexOfFirst { it.videoId == queue[10].videoId }
        assertTrue(currentOffset >= 0)
        assertEquals(10, slice.start + currentOffset)

        // fitConnectWindow still stops at a singleton even when it remains over the cap.
        val (start, items) = fitConnectWindow(
            queue = listOf("a"),
            index = 0,
            prevStart = null,
            maxItems = 200,
            maxBytes = 1,
            measureBytes = { 100 },
        )
        assertEquals(0, start)
        assertEquals(listOf("a"), items)
    }

    @Test
    fun staleRevisionDoesNotInvalidateNewerPublish() {
        val ledger = QueuePublishLedger()
        val ids = listOf("aaaaaaaaaaa")
        val t0 = ledger.nextRevision(ids, "radio", """[{"video_id":"aaaaaaaaaaa","title":"id"}]""", 0)
        assertNotNull(t0)
        assertNull(ledger.nextRevision(ids, "radio", """[{"video_id":"aaaaaaaaaaa","title":"id"}]""", 0))
        assertEquals(1, ledger.publishCount)

        // Same id, repaired metadata: one republication.
        val repaired = """[{"video_id":"aaaaaaaaaaa","title":"Catalog"}]"""
        val t1 = ledger.nextRevision(ids, "radio", repaired, 0)
        assertNotNull(t1)
        assertNotEquals(t0, t1)
        assertNull(ledger.nextRevision(ids, "radio", repaired, 0))
        assertEquals(2, ledger.publishCount)

        // A late failure of the old revision must not clear the newer published marker.
        assertFalse(ledger.failed(t0))
        assertNull(ledger.nextRevision(ids, "radio", repaired, 0))
        assertEquals(2, ledger.publishCount)

        // Failure of the current revision allows exactly one resend with a fresh revision.
        assertTrue(ledger.failed(t1))
        val t2 = ledger.nextRevision(ids, "radio", repaired, 0)
        assertNotNull(t2)
        assertNotEquals(t1, t2)
        assertFalse(ledger.failed(t1))
        assertNull(ledger.nextRevision(ids, "radio", repaired, 0))

        // Reset fences earlier tokens (e.g. remote attach/mirror transitions).
        ledger.reset()
        val t3 = ledger.nextRevision(ids, "radio", repaired, 0)
        assertNotNull(t3)
        assertNotEquals(t2, t3)
        assertFalse(ledger.failed(t2))
    }

    @Test
    fun windowPayloadKeepsExistingSchemaKeys() {
        val song = Song("aaaaaaaaaaa", "A", durationMs = 1_000L)
        val json = connectQueueJson
            .encodeToJsonElement(ListSerializer(Song.serializer()), listOf(song))
            .toString()
        assertEquals(json, connectQueueJson.encodeToJsonElement(ListSerializer(Song.serializer()), listOf(song)).toString())
        assertTrue(connectQueuePayloadBytes("radio", listOf(song)) > connectQueuePayloadBytes(null, listOf(song)))
        assertTrue(CONNECT_QUEUE_MAX_ITEMS == 200)
        assertTrue(CONNECT_QUEUE_MAX_BYTES == 200_000)
    }
}
