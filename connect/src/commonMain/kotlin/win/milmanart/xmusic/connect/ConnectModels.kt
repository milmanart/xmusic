package win.milmanart.xmusic.connect

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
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
    @SerialName("last_action_ts") val lastActionTs: Long = 0,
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
fun List<Song>.remoteTrackIndex(state: RemoteState): Int {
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
fun Json.decodeQueueSong(input: JsonElement): Song? {
    val item = input as? JsonObject ?: return null
    val normalized = if (item["duration_ms"] == JsonNull) JsonObject(item - "duration_ms") else item
    return runCatching { decodeFromJsonElement(Song.serializer(), normalized) }.getOrNull()
}

/**
 * The account's one Focus host as the broker announces it in `welcome` and every `devices` push (§7): null when no
 * device holds the role.
 */
@Serializable
data class HostInfo(
    @SerialName("device_id") val deviceId: String = "",
    val name: String = "",
    val platform: String = "",
    val online: Boolean = false,
)

/** One automatic same-account link prompt pushed by the broker (`link.prompt`). */
data class IncomingLinkPrompt(
    val rid: String,
    val fromDeviceId: String,
    val fromName: String,
    val platform: String,
    val expiresTs: Long,
    /** Opaque local identity so consecutive prompts with equal fields still deliver distinct StateFlow values. */
    val promptId: Long = 0L,
)

enum class LinkAttemptPhase { QUEUED, SHOWN, ENDED }

/** Outgoing automatic link attempt on device A (`link.request` → `link.queued` → `link.shown`). */
data class OutgoingLinkAttempt(
    val attempt: Int,
    val rid: String? = null,
    val toDeviceId: String? = null,
    val expiresTs: Long = 0L,
    val ref: String? = null,
    val phase: LinkAttemptPhase = LinkAttemptPhase.QUEUED,
    val reason: String? = null,
)

/** Public six-digit prompt reference derived from the fresh YouTube offer SID (never a transfer key). */
fun linkShownReference(offerSid: String): String {
    var h = 0xcbf29ce484222325uL
    for (b in "xmusic-link-v1|$offerSid".encodeToByteArray()) {
        h = h xor b.toUByte().toULong()
        h *= 0x100000001b3uL
    }
    return (h % 1_000_000uL).toString().padStart(6, '0')
}

data class PairConfirmRequest(
    val reqId: String,
    val deviceName: String,
    val platform: String,
    val ip: String,
    /**
     * Opaque per-prompt identity. Consecutive prompts with identical payloads still compare unequal in [ConnectUi]
     * so [kotlinx.coroutines.flow.MutableStateFlow] delivers the new value; the older request instance is stale.
     */
    val promptId: Long = 0L,
)

data class HistoryEntry(
    val trackId: String,
    val title: String,
    val deviceId: String?,
    val startedTs: Long?,
    val stoppedTs: Long?,
    val positionMs: Long,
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
    /** The account's one Focus host (`welcome` / `devices`), null when nobody holds the role. */
    val host: HostInfo? = null,
    val activeDeviceId: String? = null,
    val remoteActive: Boolean = false,
    val remoteDeviceName: String? = null,
    val error: String? = null,
    val pairCode: String? = null,
    val pairExpiresTs: Long? = null,
    val pendingPairConfirm: PairConfirmRequest? = null,
    /** True only when the broker welcome advertised `link_prompt_v1: true`. */
    val linkPromptSupported: Boolean = false,
    /** Automatic prompt waiting for device B to show its QR (`link.prompt`); null otherwise. */
    val incomingLinkPrompt: IncomingLinkPrompt? = null,
    /** Outgoing automatic link attempt on A; null when idle. */
    val outgoingLinkAttempt: OutgoingLinkAttempt? = null,
    /** A durable sign-out could not delete the saved credential; auto-restore stays suppressed until it succeeds. */
    val signOutPending: Boolean = false,
    /**
     * True when [signOutPending] is backed by durable recovery evidence (or the credential itself was invalidated),
     * so a restart will retry safely. False means cleanup could not be persisted and must be reported honestly.
     */
    val signOutPendingDurable: Boolean = true,
)

/** Caps of a device that neither plays nor offers a Focus host; the platform replaces them through [ConnectClient.capsProvider]. */
val DEFAULT_DEVICE_CAPS: JsonObject = buildJsonObject {
    put("playback", true)
    put("gpu_host", false)
    put("host_available", false)
    put("host_load", 0.0)
    put("npu", false)
}

/** The broker's `host` object (or null when absent): one Focus host per account (§7). */
fun Json.decodeHostInfo(input: JsonElement?): HostInfo? {
    val obj = input as? JsonObject ?: return null
    return runCatching { decodeFromJsonElement(HostInfo.serializer(), obj) }.getOrNull()
}

/**
 * Which signalling listeners receive one message: `rtc.answer` is the client's, `rtc.offer` the host's;
 * `rtc.ice`/`rtc.close` and an error carrying a sid go to both (each side ignores sids it does not own).
 */
enum class RtcTarget { CLIENT, HOST }

fun rtcTargets(t: String, hasSid: Boolean): Set<RtcTarget> = when (t) {
    "rtc.answer" -> setOf(RtcTarget.CLIENT)
    "rtc.offer" -> setOf(RtcTarget.HOST)
    "rtc.ice", "rtc.close" -> setOf(RtcTarget.CLIENT, RtcTarget.HOST)
    "error" -> if (hasSid) setOf(RtcTarget.CLIENT, RtcTarget.HOST) else emptySet()
    else -> emptySet()
}

/** One `host.release` push: tells the app, returns the new [ConnectUi.host] value. */
fun dispatchHostRelease(
    msg: JsonObject,
    json: Json,
    onRelease: ((HostInfo?) -> Unit)?,
): HostInfo? {
    val host = json.decodeHostInfo(msg["host"])
    onRelease?.invoke(host)
    return host
}

/** `device.update` with the caps from [ConnectClient.capsProvider]; `host_takeover` only when asked. */
fun capsUpdateMessage(caps: JsonObject, hostTakeover: Boolean): JsonObject = buildJsonObject {
    put("t", "device.update")
    put("caps", caps)
    if (hostTakeover) put("host_takeover", true)
}

/** `hello` of every session; [hostTakeover] is true when the user asked for the role while offline. */
fun helloMessage(
    proto: Int,
    device: JsonElement,
    caps: JsonObject,
    hostTakeover: Boolean,
): JsonObject = buildJsonObject {
    put("t", "hello")
    put("proto", proto)
    put("device", device)
    put("caps", caps)
    if (hostTakeover) put("host_takeover", true)
}

/**
 * Remembers a `host_takeover` requested while offline until the next successful `welcome`: the `hello` that follows
 * carries it, and the broker's `welcome` clears it so a later reconnect is not a takeover.
 */
class TakeoverPending {
    @Volatile private var pending = false

    fun request() {
        pending = true
    }

    /** Value to put into the next `hello`. */
    val inHello: Boolean get() = pending

    fun welcomeApplied() {
        pending = false
    }
}

/** Offline a takeover request waits for the next `hello`; online the caller may send `device.update` at once. */
fun capsUpdateAllowed(ready: Boolean, hostTakeover: Boolean, pending: TakeoverPending): Boolean {
    if (!ready) {
        if (hostTakeover) pending.request()
        return false
    }
    return true
}
