package win.milmanart.xmusic.innertube

import kotlinx.serialization.encodeToString
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.jsonObject
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class AudioFormatContractTest {
    @Test
    fun premiumOnlyForItags774And141() {
        assertTrue(AudioFormat(codec = "aac", container = "mp4", itag = 774).premium)
        assertTrue(AudioFormat(codec = "aac", container = "mp4", itag = 141).premium)
        assertFalse(AudioFormat(codec = "opus", container = "webm", itag = 251).premium)
        assertFalse(AudioFormat(codec = "aac", container = "mp4", itag = 140).premium)
        assertFalse(AudioFormat().premium)
    }

    @Test
    fun consumptionIsRoundedFromAverageKbps() {
        assertNull(AudioFormat().mbHour)
        assertNull(AudioFormat(kbps = 0).mbHour)
        assertEquals(58, AudioFormat(kbps = 128).mbHour)
        assertEquals(115, AudioFormat(kbps = 256).mbHour)
    }

    @Test
    fun jsonRoundTripKeepsOnlyWireFields() {
        val original = AudioFormat(
            codec = "aac",
            container = "mp4",
            itag = 141,
            kbps = 256,
            sampleRateHz = 44100,
            profile = "lc",
        )
        val encoded = Json.encodeToString(original)
        val element = Json.parseToJsonElement(encoded).jsonObject
        assertEquals(setOf("codec", "container", "itag", "kbps", "sampleRateHz", "profile"), element.keys)
        assertEquals(original, Json.decodeFromString<AudioFormat>(encoded))
        assertEquals(AudioFormat(), Json.decodeFromString<AudioFormat>("{}"))
    }

    @Test
    fun supportDefaultsToDisabled() {
        val support = StreamSupport()
        assertFalse(support.aacLc)
        assertFalse(support.heAac)
    }

    @Test
    fun displayNamesAndWebmOpusPredicate() {
        assertEquals("Opus", AudioFormat(codec = "opus", container = "webm").displayCodec)
        assertEquals("AAC", AudioFormat(codec = "aac", container = "mp4").displayCodec)
        assertEquals("Vorbis", AudioFormat(codec = "vorbis", container = "ogg").displayCodec)
        assertEquals("MP3", AudioFormat(codec = "mp3", container = "mp3").displayCodec)
        assertEquals("FLAC", AudioFormat(codec = "flac", container = "flac").displayCodec)
        assertEquals("PCM", AudioFormat(codec = "pcm", container = "wav").displayCodec)
        assertEquals("Audio", AudioFormat(codec = "unknown", container = "x").displayCodec)
        assertEquals("Audio", AudioFormat(codec = "", container = "").displayCodec)

        assertTrue(AudioFormat(codec = "opus", container = "webm").isWebmOpus())
        assertTrue(AudioFormat(codec = "Opus", container = "WebM").isWebmOpus())
        assertFalse(AudioFormat(codec = "opus", container = "ogg").isWebmOpus())
        assertFalse(AudioFormat(codec = "aac", container = "webm").isWebmOpus())
        assertFalse(AudioFormat(codec = "opus", container = "mp4").isWebmOpus())
    }
}
