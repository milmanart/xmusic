package win.milmanart.xmusic.qr

/**
 * Payload carried by a device-linking QR:
 * - [PairOnly]: legacy 6-digit code (raw or `xmusic://pair?code=...`).
 * - [YouTubeOnly]: legacy `xmusic://yt-sync?d=...&s=...&k=...` offer.
 * - [Combined]: a `yt-sync` offer carrying an additional `c=<6 digits>` pairing code. Key bytes are validated but never
 *   retained in the parsed model; only the platform crypto layer receives the raw URI when it actually syncs.
 */
sealed interface LinkQrPayload {
    data class PairOnly(val code: String) : LinkQrPayload
    data class YouTubeOnly(val senderDeviceId: String, val sid: String) : LinkQrPayload
    data class Combined(val pairCode: String, val senderDeviceId: String, val sid: String) : LinkQrPayload
}

private const val MAX_LINK_QR_CHARS = 2048

private fun isSixDigits(value: String): Boolean =
    value.length == 6 && value.all { it in '0'..'9' }

private fun decodeQueryComponent(raw: String): String? {
    if (raw.isEmpty()) return ""
    val out = StringBuilder(raw.length)
    var i = 0
    while (i < raw.length) {
        val c = raw[i]
        if (c == '%') {
            if (i + 2 >= raw.length) return null
            val hi = raw[i + 1].digitToIntOrNull(16) ?: return null
            val lo = raw[i + 2].digitToIntOrNull(16) ?: return null
            out.append(((hi shl 4) or lo).toChar())
            i += 3
        } else if (c == '+') {
            out.append(' ')
            i++
        } else {
            out.append(c)
            i++
        }
    }
    return out.toString()
}

private fun isValidYtSyncKey(value: String): Boolean {
    if (value.length != 43) return false
    var bits = 0
    var acc = 0
    var decoded = 0
    for (c in value) {
        val v = when (c) {
            in 'A'..'Z' -> c - 'A'
            in 'a'..'z' -> c - 'a' + 26
            in '0'..'9' -> c - '0' + 52
            '-' -> 62
            '_' -> 63
            else -> return false
        }
        acc = (acc shl 6) or v
        bits += 6
        if (bits >= 8) {
            bits -= 8
            decoded++
        }
    }
    if (decoded != 32 || bits == 0) return decoded == 32
    return decoded == 32 && (acc and ((1 shl bits) - 1)) == 0
}

/**
 * Parses any supported linking QR/string. Returns null for unrelated QRs, malformed fields, control characters or
 * oversized input. The calling UI must not log or persist the raw string; on Android camera dedup is hash-only.
 */
fun parseLinkQrPayload(raw: String): LinkQrPayload? {
    val text = raw.trim()
    if (text.isEmpty() || text.length > MAX_LINK_QR_CHARS) return null
    if (text.any { it.code < 0x20 || it.code == 0x7f }) return null
    if (isSixDigits(text)) return LinkQrPayload.PairOnly(text)
    // Canonical grammar only: the platform URI parsers (java.net.URI) compare scheme/host literally, so accepting
    // mixed case here would let a QR pair successfully and then fail during YouTube transfer.
    if (!text.startsWith("xmusic://")) return null
    val rest = text.substring("xmusic://".length)
    val queryAt = rest.indexOf('?')
    val host = if (queryAt >= 0) rest.substring(0, queryAt) else rest
    if (host != "pair" && host != "link" && host != "yt-sync") return null
    val query = if (queryAt >= 0) rest.substring(queryAt + 1).substringBefore('#') else ""
    val params = LinkedHashMap<String, String>()
    if (query.isNotEmpty()) {
        for (part in query.split('&')) {
            if (part.isEmpty()) continue
            val eq = part.indexOf('=')
            val rawKey = if (eq >= 0) part.substring(0, eq) else part
            val rawValue = if (eq >= 0) part.substring(eq + 1) else ""
            val key = decodeQueryComponent(rawKey) ?: return null
            if (key.isEmpty()) return null
            // Duplicate parameters are ambiguous between this parser and the platform parsers: reject them.
            if (params.containsKey(key)) return null
            val value = decodeQueryComponent(rawValue) ?: return null
            params[key] = value
        }
    }
    val pairRaw = params["code"] ?: params["c"]
    val pairCode = pairRaw?.takeIf(::isSixDigits)
    if (pairRaw != null && pairCode == null) return null
    val senderDeviceId = params["d"]?.trim()?.takeIf { it.isNotEmpty() }
    val sid = params["s"]?.trim()?.takeIf { it.isNotEmpty() }
    val key = params["k"]?.trim()
    val hasAnyYtParam = senderDeviceId != null || sid != null || key != null
    val ytValid = senderDeviceId != null && sid != null && key != null && isValidYtSyncKey(key)
    if (hasAnyYtParam && !ytValid) return null
    return when (host) {
        "pair" -> if (pairCode != null && !hasAnyYtParam) LinkQrPayload.PairOnly(pairCode) else null
        "yt-sync" -> if (ytValid) {
            if (pairCode != null) LinkQrPayload.Combined(pairCode, senderDeviceId!!, sid!!)
            else LinkQrPayload.YouTubeOnly(senderDeviceId!!, sid!!)
        } else null
        "link" -> when {
            ytValid && pairCode != null -> LinkQrPayload.Combined(pairCode, senderDeviceId!!, sid!!)
            ytValid -> LinkQrPayload.YouTubeOnly(senderDeviceId!!, sid!!)
            pairCode != null && !hasAnyYtParam -> LinkQrPayload.PairOnly(pairCode)
            else -> null
        }
        else -> null
    }
}

/**
 * Builds the single sender QR string. With both inputs it appends the pairing code to the existing `yt-sync` URI
 * (`...&c=<6 digits>`), keeping released 0.6.0 receivers compatible because their `parseYtSyncUri` ignores extra
 * query parameters. Pair/YouTube-only inputs return the corresponding standalone form.
 */
fun buildCombinedLinkQrUri(pairCode: String?, ytSyncUri: String?): String? {
    val pair = pairCode?.trim()?.takeIf(::isSixDigits)
    val ytRaw = ytSyncUri?.trim()?.takeIf { it.isNotEmpty() }
    // A non-empty YouTube offer must never silently downgrade to a Connect-only code.
    val parsedYt = ytRaw?.let(::parseLinkQrPayload)
    val validYt = when (parsedYt) {
        is LinkQrPayload.YouTubeOnly, is LinkQrPayload.Combined -> ytRaw
        else -> null
    }
    val pairProvided = pairCode?.trim()?.isNotEmpty() == true
    if (pairProvided && pair == null) return null
    if (ytRaw != null && validYt == null) return null
    if (validYt == null) return pair
    if (pair == null) return validYt
    if (parsedYt is LinkQrPayload.Combined) {
        return if (parsedYt.pairCode == pair) validYt else null
    }
    val hashAt = validYt.indexOf('#')
    val base = if (hashAt >= 0) validYt.substring(0, hashAt) else validYt
    val fragment = if (hashAt >= 0) validYt.substring(hashAt) else ""
    val separator = if ('?' in base) '&' else '?'
    val combined = "$base${separator}c=$pair$fragment"
    return if (parseLinkQrPayload(combined) is LinkQrPayload.Combined) combined else null
}
