package win.milmanart.xmusic.player

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertSame
import kotlin.test.assertTrue

/** AC34.2 / AC34.4: the Connect queue window and the radio trim are pure, so the limits are checked without a player. */
class QueueWindowTest {
    @Test
    fun shortQueueIsSentWhole() {
        assertEquals(0, connectWindow(size = 0, index = -1, prevStart = null))
        assertEquals(0, connectWindow(size = 1, index = 0, prevStart = null))
        assertEquals(0, connectWindow(size = 200, index = 199, prevStart = 400))
        assertEquals(0, connectWindow(size = 50, index = 10, prevStart = 7))
    }

    @Test
    fun longQueueStartsFiftyBeforeThePlayhead() {
        assertEquals(0, connectWindow(size = 1_000, index = 5, prevStart = null))
        assertEquals(50, connectWindow(size = 1_000, index = 100, prevStart = null))
        assertEquals(450, connectWindow(size = 1_000, index = 500, prevStart = null))
        // The window never runs past the end of the queue.
        assertEquals(800, connectWindow(size = 1_000, index = 950, prevStart = null))
    }

    @Test
    fun previousStartIsReusedWhileThePlayheadStaysInside() {
        // index - prevStart is inside [0, 180) and the whole window fits.
        assertEquals(400, connectWindow(size = 1_000, index = 500, prevStart = 400))
        assertEquals(400, connectWindow(size = 1_000, index = 400, prevStart = 400))
        assertEquals(400, connectWindow(size = 1_000, index = 579, prevStart = 400))
    }

    @Test
    fun previousStartIsDroppedWhenStaleOrOutsideTheQueue() {
        // Too far ahead: 590 - 400 = 190 >= 180.
        assertEquals(540, connectWindow(size = 1_000, index = 590, prevStart = 400))
        // Behind the previous window.
        assertEquals(150, connectWindow(size = 1_000, index = 200, prevStart = 400))
        // prevStart + max > size: only 100 items left after 900.
        assertEquals(800, connectWindow(size = 1_000, index = 950, prevStart = 900))
        // Nonsense values fall back to the computed start.
        assertEquals(450, connectWindow(size = 1_000, index = 500, prevStart = -5))
        // The playhead is behind the previous window: a negative relative index is not sent.
        assertEquals(50, connectWindow(size = 1_000, index = 100, prevStart = 150))
    }

    @Test
    fun customMaxIsHonoured() {
        assertEquals(0, connectWindow(size = 250, index = 240, prevStart = null, max = 250))
        assertEquals(50, connectWindow(size = 400, index = 100, prevStart = null, max = 250))
        assertEquals(10, connectWindow(size = 1_000, index = 60, prevStart = null, max = 60))
    }

    @Test
    fun radioTrimDropsOnlyPlayedTracks() {
        val queue = (0 until 300).toList()
        val (trimmed, index) = trimPlayed(queue, index = 101)
        // Only the oldest played track goes; the upcoming radio tail stays.
        assertEquals(299, trimmed.size)
        assertEquals(1, trimmed.first())
        assertEquals(299, trimmed.last())
        assertEquals(100, index)
        assertEquals(101, trimmed[index])
    }

    @Test
    fun radioTrimKeepsShortQueuesAndKeepsTheCurrentTrack() {
        val short = (0 until 100).toList()
        assertSame(short, trimPlayed(short, index = 100).first)
        assertEquals(100, trimPlayed(short, index = 100).second)
        assertSame(short, trimPlayed(short, index = 7).first)
        assertEquals(7, trimPlayed(short, index = 7).second)

        val queue = (0 until 1_000).toList()
        for (at in listOf(101, 500, 999)) {
            val (trimmed, index) = trimPlayed(queue, index = at, keep = 100)
            assertTrue(index in trimmed.indices)
            assertEquals(100, index)
            assertEquals(at, trimmed[index])
        }
    }
}
