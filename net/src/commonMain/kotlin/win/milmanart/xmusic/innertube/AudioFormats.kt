package win.milmanart.xmusic.innertube

import kotlinx.serialization.Serializable

@Serializable
data class AudioFormat(
    val codec: String = "opus",
    val container: String = "webm",
    val itag: Int = 0,
    val kbps: Int = 0,
    val sampleRateHz: Int = 0,
    val profile: String = "",
) {
    val premium: Boolean get() = itag == 774 || itag == 141
    val mbHour: Int? get() = if (kbps > 0) ((kbps * 450L + 500) / 1000).toInt() else null
}

val AudioFormat.displayCodec: String
    get() = when (codec.trim().lowercase()) {
        "opus" -> "Opus"
        "aac" -> "AAC"
        "vorbis" -> "Vorbis"
        "mp3" -> "MP3"
        "flac" -> "FLAC"
        "pcm" -> "PCM"
        else -> "Audio"
    }

fun AudioFormat.isWebmOpus(): Boolean =
    codec.equals("opus", ignoreCase = true) && container.equals("webm", ignoreCase = true)

data class StreamSupport(val aacLc: Boolean = false, val heAac: Boolean = false)

data class FileIdentity(
    val videoId: String,
    val itag: Int,
    val codec: String,
    val container: String,
    val profile: String,
    val contentLength: Long,
    val indexEnd: Long,
    val lastModified: String?,
)

data class PlaybackDetails(
    val actual: AudioFormat,
    val best: AudioFormat? = null,
    val offline: Boolean = false,
    val remote: Boolean = false,
)
