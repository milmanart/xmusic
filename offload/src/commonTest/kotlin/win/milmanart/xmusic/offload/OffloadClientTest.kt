package win.milmanart.xmusic.offload

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.connect.Device
import win.milmanart.xmusic.platformLocked
import win.milmanart.xmusic.connect.HostInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OffloadClientTest {
    private fun dev(
        id: String,
        online: Boolean = true,
        gpuHost: Boolean = true,
        hostAvail: Boolean = true,
        sameLan: Boolean = true,
        p2p: Boolean = false,
        load: Double = 0.0,
    ): Device = Device(
        deviceId = id,
        name = "PC-$id",
        platform = "windows",
        online = online,
        sameLanHint = sameLan,
        caps = buildJsonObject {
            put("playback", true)
            put("gpu_host", gpuHost)
            put("host_available", hostAvail)
            put("p2p_allowed", p2p)
            put("host_load", load)
        },
    )

    private fun host(id: String = "pc", online: Boolean = true, platform: String = "windows"): HostInfo =
        HostInfo(deviceId = id, name = "PC $id", platform = platform, online = online)

    @Test
    fun pickBestHostIsTheBrokerHostWhenEverythingMatches() {
        val picked = OffloadClient.pickBestHost(listOf(dev("pc"), dev("other")), host("pc"), selfId = "me")
        assertEquals("pc", picked?.deviceId)
    }

    @Test
    fun pickBestHostNeedsEveryCondition() {
        assertNull(OffloadClient.pickBestHost(listOf(dev("pc")), host = null, selfId = "me"))
        assertNull(OffloadClient.pickBestHost(listOf(dev("pc")), host("pc", online = false), selfId = "me"))
        assertNull(OffloadClient.pickBestHost(listOf(dev("pc", online = false)), host("pc"), selfId = "me"))
        assertNull(OffloadClient.pickBestHost(listOf(dev("pc", gpuHost = false)), host("pc"), selfId = "me"))
        assertNull(OffloadClient.pickBestHost(listOf(dev("pc", hostAvail = false)), host("pc"), selfId = "me"))
        assertNull(OffloadClient.pickBestHost(listOf(dev("pc", sameLan = false)), host("pc"), selfId = "me"))
        assertNull(OffloadClient.pickBestHost(listOf(dev("me")), host("me"), selfId = "me"))
        // The broker's host is not in the device list (yet).
        assertNull(OffloadClient.pickBestHost(listOf(dev("other")), host("pc"), selfId = "me"))
    }

    @Test
    fun pickBestHostNeverPicksANonHostDevice() {
        // A perfect host that the broker does not designate must not be tried.
        val devices = listOf(dev("pc"), dev("beast", sameLan = true, load = 0.0))
        assertEquals("pc", OffloadClient.pickBestHost(devices, host("pc"), selfId = "me")?.deviceId)
        // `p2p_allowed` is never read: it neither qualifies a device nor disqualifies the broker's host.
        assertNull(OffloadClient.pickBestHost(listOf(dev("far", sameLan = false, p2p = true)), host("far"), selfId = "me"))
        assertEquals(
            "pc",
            OffloadClient.pickBestHost(listOf(dev("pc", p2p = false)), host("pc"), selfId = "me")?.deviceId,
        )
    }

    @Test
    fun hostSignatureChangesWithEveryInput() {
        val base = OffloadClient.hostSignature(listOf(dev("pc")), host("pc"), selfId = "me")
        assertTrue(base.isNotEmpty())

        assertTrue(base != OffloadClient.hostSignature(listOf(dev("pc")), host("pc", online = false), "me"))
        assertTrue(base != OffloadClient.hostSignature(listOf(dev("pc", online = false)), host("pc"), "me"))
        assertTrue(base != OffloadClient.hostSignature(listOf(dev("pc", gpuHost = false)), host("pc"), "me"))
        assertTrue(base != OffloadClient.hostSignature(listOf(dev("pc", hostAvail = false)), host("pc"), "me"))
        assertTrue(base != OffloadClient.hostSignature(listOf(dev("pc", sameLan = false)), host("pc"), "me"))
        assertTrue(base != OffloadClient.hostSignature(listOf(dev("me")), host("me"), "me"))
        assertTrue(base != OffloadClient.hostSignature(listOf(dev("pc")), host("pc2"), "me"))
        assertEquals("", OffloadClient.hostSignature(listOf(dev("pc")), host = null, selfId = "me"))
        // An unrelated device appearing does not invalidate the host signature.
        assertEquals(
            base,
            OffloadClient.hostSignature(listOf(dev("pc"), dev("other", gpuHost = false)), host("pc"), "me"),
        )
    }

    @Test
    fun brokerErrorWithOurSidFailsTheLinkAtOnceAndSchedulesTheBackoff() {
        var now = 1_000L
        val retry = RetrySchedule { now }
        assertTrue(retry.canTry())

        val error = json("""{"t":"error","sid":"s_1","code":"not_same_lan"}""")
        assertEquals(RtcDecision.Fail("not_same_lan"), clientRtcDecision(error, hostId = "pc", sid = "s_1"))

        // The decision is synchronous: no ICE wait; the next attempt is scheduled 20 s out.
        assertEquals(20_000L, retry.failed())
        assertFalse(retry.canTry())
        now += 19_999L
        assertFalse(retry.canTry())
        now += 1L
        assertTrue(retry.canTry())

        assertEquals(60_000L, retry.failed())
        now += 60_000L
        assertTrue(retry.canTry())
        assertEquals(300_000L, retry.failed())
        now += 300_000L
        assertTrue(retry.canTry())
        assertEquals(300_000L, retry.failed())

        // A network (or host) change resets it.
        retry.reset()
        assertTrue(retry.canTry())
        assertEquals(20_000L, retry.failed())
    }

    @Test
    fun signallingOfOtherSessionsIsIgnored() {
        assertTrue(
            clientRtcDecision(json("""{"t":"error","sid":"s_2","code":"not_host"}"""), "pc", "s_1") is RtcDecision.Ignore,
        )
        assertTrue(
            clientRtcDecision(json("""{"t":"error","code":"not_host"}"""), "pc", "s_1") is RtcDecision.Ignore,
        )
        assertTrue(
            clientRtcDecision(json("""{"t":"rtc.answer","from":"pc","sid":"s_2","sdp":"v=0"}"""), "pc", "s_1") is RtcDecision.Ignore,
        )
        assertTrue(
            clientRtcDecision(json("""{"t":"rtc.answer","from":"spy","sid":"s_1","sdp":"v=0"}"""), "pc", "s_1") is RtcDecision.Ignore,
        )
        assertEquals(
            RtcDecision.Answer("v=0"),
            clientRtcDecision(json("""{"t":"rtc.answer","from":"pc","sid":"s_1","sdp":"v=0"}"""), "pc", "s_1"),
        )
        assertEquals(
            RtcDecision.RemoteIce("candidate:1", "0", 0),
            clientRtcDecision(
                json("""{"t":"rtc.ice","from":"pc","sid":"s_1","candidate":"candidate:1","sdp_mid":"0","sdp_mline_index":0}"""),
                "pc",
                "s_1",
            ),
        )
        assertEquals(
            RtcDecision.Fail("closed by host"),
            clientRtcDecision(json("""{"t":"rtc.close","from":"pc","sid":"s_1"}"""), "pc", "s_1"),
        )
    }

    @Test
    fun instPcmFrameValidationRejectsUnalignedOrNegativeOffset() {
        assertTrue(OffloadClient.validInstPcmFrame(XaFrame(XaFrame.KIND_INST_PCM, 0, 1, 1, 0L, 0, ByteArray(4))))
        assertFalse(OffloadClient.validInstPcmFrame(XaFrame(XaFrame.KIND_SRC_DATA, 0, 1, 1, 0L, 0, ByteArray(4))))
        assertFalse(OffloadClient.validInstPcmFrame(XaFrame(XaFrame.KIND_INST_PCM, 0, 1, 1, -1L, 0, ByteArray(4))))
        assertFalse(OffloadClient.validInstPcmFrame(XaFrame(XaFrame.KIND_INST_PCM, 0, 1, 1, 0L, 0, ByteArray(0))))
        assertFalse(OffloadClient.validInstPcmFrame(XaFrame(XaFrame.KIND_INST_PCM, 0, 1, 1, 0L, 0, ByteArray(5))))
    }

    @Test
    fun failedAttemptsBackOff20sThen1minThen5min() {
        assertEquals(20_000L, OffloadClient.backoffMs(0))
        assertEquals(60_000L, OffloadClient.backoffMs(1))
        assertEquals(300_000L, OffloadClient.backoffMs(2))
        assertEquals(300_000L, OffloadClient.backoffMs(9))
    }

    @Test
    fun applyInstPcmClampsToDurationAndChecksWriteResult() {
        val written = mutableListOf<Triple<Long, Int, Boolean>>()
        val fakeTrack = object : win.milmanart.xmusic.audio.AudioTrack {
            override val id = 1L
            var acceptWrite = true
            override fun feed(offset: Long, data: ByteArray, off: Int, len: Int) = 0
            override fun nextFetch(maxLen: Int): LongRange? = null
            override fun setFetchLimitMs(ms: Long) = Unit
            override fun info() = win.milmanart.xmusic.audio.TrackInfo(
                headerReady = true, error = false, sampleRate = 48000, channels = 2, preSkip = 0,
                clusters = 1, durationSamples = 100L, contentLength = 1000L,
                bytesResident = 1000L, pcmBytes = 0L, decodedUntil = 100L,
            )
            override fun release() = Unit
            override fun readBytes(offset: Long, dst: ByteArray, len: Int) = 0
            override fun clusterAt(sample: Long): win.milmanart.xmusic.audio.ClusterInfo? = null
            override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean {
                written += Triple(firstSample, frames, host)
                return acceptWrite
            }
            override fun instReset(host: Boolean) = 1
            override fun instReadyUntil(from: Long, host: Boolean) = 0L
            override fun hostInstSelected() = false
        }
        assertFalse(OffloadClient.applyInstPcm(fakeTrack, XaFrame(XaFrame.KIND_INST_PCM, 0, 1, 1, 100L, 0, ByteArray(16))))
        assertTrue(OffloadClient.applyInstPcm(fakeTrack, XaFrame(XaFrame.KIND_INST_PCM, 0, 1, 1, 95L, 1, ByteArray(40))))
        assertEquals(listOf(Triple(95L, 5, true)), written)
        fakeTrack.acceptWrite = false
        assertFalse(OffloadClient.applyInstPcm(fakeTrack, XaFrame(XaFrame.KIND_INST_PCM, 0, 1, 1, 0L, 2, ByteArray(8))))
    }

    @Test
    fun closeSerializesCleanupAndDeactivatesLocalFocus() = runBlocking {
        val states = mutableListOf<Boolean>()
        val stateLock = Any()
        fun lastState(): Boolean? = platformLocked(stateLock) { states.lastOrNull() }
        val focus = object : LocalFocus {
            override val state: StateFlow<LocalFocusState> = MutableStateFlow(LocalFocusState.Idle)
            override fun setActive(active: Boolean, now: () -> OffloadNow?) {
                platformLocked(stateLock) { states.add(active) }
            }
            override fun onSeek() {}
            override fun onTrackChanged() {}
        }
        val track = object : win.milmanart.xmusic.audio.AudioTrack {
            override val id = 1L
            override fun feed(offset: Long, data: ByteArray, off: Int, len: Int) = 0
            override fun nextFetch(maxLen: Int): LongRange? = null
            override fun setFetchLimitMs(ms: Long) = Unit
            override fun info() = win.milmanart.xmusic.audio.TrackInfo(
                headerReady = true, error = false, sampleRate = 48000, channels = 2, preSkip = 0,
                clusters = 1, durationSamples = 100L, contentLength = 1000L,
                bytesResident = 1000L, pcmBytes = 0L, decodedUntil = 100L,
            )
            override fun release() = Unit
            override fun readBytes(offset: Long, dst: ByteArray, len: Int) = 0
            override fun clusterAt(sample: Long): win.milmanart.xmusic.audio.ClusterInfo? = null
            override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean) = false
            override fun instReset(host: Boolean) = 1
            override fun instReadyUntil(from: Long, host: Boolean) = 0L
            override fun hostInstSelected() = false
        }
        val client = OffloadClient(connect = { null }, localFocus = focus)
        client.now = { OffloadNow(track, "t1", "251", 48000L, 0L, playing = true) }
        client.setEnabled(true)
        val deadline = Platform.monoMs() + 3_000_000L
        while (Platform.monoMs() < deadline && lastState() != true) delay(20)
        assertTrue(lastState() == true, "local focus should be active before close: $states")
        client.close()
        client.close()  // idempotent, concurrent-safe
        assertTrue(lastState() == false, "close must deactivate local focus: $states")
        assertEquals(OffloadStatus.IDLE, client.status.value)
    }

    private fun json(text: String): JsonObject = Json.parseToJsonElement(text) as JsonObject
}
