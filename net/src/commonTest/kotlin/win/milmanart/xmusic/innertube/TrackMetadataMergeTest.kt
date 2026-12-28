package win.milmanart.xmusic.innertube

import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotSame
import kotlin.test.assertNull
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
        assertTrue(completeSong(artists = listOf("Artist", "12 likes"), artistIds = listOf("UC_artist", "")).needsRepair())
        assertTrue(completeSong(artistIds = emptyList()).needsRepair())
        assertTrue(completeSong(artists = listOf("A", "B"), artistIds = listOf("UC_a", "")).needsRepair())
        assertTrue(completeSong(artists = listOf("A", "B"), artistIds = listOf("UC_a")).needsRepair())
        assertTrue(completeSong(artists = listOf("A"), artistIds = listOf("UC_a", "UC_extra")).needsRepair())
        assertTrue(completeSong(artists = listOf("A"), artistIds = listOf("UC_" + "x".repeat(70))).needsRepair())
        assertTrue(completeSong(thumb = null).needsRepair())
        assertTrue(completeSong(thumb = "   ").needsRepair())
        assertTrue(completeSong(durationMs = 0).needsRepair())
        assertTrue(completeSong(durationMs = -1).needsRepair())
        assertTrue(completeSong(album = null).needsRepair())
        assertTrue(completeSong(album = " ").needsRepair())
        assertTrue(completeSong(albumId = null).needsRepair())
        assertTrue(completeSong(albumId = "").needsRepair())
        assertTrue(completeSong(albumId = "M" + "x".repeat(70)).needsRepair())
    }

    @Test
    fun noOpReturnsTheOriginalInstance() {
        val song = completeSong(counterpartId = "cp-existing")
        val candidate = completeSong(
            title = "Other title",
            artists = listOf("Other"),
            artistIds = listOf("UC_other"),
            durationMs = 999_000,
            thumb = "https://lh3.googleusercontent.com/other",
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
        val oversizedOwnId = completeSong(videoId = "v".repeat(80), title = "")
        assertSame(oversizedOwnId, oversizedOwnId.mergeMissing(completeSong(videoId = "v".repeat(80), title = "T")))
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
            thumb = "https://lh3.googleusercontent.com/img", album = "Al", albumId = "MPREb_al",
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

        // A duplicate receiving-side name is ambiguous too and stays blank.
        val ownNamesakes = Song("vid00000001", "T", listOf("Beta", "Beta"), emptyList(), 1000)
        val single = Song("vid00000001", "", listOf("Beta"), listOf("UC_b"), 0)
        assertTrue(ownNamesakes.mergeMissing(single).artistIds.isEmpty())
    }

    @Test
    fun unalignedArtistListsNeverShiftIdsAndUseOnlyExactNameEvidence() {
        // Compact own IDs [a, c] for three names must not attach c to B; the aligned catalog supplies exact pairs.
        val compact = Song("vid00000001", "T", listOf("A", "B", "C"), listOf("a", "c"), 1000)
        assertTrue(compact.needsRepair())
        val alignedCatalog = Song(
            "vid00000001", "T", listOf("A", "B", "C"), listOf("a", "b", "c"), 1000,
            thumb = "https://lh3.googleusercontent.com/img", album = "Al", albumId = "MPREb_al",
        )
        val repaired = compact.mergeMissing(alignedCatalog)
        assertEquals(listOf("A", "B", "C"), repaired.artists)
        assertEquals(listOf("a", "b", "c"), repaired.artistIds)
        assertFalse(repaired.needsRepair())

        // Opposite direction: the candidate's short ID list is untrusted and never pads onto B.
        val own = Song(
            "vid00000001", "T", listOf("A", "B", "C"), listOf("a", "", "c"), 1000,
            thumb = "https://lh3.googleusercontent.com/img", album = "Al", albumId = "MPREb_al",
        )
        val shortCandidate = Song(
            "vid00000001", "T", listOf("A", "B", "C"), listOf("a", "c"), 1000,
            thumb = "https://lh3.googleusercontent.com/img", album = "Al", albumId = "MPREb_al",
        )
        val untouched = own.mergeMissing(shortCandidate)
        assertSame(own, untouched)
        assertEquals(listOf("a", "", "c"), own.artistIds)

        // Surplus own IDs are uncertain: no wrong positional pairing; exact-name catalog still fills safely.
        val surplusOwn = Song("vid00000001", "T", listOf("A", "B"), listOf("a", "b", "extra"), 1000)
        val filledByCatalog = surplusOwn.mergeMissing(
            Song(
                "vid00000001", "", listOf("A", "B"), listOf("a", "b"), 0,
                thumb = "https://lh3.googleusercontent.com/img", album = "Al", albumId = "MPREb_al",
            ),
        )
        assertEquals(listOf("a", "b"), filledByCatalog.artistIds)

        // Surplus candidate IDs are untrusted as a whole; they cannot shift or pad onto own names.
        val ownBlanks = Song("vid00000001", "T", listOf("A", "B"), emptyList(), 1000)
        val surplusCandidate = Song("vid00000001", "", listOf("A", "B"), listOf("a", "b", "extra"), 0)
        assertTrue(ownBlanks.mergeMissing(surplusCandidate).artistIds.isEmpty())

        // No catalog evidence: uncertain own slots become blank rather than keeping shifted links.
        val cleared = surplusOwn.mergeMissing(Song("vid00000001", "T"))
        assertTrue(cleared.artistIds.isEmpty())
    }

    @Test
    fun explicitMissingIdIsFilledAgainstReversedCandidateNames() {
        val own = Song(
            "vid00000001", "T", listOf("A", "B", "C"), listOf("a", "", "c"), 1000,
            thumb = "https://lh3.googleusercontent.com/img", album = "Al", albumId = "MPREb_al",
        )
        val reversed = Song(
            "vid00000001", "", listOf("C", "B", "A"), listOf("c", "b", "a"), 0,
            thumb = "https://lh3.googleusercontent.com/img", album = "Al", albumId = "MPREb_al",
        )
        val merged = own.mergeMissing(reversed)
        assertEquals(listOf("A", "B", "C"), merged.artists)
        assertEquals(listOf("a", "b", "c"), merged.artistIds)
    }

    @Test
    fun adoptingAMissingArtistListCopiesNamesAndIdsTogether() {
        val emptyArtists = Song("vid00000001", "T", emptyList(), emptyList(), 1000)
        val candidate = Song(
            "vid00000001", "", listOf("One", "Two"), listOf("UC_one", ""), 0,
            thumb = "https://lh3.googleusercontent.com/img", album = "Al", albumId = "MPREb_al",
        )
        val merged = emptyArtists.mergeMissing(candidate)
        assertEquals(listOf("One", "Two"), merged.artists)
        assertEquals(listOf("UC_one", ""), merged.artistIds)

        // A misaligned incoming pair list copies its names but no uncertain IDs.
        val misaligned = Song(
            "vid00000001", "", listOf("One", "Two", "Three"), listOf("UC_one", "UC_two"), 0,
            thumb = "https://lh3.googleusercontent.com/img", album = "Al", albumId = "MPREb_al",
        )
        val adopted = emptyArtists.mergeMissing(misaligned)
        assertEquals(listOf("One", "Two", "Three"), adopted.artists)
        assertTrue(adopted.artistIds.isEmpty())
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
            thumb = "https://lh3.googleusercontent.com/img",
            album = "Al",
            albumId = "MPREb_al",
        )
        val merged = song.mergeMissing(candidate)
        assertEquals(listOf("Alpha", "Beta"), merged.artists)
        assertEquals(listOf("UC_a", "UC_b"), merged.artistIds)
        assertEquals(1000, merged.durationMs)
    }

    @Test
    fun punctuationArtistsAndCountRowsAreClassifiedWithoutFalsePositives() {
        assertFalse(completeSong(artists = listOf("!!!"), artistIds = listOf("UC_bang")).needsRepair())
        assertFalse(completeSong(artists = listOf("10K.Caash"), artistIds = listOf("UC_10k")).needsRepair())
        assertTrue(completeSong(artists = listOf("12 likes"), artistIds = listOf("UC_likes")).needsRepair())
        assertTrue(completeSong(artists = listOf("Likes: 12K"), artistIds = listOf("UC_likes")).needsRepair())
        assertTrue(
            completeSong(
                artists = listOf("Отметок \"Нравится\": 77 тыс."),
                artistIds = listOf("UC_likes"),
            ).needsRepair(),
        )

        // Separator/count tokens are dropped with their own IDs while real punctuation artists survive.
        val mixed = Song(
            "vid00000001", "T",
            listOf("!!!", "12 likes", "10K.Caash", "Unknown"),
            listOf("UC_bang", "UC_likes", "UC_10k", "UC_unknown"),
            1000,
        )
        assertTrue(mixed.needsRepair())
        val merged = mixed.mergeMissing(
            Song("vid00000001", "T", emptyList(), emptyList(), 1000, thumb = "https://lh3.googleusercontent.com/img"),
        )
        assertEquals(listOf("!!!", "10K.Caash"), merged.artists)
        assertEquals(listOf("UC_bang", "UC_10k"), merged.artistIds)
    }

    @Test
    fun thirteenOwnArtistsArePreservedOnUnrelatedArtworkRepair() {
        val names = (1..13).map { "Artist $it" }
        val ids = (1..13).map { "UC_$it" }
        val complete = completeSong(artists = names, artistIds = ids)
        assertFalse(complete.needsRepair())
        val missingThumb = complete.copy(thumb = null)
        assertTrue(missingThumb.needsRepair())
        val repair = Song(
            "vid00000001", "", emptyList(), emptyList(), 0,
            thumb = "https://lh3.googleusercontent.com/new",
        )
        val merged = missingThumb.mergeMissing(repair)
        assertNotSame(missingThumb, merged)
        assertEquals(names, merged.artists)
        assertEquals(ids, merged.artistIds)
        assertEquals("https://lh3.googleusercontent.com/new", merged.thumb)
        // A no-op against an empty candidate keeps the original instance.
        assertSame(complete, complete.mergeMissing(Song("vid00000001", "")))
    }

    @Test
    fun mismatchingAlbumNeverReceivesTheCandidateAlbumId() {
        val song = Song("vid00000001", "T", listOf("Artist"), listOf("UC_a"), 1000, "https://lh3.googleusercontent.com/img", "Album A", null)
        assertTrue(song.needsRepair())
        val wrongAlbum = Song("vid00000001", "", listOf("Artist"), listOf("UC_a"), 0, null, "Album B", "MPREb_B")
        val rejected = song.mergeMissing(wrongAlbum)
        assertSame(song, rejected)

        val sameAlbum = Song("vid00000001", "", listOf("Artist"), listOf("UC_a"), 0, null, "album a", "MPREb_A")
        val filled = song.mergeMissing(sameAlbum)
        assertEquals("Album A", filled.album)
        assertEquals("MPREb_A", filled.albumId)

        val blankAlbum = Song("vid00000001", "T", listOf("Artist"), listOf("UC_a"), 1000, "https://lh3.googleusercontent.com/img", " ", null)
        val adopted = blankAlbum.mergeMissing(wrongAlbum)
        assertEquals("Album B", adopted.album)
        assertEquals("MPREb_B", adopted.albumId)

        val knownAlbumWithOrphanId = Song("vid00000001", "T", listOf("Artist"), listOf("UC_a"), 1000, "https://lh3.googleusercontent.com/img", "Album A", null)
        val orphan = Song("vid00000001", "", listOf("Artist"), listOf("UC_a"), 0, null, null, "MPREb_X")
        val untouched = knownAlbumWithOrphanId.mergeMissing(orphan)
        assertSame(knownAlbumWithOrphanId, untouched)
    }

    @Test
    fun albumConsistencyIsCheckedInBothDirections() {
        val base = completeSong(album = null, albumId = "ID_A")
        // Existing ID is preserved; a conflicting candidate name/id pair is ignored as a no-op.
        assertSame(base, base.mergeMissing(completeSong(album = "Album B", albumId = "ID_B")))
        // A candidate missing its ID cannot supply an unverified name for the existing ID.
        assertSame(base, base.mergeMissing(completeSong(album = "Album B", albumId = null)))
        // Matching ID accepts the name.
        val named = base.mergeMissing(completeSong(album = "Album A", albumId = "ID_A"))
        assertEquals("Album A", named.album)
        assertEquals("ID_A", named.albumId)

        val nameOnly = completeSong(album = "Album A", albumId = null)
        val filledId = nameOnly.mergeMissing(completeSong(album = "album   a", albumId = "ID_A"))
        assertEquals("Album A", filledId.album)
        assertEquals("ID_A", filledId.albumId)
        // Missing candidate ID leaves the row untouched.
        assertSame(nameOnly, nameOnly.mergeMissing(completeSong(album = "Album A", albumId = null)))
        // Conflicting candidate ID/name is rejected.
        assertSame(nameOnly, nameOnly.mergeMissing(completeSong(album = "Album B", albumId = "ID_B")))

        // Both local fields absent: adopt the candidate pair together.
        val bothAbsent = completeSong(album = null, albumId = null)
        val adopted = bothAbsent.mergeMissing(completeSong(album = "Album B", albumId = "ID_B"))
        assertEquals("Album B", adopted.album)
        assertEquals("ID_B", adopted.albumId)
        val adoptedNameOnly = bothAbsent.mergeMissing(completeSong(album = "Album B", albumId = null))
        assertEquals("Album B", adoptedNameOnly.album)
        assertNull(adoptedNameOnly.albumId)

        // Both local fields present: existing pair wins over any candidate.
        val complete = completeSong(album = "Album A", albumId = "ID_A")
        assertSame(complete, complete.mergeMissing(completeSong(album = "Album B", albumId = "ID_B")))
    }

    @Test
    fun fullNormalizedNamesPreventDisplayPrefixCollisions() {
        val localArtist = "A".repeat(200) + "X"
        val otherArtist = "A".repeat(200) + "Y"
        val artistSong = completeSong(artists = listOf(localArtist), artistIds = emptyList())
        val wrongArtist = completeSong(artists = listOf(otherArtist), artistIds = listOf("UC_wrong"))
        assertSame(artistSong, artistSong.mergeMissing(wrongArtist))
        val exactArtist = completeSong(artists = listOf(localArtist), artistIds = listOf("UC_exact"))
        assertEquals(listOf("UC_exact"), artistSong.mergeMissing(exactArtist).artistIds)

        val localAlbum = "B".repeat(300) + "X"
        val otherAlbum = "B".repeat(300) + "Y"
        val albumSong = completeSong(album = localAlbum, albumId = null)
        val wrongAlbum = completeSong(album = otherAlbum, albumId = "MPREb_wrong")
        assertSame(albumSong, albumSong.mergeMissing(wrongAlbum))
        val exactAlbum = completeSong(album = localAlbum, albumId = "MPREb_exact")
        val filled = albumSong.mergeMissing(exactAlbum)
        assertEquals(localAlbum, filled.album)
        assertEquals("MPREb_exact", filled.albumId)
    }

    @Test
    fun controlOnlyTitleIsSanitizedOnPartialRepairButNoOpKeepsIdentity() {
        val invalidTitle = Song(
            videoId = "vid00000001",
            title = "\u0007\u0000",
            artists = listOf("Artist"),
            artistIds = listOf("UC_a"),
            durationMs = 0,
            thumb = "https://lh3.googleusercontent.com/thumb",
            album = "Album",
            albumId = "MPREb_al",
        )
        assertTrue(invalidTitle.needsRepair())
        val partial = invalidTitle.mergeMissing(Song("vid00000001", "", durationMs = 12_345))
        assertNotSame(invalidTitle, partial)
        assertEquals("", partial.title)
        assertEquals(12_345, partial.durationMs)
        assertTrue(partial.title.none { it.code < 0x20 })
        // Nothing to fill: no-op preserves identity even with the invalid original title.
        assertSame(invalidTitle, invalidTitle.mergeMissing(Song("vid00000001", "")))
    }

    @Test
    fun durationIsPreservedWhenKnownAndFilledOnlyWhenUnknown() {
        val known = Song("vid00000001", "T", listOf("Artist"), listOf("UC_a"), 206_000, null, null, null)
        val candidate = Song("vid00000001", "", listOf("Artist"), listOf("UC_a"), 300_000, "https://lh3.googleusercontent.com/img", "Al", "MPREb_al")
        val mergedKnown = known.mergeMissing(candidate)
        assertEquals(206_000, mergedKnown.durationMs)
        assertEquals("https://lh3.googleusercontent.com/img", mergedKnown.thumb)

        val unknown = known.copy(durationMs = 0)
        val mergedUnknown = unknown.mergeMissing(candidate)
        assertEquals(300_000, mergedUnknown.durationMs)

        val stillUnknown = unknown.mergeMissing(candidate.copy(durationMs = -5))
        assertEquals(0, stillUnknown.durationMs)
    }

    @Test
    fun returnedTextIsBoundedAndControlsAreStrippedAndOversizedIdsAreRejected() {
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
        val album = merged.album!!
        // Incoming artwork must also pass the catalog allowlist; arbitrary noisy text is not artwork.
        assertNull(merged.thumb)
        assertTrue(merged.title.length <= 300)
        assertTrue(merged.artists.single().length <= 200)
        assertTrue(album.length <= 300)
        // Oversized identifiers are rejected instead of shortened.
        assertTrue(merged.artistIds.isEmpty())
        assertNull(merged.albumId)
        val allText = listOf(merged.title, merged.artists.single(), album)
        for (text in allText) {
            assertTrue(text.none { ch ->
                val code = ch.code
                code < 0x20 || code == 0x7F || code in 0x80..0x9F || ch == '\u2028' || ch == '\u2029'
            }, "control character in <$text>")
        }
        assertTrue(merged.title.startsWith("A B C"))
    }

    @Test
    fun cyrillicViewCountRowsAndSpacedSeparatorsAreDropped() {
        assertTrue(completeSong(artists = listOf("12 просмотров"), artistIds = listOf("UC_views")).needsRepair())
        assertTrue(completeSong(artists = listOf("2 миллиона просмотров"), artistIds = listOf("UC_views")).needsRepair())
        assertTrue(completeSong(artists = listOf("2 тысячи просмотров"), artistIds = listOf("UC_views")).needsRepair())
        assertTrue(
            completeSong(
                artists = listOf("Отметок \"Нравится\": 77 тыс."),
                artistIds = listOf("UC_likes"),
            ).needsRepair(),
        )
        assertTrue(isPlaceholderArtistName("12 просмотров"))
        assertTrue(isPlaceholderArtistName("2 миллиона просмотров"))
        assertTrue(isPlaceholderArtistName("2 тысячи просмотров"))
        val song = Song(
            videoId = "vid00000001",
            title = "T",
            artists = listOf("Alpha", ", &", "Beta"),
            artistIds = listOf("UC_a", "UC_bad_sep", "UC_b"),
            durationMs = 1000,
        )
        assertTrue(song.needsRepair())
        val candidate = Song(
            videoId = "vid00000001",
            title = "T",
            artists = emptyList(),
            artistIds = emptyList(),
            durationMs = 1000,
            thumb = "https://lh3.googleusercontent.com/new",
            album = "Al",
            albumId = "MPREb_al",
        )
        val merged = song.mergeMissing(candidate)
        assertEquals(listOf("Alpha", "Beta"), merged.artists)
        assertEquals(listOf("UC_a", "UC_b"), merged.artistIds)
        assertFalse(merged.needsRepair())
    }

    @Test
    fun artistCapCannotHideDuplicateNamesBeyondTheRetainedTwelfthPosition() {
        val names = listOf("Alex") + (1..11).map { "Artist $it" } + listOf("Alex")
        val ids = listOf("UC_x") + (1..11).map { "UC_$it" } + listOf("UC_y")
        val thumb = "https://lh3.googleusercontent.com/img"
        val own = Song(
            "vid00000001", "T", listOf("Alex"), emptyList(), 1000,
            thumb = thumb, album = "Al", albumId = "MPREb_al",
        )
        val candidate = Song("vid00000001", "T", names, ids, 1000, thumb = thumb)
        val merged = own.mergeMissing(candidate)
        assertSame(own, merged)
        assertTrue(merged.artistIds.isEmpty())

        // First Alex ID blank, thirteenth Alex has an ID: still ambiguous across the whole input.
        val blankFirst = candidate.copy(artistIds = listOf("") + (1..11).map { "UC_$it" } + listOf("UC_y"))
        assertTrue(own.mergeMissing(blankFirst).artistIds.isEmpty())

        // Adoption preserves nonambiguous IDs but never attaches the ambiguous/duplicated name's ID.
        val empty = Song("vid00000002", "vid00000002", emptyList(), emptyList(), 0)
        val adopted = empty.mergeMissing(candidate.copy(videoId = "vid00000002", title = "T"))
        assertEquals(names.take(12), adopted.artists)
        assertFalse(adopted.artistIds.contains("UC_x"))
        assertFalse(adopted.artistIds.contains("UC_y"))
        assertEquals("", adopted.artistIds.first())
    }

    @Test
    fun directMergeAppliesTheArtworkAllowlistToIncomingThumbnails() {
        val base = Song("vid00000001", "T", listOf("Artist"), listOf("UC_a"), 1000, null, null, null)
        val invalidPath = Song(
            "vid00000001", "T", emptyList(), emptyList(), 0,
            thumb = "C:\\Users\\me\\x.jpg", album = "Al", albumId = "MPREb_al",
        )
        val mergedPath = base.mergeMissing(invalidPath)
        assertNull(mergedPath.thumb)
        assertEquals("Al", mergedPath.album)
        assertEquals("MPREb_al", mergedPath.albumId)

        val malformed = invalidPath.copy(thumb = "https://i.ytimg.com/a%ZZ")
        assertNull(base.mergeMissing(malformed).thumb)

        val valid = invalidPath.copy(thumb = "https://i.ytimg.com/vi/x/hq.jpg")
        assertEquals("https://i.ytimg.com/vi/x/hq.jpg", base.mergeMissing(valid).thumb)
    }

    @Test
    fun malformedShortCatalogNamesNeverAttachIdsToCleanedDisplayNames() {
        val thumb = "https://lh3.googleusercontent.com/img"
        val malformedArtist = Song(
            "vid00000001", "T", listOf("Alex\uD83D"), listOf("UC_x"), 1000,
            thumb = thumb, album = "Al\uD83D", albumId = "MPREb_bad",
        )
        val plain = Song("vid00000001", "T", listOf("Alex"), emptyList(), 1000, thumb = thumb, album = "Al", albumId = null)
        assertTrue(plain.mergeMissing(malformedArtist).artistIds.isEmpty())
        assertNull(plain.mergeMissing(malformedArtist).albumId)

        val empty = Song("vid00000002", "vid00000002", emptyList(), emptyList(), 0)
        val adopted = empty.mergeMissing(malformedArtist.copy(videoId = "vid00000002"))
        assertEquals(listOf("Alex"), adopted.artists)
        assertTrue(adopted.artistIds.isEmpty(), "changed display key must drop the malformed artist ID")
        assertEquals("Al", adopted.album)
        assertNull(adopted.albumId, "changed display key must drop the malformed album ID")
    }

    @Test
    fun validCatalogHelpersRejectInvalidIdentifiersAndArtworkPaths() {
        assertTrue(validCatalogId("vid00000001") == "vid00000001")
        assertNull(validCatalogId("v".repeat(65)))
        assertNull(validCatalogId("bad id"))
        assertNull(validCatalogId("../../etc/passwd"))
        assertNull(validCatalogId("UC\u0000x"))
        assertTrue(cleanCatalogArtworkUrl("https://lh3.googleusercontent.com/thumb") != null)
        assertTrue(cleanCatalogArtworkUrl("https://yt3.ggpht.com/abc=w544-h544") != null)
        assertNull(cleanCatalogArtworkUrl("file:///C:/Users/me/portrait.jpg"))
        assertNull(cleanCatalogArtworkUrl("C:\\Users\\me\\portrait.jpg"))
        assertNull(cleanCatalogArtworkUrl("/home/user/portrait.jpg"))
        assertNull(cleanCatalogArtworkUrl("https://example.com/portrait.jpg"))
        assertNull(cleanCatalogArtworkUrl("http://lh3.googleusercontent.com/thumb"))
        assertNull(cleanCatalogArtworkUrl("https://lh3.googleusercontent.com"))
        assertNull(cleanCatalogArtworkUrl("https://lh3.googleusercontent.com/"))
        assertNull(cleanCatalogArtworkUrl("https://lh3.googleusercontent.com/" + "a".repeat(1200)))
        assertNull(cleanCatalogArtworkUrl("https://user@lh3.googleusercontent.com/thumb"))
        assertNull(cleanCatalogArtworkUrl("https://i.ytimg.com/a%ZZ"))
        assertNull(cleanCatalogArtworkUrl("https://i.ytimg.com/a%2"))
        assertNull(cleanCatalogArtworkUrl("https://i.ytimg.com/a%G0"))
        assertTrue(cleanCatalogArtworkUrl("https://i.ytimg.com/a%20b") != null)
    }
}
