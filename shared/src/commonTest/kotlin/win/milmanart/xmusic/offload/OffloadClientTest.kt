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
}
