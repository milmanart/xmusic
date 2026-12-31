package win.milmanart.xmusic.app

import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue
import win.milmanart.xmusic.connect.HostInfo

class ConnectBindingSlotTest {
    private class FakeEndpoint {
        var capsProvider: (() -> JsonObject)? = null
        var onHostRelease: ((HostInfo?) -> Unit)? = null
        var onRtc: ((JsonObject) -> Unit)? = null
    }

    @Test
    fun liveClientReplacementRebindsCapsAndRtcSignallingAcrossA_B_A() {
        var capsVersion = 1
        val rtc = ArrayList<JsonObject>()
        val releases = ArrayList<String?>()
        val slot = ConnectBindingSlot<FakeEndpoint>(
            caps = { buildJsonObject { put("version", capsVersion) } },
            onRelease = { host -> releases += host?.deviceId },
            onRtc = { msg -> rtc += msg },
            attach = { endpoint, caps, release, onRtc ->
                endpoint.capsProvider = caps
                endpoint.onHostRelease = release
                endpoint.onRtc = onRtc
            },
            detach = { endpoint, caps, release, onRtc ->
                if (endpoint.capsProvider === caps) endpoint.capsProvider = null
                if (endpoint.onHostRelease === release) endpoint.onHostRelease = null
                if (endpoint.onRtc === onRtc) endpoint.onRtc = null
            },
        )
        val a = FakeEndpoint()
        val b = FakeEndpoint()

        assertTrue(slot.bind(a), "initial A binds")
        assertEquals("1", (assertNotNull(a.capsProvider).invoke()["version"] as JsonPrimitive).content)
        capsVersion = 2
        assertEquals(
            "2",
            (assertNotNull(a.capsProvider).invoke()["version"] as JsonPrimitive).content,
            "capability provider reads live caps",
        )
        assertNotNull(a.onRtc)
        a.onRtc?.invoke(buildJsonObject { put("t", "rtc.offer"); put("n", 1) })
        a.onHostRelease?.invoke(HostInfo(deviceId = "other", name = "PC", platform = "windows", online = true))
        assertEquals(listOf("other"), releases.toList())

        assertTrue(slot.bind(b), "A -> B rebinds")
        assertNull(a.capsProvider, "old client caps provider removed")
        assertNull(a.onRtc, "old client RTC handler removed")
        assertNull(a.onHostRelease, "old client release handler removed")
        assertEquals("2", (assertNotNull(b.capsProvider).invoke()["version"] as JsonPrimitive).content)
        capsVersion = 3
        assertEquals("3", (assertNotNull(b.capsProvider).invoke()["version"] as JsonPrimitive).content)
        b.onRtc?.invoke(buildJsonObject { put("t", "rtc.ice"); put("n", 2) })

        assertTrue(slot.bind(a), "B -> A rebinds back to a fresh A identity")
        assertNull(b.capsProvider)
        assertNull(b.onRtc)
        assertNotNull(a.capsProvider)
        assertNotNull(a.onRtc)
        capsVersion = 4
        assertEquals("4", (assertNotNull(a.capsProvider).invoke()["version"] as JsonPrimitive).content)
        a.onRtc?.invoke(buildJsonObject { put("t", "rtc.close"); put("n", 3) })
        assertEquals(listOf("rtc.offer", "rtc.ice", "rtc.close"), rtc.mapNotNull { (it["t"] as? JsonPrimitive)?.content })
        assertEquals(3, rtc.size)

        assertFalse(slot.bind(a), "same client identity is idempotent")
        assertFalse(slot.bind(null), "null never unbinds or binds")
        assertTrue(slot.current() === a)
        assertTrue(a.onRtc != null && a.capsProvider != null)
    }
}
