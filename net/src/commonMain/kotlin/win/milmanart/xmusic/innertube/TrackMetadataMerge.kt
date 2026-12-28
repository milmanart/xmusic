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

private const val SEPARATOR_CHARS = ",，、&＆/／|｜;；:：·•・･~～-–—"

private const val COUNT_LABEL =
    """(?:likes?|views?|отметок(?:\s*["«]?нравится["»]?)?|нравится|просмотр(?:ов|ам|ами|ах|ы|а|у|ом|е)?|лайк(?:ов|ам|ами|ах|и|а|у|ом|е)?|j['’]aime|me gusta|mi piace|いいね|再生回数|좋아요|조회수)"""
private const val COUNT_TOKEN =
    """\d[\d\s\u00a0.,]*?[kKmMbB]?(?:\s*(?:тыс\.?|тысяч(?:а|и|у|ей|ами|ах)?|млн|миллион(?:а|ов|у|ом|е|ы|ами|ах)?|млрд|миллиард(?:а|ов|у|ом|е|ы|ами|ах)?|millions?|billions?))?"""

/** Whole YouTube count rows ("Likes: 12K", "12 likes", «Отметок "Нравится": 77 тыс.»), never `10K.Caash`. */
private val COUNT_ROW = Regex(
    """^(?:(?:$COUNT_LABEL)\s*[:：\-–—]?\s*$COUNT_TOKEN|$COUNT_TOKEN\s*$COUNT_LABEL)[\s.!?;:…]*$""",
    RegexOption.IGNORE_CASE,
)

private val ARTWORK_HOST_SUFFIXES = listOf(
    "googleusercontent.com",
    "ggpht.com",
    "ytimg.com",
    "youtube.com",
)

private fun isControl(ch: Char): Boolean {
    val code = ch.code
    return code < 0x20 || code == 0x7F || code in 0x80..0x9F || ch == '\u2028' || ch == '\u2029'
}

private data class ArtistPair(val name: String, val key: String, val id: String)

/**
 * Cleans untrusted display text: strips controls, collapses whitespace, trims and bounds length.
 */
private fun cleanText(raw: String?, max: Int): String? {
    if (raw == null || max <= 0) return null
    val out = StringBuilder(minOf(raw.length, max))
    var pendingSpace = false
    for (ch in raw) {
        if (isControl(ch) || ch.isWhitespace()) {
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

/** Strips controls, collapses whitespace and trims without a display length cap. */
private fun cleanUnboundedText(raw: String?): String? {
    if (raw == null) return null
    val out = StringBuilder(minOf(raw.length, 512))
    var pendingSpace = false
    for (ch in raw) {
        if (isControl(ch) || ch.isWhitespace()) {
            if (out.isNotEmpty()) pendingSpace = true
            continue
        }
        if (pendingSpace) {
            out.append(' ')
            pendingSpace = false
        }
        out.append(ch)
    }
    if (out.isEmpty()) return null
    return out.toString()
}

/**
 * Full normalized match key: strips controls, collapses whitespace, trims and lowercases
 * without display truncation, so names differing after the display limit never collide.
 */
fun normalizeCatalogMatchKey(raw: String?): String? = cleanUnboundedText(raw)?.lowercase()

/** Validates an identifier; blank, control-containing, malformed or oversized IDs are rejected, never shortened. */
fun validCatalogId(raw: String?, max: Int = MAX_ID_CHARS): String? {
    if (raw == null || max <= 0) return null
    val text = raw.trim()
    if (text.isEmpty() || text.length > max) return null
    for (ch in text) {
        if (isControl(ch) || ch.isWhitespace()) return null
        if (!(ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' || ch == '_' || ch == '-')) return null
    }
    return text
}

/** Catalog artwork allowlist: https URLs on trusted host suffixes with a real path, no local paths or truncation. */
fun cleanCatalogArtworkUrl(raw: String?, max: Int = MAX_THUMB_CHARS): String? {
    if (raw == null || max <= 0) return null
    val text = raw.trim()
    if (text.isEmpty() || text.length > max) return null
    if (text.any { isControl(it) || it.isWhitespace() || it == '\\' }) return null
    for (ch in text) {
        val legal = ch in 'a'..'z' || ch in 'A'..'Z' || ch in '0'..'9' ||
            ch in "-._~:/?#[]@!$&'()*+,;=%"
        if (!legal) return null
    }
    for (i in text.indices) {
        if (text[i] != '%') continue
        if (i + 2 >= text.length || !isHexDigit(text[i + 1]) || !isHexDigit(text[i + 2])) return null
    }
    if (!text.startsWith("https://", ignoreCase = true)) return null
    val rest = text.substring(8)
    if (rest.isEmpty()) return null
    val authorityEnd = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
    if (authorityEnd <= 0) return null
    val authority = rest.substring(0, authorityEnd)
    if (authority.any { it == '@' || it == ':' || it == '[' || it == ']' }) return null
    val host = authority.lowercase()
    if (host.isEmpty() || host.startsWith('.') || host.endsWith('.') || host.contains("..")) return null
    if (!host.all { it in 'a'..'z' || it in '0'..'9' || it == '.' || it == '-' }) return null
    if (host.split('.').any { it.isEmpty() || it.startsWith('-') || it.endsWith('-') }) return null
    if (ARTWORK_HOST_SUFFIXES.none { host == it || host.endsWith(".$it") }) return null
    val tail = rest.substring(authorityEnd)
    if (!tail.startsWith("/")) return null
    val pathEnd = tail.indexOfFirst { it == '?' || it == '#' }.let { if (it < 0) tail.length else it }
    val path = tail.substring(0, pathEnd)
    if (path.length <= 1 || path.none { it.isLetterOrDigit() }) return null
    if (path.contains("..")) return null
    return text
}

private fun isHexDigit(ch: Char): Boolean =
    ch in '0'..'9' || ch in 'a'..'f' || ch in 'A'..'F'

private fun isSeparatorOnly(text: String): Boolean =
    text.all { ch -> ch.isWhitespace() || SEPARATOR_CHARS.indexOf(ch) >= 0 }

/** Shared across merge, preview and fallback: empty, separator-only, placeholder and whole count rows are not artists. */
fun isPlaceholderArtistName(raw: String?): Boolean {
    val text = cleanText(raw, MAX_ARTIST_CHARS) ?: return true
    if (isSeparatorOnly(text)) return true
    if (text.lowercase() in PLACEHOLDER_ARTISTS) return true
    if (COUNT_ROW.matches(text)) return true
    return false
}

/** Names repeated anywhere in the input are ambiguous, including beyond the display cap. */
private fun ambiguousArtistKeys(rawNames: List<String>): Set<String> {
    val counts = HashMap<String, Int>()
    for (rawName in rawNames) {
        if (isPlaceholderArtistName(rawName)) continue
        val key = normalizeCatalogMatchKey(rawName) ?: continue
        counts[key] = (counts[key] ?: 0) + 1
    }
    val out = HashSet<String>()
    for ((key, count) in counts) if (count > 1) out += key
    return out
}

/**
 * Parses positional artist names/IDs into display pairs plus full normalized match keys.
 * Unaligned nonempty ID lists are untrusted: every ID becomes blank instead of shifting or padding.
 * Placeholder/separator tokens are dropped together with the ID at their own index.
 * [maxCount] applies only to incoming/candidate data; own pairs keep every valid entry.
 * Candidate names whose full key is ambiguous anywhere in the full input never carry an ID.
 */
private fun cleanArtistPairs(
    rawNames: List<String>,
    rawIds: List<String>,
    maxCount: Int?,
    ambiguousKeys: Set<String> = emptySet(),
): List<ArtistPair> {
    val alignedIds = rawIds.isNotEmpty() && rawIds.size == rawNames.size
    val out = ArrayList<ArtistPair>(minOf(rawNames.size, maxCount ?: rawNames.size))
    for (i in rawNames.indices) {
        if (maxCount != null && out.size >= maxCount) break
        val rawName = rawNames[i]
        val name = if (maxCount == null) {
            cleanUnboundedText(rawName)
        } else {
            cleanText(rawName, MAX_ARTIST_CHARS)
        } ?: continue
        if (isPlaceholderArtistName(rawName)) continue
        val key = normalizeCatalogMatchKey(rawName) ?: continue
        val id = if (alignedIds && key !in ambiguousKeys) validCatalogId(rawIds[i]) ?: "" else ""
        out += ArtistPair(name, key, id)
    }
    return out
}

private fun List<ArtistPair>.toNames(): List<String> = map { it.name }

/** Keeps the ID list aligned when any ID is known; an all-unknown list stays empty as in the old model. */
private fun List<ArtistPair>.toIds(): List<String> =
    if (any { it.id.isNotEmpty() }) map { it.id } else emptyList()

private fun candidateIdsByName(
    pairs: List<ArtistPair>,
    ambiguousKeys: Set<String>,
): Map<String, String> {
    val grouped = HashMap<String, MutableList<String>>()
    for (pair in pairs) {
        grouped.getOrPut(pair.key) { ArrayList() }.add(pair.id)
    }
    val out = HashMap<String, String>()
    for ((key, ids) in grouped) {
        if (key in ambiguousKeys) continue
        val nonEmpty = ids.filter { it.isNotEmpty() }.distinct()
        if (nonEmpty.size != 1) continue
        // A name repeated with a blank/conflicting slot is ambiguous; only identical nonempty IDs are safe.
        if (ids.size > 1 && ids.any { it.isEmpty() }) continue
        out[key] = nonEmpty[0]
    }
    return out
}

private fun ownArtistPairsNeedRepair(rawNames: List<String>, rawIds: List<String>): Boolean {
    val pairs = cleanArtistPairs(rawNames, rawIds, null)
    if (pairs.isEmpty()) return true
    if (pairs.size != rawNames.size) return true
    if (rawIds.isEmpty()) return true
    if (rawIds.size != rawNames.size) return true
    for (i in rawNames.indices) {
        if (validCatalogId(rawIds[i]) == null) return true
    }
    return false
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

    if (ownArtistPairsNeedRepair(artists, artistIds)) return true

    if (cleanText(thumb, MAX_THUMB_CHARS) == null) return true
    if (durationMs <= 0) return true
    if (cleanText(album, MAX_ALBUM_CHARS) == null) return true
    if (validCatalogId(albumId) == null) return true
    return false
}

/**
 * Fills holes in this song from [candidate] (same nonblank videoId required). Existing good fields
 * are preserved, artist lists stay aligned by exact full normalized name, and nothing is changed
 * unless a field is actually filled/cleaned; a no-op returns the original instance.
 */
fun Song.mergeMissing(candidate: Song): Song {
    val selfId = validCatalogId(videoId, MAX_ID_CHARS) ?: return this
    val candidateId = validCatalogId(candidate.videoId, MAX_ID_CHARS) ?: return this
    if (selfId != candidateId) return this

    val ownTitle = cleanUnboundedText(title)?.takeIf { it != selfId }
    val candidateTitle = cleanText(candidate.title, MAX_TITLE_CHARS)?.takeIf { it != candidateId }
    val titleFilled = ownTitle == null && candidateTitle != null
    val newTitle = ownTitle ?: candidateTitle ?: ""

    val ownPairs = cleanArtistPairs(artists, artistIds, null)
    val candidateAmbiguous = ambiguousArtistKeys(candidate.artists)
    val candidatePairs = cleanArtistPairs(
        candidate.artists,
        candidate.artistIds,
        MAX_ARTIST_COUNT,
        candidateAmbiguous,
    )
    val mergedPairs: List<ArtistPair> = if (ownPairs.isEmpty()) {
        // Adopted display names are bounded/cleaned; lossy display names cannot keep an ID for changed text.
        candidatePairs.map { pair ->
            val displayKey = normalizeCatalogMatchKey(pair.name)
            val lossy = pair.key.length >= MAX_ARTIST_CHARS || displayKey != pair.key
            if (lossy) pair.copy(id = "") else pair
        }
    } else {
        val candidateIds = candidateIdsByName(candidatePairs, candidateAmbiguous)
        val ownKeyCounts = ownPairs.groupingBy { it.key }.eachCount()
        ownPairs.map { pair ->
            if (pair.id.isNotEmpty()) pair
            else {
                val filled = if ((ownKeyCounts[pair.key] ?: 0) == 1) candidateIds[pair.key] else null
                if (filled != null) ArtistPair(pair.name, pair.key, filled) else pair
            }
        }
    }
    val newArtists = mergedPairs.toNames()
    val newArtistIds = mergedPairs.toIds()

    val ownThumb = cleanUnboundedText(thumb)
    val newThumb = ownThumb ?: cleanCatalogArtworkUrl(candidate.thumb, MAX_THUMB_CHARS)

    val newDuration = when {
        durationMs > 0 -> durationMs
        candidate.durationMs > 0 -> candidate.durationMs
        else -> durationMs
    }

    val ownAlbum = cleanUnboundedText(album)
    val candidateAlbum = cleanText(candidate.album, MAX_ALBUM_CHARS)
    val ownAlbumId = validCatalogId(albumId)
    val candidateAlbumId = validCatalogId(candidate.albumId)
    val ownAlbumKey = normalizeCatalogMatchKey(album)
    val candidateAlbumKey = normalizeCatalogMatchKey(candidate.album)
    val candidateAlbumDisplayKey = normalizeCatalogMatchKey(candidateAlbum)
    // A bounded/cleaned display album may differ from the original raw name; then its ID is not safe to adopt.
    val candidateAlbumStable = candidateAlbum != null && candidateAlbumKey != null &&
        candidateAlbumKey == candidateAlbumDisplayKey
    val newAlbum: String?
    val newAlbumId: String?
    when {
        ownAlbum != null && ownAlbumId != null -> {
            newAlbum = ownAlbum
            newAlbumId = ownAlbumId
        }
        ownAlbum == null && ownAlbumId == null -> {
            newAlbum = candidateAlbum
            newAlbumId = if (candidateAlbumStable && candidateAlbumId != null) candidateAlbumId else null
        }
        ownAlbum == null -> {
            // Existing ID is preserved; a candidate name is accepted only when stable and its ID matches.
            newAlbumId = ownAlbumId
            newAlbum = if (candidateAlbumStable && candidateAlbumId != null && candidateAlbumId == ownAlbumId) {
                candidateAlbum
            } else {
                null
            }
        }
        else -> {
            // Existing name is preserved; an ID is accepted only from an equal full normalized name.
            newAlbum = ownAlbum
            newAlbumId = if (
                candidateAlbum != null && candidateAlbumId != null &&
                ownAlbumKey != null && candidateAlbumKey == ownAlbumKey
            ) {
                candidateAlbumId
            } else {
                null
            }
        }
    }

    val ownCounterpart = validCatalogId(counterpartId)
    val candidateCounterpart = validCatalogId(candidate.counterpartId)?.takeIf { it != candidateId }
    val newCounterpart = ownCounterpart ?: candidateCounterpart

    val titleChanged = newTitle != title
    val otherChanged = newArtists != artists ||
        newArtistIds != artistIds ||
        newDuration != durationMs ||
        newThumb != thumb ||
        newAlbum != album ||
        newAlbumId != albumId ||
        newCounterpart != counterpartId
    if (!otherChanged && !titleFilled && (!titleChanged || ownTitle == null)) return this
    if (!titleChanged && !otherChanged) return this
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
