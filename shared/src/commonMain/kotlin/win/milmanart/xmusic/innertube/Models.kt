package win.milmanart.xmusic.innertube

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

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
) {
    val artistLine: String get() = artists.joinToString(", ")
}

/** A tile: an album, a playlist, an artist or a single song (home shelves, search rows). */
data class Tile(
    val kind: Kind,
    val id: String,              // browseId (album/playlist/artist) or videoId (song)
    val title: String,
    val subtitle: String,
    val thumb: String?,
    val song: Song? = null,
) {
    enum class Kind { SONG, ALBUM, PLAYLIST, ARTIST }
}

data class Shelf(val title: String, val tiles: List<Tile>)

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
)

enum class Quality { AUTO, HIGH, LOW }

/** A resolved audio stream (Opus in WebM). URL and timings are only valid for this session. */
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
) {
    /** «Opus 160»: the player badge, same text as on the PC. */
    val label: String get() = if (kbps > 0) "Opus $kbps" else "Opus"
}

class InnerTubeException(message: String, val unplayable: Boolean = false) : Exception(message)

/** Small persistent key-value store for service data only (never audio). */
interface Prefs {
    fun get(key: String): String?
    fun put(key: String, value: String?)
}
