package win.milmanart.xmusic.ui

import win.milmanart.xmusic.innertube.Song
import kotlin.test.Test
import kotlin.test.assertEquals

class ArtistLineTest {
    @Test
    fun spans_sit_where_the_names_sit_in_the_line() {
        val song = Song("v", "Title", listOf("Ado", "Someone"), listOf("UC1", "UC2"))
        val spans = artistSpans(song)
        assertEquals("Ado, Someone", song.artistLine)
        assertEquals(listOf("Ado", "Someone"), spans.map { song.artistLine.substring(it.start, it.end) })
        assertEquals(listOf("UC1", "UC2"), spans.map { it.id })
    }

    @Test
    fun blank_names_keep_their_place_and_their_id() {
        val song = Song("v", "Title", listOf("", "Ado", "  "), listOf("UC0", "UC1", "UC2"))
        val spans = artistSpans(song)
        assertEquals(1, spans.size)
        assertEquals("Ado", song.artistLine.substring(spans[0].start, spans[0].end))
        assertEquals("UC1", spans[0].id)
    }

    @Test
    fun a_song_without_ids_still_has_names() {
        val song = Song("v", "Title", listOf("Ado"))
        assertEquals(listOf(ArtistSpan(0, 3, "Ado", "")), artistSpans(song))
        assertEquals(emptyList(), artistSpans(Song("v", "Title")))
    }
}
