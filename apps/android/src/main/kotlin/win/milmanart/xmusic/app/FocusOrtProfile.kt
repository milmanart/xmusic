package win.milmanart.xmusic.app

import android.util.JsonReader
import java.io.File

/** Reads only kernel durations and provider assignment from the ORT profiling trace. */
internal fun summarizeOrtProfile(file: File): List<String> {
    data class Kernel(val name: String, val op: String)
    val durations = mutableMapOf<String, Long>()
    val cpu = mutableMapOf<Kernel, Long>()
    var runs = 0
    file.bufferedReader().use { input ->
        JsonReader(input).use { json ->
            json.beginArray()
            while (json.hasNext()) {
                var category = ""
                var name = ""
                var provider = ""
                var op = ""
                var duration = 0L
                json.beginObject()
                while (json.hasNext()) {
                    when (json.nextName()) {
                        "cat" -> category = json.nextString()
                        "name" -> name = json.nextString()
                        "dur" -> duration = json.nextLong()
                        "args" -> {
                            json.beginObject()
                            while (json.hasNext()) {
                                when (json.nextName()) {
                                    "provider" -> provider = json.nextString()
                                    "op_name" -> op = json.nextString()
                                    else -> json.skipValue()
                                }
                            }
                            json.endObject()
                        }
                        else -> json.skipValue()
                    }
                }
                json.endObject()
                if (category == "Session" && name == "model_run") runs++
                if (category != "Node" || !name.endsWith("_kernel_time") || provider.isBlank()) continue
                durations[provider] = (durations[provider] ?: 0L) + duration
                if (provider == "CPUExecutionProvider") {
                    val key = Kernel(name.removeSuffix("_kernel_time"), op)
                    cpu[key] = (cpu[key] ?: 0L) + duration
                }
            }
            json.endArray()
        }
    }
    if (durations.isEmpty()) return listOf("QNN profile: no operator timings recorded")
    val count = runs.coerceAtLeast(1)
    return buildList {
        val breakdown = durations.entries.sortedByDescending { it.value }.joinToString { (provider, us) ->
            "${provider.removeSuffix("ExecutionProvider")} ${us / count / 1000} ms/run"
        }
        add("QNN profile: $runs runs, $breakdown")
        for ((key, us) in cpu.entries.sortedByDescending { it.value }.take(4)) {
            add("QNN CPU node: ${key.op} ${key.name} ${us / count / 1000} ms/run")
        }
    }
}
