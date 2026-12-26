package win.milmanart.xmusic.ui

import win.milmanart.xmusic.innertube.CaptionLanguage

/** Desktop subtitle translation is not implemented yet (no ML Kit runtime here). */
actual object SubtitleTranslator {
    actual val languages: List<CaptionLanguage> = emptyList()
    actual suspend fun translate(lines: List<String>, source: String?, target: String): List<String> =
        throw UnsupportedOperationException("subtitle translation is not implemented on desktop yet")
}
