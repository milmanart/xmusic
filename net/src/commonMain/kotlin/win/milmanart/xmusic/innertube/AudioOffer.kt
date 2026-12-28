package win.milmanart.xmusic.innertube

import kotlinx.serialization.json.JsonElement

/** Normalized streaming source of one offer, shared by parsing, evidence and URL solving. */
internal sealed class AudioOfferSource {
    abstract val url: String

    data class Direct(override val url: String) : AudioOfferSource()
    data class Cipher(
        override val url: String,
        val sp: String,
        val signature: String?,
    ) : AudioOfferSource()
}

/** One validated audio representation from a player response. Internal and ephemeral. */
internal data class AudioOffer(
    val format: AudioFormat,
    val identity: FileIdentity,
    val raw: JsonElement,
    val source: AudioOfferSource,
    val urlExpiresAtMs: Long?,
)
