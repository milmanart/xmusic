package win.milmanart.xmusic.connect

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import win.milmanart.xmusic.innertube.Song

/** Device info sent in `auth.*` and `hello` (docs/ARCHITECTURE.md §6.1). */
@Serializable
data class DeviceInfo(
    val name: String = "",
    val platform: String = "",
    val model: String = "",
    @SerialName("app_version") val appVersion: String = "",
)

/** One device of the account, as the broker lists it (§6.3). */
@Serializable
data class Device(
    @SerialName("device_id") val deviceId: String = "",
    val name: String = "",
    val platform: String = "",
    val model: String? = null,
    val online: Boolean = false,
    @SerialName("is_active") val isActive: Boolean = false,
    val caps: JsonObject = JsonObject(emptyMap()),
    @SerialName("same_lan_hint") val sameLanHint: Boolean = false,
    @SerialName("last_seen") val lastSeen: Long = 0,
)

/** The one live state of the account (§6.4). Position is extrapolated locally with [ConnectClient.positionNowMs]. */
@Serializable
data class RemoteState(
    val rev: Int = 0,
    @SerialName("active_device_id") val activeDeviceId: String? = null,
    @SerialName("track_id") val trackId: String? = null,
    @SerialName("queue_ver") val queueVer: Int = 0,
    val index: Int = 0,
    @SerialName("position_ms") val positionMs: Long = 0,
    @SerialName("server_ts") val serverTs: Long = 0,
    @SerialName("is_playing") val isPlaying: Boolean = false,
    @SerialName("is_buffering") val isBuffering: Boolean = false,
    val volume: Double = 1.0,
    @SerialName("vocal_off") val vocalOff: Boolean = false,
    val quality: String = "auto",
    val shuffle: Boolean = false,
    val repeat: String = "off",
    @SerialName("playback_meta") val playbackMeta: PlaybackMetadata? = null,
)

@Serializable
data class PlaybackMetadata(
    val stream: PlaybackStream? = null,
    val focus: PlaybackFocus? = null,
    @SerialName("duration_ms") val durationMs: Long? = null,
)

@Serializable
data class PlaybackStream(val codec: String, val kbps: Int, val premium: Boolean = false) {
    val label: String get() = if (kbps > 0) "$codec $kbps" else codec
}

@Serializable
data class PlaybackFocus(val label: String, val ready: Boolean = false)

/** An index from a different queue version can point at an entirely different track. */
internal fun List<Song>.remoteTrackIndex(state: RemoteState): Int {
    val id = state.trackId ?: return -1
    return if (getOrNull(state.index)?.videoId == id) state.index else indexOfFirst { it.videoId == id }
}

/** The shared queue; items are exactly the Connect queue items ([Song] already has the right names). */
@Serializable
data class RemoteQueue(
    val ver: Int = 0,
    val context: String? = null,
    val items: List<Song> = emptyList(),
)

/** The broker sends null for tracks whose duration the desktop client has not resolved yet. */
internal fun Json.decodeQueueSong(input: JsonElement): Song? {
    val item = input as? JsonObject ?: return null
    val normalized = if (item["duration_ms"] == JsonNull) JsonObject(item - "duration_ms") else item
    return runCatching { decodeFromJsonElement(Song.serializer(), normalized) }.getOrNull()
}

/** What the Connect settings card and the devices sheet show. One value, updated by [ConnectClient]. */
data class ConnectUi(
    val linked: Boolean = false,
    val connected: Boolean = false,
    val ready: Boolean = false,
    val accountId: String? = null,
    val deviceId: String? = null,
    val profileName: String? = null,
    val profileEmail: String? = null,
    val devices: List<Device> = emptyList(),
    val activeDeviceId: String? = null,
    val remoteActive: Boolean = false,
    val remoteDeviceName: String? = null,
    val error: String? = null,
    val pairCode: String? = null,
    val pairExpiresTs: Long? = null,
)
