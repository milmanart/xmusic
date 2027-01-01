package win.milmanart.xmusic.qr

/**
 * Parses a device-pairing QR payload: either the raw 6-digit one-time code shown on a linked device, or an
 * `xmusic://pair?code=<6 digits>` / `xmusic://pair?c=<6 digits>` URI for forward compatibility.
 * Returns null for unrelated QRs (e.g. a YouTube session-sync QR) so callers can show an error instead of pairing.
 */
fun parsePairLinkCode(raw: String): String? {
    val text = raw.trim()
    if (text.length == 6 && text.all { it in '0'..'9' }) return text
    if (!text.startsWith("xmusic://", ignoreCase = true)) return null
    val rest = text.substring("xmusic://".length)
    val schemeEnd = rest.indexOf('?')
    if (schemeEnd <= 0) return null
    val host = rest.substring(0, schemeEnd).trimEnd('/').lowercase()
    if (host != "pair" && host != "link") return null
    val query = rest.substring(schemeEnd + 1).substringBefore('#')
    for (part in query.split('&')) {
        val key = part.substringBefore('=', "").lowercase()
        if (key != "code" && key != "c") continue
        val value = part.substringAfter('=', "").trim()
        if (value.length == 6 && value.all { it in '0'..'9' }) return value
    }
    return null
}
