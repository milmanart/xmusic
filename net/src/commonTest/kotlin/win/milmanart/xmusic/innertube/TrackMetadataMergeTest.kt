package win.milmanart.xmusic.innertube

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertSame
import kotlin.test.assertTrue

class TrackMetadataMergeTest {
    private fun completeSong(
        videoId: String = "vid00000001",
        title: String = "Song",
        artists: List<String> = listOf("Artist"),
        artistIds: List<String> = listOf("UC_artist"),
        durationMs: Long = 180_000,
        thumb: String? = "https://lh3.googleusercontent.com/thumb",
        album: String? = "Album",
        albumId: String? = "MPREb_album",
        counterpartId: String? = "cp000000001",
    ) = Song(videoId, title, artists, artistIds, durationMs, thumb, album, albumId, counterpartId)

    @Test
    fun needsRepairTriggersOnEveryMetadataHole() {
        assertFalse(completeSong().needsRepair())
        assertTrue(completeSong(videoId = " ").needsRepair())
        assertTrue(completeSong(title = " ").needsRepair())
        assertTrue(completeSong(title = "vid00000001").needsRepair())
        assertTrue(completeSong(artists = emptyList(), artistIds = emptyList()).needsRepair())
        assertTrue(completeSong(artists = listOf("Unknown Artist")).needsRepair())
        assertTrue(completeSong(artists = listOf("Artist", ","), artistIds = listOf("UC_artist", "")).needsRepair())
        assertTrue(completeSong(artists = listOf("Artist", "Likes: 12K"), artistIds = listOf("UC_artist", "")).needsRepair())
        assertTrue(completeSong(artistIds = emptyList()).needsRepair())
        assertTrue(completeSong(artists = listOf("A", "B"), artistIds = listOf("UC_a", "")).needsRepair())
        assertTrue(completeSong(artists = listOf("A", "B"), artistIds = listOf("UC_a")).needsRepair())
        assertTrue(completeSong(thumb = null).needsRepair())
        assertTrue(completeSong(thumb = "   ").needsRepair())
        assertTrue(completeSong(durationMs = 0).needsRepair())
        assertTrue(completeSong(durationMs = -1).needsRepair())
        assertTrue(completeSong(album = null).needsRepair())
        assertTrue(completeSong(album = " ").needsRepair())
        assertTrue(completeSong(albumId = null).needsRepair())
        assertTrue(completeSong(albumId = "").needsRepair())
    }

    @Test
    fun noOpReturnsTheOriginalInstance() {
        val song = completeSong(counterpartId = "cp-existing")
        val candidate = completeSong(
            title = "Other title",
            artists = listOf("Other"),
            artistIds = listOf("UC_other"),
            durationMs = 999_000,
            thumb = "https://example.org/other",
            album = "Other album",
            albumId = "MPREb_other",
            counterpartId = "cp-other",
        )
        assertSame(song, song.mergeMissing(candidate))
        // Same-title candidate alone never counts as a reason to replace anything.
        assertSame(song, song.mergeMissing(song.copy(album = null, albumId = null)))
    }

    @Test
    fun mismatchingOrBlankVideoIdIsRejected() {
        val song = completeSong(title = "vid00000001")
        val merged = song.mergeMissing(completeSong(videoId = "vid00000002", title = "New"))
        assertSame(song, merged)
        assertSame(song, song.mergeMissing(completeSong(videoId = " ", title = "New")))
        val blank = completeSong(videoId = "", title = "")
        assertSame(blank, blank.mergeMissing(completeSong(videoId = "", title = "New")))
    }

    @Test
    fun oldPlaceholderSongIsFilledFromTheCatalogCandidate() {
        val placeholder = Song(
            videoId = "vid00000001",
            title = "vid00000001",
            artists = emptyList(),
            artistIds = emptyList(),
            durationMs = 0,
            thumb = null,
            album = null,
            albumId = null,
        )
        assertTrue(placeholder.needsRepair())
        val candidate = completeSong(
            title = "Real title",
            artists = listOf("Ado", "Second"),
            artistIds = listOf("UC_ado", "UC_second"),
            durationMs = 206_000,
            thumb = "https://lh3.googleusercontent.com/real",
            album = "Real album",
            albumId = "MPREb_real",
            counterpartId = "counterpart01",
        )
        val merged = placeholder.mergeMissing(candidate)
        assertNotSame(placeholder, merged)
        assertEquals("Real title", merged.title)
        assertEquals(listOf("Ado", "Second"), merged.artists)
        assertEquals(listOf("UC_ado", "UC_second"), merged.artistIds)
        assertEquals(206_000, merged.durationMs)
        assertEquals("https://lh3.googleusercontent.com/real", merged.thumb)
        assertEquals("Real album", merged.album)
        assertEquals("MPREb_real", merged.albumId)
        assertEquals("counterpart01", merged.counterpartId)
        assertFalse(merged.needsRepair())
    }

    @Test
    fun validUserMetadataIsPreservedWhileOnlyHolesFill() {
        val userSong = Song(
            videoId = "vid00000001",
            title = "My own title",
            artists = listOf("Ado", "X"),
            artistIds = listOf("UC5D", ""),
            durationMs = 206_000,
            thumb = "https://lh3.googleusercontent.com/old",
            album = "My album",
            albumId = "MPREb_mine",
            counterpartId = "cp-mine",
        )
        val candidate = Song(
            videoId = "vid00000001",
            title = "Catalog title",
            artists = listOf("Ado", "X"),
            artistIds = listOf("UC_different", "UC_X"),
            durationMs = 300_000,
            thumb = "https://lh3.googleusercontent.com/new",
            album = "Different album",
            albumId = "MPREb_other",
            counterpartId = "cp-other",
        )
        val merged = userSong.mergeMissing(candidate)
        assertEquals("My own title", merged.title)
        assertEquals("My album", merged.album)
        assertEquals("MPREb_mine", merged.albumId)
        assertEquals(206_000, merged.durationMs)
        assertEquals("https://lh3.googleusercontent.com/old", merged.thumb)
        assertEquals("cp-mine", merged.counterpartId)
        assertEquals(listOf("Ado", "X"), merged.artists)
        // Existing IDs stay with their own artist; only the blank one is paired by exact name.
        assertEquals(listOf("UC5D", "UC_X"), merged.artistIds)
    }

    @Test
    fun artistIdsArePairedByExactNormalizedNameAndNeverShifted() {
        val song = Song("vid00000001", "T", listOf("Alpha", "Beta"), listOf("UC_a", ""), 1000)
        val candidate = Song(
            "vid00000001", "", listOf("Beta", "Gamma"), listOf("UC_b", "UC_g"), 0,
            thumb = "https://img", album = "Al", albumId = "MPREb_al",
        )
        val merged = song.mergeMissing(candidate)
        assertEquals(listOf("Alpha", "Beta"), merged.artists)
        assertEquals(listOf("UC_a", "UC_b"), merged.artistIds)

        // Candidate's ID belongs to Gamma; it must not be moved onto Alpha.
        val noMatch = Song("vid00000001", "T", listOf("Alpha"), emptyList(), 1000)
        val other = Song("vid00000001", "", listOf("Gamma"), listOf("UC_g"), 0)
        val mergedNoMatch = noMatch.mergeMissing(other)
        assertEquals(listOf("Alpha"), mergedNoMatch.artists)
        assertTrue(mergedNoMatch.artistIds.isEmpty())

        // Conflicting IDs for one candidate name are ambiguous and are not paired.
        val ambiguous = Song("vid00000001", "T", listOf("Alpha", "Beta"), listOf("UC_a", ""), 1000)
        val duplicate = Song("vid00000001", "", listOf("Beta", "Beta"), listOf("UC_b1", "UC_b2"), 0)
        val mergedAmbiguous = ambiguous.mergeMissing(duplicate)
        assertEquals(listOf("UC_a", ""), mergedAmbiguous.artistIds)
    }

    @Test
    fun adoptingAMissingArtistListCopiesNamesAndIdsTogether() {
        val emptyArtists = Song("vid00000001", "T", emptyList(), emptyList(), 1000)
        val candidate = Song(
            "vid00000001", "", listOf("One", "Two"), listOf("UC_one", ""), 0,
            thumb = "https://img", album = "Al", albumId = "MPREb_al",
        )
        val merged = emptyArtists.mergeMissing(candidate)
        assertEquals(listOf("One", "Two"), merged.artists)
        assertEquals(listOf("UC_one", ""), merged.artistIds)
    }

    @Test
    fun placeholderAndSeparatorTokensAreDroppedWithTheirOwnIds() {
        val song = Song(
            videoId = "vid00000001",
            title = "T",
            artists = listOf("Alpha", ",", "Beta", "Likes: 12K", "Unknown Artist"),
            artistIds = listOf("UC_a", "UC_bad_sep", "", "UC_bad_stats", "UC_bad_unknown"),
            durationMs = 1000,
        )
        assertTrue(song.needsRepair())
        val candidate = Song(
            videoId = "vid00000001",
            title = "",
            artists = listOf("Beta"),
            artistIds = listOf("UC_b"),
            thumb = "https://img",
            album = "Al",
            albumId = "MPREb_al",
        )
        val merged = song.mergeMissing(candidate)
        assertEquals(listOf("Alpha", "Beta"), merged.artists)
        assertEquals(listOf("UC_a", "UC_b"), merged.artistIds)
        assertEquals(1000, merged.durationMs)
    }

    @Test
    fun mismatchingAlbumNeverReceivesTheCandidateAlbumId() {
        val song = Song("vid00000001", "T", listOf("Artist"), listOf("UC_a"), 1000, "https://img", "Album A", null)
        assertTrue(song.needsRepair())
        val wrongAlbum = Song("vid00000001", "", listOf("Artist"), listOf("UC_a"), 0, null, "Album B", "MPREb_B")
        val rejected = song.mergeMissing(wrongAlbum)
        assertSame(song, rejected)

        val sameAlbum = Song("vid00000001", "", listOf("Artist"), listOf("UC_a"), 0, null, "album a", "MPREb_A")
        val filled = song.mergeMissing(sameAlbum)
        assertEquals("Album A", filled.album)
        assertEquals("MPREb_A", filled.albumId)

        val blankAlbum = Song("vid00000001", "T", listOf("Artist"), listOf("UC_a"), 1000, "https://img", " ", null)
        val adopted = blankAlbum.mergeMissing(wrongAlbum)
        assertEquals("Album B", adopted.album)
        assertEquals("MPREb_B", adopted.albumId)

        val knownAlbumWithOrphanId = Song("vid00000001", "T", listOf("Artist"), listOf("UC_a"), 1000, "https://img", "Album A", null)
        val orphan = Song("vid00000001", "", listOf("Artist"), listOf("UC_a"), 0, null, null, "MPREb_X")
        val untouched = knownAlbumWithOrphanId.mergeMissing(orphan)
        assertSame(knownAlbumWithOrphanId, untouched)
    }

    @Test
    fun durationIsPreservedWhenKnownAndFilledOnlyWhenUnknown() {
        val known = Song("vid00000001", "T", listOf("Artist"), listOf("UC_a"), 206_000, null, null, null)
        val candidate = Song("vid00000001", "", listOf("Artist"), listOf("UC_a"), 300_000, "https://img", "Al", "MPREb_al")
        val mergedKnown = known.mergeMissing(candidate)
        assertEquals(206_000, mergedKnown.durationMs)
        assertEquals("https://img", mergedKnown.thumb)

        val unknown = known.copy(durationMs = 0)
        val mergedUnknown = unknown.mergeMissing(candidate)
        assertEquals(300_000, mergedUnknown.durationMs)

        val stillUnknown = unknown.mergeMissing(candidate.copy(durationMs = -5))
        assertEquals(0, stillUnknown.durationMs)
    }

    @Test
    fun returnedTextIsBoundedAndControlsAreStripped() {
        val song = Song("vid00000001", "", emptyList(), emptyList(), 0, null, null, null)
        val noisy = "  A\u0000\n\tB\u007f\u0085\u2028C  " + "x".repeat(1200)
        val candidate = Song(
            videoId = "vid00000001",
            title = noisy,
            artists = listOf(noisy),
            artistIds = listOf("UC_" + "i".repeat(200)),
            durationMs = 5000,
            thumb = noisy,
            album = noisy,
            albumId = "MPREb_" + "a".repeat(200),
        )
        val merged = song.mergeMissing(candidate)
        val thumb = merged.thumb!!
        val album = merged.album!!
        val albumId = merged.albumId!!
        assertTrue(merged.title.length <= 300)
        assertTrue(merged.artists.single().length <= 200)
        assertTrue(thumb.length <= 1000)
        assertTrue(album.length <= 300)
        assertTrue(merged.artistIds.single().length <= 64)
        assertTrue(albumId.length <= 64)
        val allText = listOf(merged.title, merged.artists.single(), thumb, album, merged.artistIds.single(), albumId)
        for (text in allText) {
            assertTrue(text.none { ch ->
                val code = ch.code
                code < 0x20 || code == 0x7F || code in 0x80..0x9F || ch == '\u2028' || ch == '\u2029'
            }, "control character in <$text>")
        }
        assertTrue(merged.title.startsWith("A B C"))
    }
}
