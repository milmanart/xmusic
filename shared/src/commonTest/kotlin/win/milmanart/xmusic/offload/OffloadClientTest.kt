package win.milmanart.xmusic.offload

import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import win.milmanart.xmusic.connect.Device
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class OffloadClientTest {
    private fun dev(
        id: String,
        online: Boolean = true,
        gpuHost: Boolean = true,
        hostAvail: Boolean = true,
        p2p: Boolean = false,
        sameLan: Boolean = false,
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

    @Test
    fun stunServersAddedOnlyWhenP2pAllowed() {
        assertEquals(emptyList(), OffloadClient.stunServersFor(null))
        assertEquals(emptyList(), OffloadClient.stunServersFor(dev("a", p2p = false)))
        val stun = OffloadClient.stunServersFor(dev("a", p2p = true))
        assertTrue(stun.any { it.startsWith("stun:") })
    }

    @Test
    fun pickBestHostPrefersSameLanThenLowerLoadAndSkipsOfflineOrSelf() {
        val self = dev("me", sameLan = true)
        val offline = dev("off", online = false, sameLan = true)
        val wanLow = dev("wan", p2p = true, sameLan = false, load = 0.1)
        val lanLoaded = dev("lan2", sameLan = true, load = 0.5)
        val lanIdle = dev("lan1", sameLan = true, load = 0.1)

        val picked = OffloadClient.pickBestHost(listOf(self, offline, wanLow, lanLoaded, lanIdle), selfId = "me")
        assertEquals("lan1", picked?.deviceId)
        assertNull(OffloadClient.pickBestHost(listOf(self, offline), selfId = "me"))
    }

    @Test
    fun hostSignatureChangesWhenLanHintOrP2pFlips() {
        val s1 = OffloadClient.hostSignature(listOf(dev("pc", sameLan = false, p2p = false)), "me")
        val s2 = OffloadClient.hostSignature(listOf(dev("pc", sameLan = true, p2p = false)), "me")
        val s3 = OffloadClient.hostSignature(listOf(dev("pc", sameLan = false, p2p = true)), "me")
        assertTrue(s1.isNotEmpty())
        assertTrue(s1 != s2)
        assertTrue(s1 != s3)
        assertEquals("", OffloadClient.hostSignature(listOf(dev("pc", online = false)), "me"))
    }

    @Test
    fun unreachableHostIsNeverTried() {
        // A phone on mobile data and a PC with host candidates only: ICE cannot succeed, so no attempt at all.
        assertNull(OffloadClient.pickBestHost(listOf(dev("pc", sameLan = false, p2p = false)), selfId = "me"))
        // Same network, or the PC allows the internet path: reachable.
        assertEquals("pc", OffloadClient.pickBestHost(listOf(dev("pc", sameLan = true, p2p = false)), "me")?.deviceId)
        assertEquals("pc", OffloadClient.pickBestHost(listOf(dev("pc", sameLan = false, p2p = true)), "me")?.deviceId)
        // An unreachable host never wins over a reachable one, whatever its load.
        val picked = OffloadClient.pickBestHost(
            listOf(dev("far", sameLan = false, p2p = false, load = 0.0), dev("wan", sameLan = false, p2p = true, load = 0.9)),
            "me",
        )
        assertEquals("wan", picked?.deviceId)
    }

    @Test
    fun failedAttemptsBackOff20sThen1minThen5min() {
        assertEquals(20_000L, OffloadClient.backoffMs(0))
        assertEquals(60_000L, OffloadClient.backoffMs(1))
        assertEquals(300_000L, OffloadClient.backoffMs(2))
        assertEquals(300_000L, OffloadClient.backoffMs(9))
    }
}
