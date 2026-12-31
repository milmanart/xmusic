package win.milmanart.xmusic.app

import java.net.URI
import java.net.URLDecoder
import java.security.MessageDigest

/**
 * Android Connect broker URL validation and endpoint fingerprinting, mirroring `DesktopConnectConfig`:
 * - `wss://` only, except plain `ws://` for explicit loopback development addresses;
 * - no embedded credentials, fragment, sensitive query parameters or traversal paths;
 * - endpoint identity is a SHA-256 fingerprint of the canonical broker URL, so tokens are scoped per broker.
 */
internal object AndroidConnectConfig {
    private val SENSITIVE_QUERY_KEYS = setOf(
        "token", "access_token", "auth", "authorization", "key", "api_key", "apikey", "secret",
        "password", "passwd", "pwd", "sig", "signature", "jwt", "session", "sessionid", "cookie", "code",
    )
    private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1", "0:0:0:0:0:0:0:1")
    private val ENDPOINT_ID_PATTERN = Regex("[0-9a-f]{32}")

    /** Returns the trimmed valid URL, or null when the URL must be rejected. */
    fun validateUrl(raw: String): String? {
        val trimmed = raw.trim()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.isWhitespace() || it.isISOControl() }) return null
        val uri = runCatching { URI(trimmed) }.getOrNull() ?: return null
        if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) return null
        val scheme = uri.scheme?.lowercase() ?: return null
        if (scheme != "wss" && scheme != "ws") return null
        val hostRaw = uri.host?.trim()?.lowercase().orEmpty()
        if (hostRaw.isEmpty()) return null
        val host = hostRaw.removePrefix("[").removeSuffix("]")
        if (scheme == "ws" && host !in LOOPBACK_HOSTS) return null
        val authority = uri.rawAuthority.orEmpty()
        val portPart = if (authority.startsWith("[")) {
            val close = authority.indexOf(']')
            if (close < 0) return null
            val tail = authority.substring(close + 1)
            when {
                tail.isEmpty() -> null
                tail.startsWith(":") -> tail.substring(1)
                else -> return null
            }
        } else if (authority.contains(':')) {
            authority.substringAfterLast(':')
        } else {
            null
        }
        if (portPart != null) {
            val port = portPart.toIntOrNull() ?: return null
            if (port !in 1..65535) return null
        }
        if (uri.rawFragment != null) return null
        val rawQuery = uri.rawQuery
        if (rawQuery != null) {
            for (part in rawQuery.split('&')) {
                val rawKey = part.substringBefore('=')
                val key = runCatching { URLDecoder.decode(rawKey, "UTF-8") }.getOrDefault(rawKey)
                    .trim()
                    .lowercase()
                if (key in SENSITIVE_QUERY_KEYS) return null
            }
        }
        val rawPath = uri.rawPath.orEmpty()
        val decodedPath = uri.path.orEmpty()
        val lowerDecoded = decodedPath.lowercase()
        if (rawPath.contains('\\') || decodedPath.contains('\\') ||
            rawPath.split('/').any { it == ".." || it == "." } ||
            decodedPath.split('/').any { it == ".." || it == "." } ||
            lowerDecoded.contains("%2e") || lowerDecoded.contains("%2f") || lowerDecoded.contains("%5c")
        ) {
            return null
        }
        return trimmed
    }

    /** Blank configured URL falls back to [defaultUrl]; an explicit invalid URL fails closed (returns null). */
    fun resolveUrl(configured: String?, defaultUrl: String): String? {
        val raw = configured?.trim().orEmpty()
        return validateUrl(if (raw.isEmpty()) defaultUrl else raw)
    }

    /** Canonical endpoint form: lowercased scheme/host, default port removed, no trailing slash or fragment. */
    fun canonicalBrokerUrl(raw: String): String {
        val noFragment = raw.trim().substringBefore('#')
        val schemeEnd = noFragment.indexOf("://")
        if (schemeEnd <= 0) return noFragment
        val scheme = noFragment.substring(0, schemeEnd).lowercase()
        val rest = noFragment.substring(schemeEnd + 3)
        val cut = rest.indexOfAny(charArrayOf('/', '?')).let { if (it < 0) rest.length else it }
        var authority = rest.substring(0, cut).lowercase()
        val tail = rest.substring(cut)
        val queryIdx = tail.indexOf('?')
        val path = if (queryIdx >= 0) tail.substring(0, queryIdx) else tail
        val query = if (queryIdx >= 0) tail.substring(queryIdx) else ""
        val defaultPort = when (scheme) {
            "wss", "https" -> ":443"
            "ws", "http" -> ":80"
            else -> null
        }
        if (defaultPort != null && authority.endsWith(defaultPort)) {
            authority = authority.removeSuffix(defaultPort)
        }
        val cleanPath = if (path == "/") "" else path.trimEnd('/')
        return "$scheme://$authority$cleanPath$query"
    }

    fun endpointId(brokerUrl: String): String {
        val digest = MessageDigest.getInstance("SHA-256")
            .digest(canonicalBrokerUrl(brokerUrl).toByteArray(Charsets.UTF_8))
        return digest.take(16).joinToString("") { "%02x".format(it) }
    }

    fun isValidEndpointId(id: String): Boolean = ENDPOINT_ID_PATTERN.matches(id)
}
