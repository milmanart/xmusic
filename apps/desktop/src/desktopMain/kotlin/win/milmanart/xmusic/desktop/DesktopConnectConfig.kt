package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.innertube.Prefs
import java.net.URI
import java.net.URLDecoder

/**
 * Connect broker configuration of the desktop client.
 *
 * In the Windows release app image (`-Dxmusic.release=1`, see [DesktopReleaseDefaults]) a fresh profile defaults to
 * Connect enabled with the production broker [DesktopReleaseDefaults.RELEASE_CONNECT_BROKER_URL]. Dev staging,
 * tests and smoke runs have no release flag, so a fresh profile stays [Disabled] until the user explicitly enables
 * Connect through the profile (`connect.enabled=1` and `connect.url=...` in `prefs.json`) or the environment
 * override [ENV_URL] (which also acts as explicit opt-in). Smoke runs always disable Connect.
 *
 * Precedence: smoke -> Disabled; explicit user disable (`connect.enabled=0`) -> Disabled unless [ENV_URL] is set;
 * [ENV_URL] overrides the saved URL; saved `connect.url` overrides the release default; absent preference in release
 * uses the production broker.
 *
 * The URL is validated before it can reach the WebSocket client:
 * - `wss://` only, except plain `ws://` for explicit loopback development addresses (`localhost`, `127.0.0.1`, `::1`);
 * - no embedded credentials (`user:pass@host`), no fragment, no path `..` segments;
 * - no sensitive query parameters (tokens/keys/codes/signatures).
 */
sealed interface DesktopConnectConfig {
    data object Disabled : DesktopConnectConfig

    data class Invalid(val problem: Problem, val detail: String = "") : DesktopConnectConfig

    data class Configured(val url: String, val endpointId: String) : DesktopConnectConfig

    enum class Problem {
        URL_MISSING,
        MALFORMED_URL,
        CREDENTIALS_IN_URL,
        SCHEME_NOT_WSS,
        PLAIN_WS_NOT_LOOPBACK,
        HOST_MISSING,
        PORT_OUT_OF_RANGE,
        FRAGMENT_NOT_ALLOWED,
        SENSITIVE_QUERY,
        PATH_INVALID,
    }

    companion object {
        const val PREF_ENABLED = "connect.enabled"
        const val PREF_URL = "connect.url"
        const val ENV_URL = "XMUSIC_CONNECT_URL"

        private val SENSITIVE_QUERY_KEYS = setOf(
            "token", "access_token", "auth", "authorization", "key", "api_key", "apikey", "secret",
            "password", "passwd", "pwd", "sig", "signature", "jwt", "session", "sessionid", "cookie", "code",
        )
        private val LOOPBACK_HOSTS = setOf("localhost", "127.0.0.1", "::1", "0:0:0:0:0:0:0:1")

        /**
         * Resolves the effective configuration. Precedence: smoke mode -> Disabled; environment URL -> configured
         * (explicit opt-in, overrides the saved URL); explicit `connect.enabled == "0"` -> Disabled; otherwise
         * `connect.enabled == "1"`, a saved URL or the release default (when [releaseMode] is active) can enable it.
         */
        fun resolve(
            prefs: Prefs,
            env: Map<String, String> = System.getenv(),
            smokeMode: Boolean = false,
            releaseMode: Boolean = DesktopReleaseDefaults.isEnabled(),
        ): DesktopConnectConfig {
            if (smokeMode) return Disabled
            val envUrl = env[ENV_URL]?.trim().orEmpty()
            val savedEnabled = prefs.get(PREF_ENABLED)?.trim()
            val defaultUrl = if (releaseMode) DesktopReleaseDefaults.RELEASE_CONNECT_BROKER_URL else ""
            val enabled = envUrl.isNotEmpty() ||
                savedEnabled == "1" ||
                (savedEnabled != "0" && defaultUrl.isNotEmpty())
            if (!enabled) return Disabled
            val raw = envUrl
                .ifEmpty { prefs.get(PREF_URL)?.trim().orEmpty() }
                .ifEmpty { defaultUrl }
            if (raw.isEmpty()) return Invalid(Problem.URL_MISSING)
            return when (val check = validateUrl(raw)) {
                is UrlCheck.Valid -> Configured(url = check.url, endpointId = DpapiSecretStore.endpointId(check.url))
                is UrlCheck.Invalid -> Invalid(check.problem, check.detail)
            }
        }

        /** Validates and returns the URL string to pass to the WebSocket client. */
        fun validateUrl(raw: String): UrlCheck {
            val trimmed = raw.trim()
            if (trimmed.isEmpty()) return UrlCheck.Invalid(Problem.URL_MISSING)
            if (trimmed.any { it.isWhitespace() || it.isISOControl() }) {
                return UrlCheck.Invalid(Problem.MALFORMED_URL, "whitespace or control characters")
            }
            val uri = try {
                URI(trimmed)
            } catch (_: Exception) {
                return UrlCheck.Invalid(Problem.MALFORMED_URL)
            }
            if (uri.rawUserInfo != null || uri.rawAuthority?.contains('@') == true) {
                return UrlCheck.Invalid(Problem.CREDENTIALS_IN_URL)
            }
            val scheme = uri.scheme?.lowercase()
            if (scheme != "wss" && scheme != "ws") return UrlCheck.Invalid(Problem.SCHEME_NOT_WSS)
            val hostRaw = uri.host?.trim()?.lowercase().orEmpty()
            if (hostRaw.isEmpty()) return UrlCheck.Invalid(Problem.HOST_MISSING)
            val host = hostRaw.removePrefix("[").removeSuffix("]")
            if (scheme == "ws" && host !in LOOPBACK_HOSTS) {
                return UrlCheck.Invalid(Problem.PLAIN_WS_NOT_LOOPBACK)
            }
            // Explicit ports must be real TCP ports (1..65535); reject :0, :70000 and non-numeric ports.
            val authority = uri.rawAuthority.orEmpty()
            val portPart = if (authority.startsWith("[")) {
                val close = authority.indexOf(']')
                if (close < 0) return UrlCheck.Invalid(Problem.MALFORMED_URL)
                val tail = authority.substring(close + 1)
                when {
                    tail.isEmpty() -> null
                    tail.startsWith(":") -> tail.substring(1)
                    else -> return UrlCheck.Invalid(Problem.MALFORMED_URL)
                }
            } else if (authority.contains(':')) {
                authority.substringAfterLast(':')
            } else null
            if (portPart != null) {
                val port = portPart.toIntOrNull() ?: return UrlCheck.Invalid(Problem.MALFORMED_URL)
                if (port !in 1..65535) return UrlCheck.Invalid(Problem.PORT_OUT_OF_RANGE)
            }
            if (uri.rawFragment != null) return UrlCheck.Invalid(Problem.FRAGMENT_NOT_ALLOWED)
            val rawQuery = uri.rawQuery
            if (rawQuery != null) {
                for (part in rawQuery.split('&')) {
                    val rawKey = part.substringBefore('=')
                    val key = runCatching { URLDecoder.decode(rawKey, Charsets.UTF_8.name()) }.getOrDefault(rawKey)
                        .trim()
                        .lowercase()
                    if (key in SENSITIVE_QUERY_KEYS) return UrlCheck.Invalid(Problem.SENSITIVE_QUERY)
                }
            }
            // Check both the raw and the percent-decoded path so /%2e%2e/ and /%5c cannot smuggle traversal or
            // backslashes past the validation; also reject double-encoded traversal markers.
            val rawPath = uri.rawPath.orEmpty()
            val decodedPath = uri.path.orEmpty()
            val lowerDecoded = decodedPath.lowercase()
            if (rawPath.contains('\\') || decodedPath.contains('\\') ||
                rawPath.split('/').any { it == ".." || it == "." } ||
                decodedPath.split('/').any { it == ".." || it == "." } ||
                lowerDecoded.contains("%2e") || lowerDecoded.contains("%2f") || lowerDecoded.contains("%5c")
            ) {
                return UrlCheck.Invalid(Problem.PATH_INVALID)
            }
            return UrlCheck.Valid(trimmed)
        }
    }
}

sealed interface UrlCheck {
    data class Valid(val url: String) : UrlCheck
    data class Invalid(val problem: DesktopConnectConfig.Problem, val detail: String = "") : UrlCheck
}
