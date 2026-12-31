package win.milmanart.xmusic.app

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

internal sealed interface ProbeStorageRead {
    data object Missing : ProbeStorageRead
    data class Value(val value: String) : ProbeStorageRead
    data object Error : ProbeStorageRead
}

/** Decodes the explicit `{status: missing|value|error}` JSON returned by the WebStorage probe JS. */
internal fun decodeProbeStorageRead(raw: String?): ProbeStorageRead {
    val text = raw?.trim().orEmpty()
    if (text.isEmpty() || text == "null") return ProbeStorageRead.Error
    return runCatching {
        val outer = Json.parseToJsonElement(text)
        val obj = when (outer) {
            is JsonObject -> outer
            is JsonPrimitive -> {
                if (!outer.isString) return@runCatching ProbeStorageRead.Error
                Json.parseToJsonElement(outer.content) as? JsonObject ?: return@runCatching ProbeStorageRead.Error
            }
            else -> return@runCatching ProbeStorageRead.Error
        }
        val statusPrimitive = obj["status"] as? JsonPrimitive
        if (statusPrimitive == null || !statusPrimitive.isString) return@runCatching ProbeStorageRead.Error
        when (statusPrimitive.content) {
            "missing" -> ProbeStorageRead.Missing
            "value" -> {
                val value = obj["value"] as? JsonPrimitive
                if (value == null || !value.isString) return@runCatching ProbeStorageRead.Error
                ProbeStorageRead.Value(value.content)
            }
            else -> ProbeStorageRead.Error
        }
    }.getOrDefault(ProbeStorageRead.Error)
}

/** Explicit probe presence token for exact parsed log assertions (never conflates error/unexpected with absence). */
internal fun probeStoragePresence(read: ProbeStorageRead, expectedPresent: Boolean, expectedValue: String): String =
    when (read) {
        ProbeStorageRead.Error -> "error"
        ProbeStorageRead.Missing -> "false"
        is ProbeStorageRead.Value -> when {
            !expectedPresent -> "true"
            read.value == expectedValue -> "true"
            else -> "unexpected"
        }
    }
