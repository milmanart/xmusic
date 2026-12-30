package win.milmanart.xmusic.app

/** Keeps parity with the desktop YouTube cookie sanitizer: no control characters and at most 32 KiB. */
internal const val MAX_YOUTUBE_COOKIE_BYTES = 32 * 1024

internal const val PREF_YOUTUBE_CLEAR_PENDING = "youtube.clear_pending"

internal fun sanitizeYouTubeCookieHeader(raw: String): String? {
    val cleaned = buildString(raw.length) {
        for (ch in raw) {
            when {
                ch == '\r' || ch == '\n' || ch == '\t' -> append(' ')
                ch.code < 0x20 || ch.code == 0x7F -> Unit
                else -> append(ch)
            }
        }
    }.trim()
    if (cleaned.isEmpty()) return null
    if (cleaned.toByteArray(Charsets.UTF_8).size > MAX_YOUTUBE_COOKIE_BYTES) return null
    return cleaned
}

internal fun hasYouTubeSessionCookie(cookie: String?): Boolean {
    if (cookie.isNullOrBlank()) return false
    for (part in cookie.split(';')) {
        val eq = part.indexOf('=')
        if (eq <= 0) continue
        val name = part.substring(0, eq).trim()
        val value = part.substring(eq + 1).trim()
        if ((name == "__Secure-3PAPISID" || name == "SAPISID") && value.isNotEmpty()) return true
    }
    return false
}
