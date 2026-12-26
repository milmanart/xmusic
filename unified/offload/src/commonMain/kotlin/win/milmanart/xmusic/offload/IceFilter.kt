package win.milmanart.xmusic.offload

/**
 * Focus is served inside the home network only (docs/ARCHITECTURE.md §7): every candidate that is not `typ host`
 * on a LAN-eligible address (RFC1918 IPv4, link-local, IPv6 ULA `fc00::/7`, or `*.local` mDNS) is dropped on both
 * ends. Loopback, unspecified, multicast, CGNAT (`100.64.0.0/10`), and public unicast addresses are rejected, matching
 * `_is_host_candidate` / `_lan_only_sdp` in `xmusic/connect/host.py`.
 */
object IceFilter {
    private val whitespace = Regex("\\s+")

    /** `typ host` on a LAN address wins; an empty string is the end-of-candidates signal and counts as host. */
    fun isHostCandidate(candidate: String, localAddrs: List<String>? = null): Boolean {
        if (candidate.isEmpty()) return true
        val parts = candidate.trim().split(whitespace)
        val idx = parts.indexOf("typ")
        if (idx < 0 || idx + 1 >= parts.size || !parts[idx + 1].equals("host", ignoreCase = true)) return false
        if (parts.size <= 4) return false
        val host = parts[4].substringBefore('%')
        val parsed = parseAddr(host)
        if (parsed == null) {
            return host.lowercase().endsWith(".local")
        }
        if (!parsed.isLanHost()) return false
        if (localAddrs != null) {
            when (parsed) {
                is Addr.V4 -> {
                    val target24 = parsed.u32 and 0xFFFFFF00.toInt()
                    for (raw in localAddrs) {
                        val loc = parseAddr(raw.substringBefore('%')) as? Addr.V4 ?: continue
                        if ((loc.u32 and 0xFFFFFF00.toInt()) == target24) return true
                    }
                    return false
                }
                is Addr.V6 -> {
                    if (!parsed.isLinkLocal()) {
                        val localUlas = localAddrs.mapNotNull {
                            parseAddr(it.substringBefore('%')) as? Addr.V6
                        }.filter { !it.isLinkLocal() && it.isLanHost() }
                        if (localUlas.isNotEmpty()) {
                            return localUlas.any { it.prefix64Matches(parsed) }
                        }
                    }
                }
            }
        }
        return true
    }

    /** [sdp] without non-host/non-LAN candidates: lines joined with `\r\n` and a trailing `\r\n`. */
    fun lanOnlySdp(sdp: String, localAddrs: List<String>? = null): String {
        val keep = ArrayList<String>()
        for (line in splitLines(sdp)) {
            if (line.startsWith("a=candidate:") && !isHostCandidate(line.substring(2), localAddrs)) continue
            keep.add(line)
        }
        return keep.joinToString("\r\n") + "\r\n"
    }

    private sealed class Addr {
        abstract fun isLanHost(): Boolean
        data class V4(val u32: Int) : Addr() {
            override fun isLanHost(): Boolean {
                val b0 = (u32 ushr 24) and 0xFF
                val b1 = (u32 ushr 16) and 0xFF
                if (b0 == 0 || b0 == 127 || b0 in 224..255) return false // unspecified, loopback, multicast/reserved
                if (b0 == 100 && b1 in 64..127) return false // CGNAT / Tailscale 100.64.0.0/10
                if (b0 == 10) return true
                if (b0 == 172 && b1 in 16..31) return true
                if (b0 == 192 && b1 == 168) return true
                if (b0 == 169 && b1 == 254) return true
                return false
            }
        }

        data class V6(val groups: IntArray) : Addr() {
            fun isLinkLocal(): Boolean = (groups[0] and 0xFFC0) == 0xFE80 // fe80::/10
            fun prefix64Matches(other: V6): Boolean =
                groups[0] == other.groups[0] && groups[1] == other.groups[1] &&
                    groups[2] == other.groups[2] && groups[3] == other.groups[3]

            override fun isLanHost(): Boolean {
                val allZero = groups.all { it == 0 }
                if (allZero) return false // ::
                if (groups[0] == 0 && groups[1] == 0 && groups[2] == 0 && groups[3] == 0 &&
                    groups[4] == 0 && groups[5] == 0 && groups[6] == 0 && groups[7] == 1) return false // ::1
                if ((groups[0] and 0xFF00) == 0xFF00) return false // multicast
                if (isLinkLocal()) return true
                if ((groups[0] and 0xFE00) == 0xFC00) return true // ULA fc00::/7
                return false
            }
        }
    }

    private fun parseAddr(raw: String): Addr? {
        if ('.' in raw && ':' !in raw) return parseV4(raw)
        if (':' !in raw) return null
        val groups = parseV6Groups(raw) ?: return null
        // Unwrap IPv4-mapped IPv6 (::ffff:a.b.c.d)
        if (groups[0] == 0 && groups[1] == 0 && groups[2] == 0 && groups[3] == 0 &&
            groups[4] == 0 && groups[5] == 0xFFFF) {
            val u32 = ((groups[6] and 0xFFFF) shl 16) or (groups[7] and 0xFFFF)
            return Addr.V4(u32)
        }
        return Addr.V6(groups)
    }

    private fun parseV4(raw: String): Addr.V4? {
        val segs = raw.split('.')
        if (segs.size != 4) return null
        var acc = 0
        for (s in segs) {
            val v = s.toIntOrNull() ?: return null
            if (v !in 0..255) return null
            acc = (acc shl 8) or v
        }
        return Addr.V4(acc)
    }

    private fun parseV6Groups(raw: String): IntArray? {
        val dbl = raw.indexOf("::")
        if (dbl >= 0 && raw.indexOf("::", dbl + 2) >= 0) return null
        val leftStr = if (dbl >= 0) raw.substring(0, dbl) else raw
        val rightStr = if (dbl >= 0) raw.substring(dbl + 2) else null

        fun parseSide(side: String): List<Int>? {
            if (side.isEmpty()) return emptyList()
            val parts = side.split(':')
            val out = ArrayList<Int>(parts.size + 1)
            for (i in parts.indices) {
                val p = parts[i]
                if ('.' in p) {
                    if (i != parts.lastIndex) return null
                    val v4 = parseV4(p) ?: return null
                    out.add((v4.u32 ushr 16) and 0xFFFF)
                    out.add(v4.u32 and 0xFFFF)
                } else {
                    if (p.isEmpty() || p.length > 4) return null
                    val h = p.toIntOrNull(16) ?: return null
                    out.add(h)
                }
            }
            return out
        }

        val left = parseSide(leftStr) ?: return null
        if (rightStr == null) {
            if (left.size != 8) return null
            return IntArray(8) { left[it] }
        }
        val right = parseSide(rightStr) ?: return null
        val zeros = 8 - left.size - right.size
        if (zeros < 1) return null
        val out = IntArray(8)
        for (i in left.indices) out[i] = left[i]
        for (i in right.indices) out[left.size + zeros + i] = right[i]
        return out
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
