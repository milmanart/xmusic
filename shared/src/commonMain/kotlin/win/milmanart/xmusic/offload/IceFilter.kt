package win.milmanart.xmusic.offload

/**
 * Focus is served inside the home network only (docs/ARCHITECTURE.md §7): every candidate that is not of type `host`
 * is dropped on both ends. These helpers are byte-for-byte equivalents of `_is_host_candidate` / `_lan_only_sdp` in
 * the reference host (`xmusic/connect/host.py`).
 */
object IceFilter {
    private val whitespace = Regex("\\s+")

    /** `typ host` wins; an empty string is the end-of-candidates signal and counts as host. */
    fun isHostCandidate(candidate: String): Boolean {
        if (candidate.isEmpty()) return true
        val parts = candidate.trim().split(whitespace)
        val idx = parts.indexOf("typ")
        if (idx < 0 || idx + 1 >= parts.size) return false
        return parts[idx + 1].equals("host", ignoreCase = true)
    }

    /** [sdp] without server-reflexive/relay candidates: lines joined with `\r\n` and a trailing `\r\n`. */
    fun lanOnlySdp(sdp: String): String {
        val keep = ArrayList<String>()
        for (line in splitLines(sdp)) {
            if (line.startsWith("a=candidate:") && !isHostCandidate(line.substring(2))) continue
            keep.add(line)
        }
        return keep.joinToString("\r\n") + "\r\n"
    }

    /** Python's `str.splitlines()`: a break never adds a trailing empty line, an empty string has no lines. */
    private fun splitLines(text: String): List<String> {
        if (text.isEmpty()) return emptyList()
        val out = ArrayList<String>()
        var start = 0
        var i = 0
        while (i < text.length) {
            val c = text[i]
            val breakHere = c == '\n' || c == '\r' || c == '\u000B' || c == '\u000C' ||
                c == '\u0085' || c == '\u2028' || c == '\u2029' || c in '\u001C'..'\u001E'
            if (breakHere) {
                out.add(text.substring(start, i))
                if (c == '\r' && i + 1 < text.length && text[i + 1] == '\n') i++
                start = i + 1
            }
            i++
        }
        if (start < text.length) out.add(text.substring(start))
        return out
    }
}
