package win.milmanart.xmusic.desktop.discord

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonArray
import kotlinx.serialization.json.jsonObject
import kotlinx.serialization.json.jsonPrimitive
import java.nio.file.Files
import java.nio.file.Path
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class DiscordPolicyTest {
    private fun vectorsFile(): Path {
        var dir: Path? = Path.of(System.getProperty("user.dir")).toAbsolutePath()
        while (dir != null) {
            val f = dir.resolve("discord/spec/activity-filter-vectors.v1.json")
            if (Files.isRegularFile(f)) return f
            dir = dir.parent
        }
        error("activity-filter-vectors.v1.json not found")
    }

    private val vectors: JsonObject by lazy {
        Json.parseToJsonElement(Files.readString(vectorsFile())).jsonObject
    }

    @Test
    fun metadataAndPreferenceValidationVectors() {
        assertEquals(1, vectors["version"]!!.jsonPrimitive.content.toInt())
        val bundled = vectors["bundledAppId"]!!.jsonPrimitive.content
        assertEquals(bundled, DiscordPolicy.BUNDLED_XMUSIC_APP_ID)
        for (row in vectors["prefValidation"]!!.jsonArray) {
            val obj = row.jsonObject
            val raw = obj["raw"]!!.jsonPrimitive.content
            val expectOk = obj["ok"]!!.jsonPrimitive.booleanOrNull!!
            val got = DiscordPolicy.validatePrefAppId(raw)
            assertEquals(expectOk, got.ok, "raw=$raw")
            if (expectOk) assertEquals(obj["id"]!!.jsonPrimitive.content, got.id)
            else assertEquals(null, got.id)
        }
        assertFalse(DiscordPolicy.validatePrefAppId(1576693200893120772L).ok)
        assertFalse(DiscordPolicy.validatePrefAppId(null).ok)
        assertEquals("123", DiscordPolicy.validatePrefAppId(" \t 123 \r\n ").id)
    }

    @Test
    fun activityApplicationIdVectors() {
        for (row in vectors["activityCanonical"]!!.jsonArray) {
            val obj = row.jsonObject
            val id = obj["activityId"]!!
            val expectOk = obj["ok"]!!.jsonPrimitive.booleanOrNull!!
            val got = DiscordPolicy.canonicalActivityAppId(id)
            if (expectOk) assertEquals(obj["id"]!!.jsonPrimitive.content, got)
            else assertEquals(null, got, "activityId=$id")
        }
        assertEquals(null, DiscordPolicy.canonicalActivityAppId(JsonNull))
        assertEquals(null, DiscordPolicy.canonicalActivityAppId(JsonPrimitive(true)))
    }

    @Test
    fun filterVectorsAreIdempotentAndDoNotMutateInput() {
        for (row in vectors["cases"]!!.jsonArray) {
            val c = row.jsonObject
            val name = c["name"]!!.jsonPrimitive.content
            val policy = DiscordPolicy.resolvePolicy(
                c["allowedAppId"]?.jsonPrimitive?.content,
                c["keepCustomStatus"]?.jsonPrimitive?.booleanOrNull,
            )
            val input = c["activities"]!!.jsonArray
            val snapshot = input.toString()
            val expected = c["expected"]!!.jsonArray.map { c["activities"]!!.jsonArray[it.jsonPrimitive.content.toInt()] }
            val result = DiscordPolicy.filterActivities(input, policy)
            assertTrue(result.ok, name)
            assertEquals(snapshot, input.toString(), "input mutated: $name")
            assertEquals(JsonArray(expected), result.activities, name)
            assertEquals(expected.size, result.after, name)
            val again = DiscordPolicy.filterActivities(result.activities, policy)
            assertFalse(again.changed, "not idempotent: $name")
            assertEquals(result.activities, again.activities, "not idempotent: $name")
        }
    }

    @Test
    fun genuineCustomStatusAndSpoofRejection() {
        val genuine = Json.parseToJsonElement("""{"type":4,"id":"custom","name":"Custom Status"}""")
        val spoofed = Json.parseToJsonElement("""{"type":4,"application_id":"1576693200893120772","name":"Custom Status"}""")
        val stringType = Json.parseToJsonElement("""{"type":"4","id":"custom","name":"Custom Status"}""")
        assertTrue(DiscordPolicy.isGenuineCustomStatus(genuine))
        assertFalse(DiscordPolicy.isGenuineCustomStatus(spoofed))
        assertFalse(DiscordPolicy.isGenuineCustomStatus(stringType))
        val policy = DiscordPolicy.resolvePolicy("0", true)
        assertEquals(listOf(false, true), listOf(
            DiscordPolicy.shouldKeepActivity(Json.parseToJsonElement("""{"type":2,"application_id":"1576693200893120772"}"""), policy),
            DiscordPolicy.shouldKeepActivity(genuine, policy),
        ))
    }

    @Test
    fun invalidOuterValueReturnedSafely() {
        val policy = DiscordPolicy.resolvePolicy("", true)
        val result = DiscordPolicy.filterActivities(JsonPrimitive("not an array"), policy)
        assertFalse(result.ok)
        assertFalse(result.changed)
        assertEquals(0, result.before)
        assertEquals(0, result.after)
        assertNotNull(policy.effectiveId)
    }
}
