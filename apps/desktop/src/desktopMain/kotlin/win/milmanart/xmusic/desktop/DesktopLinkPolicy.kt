package win.milmanart.xmusic.desktop

import java.awt.Desktop
import java.net.URI

private const val MAX_EXTERNAL_URL_LENGTH = 2048
private val ALLOWED_EXTERNAL_SCHEMES = setOf("http", "https")

/**
 * Strict allowlist for links handed to the system browser: only absolute `http://`/`https://` URLs with a non-empty
 * host and length <= 2048 are accepted. `file:`, `javascript:`, `cmd:`, `mailto:`, UNC paths and control characters
 * are rejected.
 */
fun isAllowedExternalUrl(raw: String): Boolean {
    if (raw.isEmpty() || raw.length > MAX_EXTERNAL_URL_LENGTH) return false
    if (raw.any { it.code < 0x20 || it.code == 0x7F }) return false
    if (raw.startsWith("\\\\")) return false
    val uri = runCatching { URI(raw) }.getOrNull() ?: return false
    val scheme = uri.scheme?.lowercase() ?: return false
    if (scheme !in ALLOWED_EXTERNAL_SCHEMES) return false
    return !uri.host.isNullOrBlank()
}

/**
 * Opens [raw] in the system browser only when it passes [isAllowedExternalUrl]. [opener] is injectable for tests;
 * any failure while launching the browser is swallowed and reported as `false`.
 */
fun openExternalUrl(
    raw: String,
    opener: (URI) -> Unit = { Desktop.getDesktop().browse(it) },
): Boolean {
    if (!isAllowedExternalUrl(raw)) return false
    val uri = runCatching { URI(raw) }.getOrNull() ?: return false
    return runCatching { opener(uri) }.isSuccess
}
