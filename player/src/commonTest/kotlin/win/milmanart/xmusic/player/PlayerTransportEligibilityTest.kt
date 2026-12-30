package win.milmanart.xmusic.player

import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.ClusterInfo
import win.milmanart.xmusic.audio.TrackInfo
import win.milmanart.xmusic.innertube.AudioFormat
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertTrue

class PlayerTransportEligibilityTest {
    private val opusWebm = AudioFormat(codec = "opus", container = "webm", itag = 251)
    private val aacMp4 = AudioFormat(codec = "aac", container = "mp4", itag = 140, profile = "lc")
    private val aacAdts = AudioFormat(codec = "aac", container = "adts", itag = 139, profile = "lc")
    private val wav = AudioFormat(codec = "pcm", container = "wav", itag = 0)
    private val flac = AudioFormat(codec = "flac", container = "flac", itag = 0)
    private val mp3 = AudioFormat(codec = "mp3", container = "mp3", itag = 0)
    private val oggVorbis = AudioFormat(codec = "vorbis", container = "ogg", itag = 0)
    private val unknown = AudioFormat(codec = "ac3", container = "mka", itag = 0)

    @Test
    fun webmOnlyTransportStaysSeparateFromLocalPcmFocus() {
        assertTrue(isOffloadTransportEligible("network", opusWebm))
        assertFalse(isOffloadTransportEligible("folder", opusWebm))
        assertFalse(isOffloadTransportEligible("network", aacMp4))
        assertFalse(isOffloadTransportEligible("network", aacAdts))

        // Desktop PCM decoders: AAC and private cached formats are locally separable.
        for (fmt in listOf(opusWebm, aacMp4, aacAdts, wav, flac, mp3, oggVorbis)) {
            assertTrue(isLocalFocusEligible("network", fmt, pcmDecoders = true), "expected local PCM eligibility for $fmt")
        }
        // Folder copies and unsupported media never enter local Focus or offload transport.
        assertFalse(isLocalFocusEligible("folder", opusWebm, pcmDecoders = true))
        assertFalse(isLocalFocusEligible("folder", aacMp4, pcmDecoders = true))
        assertFalse(isLocalFocusEligible("network", unknown, pcmDecoders = true))
        assertFalse(isOffloadTransportEligible("network", unknown))
    }

    @Test
    fun androidAndOtherPlatformsKeepLegacyWebmOpusOnlySemantics() {
        assertTrue(isLocalFocusEligible("network", opusWebm, pcmDecoders = false))
        assertFalse(isLocalFocusEligible("network", aacMp4, pcmDecoders = false))
        assertFalse(isLocalFocusEligible("network", aacAdts, pcmDecoders = false))
        assertFalse(isLocalFocusEligible("folder", opusWebm, pcmDecoders = false))
    }

    @Test
    fun computeInstrumentalRangesMergesLocalAndHostReadySpans() {
        val track = object : AudioTrack {
            override val id: Long = 7L
            override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int = 0
            override fun nextFetch(maxLen: Int): LongRange? = null
            override fun setFetchLimitMs(ms: Long) = Unit
            override fun info(): TrackInfo = TrackInfo(
                headerReady = true, error = false, sampleRate = 48_000, channels = 2, preSkip = 0,
                clusters = 1, durationSamples = 960_000L, contentLength = 100L,
                bytesResident = 100L, pcmBytes = 0L, decodedUntil = 0L,
            )
            override fun release() = Unit
            override fun readBytes(offset: Long, dst: ByteArray, len: Int): Int = 0
            override fun clusterAt(sample: Long): ClusterInfo? = null
            override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean = false
            override fun instReset(host: Boolean): Int = 1
            override fun instReadyUntil(from: Long, host: Boolean): Long = when {
                // local ready [0, 480_000) and host ready [480_000, 720_000)
                !host && from < 480_000L -> 480_000L
                host && from in 480_000L..719_999L -> 720_000L
                else -> from
            }
            override fun hostInstSelected(): Boolean = false
        }
        val ranges = computeInstrumentalRanges(track, 960_000L, cursor = 0L)
        assertEquals(listOf(InstrumentalRange(0L, 15_000L)), ranges)
        assertEquals(emptyList(), computeInstrumentalRanges(track, 0L, cursor = 0L))
    }
}
