package win.milmanart.xmusic.innertube

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

private val SONG_VIDEO_TAG = Regex(
    """\s*[(\[]\s*(?:official\s*)?(?:music\s*|lyric\s*|audio\s*)?(?:video|mv|m/v|visualizer|audio)\s*[)\]]""",
    RegexOption.IGNORE_CASE,
)
private val SONG_SPACES = Regex("""\s+""")

/** A playable item; field names match the Connect queue item (docs/ARCHITECTURE.md §6.4). */
@Serializable
data class Song(
    @SerialName("video_id") val videoId: String,
    val title: String,
    val artists: List<String> = emptyList(),
    @SerialName("artist_ids") val artistIds: List<String> = emptyList(),
    @SerialName("duration_ms") val durationMs: Long = 0,
    val thumb: String? = null,
    val album: String? = null,
    @SerialName("album_id") val albumId: String? = null,
    @Transient val counterpartId: String? = null,
) {
    val artistLine: String get() = artists.joinToString(", ")

    /**
     * Title + first artist, normalised: the audio and the video upload of one song have different video ids but the
     * same key (a radio returns both, so the queue showed every song twice). A "(Live)" or "(Remix)" is another song.
     */
    val sameSongKey: Pair<String, String>
        get() = Pair(
            title.replace(SONG_VIDEO_TAG, "").replace(SONG_SPACES, " ").trim().lowercase(),
            (artists.firstOrNull() ?: "").replace(SONG_SPACES, " ").trim().lowercase(),
        )
}

fun List<Song>.dedupeSongs(
    existing: Iterable<Song> = emptyList(),
    excludeIds: Set<String> = emptySet(),
): List<Song> {
    val seenIds = mutableSetOf<String>()
    seenIds += excludeIds
    val seenSongs = mutableSetOf<Pair<String, String>>()
    for (s in existing) {
        seenIds += s.videoId
        s.counterpartId?.let(seenIds::add)
        if (s.title.isNotBlank()) seenSongs += s.sameSongKey
    }
    val out = mutableListOf<Song>()
    for (s in this) {
        val cp = s.counterpartId
        val key = s.sameSongKey
        if (s.videoId in seenIds ||
            (cp != null && cp in seenIds) ||
            (s.title.isNotBlank() && key in seenSongs)
        ) {
            continue
        }
        seenIds += s.videoId
        if (cp != null) seenIds += cp
        if (s.title.isNotBlank()) seenSongs += key
        out += s
    }
    return out
}

/** Signed-in YouTube Music account header, shown separately from the Connect profile. */
@Serializable
data class YouTubeAccountInfo(
    val name: String,
    val email: String? = null,
    val handle: String? = null,
    val avatarUrl: String? = null,
)

data class TrackMedia(
    val clipId: String? = null,
    val year: String? = null,
    val liked: Boolean = false,
    val lyricsId: String? = null,
)
data class TrackLyrics(val text: String, val source: String?, val cues: List<CaptionCue> = emptyList())
data class TrackClip(val url: String, val userAgent: String)
data class CaptionLanguage(val code: String, val name: String)
data class TrackCaptions(val cues: List<CaptionCue>, val language: String)
data class CaptionCue(val startMs: Long, val endMs: Long, val text: String)
data class TrackArtist(
    val portrait: String?,
    val description: String?,
    val name: String? = null,
    val audience: String? = null,
    val songs: List<Song> = emptyList(),
    val shelves: List<Shelf> = emptyList(),
    val allSongsId: String? = null,
)

/** A tile: an album, a playlist, an artist or a single song (home shelves, search rows). */
data class Tile(
    val kind: Kind,
    val id: String,              // browseId (album/playlist/artist) or videoId (song)
    val title: String,
    val subtitle: String,
    val thumb: String?,
    val song: Song? = null,
    val wide: Boolean = false,
) {
    enum class Kind { SONG, ALBUM, PLAYLIST, ARTIST, PROFILE, PODCAST, UPLOAD }
}

data class Shelf(
    val title: String,
    val tiles: List<Tile>,
    val compact: Boolean = false,
    /** Genre/mood navigation buttons (e.g. YouTube Music's "Recommended genres" shelf). */
    val topics: List<DiscoveryTopic> = emptyList(),
)

data class HomeFilter(val title: String, val params: String)
data class HomeFeed(
    val shelves: List<Shelf>,
    val filters: List<HomeFilter>,
    val continuation: String?,
    val visitor: String?,
    val seenContinuations: Set<String> = emptySet(),
)

data class DiscoveryTopic(val title: String, val params: String)
enum class ExploreView(val browseId: String) {
    ALL("FEmusic_explore"), RELEASES("FEmusic_new_releases_albums"),
    CHARTS("FEmusic_charts"), MOODS("FEmusic_moods_and_genres")
}
data class TopicGroup(val title: String, val topics: List<DiscoveryTopic>)
data class HomeDiscovery(val shelves: List<Shelf>, val groups: List<TopicGroup>)

enum class LibraryCategory(val browseId: String) {
    ALL("FEmusic_library_landing"), PLAYLISTS("FEmusic_liked_playlists"),
    SONGS("FEmusic_liked_videos"), ALBUMS("FEmusic_liked_albums"),
    ARTISTS("FEmusic_library_corpus_artists"), PROFILES("FEmusic_library_landing"),
    PODCASTS("FEmusic_library_non_music_audio_list"), UPLOADS("FEmusic_library_privately_owned_tracks")
}
enum class LibraryOrder(val params: String?) {
    ACTIVITY(null), ADDED("ggMGKgQIABAB"), TITLE("ggMGKgQIARAA"), REVERSE_TITLE("ggMGKgQIARAB")
}
data class LibraryPageData(val items: List<Tile>, val next: String?)

data class Collection(
    val browseId: String,
    val isAlbum: Boolean,
    val title: String,
    val subtitle: String,
    val thumb: String?,
    val songs: List<Song>,
    val continuation: String?,
)

data class SearchResults(
    val query: String,
    val songs: List<Song>,
    val albums: List<Tile>,
    val playlists: List<Tile>,
    val videos: List<Song> = emptyList(),
    val artists: List<Tile> = emptyList(),
)

enum class Quality { AUTO, HIGH, LOW }

/** A resolved audio stream. URL and timings are only valid for this session. */
data class StreamInfo(
    val videoId: String,
    val itag: Int,
    val url: String,
    val contentLength: Long,
    val kbps: Int,               // average bitrate, as the desktop shows it
    val durationMs: Long,
    val indexEnd: Long,          // end (exclusive) of the WebM Cues, 0 if unknown
    val client: String,          // InnerTube client that produced the URL
    val userAgent: String,
    val availableAtMs: Long,     // wall clock; googlevideo answers 403 until YouTube's ad slot has passed
    val expiresAtMs: Long,
    val loudnessDb: Double?,
    val codec: String = "opus",
    val container: String = "webm",
    val sampleRateHz: Int = 0,
    val profile: String = "",
    val best: AudioFormat? = null,
    val lastModified: String? = null,
) {
    val format: AudioFormat
        get() = AudioFormat(
            codec = codec,
            container = container,
            itag = itag,
            kbps = kbps,
            sampleRateHz = sampleRateHz,
            profile = profile,
        )

    val identity: FileIdentity
        get() = FileIdentity(
            videoId = videoId,
            itag = itag,
            codec = codec,
            container = container,
            profile = profile,
            contentLength = contentLength,
            indexEnd = indexEnd,
            lastModified = lastModified,
        )

    val premium: Boolean get() = format.premium
    val mbHour: Int? get() = format.mbHour

    /** Codec-aware player badge; offline and existing Opus labels are preserved. */
    val label: String
        get() = if (client == "offline") {
            "Offline"
        } else {
            val name = format.displayCodec
            if (kbps > 0) "$name $kbps" else name
        }
}

class InnerTubeException(
    message: String,
    val unplayable: Boolean = false,
    val playabilityStatus: String? = null,
) : Exception(message) {
    val loginRequired: Boolean get() = playabilityStatus == "LOGIN_REQUIRED"
}

/** The shared resolution was invalidated repeatedly before it could be delivered; no stale URL is returned. */
class StreamStaleException : Exception("stream_stale")

/** The caller's authorization for this resolution was withdrawn before the next resolver/network request. */
class StreamAuthorizationRevoked : Exception("stream_authorization_revoked")

/** The catalog session generation changed before or during a metadata request; no stale result is returned. */
class CatalogStaleException(
    val expectedGeneration: Long,
    val actualGeneration: Long,
) : Exception("catalog_stale")

/** Small persistent key-value store for service data only (never audio). */
interface Prefs {
    fun get(key: String): String?
    fun put(key: String, value: String?)

    /**
     * Sets [key] to [value] (or removes it when null) and reports whether the new state is durably persisted.
     * The default implementation verifies by reading back; durable file/preference stores override it with a
     * checked transactional write so in-memory caching can never produce a false positive.
     */
    fun putDurable(key: String, value: String?): Boolean {
        return try {
            put(key, value)
            get(key) == value
        } catch (_: Throwable) {
            false
        }
    }
}
