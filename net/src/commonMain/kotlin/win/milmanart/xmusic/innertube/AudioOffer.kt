package win.milmanart.xmusic.innertube

import kotlinx.serialization.json.JsonElement

/** One validated audio representation from a player response. Internal and ephemeral. */
internal data class AudioOffer(
    val format: AudioFormat,
    val identity: FileIdentity,
    val raw: JsonElement,
)
