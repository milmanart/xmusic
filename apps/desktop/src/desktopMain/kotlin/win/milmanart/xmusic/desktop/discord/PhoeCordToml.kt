package win.milmanart.xmusic.desktop.discord

/**
 * Bounded strict subset of TOML used by PhoeCord's config.toml. It reads only
 * the keys needed for xMusic plugin status and can surgically strip
 * plugins.xmusic_only_presence while preserving unrelated tables, comments,
 * line endings and the UTF-8 BOM. Unsupported syntax fails closed.
 */
object PhoeCordToml {
    const val PLUGIN_ID = "xmusic_only_presence"
    const val MAX_BYTES = 1_048_576

    data class Summary(
        val hasPluginTable: Boolean = false,
        val enabledInTable: Boolean? = null,
        val pluginsOff: Set<String> = emptySet(),
        val allowedAppIds: List<String> = emptyList(),
        val keepCustomStatus: Boolean? = null,
        val debugLog: Boolean? = null,
        val unsupported: Boolean = false,
        val unsupportedReason: String? = null,
    )

    data class StripResult(val ok: Boolean, val text: String?, val reason: String? = null)

    private data class Line(val text: String, val eol: String)

    private fun splitLines(raw: String): List<Line> {
        val out = ArrayList<Line>()
        var i = 0
        while (i < raw.length) {
            var j = i
            while (j < raw.length && raw[j] != '\n' && raw[j] != '\r') j++
            val text = raw.substring(i, j)
            val eol = when {
                j >= raw.length -> ""
                raw[j] == '\r' && j + 1 < raw.length && raw[j + 1] == '\n' -> {
                    j += 2; "\r\n"
                }
                else -> {
                    j += 1; raw[j - 1].toString()
                }
            }
            out += Line(text, eol)
            i = j
        }
        return out
    }

    private fun stripComment(text: String): String {
        var quote: Char? = null
        var escaped = false
        for (i in text.indices) {
            val c = text[i]
            if (quote != null) {
                if (quote == '"' && escaped) escaped = false
                else if (quote == '"' && c == '\\') escaped = true
                else if (c == quote) quote = null
            } else if (c == '"' || c == '\'') {
                quote = c
            } else if (c == '#') {
                return text.substring(0, i)
            }
        }
        return text
    }

    private fun unquoteSegment(seg: String): String {
        val s = seg.trim()
        if (s.length >= 2 && ((s.first() == '"' && s.last() == '"') || (s.first() == '\'' && s.last() == '\''))) {
            return s.substring(1, s.length - 1)
        }
        return s
    }

    private fun splitKeyPath(key: String): List<String> {
        val parts = ArrayList<String>()
        val cur = StringBuilder()
        var quote: Char? = null
        for (c in key.trim()) {
            when {
                quote != null -> {
                    if (c == quote) quote = null else cur.append(c)
                }
                c == '"' || c == '\'' -> quote = c
                c == '.' -> {
                    parts += cur.toString().trim()
                    cur.clear()
                }
                else -> cur.append(c)
            }
        }
        if (cur.isNotEmpty()) parts += cur.toString().trim()
        return parts
    }

    private fun parseHeader(trimmed: String): Pair<String, Boolean>? {
        if (!trimmed.startsWith("[")) return null
        if (trimmed.startsWith("[[")) {
            val end = trimmed.indexOf("]]")
            if (end < 0) return null
            return unquoteSegment(trimmed.substring(2, end)).trim() to true
        }
        val end = trimmed.indexOf(']')
        if (end < 0) return null
        val key = trimmed.substring(1, end)
        val path = splitKeyPath(key).joinToString(".")
        return path to false
    }

    private fun parseBoolean(raw: String): Boolean? = when (stripComment(raw).trim()) {
        "true" -> true
        "false" -> false
        else -> null
    }

    private fun parseStringArray(raw: String): List<String>? {
        val s = stripComment(raw).trim()
        if (!s.startsWith("[")) return null
        val end = findArrayEnd(s)
        if (end < 0) return null
        return stringLiterals(s.substring(1, end))
    }

    private fun findArrayEnd(text: String): Int {
        var quote: Char? = null
        var escaped = false
        for (i in text.indices) {
            val c = text[i]
            if (quote != null) {
                if (quote == '"' && escaped) escaped = false
                else if (quote == '"' && c == '\\') escaped = true
                else if (c == quote) quote = null
            } else if (c == '"' || c == '\'') {
                quote = c
            } else if (c == ']') {
                return i
            }
        }
        return -1
    }

    private fun stringLiterals(text: String): List<String> {
        val out = ArrayList<String>()
        var i = 0
        while (i < text.length) {
            val c = text[i]
            if (c == '"' || c == '\'') {
                val quote = c
                val sb = StringBuilder()
                i++
                while (i < text.length && text[i] != quote) {
                    if (quote == '"' && text[i] == '\\' && i + 1 < text.length) {
                        i++
                        sb.append(
                            when (text[i]) {
                                'n' -> '\n'
                                'r' -> '\r'
                                't' -> '\t'
                                else -> text[i]
                            },
                        )
                    } else {
                        sb.append(text[i])
                    }
                    i++
                }
                out += sb.toString()
                i++
            } else {
                i++
            }
        }
        return out
    }

    private fun appendArrayItems(target: MutableList<String>, chunk: String) {
        val cleaned = stripComment(chunk)
        if (cleaned.isNotBlank()) target += stringLiterals(cleaned)
    }

    private fun isOurTable(table: String): Boolean =
        table == "plugins.$PLUGIN_ID" || table.startsWith("plugins.$PLUGIN_ID.")

    fun inspect(raw: String): Summary {
        if (raw.toByteArray(Charsets.UTF_8).size > MAX_BYTES) {
            return Summary(unsupported = true, unsupportedReason = "CONFIG_TOO_LARGE")
        }
        val body = if (raw.startsWith("\uFEFF")) raw.substring(1) else raw
        var table = ""
        var hasPluginTable = false
        var enabledInTable: Boolean? = null
        val pluginsOff = LinkedHashSet<String>()
        var allowed: List<String> = emptyList()
        var keepCustom: Boolean? = null
        var debug: Boolean? = null
        var pendingOff: StringBuilder? = null
        var pendingOffBracketDepth = 0
        val lines = splitLines(body)
        for ((idx, line) in lines.withIndex()) {
            val noComment = stripComment(line.text).trim()
            if (pendingOff != null) {
                pendingOff.append(' ').append(stripComment(line.text))
                if (line.text.contains(']')) {
                    val text = pendingOff.toString()
                    val end = findArrayEnd(text)
                    if (end >= 0) {
                        pluginsOff += stringLiterals(text.substring(1, end))
                        pendingOff = null
                    }
                }
                continue
            }
            if (noComment.isEmpty()) continue
            if (noComment.startsWith("[")) {
                val header = parseHeader(noComment)
                if (header == null) {
                    if (noComment.startsWith("[[") || noComment.startsWith("[\"")) {
                        return Summary(unsupported = true, unsupportedReason = "CONFIG_UNSUPPORTED_TOML")
                    }
                    continue
                }
                table = header.first
                if (isOurTable(table)) hasPluginTable = true
                continue
            }
            val eq = noComment.indexOf('=')
            if (eq <= 0) {
                if (line.text.contains("plugins") && line.text.contains("{")) {
                    return Summary(unsupported = true, unsupportedReason = "CONFIG_UNSUPPORTED_TOML")
                }
                continue
            }
            val rawKey = noComment.substring(0, eq).trim()
            val rawValue = noComment.substring(eq + 1).trim()
            val keyPath = splitKeyPath(rawKey)
            if (keyPath.isEmpty()) continue
            val fullPath = when {
                table.isNotEmpty() -> "$table.${keyPath.joinToString(".")}"
                else -> keyPath.joinToString(".")
            }
            if (rawValue.startsWith("{")) {
                if (fullPath.contains(PLUGIN_ID) || rawKey == "plugins") {
                    return Summary(unsupported = true, unsupportedReason = "CONFIG_UNSUPPORTED_TOML")
                }
                continue
            }
            when {
                fullPath == "plugins_off" -> {
                    if (rawValue.startsWith("[")) {
                        val end = findArrayEnd(rawValue)
                        if (end >= 0) {
                            pluginsOff += stringLiterals(rawValue.substring(1, end))
                        } else {
                            // Multiline array: continue until a closing bracket appears in a later line.
                            pendingOff = StringBuilder(rawValue)
                            pendingOffBracketDepth = 1
                        }
                    }
                }
                fullPath == "plugins.$PLUGIN_ID.enabled" -> {
                    hasPluginTable = true
                    enabledInTable = parseBoolean(rawValue) ?: enabledInTable
                }
                fullPath == "plugins.$PLUGIN_ID.allowed_app_ids" -> {
                    hasPluginTable = true
                    val end = findArrayEnd(rawValue)
                    if (end >= 0) allowed = stringLiterals(rawValue.substring(0, end + 1))
                }
                fullPath == "plugins.$PLUGIN_ID.keep_custom_status" -> {
                    hasPluginTable = true
                    keepCustom = parseBoolean(rawValue) ?: keepCustom
                }
                fullPath == "plugins.$PLUGIN_ID.debug_log" -> {
                    hasPluginTable = true
                    debug = parseBoolean(rawValue) ?: debug
                }
                table.isNotEmpty() && isOurTable(table) && keyPath.size == 1 -> {
                    when (keyPath[0]) {
                        "enabled" -> enabledInTable = parseBoolean(rawValue) ?: enabledInTable
                        "allowed_app_ids" -> {
                            val end = findArrayEnd(rawValue)
                            if (end >= 0) allowed = stringLiterals(rawValue.substring(0, end + 1))
                        }
                        "keep_custom_status" -> keepCustom = parseBoolean(rawValue) ?: keepCustom
                        "debug_log" -> debug = parseBoolean(rawValue) ?: debug
                    }
                }
            }
            if (pendingOff != null && line.text.contains(']')) {
                val text = pendingOff.toString()
                val end = findArrayEnd(text)
                if (end >= 0) {
                    pluginsOff += stringLiterals(text.substring(1, end))
                    pendingOff = null
                }
            }
        }
        return Summary(
            hasPluginTable = hasPluginTable,
            enabledInTable = enabledInTable,
            pluginsOff = pluginsOff,
            allowedAppIds = allowed,
            keepCustomStatus = keepCustom,
            debugLog = debug,
            unsupported = pendingOff != null,
            unsupportedReason = if (pendingOff != null) "CONFIG_UNSUPPORTED_TOML" else null,
        )
    }

    fun stripPlugin(raw: String): StripResult {
        val summary = inspect(raw)
        if (summary.unsupported) {
            return StripResult(false, null, summary.unsupportedReason ?: "CONFIG_UNSUPPORTED_TOML")
        }
        val hadBom = raw.startsWith("\uFEFF")
        val body = if (hadBom) raw.substring(1) else raw
        val lines = splitLines(body)
        val defaultEol = lines.firstOrNull { it.eol.isNotEmpty() }?.eol ?: "\n"
        val out = StringBuilder()
        var table = ""
        var skipping = false
        var i = 0
        while (i < lines.size) {
            val line = lines[i]
            val noComment = stripComment(line.text).trim()
            if (noComment.startsWith("[")) {
                val header = parseHeader(noComment)
                if (header == null) return StripResult(false, null, "CONFIG_UNSUPPORTED_TOML")
                table = header.first
                skipping = isOurTable(table)
                if (skipping) {
                    i++
                    continue
                }
                out.append(line.text).append(line.eol)
                i++
                continue
            }
            if (skipping) {
                i++
                continue
            }
            if (table.isEmpty() && noComment.isNotEmpty()) {
                val eq = noComment.indexOf('=')
                if (eq > 0 && splitKeyPath(noComment.substring(0, eq)).joinToString(".") == "plugins_off") {
                    val rhs = noComment.substring(eq + 1).trim()
                    if (rhs.startsWith("[")) {
                        // Collect possibly multiline array through its closing bracket.
                        val span = StringBuilder(rhs)
                        var j = i
                        while (findArrayEnd(span.toString()) < 0 && j + 1 < lines.size) {
                            j++
                            span.append('\n').append(stripComment(lines[j].text))
                        }
                        val end = findArrayEnd(span.toString())
                        if (end < 0) return StripResult(false, null, "CONFIG_UNSUPPORTED_TOML")
                        val entries = stringLiterals(span.substring(1, end))
                        val remaining = entries.filter { it != PLUGIN_ID }
                        if (remaining.size != entries.size) {
                            val indent = line.text.substringBefore("plugins_off")
                            out.append(indent).append("plugins_off = [")
                                .append(remaining.joinToString(", ") { "\"${it.replace("\"", "\\\"")}\"" })
                                .append("]").append(line.eol.ifEmpty { defaultEol })
                        } else {
                            for (k in i..j) out.append(lines[k].text).append(lines[k].eol)
                        }
                        i = j + 1
                        continue
                    }
                }
            }
            out.append(line.text).append(line.eol)
            i++
        }
        val stripped = out.toString().trimEnd('\r', '\n')
        val result = (if (hadBom) "\uFEFF" else "") + stripped + "\n"
        // Post-edit structural validation: must parse and no longer contain our plugin entries.
        val check = inspect(result)
        if (check.unsupported || check.hasPluginTable || check.pluginsOff.contains(PLUGIN_ID)) {
            return StripResult(false, null, "CONFIG_VERIFY_FAILED")
        }
        return StripResult(true, result)
    }
}
