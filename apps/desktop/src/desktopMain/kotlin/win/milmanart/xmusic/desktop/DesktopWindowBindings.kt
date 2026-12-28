package win.milmanart.xmusic.desktop

import win.milmanart.xmusic.player.PlayerUi
import java.net.URI

/**
 * Window title "Title — Artist · xMusic", "Title · xMusic" or "xMusic". Line breaks and control characters are
 * removed and the total length is bounded. Derived from the current track only (never from progress ticks).
 */
internal fun desktopWindowTitle(ui: PlayerUi, maxLength: Int = 120): String {
    val song = ui.current ?: return "xMusic"

    fun clean(raw: String): String {
        val out = StringBuilder(raw.length)
        var pendingSpace = false
        for (ch in raw) {
            val code = ch.code
            val control = code < 0x20 || code == 0x7F || code in 0x80..0x9F || ch == '\u2028' || ch == '\u2029'
            if (control || ch.isWhitespace()) {
                if (out.isNotEmpty()) pendingSpace = true
            } else {
                if (pendingSpace) {
                    out.append(' ')
                    pendingSpace = false
                }
                out.append(ch)
            }
        }
        return out.toString().trim()
    }

    val title = clean(song.title)
    if (title.isEmpty()) return "xMusic"
    val artist = clean(song.artistLine)
    val base = if (artist.isEmpty()) title else "$title — $artist"
    val suffix = " · xMusic"
    val limit = maxLength.coerceAtLeast(suffix.length + 1)
    val room = limit - suffix.length
    val shown = if (base.length <= room) base else base.take(room).trimEnd()
    return shown + suffix
}

/** Effective dark state used by both Compose and the Windows title bar for a sampled system value. */
internal fun desktopEffectiveDark(themePref: String, sampledSystemDark: Boolean): Boolean =
    resolveEffectiveDark(themePref) { sampledSystemDark }

internal data class TrayMenuLabels(val playPause: String, val next: String, val prev: String)

internal fun trayMenuLabels(playing: Boolean, lang: String): TrayMenuLabels {
    val ru = lang == "ru"
    return TrayMenuLabels(
        playPause = when {
            playing -> if (ru) "Пауза" else "Pause"
            else -> if (ru) "Воспроизвести" else "Play"
        },
        next = if (ru) "Следующий трек" else "Next track",
        prev = if (ru) "Предыдущий трек" else "Previous track",
    )
}

/**
 * Narrow allowlist for links originating in catalog UI: after the shared external-URL policy, requires https,
 * a default port, no user info and the exact host with one of the known catalog paths. The opener refusal is final.
 */
internal fun openCatalogLink(raw: String, open: (String) -> Boolean): Boolean {
    if (!isAllowedExternalUrl(raw)) return false
    if (raw.any { it == '\\' || it.code in 0x80..0x9F }) return false
    val uri = runCatching { URI(raw) }.getOrNull() ?: return false
    if (!uri.scheme.equals("https", ignoreCase = true)) return false
    if (uri.port != -1 && uri.port != 443) return false
    if (uri.rawUserInfo != null || uri.userInfo != null) return false
    val host = uri.host?.lowercase() ?: return false
    val path = uri.rawPath ?: return false
    val allowed = when (host) {
        "music.youtube.com" -> {
            val channel = path.startsWith("/channel/") &&
                path.length > "/channel/".length &&
                '/' !in path.substring("/channel/".length)
            val browse = path.startsWith("/browse/") &&
                path.length > "/browse/".length &&
                '/' !in path.substring("/browse/".length)
            val watch = path == "/watch" && uri.rawQuery.orEmpty().split('&').any { part ->
                part.startsWith("v=") && part.length > 2
            }
            channel || browse || watch
        }
        "developers.google.com" -> path == "/ml-kit/language/translation"
        else -> false
    }
    if (!allowed) return false
    return runCatching { open(raw) }.getOrDefault(false)
}
