package win.milmanart.xmusic.ui

import com.google.mlkit.nl.languageid.LanguageIdentification
import com.google.mlkit.nl.translate.TranslateLanguage
import com.google.mlkit.nl.translate.Translation
import com.google.mlkit.nl.translate.TranslatorOptions
import java.util.Locale
import kotlinx.coroutines.tasks.await
import win.milmanart.xmusic.innertube.CaptionLanguage

internal actual object SubtitleTranslator {
    actual val languages: List<CaptionLanguage>
        get() {
            val locale = Locale.getDefault()
            return TranslateLanguage.getAllLanguages().map { code ->
                val name = Locale.forLanguageTag(code).getDisplayLanguage(locale)
                CaptionLanguage(code, name.replaceFirstChar { it.titlecase(locale) })
            }.sortedBy { it.name }
        }

    actual suspend fun translate(lines: List<String>, source: String?, target: String): List<String> {
        val known = source?.let(TranslateLanguage::fromLanguageTag)
        val from = known ?: LanguageIdentification.getClient().let { identifier ->
            try {
                TranslateLanguage.fromLanguageTag(identifier.identifyLanguage(lines.joinToString(" ").take(1500)).await())
            } finally {
                identifier.close()
            }
        } ?: error("Subtitle language is not supported")
        if (from == target) return lines
        val options = TranslatorOptions.Builder().setSourceLanguage(from).setTargetLanguage(target).build()
        val translator = Translation.getClient(options)
        try {
            translator.downloadModelIfNeeded().await()
            val translated = mutableMapOf<String, String>()
            return lines.map { line ->
                if (line.isBlank()) line else translated.getOrPut(line) { translator.translate(line).await() }
            }
        } finally {
            translator.close()
        }
    }
}
