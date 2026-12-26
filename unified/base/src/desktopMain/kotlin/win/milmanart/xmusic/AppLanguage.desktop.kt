package win.milmanart.xmusic

import java.io.File
import java.util.Locale

/**
 * Desktop language choice. Kept in the unified profile directory (`%APPDATA%/xMusic-Unified/language.txt`,
 * falling back to `<user.home>/xMusic-Unified/language.txt`), separate from the Python client's profile.
 */
actual object AppLanguage {
    private val file: File by lazy {
        val base = System.getenv("APPDATA")?.takeIf { it.isNotBlank() }
            ?: System.getProperty("user.home").orEmpty()
        File(File(base, "xMusic-Unified"), "language.txt")
    }

    init {
        apply(readChoice())
    }

    actual fun choice(): String = readChoice()

    actual fun setChoice(choice: String) {
        val c = normalize(choice)
        runCatching {
            file.parentFile?.mkdirs()
            file.writeText(c, Charsets.UTF_8)
        }
        apply(c)
    }

    /** Re-reads the saved choice and applies it (e.g. after the system locale changed). */
    fun refresh() {
        apply(readChoice())
    }

    private fun apply(choice: String) {
        Lang.set(resolve(choice))
    }

    private fun readChoice(): String = normalize(
        runCatching { if (file.isFile) file.readText(Charsets.UTF_8).trim() else null }.getOrNull(),
    )

    private fun normalize(value: String?): String = when (value) {
        "ru", "en" -> value
        else -> "system"
    }

    private fun resolve(choice: String): String = when (choice) {
        "ru", "en" -> choice
        else -> if (Locale.getDefault().language == "ru") "ru" else "en"
    }
}
