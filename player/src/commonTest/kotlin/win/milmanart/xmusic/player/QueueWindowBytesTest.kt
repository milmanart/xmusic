package win.milmanart.xmusic.player

import kotlinx.serialization.builtins.ListSerializer
import kotlinx.serialization.json.Json
import win.milmanart.xmusic.innertube.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue

class QueueWindowBytesTest {
    @Test
    fun fitConnectWindowShrinksBelowTwentyWhenJsonExceeds200Kb() {
        val huge = "x".repeat(20_000)
        val queue = (0 until 25).map { i ->
            Song(
                videoId = "v${i.toString().padStart(11, '0')}",
                title = "Track $i",
                album = huge,
                thumb = huge,
            )
        }
        val json = Json { encodeDefaults = true }
        val measure: (List<Song>) -> Int = { items ->
            json.encodeToJsonElement(ListSerializer(Song.serializer()), items).toString().encodeToByteArray().size
        }
        assertTrue(measure(queue) > 200_000, "fixture must exceed the broker cap")

        val (start, items) = fitConnectWindow(queue, index = 12, prevStart = null, measureBytes = measure)
        assertTrue(items.size < 20, "window must shrink below the old 20-item floor, got ${items.size}")
        assertTrue(items.isNotEmpty())
        assertTrue(measure(items) <= 200_000, "window JSON must fit 200_000 bytes, got ${measure(items)}")
        val currentOffset = items.indexOfFirst { it.videoId == queue[12].videoId }
        assertTrue(currentOffset >= 0, "current track must stay inside the window")
        assertEquals(12, start + currentOffset)
        assertEquals(queue[12], items[currentOffset])

        // A single oversized item is returned as the final window instead of looping forever.
        val single = listOf(queue[0].copy(album = "y".repeat(250_000)))
        val (singleStart, one) = fitConnectWindow(single, index = 0, prevStart = null, measureBytes = measure)
        assertEquals(0, singleStart)
        assertEquals(1, one.size)
        assertEquals(queue[0].videoId, one[0].videoId)

        // Without byte pressure the regular 200-item window and its previous start are preserved.
        val big = (0 until 1_000).map { i -> Song("w${i.toString().padStart(11, '0')}", "T$i") }
        val (start2, items2) = fitConnectWindow(big, index = 500, prevStart = 400, measureBytes = { 0 })
        assertEquals(400, start2)
        assertEquals(200, items2.size)
        assertEquals(big[500], items2[100])
    }
}
