package win.milmanart.xmusic.ui

import win.milmanart.xmusic.innertube.CaptionLanguage

internal expect object SubtitleTranslator {
    val languages: List<CaptionLanguage>
    suspend fun translate(lines: List<String>, source: String?, target: String): List<String>
}
