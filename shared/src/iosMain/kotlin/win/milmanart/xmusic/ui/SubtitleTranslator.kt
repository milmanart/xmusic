package win.milmanart.xmusic.ui

import win.milmanart.xmusic.innertube.CaptionLanguage

internal actual object SubtitleTranslator {
    actual val languages: List<CaptionLanguage> = emptyList()
    actual suspend fun translate(lines: List<String>, source: String?, target: String): List<String> =
        error("Subtitle translation is not available")
}
