package win.milmanart.xmusic.desktop.discord

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

/**
 * Pure xMusic Only Presence policy shared by Kotlin, the Vencord plugin and the
 * PhoeCord contract. Activity application IDs are kept as canonical decimal
 * strings: uint64 values exceed JavaScript's safe integer range.
 */
object DiscordPolicy {
    const val BUNDLED_XMUSIC_APP_ID = "1576693200893120772"
    const val MAX_UINT64_STR = "18446744073709551615"

    private val CANONICAL_ID = Regex("^[1-9][0-9]{0,19}$")

    data class AppIdValidation(val ok: Boolean, val id: String?)

    data class ActivityPolicy(
        val validId: Boolean,
        val effectiveId: String?,
        val keepCustomStatus: Boolean,
    )

    data class FilterResult(
        val ok: Boolean,
        val changed: Boolean,
        val activities: JsonArray?,
        val before: Int,
        val after: Int,
    )

    private fun trimAsciiOuter(raw: String): String {
        var start = 0
        var end = raw.length
        while (start < end && raw[start].isAsciiTrim()) start++
        while (end > start && raw[end - 1].isAsciiTrim()) end--
        return raw.substring(start, end)
    }

    private fun Char.isAsciiTrim(): Boolean = this == ' ' || this == '\t' || this == '\r' || this == '\n'

    fun validatePrefAppId(raw: Any?): AppIdValidation {
        if (raw !is String) return AppIdValidation(false, null)
        val trimmed = trimAsciiOuter(raw)
        if (trimmed.isEmpty()) return AppIdValidation(true, BUNDLED_XMUSIC_APP_ID)
        if (!CANONICAL_ID.matches(trimmed)) return AppIdValidation(false, null)
        if (trimmed.length == 20 && trimmed > MAX_UINT64_STR) return AppIdValidation(false, null)
        return AppIdValidation(true, trimmed)
    }

    /** Accepts only canonical ASCII decimal strings (or Kotlin ULong/Long via string form, never JSON numbers). */
    fun canonicalActivityAppId(raw: JsonElement?): String? {
        if (raw == null || raw is JsonNull || raw !is JsonPrimitive) return null
        if (!raw.isString) return null // JSON numbers are rejected (uint64 unsafe at JS/JSON boundaries)
        return canonicalActivityAppId(raw.content)
    }

    fun canonicalActivityAppId(raw: String?): String? {
        if (raw == null) return null
        if (!CANONICAL_ID.matches(raw)) return null
        if (raw.length == 20 && raw > MAX_UINT64_STR) return null
        return raw
    }

    fun resolvePolicy(allowedAppId: Any? = null, keepCustomStatus: Any? = true): ActivityPolicy {
        val validated = validatePrefAppId(allowedAppId)
        val keep = keepCustomStatus as? Boolean ?: true
        return ActivityPolicy(
            validId = validated.ok,
            effectiveId = if (validated.ok) validated.id else null,
            keepCustomStatus = keep,
        )
    }

    fun isGenuineCustomStatus(item: JsonElement?): Boolean {
        val obj = item as? JsonObject ?: return false
        val type = obj["type"] as? JsonPrimitive ?: return false
        if (type.isString || type.content != "4") return false
        val applicationId = obj["application_id"]
        if (applicationId != null && applicationId !is JsonNull) return false
        val id = (obj["id"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        val name = (obj["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        return id == "custom" || name == "Custom Status"
    }

    fun shouldKeepActivity(item: JsonElement?, policy: ActivityPolicy): Boolean {
        if (item !is JsonObject) return false
        if (isGenuineCustomStatus(item)) return policy.keepCustomStatus
        val type = item["type"] as? JsonPrimitive ?: return false
        if (type.isString || type.content != "2") return false
        if (!policy.validId) return false
        val effective = policy.effectiveId ?: return false
        return canonicalActivityAppId(item["application_id"]) == effective
    }

    fun filterActivities(list: JsonElement?, policy: ActivityPolicy): FilterResult {
        if (list !is JsonArray) {
            return FilterResult(ok = false, changed = false, activities = null, before = 0, after = 0)
        }
        val kept = ArrayList<JsonElement>(list.size)
        var changed = false
        for (item in list) {
            val keep = try {
                shouldKeepActivity(item, policy)
            } catch (_: Throwable) {
                false
            }
            if (keep) kept += item else changed = true
        }
        return FilterResult(
            ok = true,
            changed = changed,
            activities = if (changed) JsonArray(kept) else list,
            before = list.size,
            after = kept.size,
        )
    }
}
