package win.milmanart.xmusic.connect

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

/** B3-1 / B3-2: the host role and its signalling, without a socket. */
class ConnectHostTest {
    private val json = Json {
        ignoreUnknownKeys = true
        isLenient = true
        explicitNulls = false
        encodeDefaults = false
    }

    private val welcome = json.parseToJsonElement(
        """
        {
          "t":"welcome",
          "account_id":"a1",
          "device_id":"me",
          "devices":[
            {"device_id":"pc","name":"PC","platform":"windows","online":true,
             "same_lan_hint":true,"caps":{"gpu_host":true,"host_available":true}},
            {"device_id":"phone","name":"Phone","platform":"android","online":true,
             "same_lan_hint":true,"caps":{"gpu_host":false,"host_available":false}}
          ],
          "host":{"device_id":"pc","name":"PC","platform":"windows","online":true}
        }
        """.trimIndent(),
    ) as JsonObject

    @Test
    fun hostInfoIsParsedFromWelcomeAndDevicesPushes() {
        val host = json.decodeHostInfo(welcome["host"])
        assertNotNull(host)
        assertEquals("pc", host.deviceId)
        assertEquals("PC", host.name)
        assertEquals("windows", host.platform)
        assertTrue(host.online)

        val push = json.parseToJsonElement(
            """{"t":"devices","devices":[],"host":{"device_id":"phone","name":"Phone","platform":"android","online":false}}""",
        ) as JsonObject
        val pushed = json.decodeHostInfo(push["host"])
        assertEquals("phone", pushed?.deviceId)
        assertFalse(pushed?.online ?: true)

        // Absent, null and a non-object host mean "nobody holds the role".
        assertNull(json.decodeHostInfo(null))
        assertNull(json.decodeHostInfo(JsonNull))
        val noHost = json.parseToJsonElement("""{"t":"devices","devices":[]}""") as JsonObject
        assertNull(json.decodeHostInfo(noHost["host"]))
        val nullHost = json.parseToJsonElement("""{"t":"devices","devices":[],"host":null}""") as JsonObject
        assertNull(json.decodeHostInfo(nullHost["host"]))
    }

    @Test
    fun hostReleaseNotifiesTheAppAndUpdatesTheUiHost() {
        var released: HostInfo? = null
        var calls = 0
        val msg = json.parseToJsonElement(
            """{"t":"host.release","host":{"device_id":"phone","name":"Phone","platform":"android","online":true}}""",
        ) as JsonObject
        val newHost = dispatchHostRelease(msg, json) { released = it; calls++ }
        assertEquals(1, calls)
        assertEquals("phone", released?.deviceId)
        assertEquals(newHost, released)

        var cleared: HostInfo? = HostInfo("phone")
        dispatchHostRelease(
            json.parseToJsonElement("""{"t":"host.release","host":null}""") as JsonObject,
            json,
        ) { cleared = it }
        assertNull(cleared)
    }

    @Test
    fun errorWithSidIsRoutedToBothSides() {
        // The offering client gets rtc.answer, the answering host rtc.offer; ice/close and a broker error with our
        // sid go to both (each side ignores sids it does not own).
        assertEquals(setOf(RtcTarget.CLIENT), rtcTargets("rtc.answer", hasSid = true))
        assertEquals(setOf(RtcTarget.HOST), rtcTargets("rtc.offer", hasSid = true))
        assertEquals(setOf(RtcTarget.CLIENT, RtcTarget.HOST), rtcTargets("rtc.ice", hasSid = true))
        assertEquals(setOf(RtcTarget.CLIENT, RtcTarget.HOST), rtcTargets("rtc.close", hasSid = true))
        assertEquals(setOf(RtcTarget.CLIENT, RtcTarget.HOST), rtcTargets("error", hasSid = true))
        assertEquals(emptySet(), rtcTargets("error", hasSid = false))
        assertEquals(emptySet(), rtcTargets("devices", hasSid = false))
    }

    @Test
    fun takeoverIsSentInDeviceUpdateWhenOnline() {
        val caps = buildJsonObject { put("gpu_host", true); put("host_available", true) }
        val takeover = capsUpdateMessage(caps, hostTakeover = true)
        assertEquals("device.update", takeover["t"].toString().trim('"'))
        assertEquals(caps, takeover["caps"] as JsonObject)
        assertEquals("true", takeover["host_takeover"].toString())

        val plain = capsUpdateMessage(caps, hostTakeover = false)
        assertFalse(plain.containsKey("host_takeover"))
    }

    @Test
    fun takeoverAskedOfflineRidesOnTheNextHello() {
        val pending = TakeoverPending()
        val caps = DEFAULT_DEVICE_CAPS
        val device = buildJsonObject { put("name", "Phone"); put("platform", "android") }

        // Offline: no device.update is possible; the next hello must carry the takeover.
        assertFalse(capsUpdateAllowed(ready = false, hostTakeover = true, pending))
        assertTrue(pending.inHello)
        val hello = helloMessage(proto = 2, device = device, caps = caps, hostTakeover = pending.inHello)
        assertEquals("true", hello["host_takeover"].toString())

        // A successful welcome clears it; a later reconnect is not a takeover any more.
        pending.welcomeApplied()
        assertFalse(pending.inHello)
        assertFalse(helloMessage(2, device, caps, pending.inHello).containsKey("host_takeover"))

        // Online: the caller sends device.update immediately instead.
        assertTrue(capsUpdateAllowed(ready = true, hostTakeover = true, pending))
        // An offline request without takeover changes nothing.
        assertFalse(capsUpdateAllowed(ready = false, hostTakeover = false, pending))
        assertFalse(pending.inHello)
    }
}
