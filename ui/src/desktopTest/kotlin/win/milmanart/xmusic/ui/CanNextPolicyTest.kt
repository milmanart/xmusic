package win.milmanart.xmusic.ui

import win.milmanart.xmusic.innertube.Song
import win.milmanart.xmusic.player.PlayerUi
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class CanNextPolicyTest {
    private val one = listOf(Song("aaaaaaaaaaa", "A"))
    private val two = listOf(Song("aaaaaaaaaaa", "A"), Song("bbbbbbbbbbb", "B"))

    @Test
    fun canGoNextRespectsRepeatAllOneAndShuffle() {
        // repeat off: only while there is a track after the current one
        assertTrue(canGoNext(PlayerUi(queue = two, index = 0, repeat = "off", shuffle = false)))
        assertFalse(canGoNext(PlayerUi(queue = two, index = 1, repeat = "off", shuffle = false)))
        // repeat all keeps Next enabled on the last track (wrap to zero)
        assertTrue(canGoNext(PlayerUi(queue = two, index = 1, repeat = "all")))
        assertTrue(canGoNext(PlayerUi(queue = one, index = 0, repeat = "all")))
        // repeat one does not wrap or restart: Next only advances while a later track exists
        assertTrue(canGoNext(PlayerUi(queue = two, index = 0, repeat = "one")))
        assertFalse(canGoNext(PlayerUi(queue = two, index = 1, repeat = "one")))
        assertFalse(canGoNext(PlayerUi(queue = one, index = 0, repeat = "one")))
        // shuffle needs another track to pick (also with repeat one)
        assertTrue(canGoNext(PlayerUi(queue = two, index = 1, shuffle = true)))
        assertTrue(canGoNext(PlayerUi(queue = two, index = 1, repeat = "one", shuffle = true)))
        assertFalse(canGoNext(PlayerUi(queue = one, index = 0, shuffle = true)))
        // an empty queue disables Next even with repeat all / shuffle
        assertFalse(canGoNext(PlayerUi(queue = emptyList(), index = -1, repeat = "all", shuffle = true)))
        assertFalse(canGoNext(PlayerUi()))
    }
}
