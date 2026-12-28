package win.milmanart.xmusic.innertube

private const val MAX_TITLE_CHARS = 300
private const val MAX_ARTIST_CHARS = 200
private const val MAX_ALBUM_CHARS = 300
private const val MAX_ID_CHARS = 64
private const val MAX_THUMB_CHARS = 1000
private const val MAX_ARTIST_COUNT = 12

private val PLACEHOLDER_ARTISTS = setOf(
    "unknown",
    "unknown artist",
    "unknown artists",
    "неизвестный исполнитель",
    "неизвестный артист",
    "неизвестно",
)

/** YouTube count rows ("Likes: 12K", «Отметок "Нравится": 77 тыс.») are not artists. */
private val STATS_ROW = Regex(
    """(?:\b(?:likes?|views?|отметок|нравится|просмотр\w*|j['’]aime|me gusta|mi piace|いいね|再生回数|좋아요|조회수)\b.*\d|\d[\d\s\u00a0.,]*\s*(?:тыс|млн|млрд|k|m|b)\b)""",
    RegexOption.IGNORE_CASE,
)

private data class ArtistPair(val name: String, val id: String)

/** Cleans untrusted display text: strips controls, collapses whitespace, trims and bounds length. */
private fun cleanText(raw: String?, max: Int): String? {
    if (raw == null || max <= 0) return null
    val out = StringBuilder(minOf(raw.length, max))
    var pendingSpace = false
    for (ch in raw) {
        val code = ch.code
        val control = code < 0x20 || code == 0x7F || code in 0x80..0x9F || ch == '\u2028' || ch == '\u2029'
        if (control || ch.isWhitespace()) {
            if (out.isNotEmpty()) pendingSpace = true
            continue
        }
        if (pendingSpace) {
            if (out.length + 1 >= max) break
            out.append(' ')
            pendingSpace = false
        }
        if (out.length >= max) break
        out.append(ch)
    }
    var text = out.toString().trim()
    if (text.length > max) text = text.substring(0, max)
    while (text.isNotEmpty() && text.last().isHighSurrogate()) text = text.dropLast(1)
    return text.ifEmpty { null }
}

private fun cleanId(raw: String?, max: Int = MAX_ID_CHARS): String? = cleanText(raw, max)

private fun normalizedName(raw: String): String? =
    cleanText(raw, MAX_ARTIST_CHARS)?.lowercase()

private fun normalizedAlbum(raw: String): String? =
    cleanText(raw, MAX_ALBUM_CHARS)?.lowercase()

private fun isPlaceholderArtist(raw: String?): Boolean {
    val text = cleanText(raw, MAX_ARTIST_CHARS) ?: return true
    if (text.all { !it.isLetterOrDigit() }) return true
    if (text.lowercase() in PLACEHOLDER_ARTISTS) return true
    if (STATS_ROW.containsMatchIn(text)) return true
    return false
}

/**
 * Cleans a positional artist/name list. Empty, separator-only, placeholder and count-row tokens are
 * dropped together with the ID at their own position, so an ID can never shift onto another artist.
 */
private fun cleanArtistPairs(rawNames: List<String>, rawIds: List<String>): List<ArtistPair> {
    val out = ArrayList<ArtistPair>(minOf(rawNames.size, MAX_ARTIST_COUNT))
    for (i in rawNames.indices) {
        if (out.size >= MAX_ARTIST_COUNT) break
        val name = cleanText(rawNames[i], MAX_ARTIST_CHARS) ?: continue
        if (isPlaceholderArtist(name)) continue
        val id = cleanId(rawIds.getOrNull(i)).orEmpty()
        out += ArtistPair(name, id)
    }
    return out
}

private fun List<ArtistPair>.toNames(): List<String> = map { it.name }

/** Keeps the ID list aligned when any ID is known; an all-unknown list stays empty as in the old model. */
private fun List<ArtistPair>.toIds(): List<String> =
    if (any { it.id.isNotEmpty() }) map { it.id } else emptyList()

private fun candidateIdsByName(pairs: List<ArtistPair>): Map<String, String> {
    val ids = HashMap<String, String>()
    val conflicts = HashSet<String>()
    for (pair in pairs) {
        if (pair.id.isEmpty()) continue
        val key = pair.name.lowercase()
        val existing = ids[key]
        when {
            existing == null -> ids[key] = pair.id
            existing != pair.id -> conflicts += key
        }
    }
    for (key in conflicts) ids.remove(key)
    return ids
}

/**
 * True when [Song] carries a hole that metadata repair may be able to fill:
 * blank or video-id title, missing/placeholder artists, missing/blank/misaligned artist IDs,
 * absent artwork, unknown duration or missing album name/ID.
 */
fun Song.needsRepair(): Boolean {
    val trimmedId = videoId.trim()
    if (trimmedId.isEmpty()) return true
    val cleanedTitle = cleanText(title, MAX_TITLE_CHARS)
    if (cleanedTitle == null || cleanedTitle == trimmedId) return true

    val pairs = cleanArtistPairs(artists, artistIds)
    if (pairs.isEmpty()) return true
    if (pairs.size != artists.size) return true
    if (artistIds.size != artists.size) return true
    for (i in artists.indices) {
        if (cleanId(artistIds.getOrNull(i)).isNullOrEmpty()) return true
    }

    if (cleanText(thumb, MAX_THUMB_CHARS) == null) return true
    if (durationMs <= 0) return true
    if (cleanText(album, MAX_ALBUM_CHARS) == null) return true
    if (cleanId(albumId) == null) return true
    return false
}

/**
 * Fills holes in this song from [candidate] (same nonblank videoId required). Existing good fields
 * are preserved, artist lists stay aligned by exact normalised name, and nothing is changed unless
 * a field is actually filled/cleaned; a no-op returns the original instance.
 */
fun Song.mergeMissing(candidate: Song): Song {
    val selfId = videoId.trim()
    val candidateId = candidate.videoId.trim()
    if (selfId.isEmpty() || candidateId.isEmpty() || selfId != candidateId) return this

    val ownTitle = cleanText(title, MAX_TITLE_CHARS)?.takeIf { it != selfId }
    val candidateTitle = cleanText(candidate.title, MAX_TITLE_CHARS)?.takeIf { it != candidateId }
    val newTitle = ownTitle ?: candidateTitle ?: title

    val ownArtists = cleanArtistPairs(artists, artistIds)
    val candidateArtists = cleanArtistPairs(candidate.artists, candidate.artistIds)
    val mergedArtists: List<ArtistPair> = when {
        ownArtists.isEmpty() -> candidateArtists
        else -> {
            val candidateIds = candidateIdsByName(candidateArtists)
            ownArtists.map { pair ->
                if (pair.id.isNotEmpty()) pair
                else {
                    val filled = candidateIds[pair.name.lowercase()]
                    if (filled != null) ArtistPair(pair.name, filled) else pair
                }
            }
        }
    }
    val newArtists = mergedArtists.toNames()
    val newArtistIds = mergedArtists.toIds()

    val ownThumb = cleanText(thumb, MAX_THUMB_CHARS)
    val newThumb = ownThumb ?: cleanText(candidate.thumb, MAX_THUMB_CHARS)

    val newDuration = when {
        durationMs > 0 -> durationMs
        candidate.durationMs > 0 -> candidate.durationMs
        else -> durationMs
    }

    val ownAlbum = cleanText(album, MAX_ALBUM_CHARS)
    val candidateAlbum = cleanText(candidate.album, MAX_ALBUM_CHARS)
    val ownAlbumId = cleanId(albumId)
    val candidateAlbumId = cleanId(candidate.albumId)
    val newAlbum: String?
    val newAlbumId: String?
    if (ownAlbum == null) {
        newAlbum = candidateAlbum
        newAlbumId = ownAlbumId ?: if (candidateAlbum != null) candidateAlbumId else null
    } else {
        newAlbum = ownAlbum
        val sameAlbum = candidateAlbum != null &&
            normalizedAlbum(candidateAlbum) == normalizedAlbum(ownAlbum)
        newAlbumId = ownAlbumId ?: if (sameAlbum) candidateAlbumId else null
    }

    val ownCounterpart = cleanId(counterpartId)
    val candidateCounterpart = cleanId(candidate.counterpartId)?.takeIf { it != candidateId }
    val newCounterpart = ownCounterpart ?: candidateCounterpart

    if (newTitle == title &&
        newArtists == artists &&
        newArtistIds == artistIds &&
        newDuration == durationMs &&
        newThumb == thumb &&
        newAlbum == album &&
        newAlbumId == albumId &&
        newCounterpart == counterpartId
    ) {
        return this
    }
    return Song(
        videoId = videoId,
        title = newTitle,
        artists = newArtists,
        artistIds = newArtistIds,
        durationMs = newDuration,
        thumb = newThumb,
        album = newAlbum,
        albumId = newAlbumId,
        counterpartId = newCounterpart,
    )
}
