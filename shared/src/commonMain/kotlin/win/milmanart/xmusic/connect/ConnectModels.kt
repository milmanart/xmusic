package win.milmanart.xmusic.connect

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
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
    val volume: Double = 1.0,
    @SerialName("vocal_off") val vocalOff: Boolean = false,
    val quality: String = "auto",
    val shuffle: Boolean = false,
    val repeat: String = "off",
)

/** The shared queue; items are exactly the Connect queue items ([Song] already has the right names). */
@Serializable
data class RemoteQueue(
    val ver: Int = 0,
    val context: String? = null,
    val items: List<Song> = emptyList(),
)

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
