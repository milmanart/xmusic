package win.milmanart.xmusic

import androidx.compose.runtime.mutableStateOf

/**
 * The app's one language, Russian or English: UI strings, YouTube texts (`hl`), the notification and the media
 * session. Snapshot state, so a change recomposes every screen that read it (the app UI is keyed on it as well).
 */
object Lang {
    private val code = mutableStateOf("ru")

    /** "ru" or "en". */
    val current: String get() = code.value
    val isRu: Boolean get() = code.value == "ru"

    fun set(resolved: String) {
        val next = if (resolved == "ru") "ru" else "en"
        if (code.value != next) code.value = next
    }
}

/** A UI string in the app's language. */
fun tr(ru: String, en: String): String = if (Lang.isRu) ru else en

/** The user's language choice; "system" is Russian when the system language is Russian, English otherwise. */
expect object AppLanguage {
    /** "system", "ru" or "en". */
    fun choice(): String

    /** Saves [choice] and applies it at once (the UI is rebuilt in the new language; no app restart). */
    fun setChoice(choice: String)
}
