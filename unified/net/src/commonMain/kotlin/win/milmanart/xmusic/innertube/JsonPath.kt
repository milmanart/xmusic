package win.milmanart.xmusic.innertube

import kotlinx.serialization.json.JsonArray
import kotlinx.serialization.json.JsonElement
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive

// Tolerant navigation over InnerTube JSON: every step may be missing.

operator fun JsonElement?.get(key: String): JsonElement? = (this as? JsonObject)?.get(key)
operator fun JsonElement?.get(index: Int): JsonElement? = (this as? JsonArray)?.getOrNull(index)
val JsonElement?.str: String? get() = (this as? JsonPrimitive)?.takeIf { it.isString }?.content
val JsonElement?.long: Long? get() = (this as? JsonPrimitive)?.content?.toLongOrNull()
val JsonElement?.list: List<JsonElement> get() = (this as? JsonArray) ?: emptyList()

/** All values stored under [key] anywhere in the tree (depth-first, document order). */
fun JsonElement?.findAll(key: String, out: MutableList<JsonElement> = mutableListOf()): MutableList<JsonElement> {
    when (this) {
        is JsonObject -> for ((k, v) in this) {
            if (k == key) out += v
            v.findAll(key, out)
        }
        is JsonArray -> for (v in this) v.findAll(key, out)
        else -> Unit
    }
    return out
}

fun JsonElement?.findFirst(key: String): JsonElement? {
    when (this) {
        is JsonObject -> {
            this[key]?.let { return it }
            for (v in values) v.findFirst(key)?.let { return it }
        }
        is JsonArray -> for (v in this) v.findFirst(key)?.let { return it }
        else -> Unit
    }
    return null
}

/** Joined text of a `{runs:[{text}]}` or `{simpleText}` object. */
fun JsonElement?.text(): String? {
    this["simpleText"].str?.let { return it }
    val runs = this["runs"].list
    if (runs.isEmpty()) return null
    return runs.joinToString("") { it["text"].str.orEmpty() }
}
