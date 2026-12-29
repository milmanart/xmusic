package win.milmanart.xmusic

import java.io.File
import java.util.Locale

/**
 * Desktop language choice. Kept in the unified profile directory (matching `DesktopProfile`:
 * `-Dxmusic.desktop.profileDir`, or `%LOCALAPPDATA%/xMusic-Unified` on Windows,
 * `~/Library/Application Support/xMusic-Unified` on macOS, `~/.local/share/xMusic-Unified` elsewhere),
 * completely separate from the legacy Python client's profile.
 */
actual object AppLanguage {
    private const val PROFILE_DIR_PROPERTY = "xmusic.desktop.profileDir"
    private const val PROFILE_DIR_NAME = "xMusic-Unified"

    fun languageFile(
        override: String? = System.getProperty(PROFILE_DIR_PROPERTY),
        osName: String = System.getProperty("os.name").orEmpty(),
        env: Map<String, String> = System.getenv(),
        home: String = System.getProperty("user.home").orEmpty(),
    ): File {
        val raw = override?.trim()?.takeIf { it.isNotEmpty() }
        val dir = if (raw != null) {
            File(raw)
        } else {
            val lower = osName.lowercase()
            when {
                lower.contains("mac") || lower.contains("darwin") ->
                    File(File(File(home, "Library"), "Application Support"), PROFILE_DIR_NAME)
                lower.contains("win") -> {
                    val localAppData = env["LOCALAPPDATA"]?.trim().orEmpty()
                    if (localAppData.isNotEmpty()) File(localAppData, PROFILE_DIR_NAME)
                    else File(home, ".xmusic-unified")
                }
                else -> File(File(File(home, ".local"), "share"), PROFILE_DIR_NAME)
            }
        }
        return File(dir, "language.txt")
    }

    // Language is applied explicitly via refresh()/setChoice() (Main/DesktopGraph refresh before UI);
    // reading choice() has no side effects on Lang.
    actual fun choice(): String = readChoice()

    actual fun setChoice(choice: String) {
        val c = normalize(choice)
        val target = languageFile()
        runCatching {
            target.parentFile?.mkdirs()
            target.writeText(c, Charsets.UTF_8)
        }
        apply(c)
    }

    /** Re-reads the saved choice and applies it (e.g. after the system locale or profile override changed). */
    fun refresh() {
        apply(readChoice())
    }

    private fun apply(choice: String) {
        Lang.set(resolve(choice))
    }

    private fun readChoice(): String {
        val target = languageFile()
        return normalize(
            runCatching { if (target.isFile) target.readText(Charsets.UTF_8).trim() else null }.getOrNull(),
        )
    }

    private fun normalize(value: String?): String = when (value) {
        "ru", "en" -> value
        else -> "system"
    }

    private fun resolve(choice: String): String = when (choice) {
        "ru", "en" -> choice
        else -> if (Locale.getDefault().language == "ru") "ru" else "en"
    }
}
