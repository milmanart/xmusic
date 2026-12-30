package win.milmanart.xmusic.desktop.discord

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.intOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.tr
import java.nio.charset.StandardCharsets
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFailsWith
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DiscordRpcProtocolTest {
    private fun parse(bytes: ByteArray): JsonObject =
        Json.parseToJsonElement(String(bytes, StandardCharsets.UTF_8)).jsonObject

    private fun countScalars(text: String): Int {
        var index = 0
        var count = 0
        while (index < text.length) {
            val ch = text[index]
            val pair = Character.isHighSurrogate(ch) && index + 1 < text.length && Character.isLowSurrogate(text[index + 1])
            index += if (pair) 2 else 1
            count++
        }
        return count
    }

    @Test
    fun frameEncodingIsLittleEndianAndBounded() {
        val payload = ByteArray(300) { (it % 251).toByte() }
        val encoded = DiscordRpcProtocol.encodeFrame(DiscordRpcFrame(DiscordRpcProtocol.OP_FRAME, payload))
        assertEquals(8 + 300, encoded.size)
        assertEquals(1, encoded[0].toInt() and 0xFF)
        assertEquals(0, encoded[1].toInt() and 0xFF)
        assertEquals(0, encoded[3].toInt() and 0xFF)
        assertEquals(0x2C, encoded[4].toInt() and 0xFF)
        assertEquals(0x01, encoded[5].toInt() and 0xFF)
        assertEquals(0, encoded[6].toInt() and 0xFF)
        assertEquals(0, encoded[7].toInt() and 0xFF)
        assertEquals(DiscordRpcHeader(1, 300), DiscordRpcProtocol.decodeHeader(encoded.copyOfRange(0, 8)))
        assertTrue(encoded.copyOfRange(8, encoded.size).contentEquals(payload))

        val maxPayload = ByteArray(DiscordRpcProtocol.MAX_FRAME_BYTES) { 0x41 }
        val maxFrame = DiscordRpcFrame(DiscordRpcProtocol.OP_FRAME, maxPayload)
        assertEquals(8 + DiscordRpcProtocol.MAX_FRAME_BYTES, DiscordRpcProtocol.encodeFrame(maxFrame).size)
        assertFailsWith<DiscordRpcProtocolException> {
            DiscordRpcProtocol.encodeFrame(DiscordRpcProtocol.OP_FRAME, ByteArray(DiscordRpcProtocol.MAX_FRAME_BYTES + 1))
        }
        // Header advertising 65537 bytes must be rejected before allocating a payload.
        assertFailsWith<DiscordRpcProtocolException> {
            DiscordRpcProtocol.decodeHeader(byteArrayOf(1, 0, 0, 0, 0x01, 0x00, 0x01, 0x00))
        }
        assertFailsWith<DiscordRpcProtocolException> {
            DiscordRpcProtocol.decodeHeader(byteArrayOf(1, 0, 0, 0, 0x00, 0x00, 0x00)) // short header
        }
    }

    @Test
    fun frameAccumulatorHandlesPartialChunksAndOversizeRejection() {
        val first = DiscordRpcFrame(
            DiscordRpcProtocol.OP_HANDSHAKE,
            """{"v":1,"client_id":"1576693200893120772"}""".toByteArray(StandardCharsets.UTF_8),
        )
        val second = DiscordRpcFrame(
            DiscordRpcProtocol.OP_FRAME,
            """{"cmd":"DISPATCH","evt":"READY","data":{"secret":"ignored"}}""".toByteArray(StandardCharsets.UTF_8),
        )
        val wire = DiscordRpcProtocol.encodeFrame(first) + DiscordRpcProtocol.encodeFrame(second)
        val accumulator = DiscordRpcFrameAccumulator()
        val frames = ArrayList<DiscordRpcFrame>()
        var index = 0
        var step = 1
        while (index < wire.size) {
            val count = minOf(step, wire.size - index)
            frames += accumulator.feed(wire, index, count)
            index += count
            step = if (step >= 5) 1 else step + 1
        }
        assertEquals(listOf(first, second), frames)
        assertTrue(DiscordRpcFrameAccumulator().feed(ByteArray(0)).isEmpty())

        val oversizeHeader = byteArrayOf(1, 0, 0, 0, 0x01, 0x00, 0x01, 0x00)
        assertFailsWith<DiscordRpcProtocolException> {
            DiscordRpcFrameAccumulator().feed(oversizeHeader)
        }
        // Overflow-safe range validation: offset + length must not wrap to a small positive value.
        assertFailsWith<DiscordRpcProtocolException> {
            DiscordRpcFrameAccumulator().feed(ByteArray(4), offset = Int.MAX_VALUE, length = 1)
        }
        assertFailsWith<DiscordRpcProtocolException> {
            DiscordRpcFrameAccumulator().feed(ByteArray(4), offset = 0, length = Int.MAX_VALUE)
        }
    }

    @Test
    fun handshakeRequestsClearCloseAndPongUseMinimalCommands() {
        val handshake = DiscordRpcProtocol.buildHandshake(DiscordPolicy.BUNDLED_XMUSIC_APP_ID)
        assertEquals(DiscordRpcProtocol.OP_HANDSHAKE, handshake.opcode)
        val hsJson = parse(handshake.payload)
        assertEquals("1", hsJson["v"]!!.jsonPrimitive.content)
        assertEquals(DiscordPolicy.BUNDLED_XMUSIC_APP_ID, hsJson["client_id"]!!.jsonPrimitive.content)
        assertFailsWith<DiscordRpcProtocolException> { DiscordRpcProtocol.buildHandshake("0") }
        assertFailsWith<DiscordRpcProtocolException> { DiscordRpcProtocol.buildHandshake("1576693200893120772 ") }

        val activity = Json.parseToJsonElement("""{"type":2,"details":"Song","state":"Artist"}""").jsonObject
        val request = DiscordRpcProtocol.buildSetActivity(pid = 1234L, activity = activity, nonce = "n1")
        assertEquals(DiscordRpcProtocol.OP_FRAME, request.opcode)
        val requestJson = parse(request.payload)
        assertEquals("SET_ACTIVITY", requestJson["cmd"]!!.jsonPrimitive.content)
        assertEquals("n1", requestJson["nonce"]!!.jsonPrimitive.content)
        val args = requestJson["args"]!!.jsonObject
        assertEquals("1234", args["pid"]!!.jsonPrimitive.content)
        assertEquals(activity, args["activity"]!!.jsonObject)
        assertFalse(requestJson.containsKey("evt"))
        assertFalse(requestJson.containsKey("access_token"))

        val clear = DiscordRpcProtocol.buildSetActivityClear(pid = 4321L, nonce = "n2")
        val clearJson = parse(clear.payload)
        assertEquals("SET_ACTIVITY", clearJson["cmd"]!!.jsonPrimitive.content)
        assertEquals("n2", clearJson["nonce"]!!.jsonPrimitive.content)
        val clearArgs = clearJson["args"]!!.jsonObject
        assertEquals("4321", clearArgs["pid"]!!.jsonPrimitive.content)
        assertFalse(clearArgs.containsKey("activity"))

        val close = DiscordRpcProtocol.buildClose(DiscordPolicy.BUNDLED_XMUSIC_APP_ID)
        assertEquals(DiscordRpcProtocol.OP_CLOSE, close.opcode)
        assertEquals(DiscordPolicy.BUNDLED_XMUSIC_APP_ID, parse(close.payload)["client_id"]!!.jsonPrimitive.content)
        val pong = DiscordRpcProtocol.buildPong(byteArrayOf(1, 2, 3))
        assertEquals(DiscordRpcProtocol.OP_PONG, pong.opcode)
        assertTrue(pong.payload.contentEquals(byteArrayOf(1, 2, 3)))

        assertFailsWith<DiscordRpcProtocolException> { DiscordRpcProtocol.buildSetActivity(0L, activity, "n") }
        assertFailsWith<DiscordRpcProtocolException> { DiscordRpcProtocol.buildSetActivity(1L, activity, " ") }
    }

    @Test
    fun envelopeParserConsumesEnvelopeOnlyAndSkipsUserData() {
        val ready = """{"cmd":"DISPATCH","evt":"READY","data":{"user":{"id":"private-user","nonce":"nested"},"nested":{"error":{"code":9}}},"nonce":null,"s":1}"""
            .toByteArray(StandardCharsets.UTF_8)
        val readyEnv = assertNotNull(DiscordRpcProtocol.parseEnvelope(ready))
        assertEquals("DISPATCH", readyEnv.cmd)
        assertEquals("READY", readyEnv.evt)
        assertNull(readyEnv.nonce)
        assertNull(readyEnv.success)
        assertFalse(readyEnv.hasError)
        assertNull(readyEnv.errorCode)

        val response = """{"nonce":"n1","cmd":"SET_ACTIVITY","data":{"activity":{"details":"Private \"quoted\" {} [] value"}},"evt":null}"""
            .toByteArray(StandardCharsets.UTF_8)
        val ack = assertNotNull(DiscordRpcProtocol.parseEnvelope(response))
        assertEquals("n1", ack.nonce)
        assertEquals("SET_ACTIVITY", ack.cmd)
        assertNull(ack.evt)
        assertFalse(ack.hasError)
        assertNull(ack.errorCode)

        val error = """{"cmd":"SET_ACTIVITY","data":null,"evt":null,"nonce":"n2","error":{"code":4000,"message":"bad {\"thing\":1}"}}"""
            .toByteArray(StandardCharsets.UTF_8)
        val rejected = assertNotNull(DiscordRpcProtocol.parseEnvelope(error))
        assertTrue(rejected.hasError)
        assertEquals(4000, rejected.errorCode)
        assertEquals("n2", rejected.nonce)

        // Event-only Discord error frames carry the error object in normal data, not a top-level error field.
        val errorEvent = """{"cmd":"SET_ACTIVITY","data":{"code":1000,"message":"bad"},"evt":"ERROR","nonce":"n5"}"""
            .toByteArray(StandardCharsets.UTF_8)
        val errorEventEnv = assertNotNull(DiscordRpcProtocol.parseEnvelope(errorEvent))
        assertEquals("ERROR", errorEventEnv.evt)
        assertEquals("SET_ACTIVITY", errorEventEnv.cmd)
        assertEquals("n5", errorEventEnv.nonce)
        assertFalse(errorEventEnv.hasError)
        assertNull(errorEventEnv.errorCode)

        val successFalse = """{"success":false,"nonce":"n3"}""".toByteArray(StandardCharsets.UTF_8)
        val failed = assertNotNull(DiscordRpcProtocol.parseEnvelope(successFalse))
        assertEquals(false, failed.success)
        assertFalse(failed.hasError)
        assertEquals("n3", failed.nonce)

        val escaped = """{"cmd":"SET_ACTIVITY","nonce":"a\"b\\c","success":true}""".toByteArray(StandardCharsets.UTF_8)
        val escapedEnv = assertNotNull(DiscordRpcProtocol.parseEnvelope(escaped))
        assertEquals("a\"b\\c", escapedEnv.nonce)
        assertEquals(true, escapedEnv.success)

        val nullError = """{"nonce":"n4","error":null,"success":true}""".toByteArray(StandardCharsets.UTF_8)
        val nullErrorEnv = assertNotNull(DiscordRpcProtocol.parseEnvelope(nullError))
        assertFalse(nullErrorEnv.hasError)
        assertEquals(true, nullErrorEnv.success)

        assertNull(DiscordRpcProtocol.parseEnvelope("{\"cmd\":\"SET_ACTIVITY\"".toByteArray(StandardCharsets.UTF_8)))
        assertNull(DiscordRpcProtocol.parseEnvelope("[]".toByteArray(StandardCharsets.UTF_8)))
        assertNull(DiscordRpcProtocol.parseEnvelope("""{"cmd":"SET_ACTIVITY"} trailing""".toByteArray(StandardCharsets.UTF_8)))
        assertNull(DiscordRpcProtocol.parseEnvelope(ByteArray(0)))
    }

    @Test
    fun envelopeScannerRejectsInvalidUtf8EscapesNumbersAndDuplicateFields() {
        fun json(text: String): ByteArray = text.toByteArray(StandardCharsets.UTF_8)

        // Invalid UTF-8 bytes in a skipped nested string (0xFF, overlong C0 AF, encoded surrogate ED A0 80).
        assertNull(DiscordRpcProtocol.parseEnvelope(byteArrayOf(
            0x7B, 0x22, 0x64, 0x61, 0x74, 0x61, 0x22, 0x3A, 0x22, 0xFF.toByte(), 0x22, 0x7D,
        )))
        assertNull(DiscordRpcProtocol.parseEnvelope(byteArrayOf(
            0x7B, 0x22, 0x64, 0x61, 0x74, 0x61, 0x22, 0x3A, 0x22, 0xC0.toByte(), 0xAF.toByte(), 0x22, 0x7D,
        )))
        assertNull(DiscordRpcProtocol.parseEnvelope(byteArrayOf(
            0x7B, 0x22, 0x64, 0x61, 0x74, 0x61, 0x22, 0x3A, 0x22,
            0xED.toByte(), 0xA0.toByte(), 0x80.toByte(), 0x22, 0x7D,
        )))
        // Valid UTF-8 in skipped data remains accepted.
        assertNotNull(DiscordRpcProtocol.parseEnvelope(json("""{"data":"Привет 😀"}""")))

        // Invalid escapes and unescaped controls inside skipped user data.
        assertNull(DiscordRpcProtocol.parseEnvelope(json("""{"data":"\x41"}""")))
        assertNull(DiscordRpcProtocol.parseEnvelope(json("""{"data":"\u12"}""")))
        assertNull(DiscordRpcProtocol.parseEnvelope("{\"data\":\"a\nb\"}".toByteArray(StandardCharsets.UTF_8)))

        // Malformed numbers anywhere in skipped data.
        assertNull(DiscordRpcProtocol.parseEnvelope(json("""{"data":1+2}""")))
        assertNull(DiscordRpcProtocol.parseEnvelope(json("""{"data":01}""")))
        assertNull(DiscordRpcProtocol.parseEnvelope(json("""{"data":1.}""")))
        assertNull(DiscordRpcProtocol.parseEnvelope(json("""{"data":1e}""")))
        assertNull(DiscordRpcProtocol.parseEnvelope(json("""{"s":-0.5e+}""")))
        assertNotNull(DiscordRpcProtocol.parseEnvelope(json("""{"s":-0.5e+2}""")))

        // Duplicate envelope fields are rejected instead of overwriting earlier error information.
        assertNull(DiscordRpcProtocol.parseEnvelope(
            json("""{"cmd":"SET_ACTIVITY","nonce":"a","error":{"code":1},"error":null}"""),
        ))
        assertNull(DiscordRpcProtocol.parseEnvelope(
            json("""{"nonce":"a","nonce":"b"}"""),
        ))
        assertNull(DiscordRpcProtocol.parseEnvelope(
            json("""{"cmd":"A","cmd":"B"}"""),
        ))

        // Oversized recognized envelope fields are protocol errors, never silently interpreted as null.
        val oversized = "x".repeat(DiscordRpcProtocol.MAX_ENVELOPE_STRING + 1)
        assertNull(DiscordRpcProtocol.parseEnvelope(json("""{"cmd":"SET_ACTIVITY","evt":"$oversized","nonce":"n1"}""")))
        assertNull(DiscordRpcProtocol.parseEnvelope(json("""{"cmd":"$oversized","nonce":"n1"}""")))
        assertNull(DiscordRpcProtocol.parseEnvelope(json("""{"cmd":"SET_ACTIVITY","nonce":"$oversized"}""")))
        assertNull(DiscordRpcProtocol.parseEnvelope(json("""{"cmd":"DISPATCH","evt":"READY","nonce":"$oversized"}""")))
        assertNull(
            DiscordRpcProtocol.parseEnvelope(
                json("""{"cmd":"SET_ACTIVITY","nonce":"n1","error":{"code":"$oversized"}}"""),
            ),
        )
        val maxField = "y".repeat(DiscordRpcProtocol.MAX_ENVELOPE_STRING)
        val maxEnvelope = assertNotNull(
            DiscordRpcProtocol.parseEnvelope(json("""{"cmd":"SET_ACTIVITY","nonce":"$maxField"}""")),
        )
        assertEquals(maxField, maxEnvelope.nonce)
        // Unknown keys longer than the envelope key bound are skipped as data, not treated as fields.
        assertNotNull(DiscordRpcProtocol.parseEnvelope(json("""{"${"k".repeat(300)}":"$oversized","nonce":"n1"}""")))
        // Escaped scalars count toward the same bound.
        val escapedLong = "\\u0061".repeat(DiscordRpcProtocol.MAX_ENVELOPE_STRING + 1)
        assertNull(DiscordRpcProtocol.parseEnvelope(json("""{"cmd":"SET_ACTIVITY","nonce":"$escapedLong"}""")))

        // Unicode escapes in envelope fields are strictly decoded when paired.
        val escaped = assertNotNull(DiscordRpcProtocol.parseEnvelope(
            json("""{"cmd":"SET_ACTIVITY","nonce":"n\uD83D\uDE00","success":true}"""),
        ))
        assertEquals("n\uD83D\uDE00", escaped.nonce)
        assertNull(DiscordRpcProtocol.parseEnvelope(
            json("""{"cmd":"SET_ACTIVITY","nonce":"n\uD800"}"""),
        ))
        assertNull(DiscordRpcProtocol.parseEnvelope(
            json("""{"cmd":"SET_ACTIVITY","nonce":"n\uDE00"}"""),
        ))
    }

    private fun sample(
        title: String? = "Anthem",
        artists: List<String> = listOf("Artist One", "Artist Two"),
        artistIds: List<String> = listOf("UC1234567890123456789012"),
        album: String? = "Album",
        albumId: String? = "OLAK5uy_kAlbum",
        videoId: String? = "dQw4w9WgXcQ",
        artworkUrl: String? = "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
        sampledAtUtcMs: Long = 1_700_000_010_000L,
        positionMs: Long = 10_000L,
        durationMs: Long? = 200_000L,
        focusActive: Boolean = false,
    ) = DiscordPlaybackSample(
        track = DiscordTrackMetadata(
            title = title,
            artists = artists,
            artistIds = artistIds,
            album = album,
            albumId = albumId,
            videoId = videoId,
            artworkUrl = artworkUrl,
        ),
        sampledAtUtcMs = sampledAtUtcMs,
        positionMs = positionMs,
        durationMs = durationMs,
        focusActive = focusActive,
    )

    @Test
    fun listeningPayloadContainsExpectedFieldsLinksAssetsAndFrozenTimestamps() {
        val activity = DiscordPresencePayloadBuilder.buildActivity(
            sample(),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = true,
        )
        assertEquals(2, activity["type"]!!.jsonPrimitive.intOrNull)
        assertEquals(1, activity["status_display_type"]!!.jsonPrimitive.intOrNull)
        assertEquals("Anthem", activity["details"]!!.jsonPrimitive.content)
        assertEquals("Artist One, Artist Two", activity["state"]!!.jsonPrimitive.content)
        assertEquals("https://music.youtube.com/watch?v=dQw4w9WgXcQ", activity["details_url"]!!.jsonPrimitive.content)
        assertEquals(
            "https://music.youtube.com/channel/UC1234567890123456789012",
            activity["state_url"]!!.jsonPrimitive.content,
        )
        val timestamps = activity["timestamps"]!!.jsonObject
        assertEquals(1_700_000_000L, timestamps["start"]!!.jsonPrimitive.content.toLong())
        assertEquals(1_700_000_200L, timestamps["end"]!!.jsonPrimitive.content.toLong())
        val assets = activity["assets"]!!.jsonObject
        assertEquals(
            "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
            assets["large_image"]!!.jsonPrimitive.content,
        )
        assertEquals("Album", assets["large_text"]!!.jsonPrimitive.content)
        assertEquals(
            "https://music.youtube.com/playlist?list=OLAK5uy_kAlbum",
            assets["large_url"]!!.jsonPrimitive.content,
        )
        assertEquals(DiscordPresencePayloadBuilder.BUNDLED_PLAYING_BADGE_URL, assets["small_image"]!!.jsonPrimitive.content)
        assertEquals(tr("Играет в xMusic", "Playing in xMusic"), assets["small_text"]!!.jsonPrimitive.content)
        val buttons = activity["buttons"]!!.jsonArray
        assertEquals(1, buttons.size)
        val button = buttons[0].jsonObject
        assertEquals(tr("Слушать в YouTube Music", "Listen on YouTube Music"), button["label"]!!.jsonPrimitive.content)
        assertEquals("https://music.youtube.com/watch?v=dQw4w9WgXcQ", button["url"]!!.jsonPrimitive.content)
        assertFalse(activity.containsKey("instance"))
        assertFalse(activity.containsKey("party"))
        assertFalse(activity.containsKey("secrets"))
        // Frozen sample: recomputing the same sample is identical; a seek produces a new start, not a progress tick.
        val again = DiscordPresencePayloadBuilder.buildActivity(
            sample(),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = true,
        )
        assertEquals(activity, again)
        val seeked = DiscordPresencePayloadBuilder.buildActivity(
            sample(positionMs = 30_000L, sampledAtUtcMs = 1_700_000_025_000L),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = true,
        )
        val seekedStart = seeked["timestamps"]!!.jsonObject["start"]!!.jsonPrimitive.content.toLong()
        assertEquals(1_699_999_995L, seekedStart) // 1_700_000_025 - 30 s: seek moves the frozen start (payload stores seconds)
        assertFalse(seeked == activity)
    }

    @Test
    fun focusBadgeAndArtistDisplayRules() {
        val focus = DiscordPresencePayloadBuilder.buildActivity(
            sample(focusActive = true),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = true,
        )
        assertEquals(
            "Artist One, Artist Two · " + tr("Фокус", "Focus"),
            focus["state"]!!.jsonPrimitive.content,
        )
        val focusAssets = focus["assets"]!!.jsonObject
        assertEquals(DiscordPresencePayloadBuilder.BUNDLED_FOCUS_BADGE_URL, focusAssets["small_image"]!!.jsonPrimitive.content)
        assertEquals(
            tr("Режим фокуса · xMusic", "Focus mode · xMusic"),
            focusAssets["small_text"]!!.jsonPrimitive.content,
        )
        val focusNotRequested = DiscordPresencePayloadBuilder.buildActivity(
            sample(focusActive = true),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = false,
        )
        assertEquals("Artist One, Artist Two", focusNotRequested["state"]!!.jsonPrimitive.content)
        assertEquals(
            DiscordPresencePayloadBuilder.BUNDLED_PLAYING_BADGE_URL,
            focusNotRequested["assets"]!!.jsonObject["small_image"]!!.jsonPrimitive.content,
        )
        val customId = "12345678901234567890"
        val customFocus = DiscordPresencePayloadBuilder.buildActivity(
            sample(focusActive = true),
            customId,
            focusBadgeRequested = true,
        )
        assertEquals("focus", customFocus["assets"]!!.jsonObject["small_image"]!!.jsonPrimitive.content)
        val customPlaying = DiscordPresencePayloadBuilder.buildActivity(
            sample(),
            customId,
            focusBadgeRequested = true,
        )
        assertEquals("playing", customPlaying["assets"]!!.jsonObject["small_image"]!!.jsonPrimitive.content)

        val noArtist = DiscordPresencePayloadBuilder.buildActivity(
            sample(artists = emptyList(), artistIds = emptyList()),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = true,
        )
        assertEquals(2, noArtist["status_display_type"]!!.jsonPrimitive.intOrNull)
        assertNull(noArtist["state"])
        assertNull(noArtist["state_url"])
        val noArtistFocus = DiscordPresencePayloadBuilder.buildActivity(
            sample(artists = emptyList(), artistIds = emptyList(), focusActive = true),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = true,
        )
        assertEquals(tr("Фокус", "Focus"), noArtistFocus["state"]!!.jsonPrimitive.content)
        assertEquals(1, noArtistFocus["status_display_type"]!!.jsonPrimitive.intOrNull)

        val unknownDuration = DiscordPresencePayloadBuilder.buildActivity(
            sample(durationMs = null),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = true,
        )
        assertFalse(unknownDuration.containsKey("timestamps"))
        val zeroDuration = DiscordPresencePayloadBuilder.buildActivity(
            sample(durationMs = 0L),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = true,
        )
        assertFalse(zeroDuration.containsKey("timestamps"))
    }

    @Test
    fun localizedStringsRespectLanguage() {
        val previous = Lang.current
        try {
            Lang.set("en")
            val activity = DiscordPresencePayloadBuilder.buildActivity(
                sample(),
                DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
                focusBadgeRequested = true,
            )
            assertEquals("Playing in xMusic", activity["assets"]!!.jsonObject["small_text"]!!.jsonPrimitive.content)
            assertEquals(
                "Listen on YouTube Music",
                activity["buttons"]!!.jsonArray[0].jsonObject["label"]!!.jsonPrimitive.content,
            )
            Lang.set("ru")
            val ruActivity = DiscordPresencePayloadBuilder.buildActivity(
                sample(),
                DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
                focusBadgeRequested = true,
            )
            assertEquals("Играет в xMusic", ruActivity["assets"]!!.jsonObject["small_text"]!!.jsonPrimitive.content)
            assertEquals(
                "Слушать в YouTube Music",
                ruActivity["buttons"]!!.jsonArray[0].jsonObject["label"]!!.jsonPrimitive.content,
            )
        } finally {
            Lang.set(previous)
        }
    }

    @Test
    fun fieldFormattingBoundsUnicodeScalarsAndPadsThinSpace() {
        assertEquals("A\u2009", DiscordPresencePayloadBuilder.formatField(" A "))
        assertEquals("AB", DiscordPresencePayloadBuilder.formatField("AB"))
        assertNull(DiscordPresencePayloadBuilder.formatField("   "))
        assertNull(DiscordPresencePayloadBuilder.formatField(null))
        assertNull(DiscordPresencePayloadBuilder.formatField(""))
        val emoji = "\uD83D\uDE00" // one Unicode scalar, two UTF-16 chars
        assertEquals(emoji + "\u2009", DiscordPresencePayloadBuilder.formatField(emoji))
        val longAscii = "x".repeat(200)
        assertEquals("x".repeat(128), DiscordPresencePayloadBuilder.formatField(longAscii))
        val longEmoji = emoji.repeat(130)
        val boundedEmoji = assertNotNull(DiscordPresencePayloadBuilder.formatField(longEmoji))
        assertEquals(128, countScalars(boundedEmoji))
        assertTrue(boundedEmoji == emoji.repeat(128))
        assertEquals("a".repeat(127) + "b", DiscordPresencePayloadBuilder.formatField("a".repeat(127) + "b"))
        assertEquals("a".repeat(128), DiscordPresencePayloadBuilder.formatField("a".repeat(128) + "b"))
    }

    @Test
    fun linksAndArtworkAreStrictlyValidated() {
        assertEquals("https://music.youtube.com/watch?v=abc_DEF-123", DiscordPresencePayloadBuilder.watchUrl(" abc_DEF-123 "))
        assertNull(DiscordPresencePayloadBuilder.watchUrl("bad id"))
        assertNull(DiscordPresencePayloadBuilder.watchUrl("x"))
        assertNull(DiscordPresencePayloadBuilder.watchUrl("https://evil.example/watch"))
        assertNull(DiscordPresencePayloadBuilder.watchUrl("../abc"))

        assertEquals(
            "https://music.youtube.com/channel/UC1234567890123456789012",
            DiscordPresencePayloadBuilder.artistUrl(DiscordTrackMetadata(artistIds = listOf("UC1234567890123456789012"))),
        )
        assertEquals(
            "https://music.youtube.com/search?q=AC%2FDC+%26+Friends",
            DiscordPresencePayloadBuilder.artistUrl(DiscordTrackMetadata(artists = listOf("AC/DC & Friends"))),
        )
        assertNull(DiscordPresencePayloadBuilder.artistUrl(DiscordTrackMetadata(artists = listOf("   "))))

        assertEquals(
            "https://music.youtube.com/playlist?list=PLabc123",
            DiscordPresencePayloadBuilder.albumUrl(DiscordTrackMetadata(albumId = "PLabc123"), null),
        )
        assertEquals(
            "https://music.youtube.com/browse/MPREb_123456",
            DiscordPresencePayloadBuilder.albumUrl(DiscordTrackMetadata(albumId = "MPREb_123456"), null),
        )
        assertEquals(
            "https://music.youtube.com/search?q=Album+One+Artist",
            DiscordPresencePayloadBuilder.albumUrl(
                DiscordTrackMetadata(album = "Album One", artists = listOf("Artist")),
                null,
            ),
        )
        assertEquals(
            "https://music.youtube.com/watch?v=dQw4w9WgXcQ",
            DiscordPresencePayloadBuilder.albumUrl(DiscordTrackMetadata(), "https://music.youtube.com/watch?v=dQw4w9WgXcQ"),
        )

        assertEquals(
            "https://lh3.googleusercontent.com/cover=w544-h544-l90-rj",
            DiscordPresencePayloadBuilder.sanitizeArtworkUrl("https://lh3.googleusercontent.com/cover=w544-h544-l90-rj"),
        )
        assertEquals(
            "https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg",
            DiscordPresencePayloadBuilder.sanitizeArtworkUrl("https://i.ytimg.com/vi/dQw4w9WgXcQ/hqdefault.jpg"),
        )
        assertNull(DiscordPresencePayloadBuilder.sanitizeArtworkUrl("http://i.ytimg.com/vi/x/hq.jpg"))
        assertNull(DiscordPresencePayloadBuilder.sanitizeArtworkUrl("https://evil.example/cover.jpg"))
        assertNull(DiscordPresencePayloadBuilder.sanitizeArtworkUrl("https://i.ytimg.com/vi/x/hq.jpg?token=signed"))
        assertNull(DiscordPresencePayloadBuilder.sanitizeArtworkUrl("https://user@i.ytimg.com/vi/x/hq.jpg"))
        assertNull(DiscordPresencePayloadBuilder.sanitizeArtworkUrl("https://i.ytimg.com:8443/vi/x/hq.jpg"))
        assertNull(DiscordPresencePayloadBuilder.sanitizeArtworkUrl("https://i.ytimg.com/../x.jpg"))
        assertNull(DiscordPresencePayloadBuilder.sanitizeArtworkUrl("C:\\art.jpg"))
        assertNull(DiscordPresencePayloadBuilder.sanitizeArtworkUrl("file:///C:/art.jpg"))
        assertNull(DiscordPresencePayloadBuilder.sanitizeArtworkUrl("  "))

        val unsafe = DiscordPresencePayloadBuilder.buildActivity(
            sample(videoId = "bad id", artworkUrl = "https://i.ytimg.com/vi/x/hq.jpg?sig=1", albumId = null, album = null),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = true,
        )
        assertFalse(unsafe.containsKey("details_url"))
        assertFalse(unsafe.containsKey("buttons"))
        assertFalse(unsafe["assets"]!!.jsonObject.containsKey("large_image"))
    }

    @Test
    fun linkValidationIsFieldSpecificAndExcludesPrivateMetadata() {
        assertEquals("https://music.youtube.com/watch?v=dQw4w9WgXcQ", DiscordPresencePayloadBuilder.watchUrl("dQw4w9WgXcQ"))
        assertNull(DiscordPresencePayloadBuilder.watchUrl("dQw4w9WgXc")) // 10 chars
        assertNull(DiscordPresencePayloadBuilder.watchUrl("dQw4w9WgXcQQ")) // 12 chars

        // Channel IDs require the exact 24-character UC form; short or arbitrary IDs are rejected.
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artistIds = listOf("not-a-channel-identifier")),
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artistIds = listOf("UC12345678")),
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artistIds = listOf("UC123456789012345678901")), // 23 chars
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artistIds = listOf("UC12345678901234567890123")), // 25 chars
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artistIds = listOf("not-a-channel"), artists = listOf("C:\\Users\\me\\voice.wav")),
            ),
        )

        // Album catalog IDs are field-specific: only playlist and MPREb browse forms become public links.
        assertNull(
            DiscordPresencePayloadBuilder.albumUrl(DiscordTrackMetadata(albumId = "arbitrary_safe_id"), null),
        )
        assertNull(
            DiscordPresencePayloadBuilder.albumUrl(DiscordTrackMetadata(albumId = "MPREb_123"), null),
        )
        assertNull(
            DiscordPresencePayloadBuilder.albumUrl(DiscordTrackMetadata(albumId = "VLMPREb_123456"), null),
        )
        assertNull(
            DiscordPresencePayloadBuilder.albumUrl(DiscordTrackMetadata(albumId = "VLarbitrary"), null),
        )

        // VL browse prefixes are normalized for playlist query IDs.
        assertEquals(
            "https://music.youtube.com/playlist?list=PLabc123",
            DiscordPresencePayloadBuilder.albumUrl(DiscordTrackMetadata(albumId = "VLPLabc123"), null),
        )
        assertEquals(
            "https://music.youtube.com/playlist?list=OLAK5uy_kAlbum",
            DiscordPresencePayloadBuilder.albumUrl(DiscordTrackMetadata(albumId = "VLOLAK5uy_kAlbum"), null),
        )

        // Artist/album search fallbacks reject local paths, URI schemes and environment references.
        assertNull(
            DiscordPresencePayloadBuilder.albumUrl(
                DiscordTrackMetadata(album = "C:\\Users\\me\\Music\\Album", artists = listOf("Artist")),
                null,
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.albumUrl(
                DiscordTrackMetadata(album = "/home/me/album", artists = listOf("file:///home/me/a")),
                null,
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(DiscordTrackMetadata(artists = listOf("%LOCALAPPDATA%\\x"))),
        )
        assertEquals(
            "https://music.youtube.com/search?q=Album",
            DiscordPresencePayloadBuilder.albumUrl(
                DiscordTrackMetadata(album = "Album", artists = listOf("../private")),
                null,
            ),
        )
        // Embedded forward-slash paths, embedded URLs and signed query locators are rejected anywhere in metadata.
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artists = listOf("Artist /home/me/voice.wav")),
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artists = listOf("Artist C:/Users/me/secret.mp3")),
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artists = listOf("Artist https://rr1.googlevideo.com/videoplayback?sig=secret")),
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artists = listOf("Artist ~/private/song")),
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artists = listOf("Artist /tmp/a/b")),
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artists = listOf("AC/DC/private/path")),
            ),
        )
        // Relative file locators are rejected in display and search metadata too.
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artists = listOf("./private-recording.wav")),
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artists = listOf("Artist ./private-recording.wav")),
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artists = listOf("../private-recording.wav")),
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.albumUrl(
                DiscordTrackMetadata(album = "./private-recording.wav", artists = listOf("Artist")),
                null,
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.albumUrl(
                DiscordTrackMetadata(album = "Album ../private-recording.wav", artists = listOf("Artist")),
                null,
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.albumUrl(
                DiscordTrackMetadata(album = "Album /home/me/music", artists = listOf("Artist")),
                null,
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.albumUrl(
                DiscordTrackMetadata(album = "Album token=secret", artists = listOf("Artist")),
                null,
            ),
        )
        val relativeLocatorMetadata = DiscordPresencePayloadBuilder.buildActivity(
            sample(
                title = "Song ./private-recording.wav",
                artists = listOf("./private-recording.wav"),
                album = "../private-recording.wav",
            ),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = true,
        )
        assertFalse(relativeLocatorMetadata.containsKey("details"))
        assertFalse(relativeLocatorMetadata.containsKey("state"))
        assertFalse(relativeLocatorMetadata["assets"]!!.jsonObject.containsKey("large_text"))

        // Large invalid artist/ID lists are processed under the same metadata bound; later valid entries are not scanned.
        val largeInvalidArtists = (0 until 10_000).map { "./private-recording.wav" }
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artists = largeInvalidArtists),
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artists = largeInvalidArtists + "Late Valid Artist"),
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(
                    artistIds = (0 until 10_000).map { "bad/./channel" } + "UC1234567890123456789012",
                ),
            ),
        )
        assertEquals(
            "https://music.youtube.com/search?q=Album",
            DiscordPresencePayloadBuilder.albumUrl(
                DiscordTrackMetadata(album = "Album", artists = largeInvalidArtists + "Late Valid Artist"),
                null,
            ),
        )
        val unsafeMetadata = DiscordPresencePayloadBuilder.buildActivity(
            sample(
                title = "Song https://evil.example/signed?sig=1",
                artists = listOf("Artist /home/me/voice.wav"),
                album = "Album C:/Users/me/private",
            ),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = true,
        )
        assertFalse(unsafeMetadata.containsKey("details"))
        assertFalse(unsafeMetadata.containsKey("details_url"))
        assertFalse(unsafeMetadata.containsKey("state"))
        assertFalse(unsafeMetadata.containsKey("state_url"))
        assertFalse(unsafeMetadata["assets"]!!.jsonObject.containsKey("large_text"))

        // Artist aggregation is bounded before truncation and never includes trailing artists past the field cap.
        val manyArtists = (0 until 10_000).map { i -> if (i == 0) "First Artist" else "Artist$i" }
        val aggregated = DiscordPresencePayloadBuilder.buildActivity(
            sample(artists = manyArtists, artistIds = emptyList()),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = true,
        )
        val state = assertNotNull(aggregated["state"]).jsonPrimitive.content
        assertTrue(countScalars(state) <= DiscordPresencePayloadBuilder.MAX_FIELD_SCALARS)
        assertTrue(state.startsWith("First Artist, "))
        assertFalse(state.contains("Artist9999"))
        val manyInvalidArtists = (0 until 10_000).map { i -> if (i == 0) "Valid Artist" else "bad /home/me/path" }
        val aggregatedInvalid = DiscordPresencePayloadBuilder.buildActivity(
            sample(artists = manyInvalidArtists, artistIds = emptyList()),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = true,
        )
        assertEquals("Valid Artist", aggregatedInvalid["state"]!!.jsonPrimitive.content)

        // URL-encoded length is enforced on the ASCII representation of artwork URLs.
        val longUnicodeArtwork = "https://lh3.googleusercontent.com/" + "\uD83D\uDE00".repeat(100)
        assertNull(DiscordPresencePayloadBuilder.sanitizeArtworkUrl(longUnicodeArtwork))
        assertNull(
            DiscordPresencePayloadBuilder.sanitizeArtworkUrl(
                "https://i.ytimg.com/" + "a".repeat(DiscordPresencePayloadBuilder.MAX_ARTWORK_URL_CHARS),
            ),
        )
    }
    @Test
    fun metadataIdsAndSingleDirectoryRelativeLocatorsAreBoundedWithoutBlockingLegitNames() {
        val huge = " ".repeat(200_000)
        assertNull(DiscordPresencePayloadBuilder.watchUrl(huge + "dQw4w9WgXcQ"))
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(
                    artistIds = listOf(huge + "UC1234567890123456789012"),
                    artists = emptyList(),
                ),
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.albumUrl(
                DiscordTrackMetadata(albumId = huge + "OLAK5uy_kAlbum", artists = emptyList()),
                null,
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artists = listOf("recordings/private.wav")),
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.artistUrl(
                DiscordTrackMetadata(artists = listOf("Artist recordings/private.wav")),
            ),
        )
        assertNull(
            DiscordPresencePayloadBuilder.albumUrl(
                DiscordTrackMetadata(album = "recordings/private.wav", artists = listOf("Artist")),
                null,
            ),
        )
        assertEquals(
            "https://music.youtube.com/search?q=AC%2FDC",
            DiscordPresencePayloadBuilder.artistUrl(DiscordTrackMetadata(artists = listOf("AC/DC"))),
        )
        val legit = DiscordPresencePayloadBuilder.buildActivity(
            sample(artists = listOf("AC/DC")),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = true,
        )
        assertEquals("AC/DC", legit["state"]!!.jsonPrimitive.content)
        val relative = DiscordPresencePayloadBuilder.buildActivity(
            sample(
                title = "Song recordings/private.wav",
                artists = listOf("recordings/private.wav"),
                album = "recordings/private.wav",
            ),
            DiscordPolicy.BUNDLED_XMUSIC_APP_ID,
            focusBadgeRequested = true,
        )
        assertFalse(relative.containsKey("details"))
        assertFalse(relative.containsKey("state"))
        assertFalse(relative.containsKey("state_url"))
        assertFalse(relative["assets"]!!.jsonObject.containsKey("large_text"))
    }

}
