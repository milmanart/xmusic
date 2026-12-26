package win.milmanart.xmusic.desktop

import java.nio.file.Path
import java.nio.file.Paths

/**
 * Runtime OS family of the JVM desktop client. The unified desktop app is one JVM/Compose code base for
 * Windows, macOS and other JVMs; only the profile location, secret storage, integration bridges and
 * shortcuts differ, and those pick their implementation from this value (never from Compose platform flags).
 */
enum class DesktopOs {
    WINDOWS,
    MACOS,
    OTHER;

    companion object {
        /** Detects the OS family from an `os.name`-style string. macOS is checked first ("Darwin" contains "win"). */
        fun detect(osName: String = System.getProperty("os.name").orEmpty()): DesktopOs = when {
            osName.contains("mac", ignoreCase = true) ||
                osName.contains("darwin", ignoreCase = true) -> MACOS
            osName.contains("win", ignoreCase = true) -> WINDOWS
            else -> OTHER
        }

        fun current(): DesktopOs = detect()
    }
}

/**
 * Profile directory resolution for the unified desktop client.
 *
 * The unified client keeps its own profile (`xMusic-Unified`) and NEVER reads or writes the existing Python
 * client's profiles (`%APPDATA%\xMusic` / `%LOCALAPPDATA%\xMusic`). A system-property override
 * (`-Dxmusic.desktop.profileDir=<dir>`, used by tests and portable runs) is honoured, but pointing it at the
 * legacy Python profile is rejected.
 */
object DesktopProfile {
    /** System property that overrides the profile directory (tests, portable runs). */
    const val PROFILE_DIR_PROPERTY = "xmusic.desktop.profileDir"

    /** Directory name of the unified desktop profile. */
    const val PROFILE_DIR_NAME = "xMusic-Unified"

    /** File name of the persisted service preferences inside the profile directory. */
    const val PREFS_FILE_NAME = "prefs.json"

    /** Directory name of the existing Python client profile, which the unified client must never touch. */
    private const val LEGACY_PYTHON_PROFILE_NAME = "xMusic"

    /** Fallback directory under the user's home when LOCALAPPDATA is missing on Windows. */
    private const val WINDOWS_FALLBACK_DIR_NAME = ".xmusic-unified"

    /**
     * Platform default profile directory:
     * - Windows: `%LOCALAPPDATA%\xMusic-Unified`, or `<home>/.xmusic-unified` when LOCALAPPDATA is blank/missing;
     * - macOS: `~/Library/Application Support/xMusic-Unified`;
     * - other: `~/.local/share/xMusic-Unified`.
     */
    fun defaultProfileDir(
        os: DesktopOs = DesktopOs.current(),
        env: Map<String, String> = System.getenv(),
        home: String = System.getProperty("user.home").orEmpty(),
    ): Path = when (os) {
        DesktopOs.WINDOWS -> {
            val localAppData = env["LOCALAPPDATA"]?.trim().orEmpty()
            if (localAppData.isNotEmpty()) Paths.get(localAppData, PROFILE_DIR_NAME)
            else Paths.get(home, WINDOWS_FALLBACK_DIR_NAME)
        }
        DesktopOs.MACOS -> Paths.get(home, "Library", "Application Support", PROFILE_DIR_NAME)
        DesktopOs.OTHER -> Paths.get(home, ".local", "share", PROFILE_DIR_NAME)
    }

    /**
     * Resolves the effective profile directory: [override] (non-blank) wins over [defaultProfileDir].
     * The result is absolute, normalised and guaranteed not to be (or live inside) the legacy Python profile.
     */
    fun resolveProfileDir(
        override: String? = System.getProperty(PROFILE_DIR_PROPERTY),
        os: DesktopOs = DesktopOs.current(),
        env: Map<String, String> = System.getenv(),
        home: String = System.getProperty("user.home").orEmpty(),
    ): Path {
        val raw = override?.trim()?.takeIf { it.isNotEmpty() }
        val candidate = if (raw != null) Paths.get(raw) else defaultProfileDir(os, env, home)
        val normalized = candidate.toAbsolutePath().normalize()
        require(!isLegacyPythonProfileDir(normalized, os, env)) {
            "Refusing to use the existing Python xMusic profile directory ($normalized). " +
                "The unified desktop keeps its own profile ($PROFILE_DIR_NAME); " +
                "pass -D$PROFILE_DIR_PROPERTY=<separate directory> instead."
        }
        return normalized
    }

    /**
     * True when [dir] is the existing Python client's profile (`%APPDATA%\xMusic` or `%LOCALAPPDATA%\xMusic`)
     * or a path inside it. Case-insensitive matching on Windows.
     */
    fun isLegacyPythonProfileDir(
        dir: Path,
        os: DesktopOs = DesktopOs.current(),
        env: Map<String, String> = System.getenv(),
    ): Boolean {
        val target = dir.toAbsolutePath().normalize().toString().trimEnd('\\', '/')
        val ignoreCase = os == DesktopOs.WINDOWS
        val bases = listOfNotNull(
            env["APPDATA"]?.trim()?.takeIf { it.isNotEmpty() },
            env["LOCALAPPDATA"]?.trim()?.takeIf { it.isNotEmpty() },
        )
        return bases.any { base ->
            val legacy = Paths.get(base, LEGACY_PYTHON_PROFILE_NAME)
                .toAbsolutePath().normalize().toString().trimEnd('\\', '/')
            if (legacy.isEmpty()) return@any false
            val prefixMatches = target.startsWith(legacy, ignoreCase = ignoreCase)
            prefixMatches && (target.length == legacy.length ||
                target[legacy.length] == '\\' || target[legacy.length] == '/')
        }
    }

    /** Persisted service-preferences file of a profile directory. */
    fun prefsFile(profileDir: Path): Path = profileDir.resolve(PREFS_FILE_NAME)
}

/** Persisted window size in density-independent pixels (Compose `Dp` values). */
data class WindowSize(val width: Int, val height: Int)

/**
 * Restores and persists the main window size in the unified profile (`ui.window.w`, `ui.window.h`).
 * Values are clamped to a usable range so a bad/old pref can never create an invisible 0×0 window.
 */
object DesktopWindowSize {
    const val PREF_WIDTH = "ui.window.w"
    const val PREF_HEIGHT = "ui.window.h"

    const val DEFAULT_WIDTH = 900
    const val DEFAULT_HEIGHT = 640
    const val MIN_WIDTH = 420
    const val MIN_HEIGHT = 560
    const val MAX_WIDTH = 4096
    const val MAX_HEIGHT = 2400

    fun clampWidth(raw: Int?): Int =
        if (raw == null || raw <= 0) DEFAULT_WIDTH else raw.coerceIn(MIN_WIDTH, MAX_WIDTH)

    fun clampHeight(raw: Int?): Int =
        if (raw == null || raw <= 0) DEFAULT_HEIGHT else raw.coerceIn(MIN_HEIGHT, MAX_HEIGHT)

    /** Reads `ui.window.w` / `ui.window.h` from [prefs], falling back to the 900×640 default and clamping. */
    fun restore(prefs: win.milmanart.xmusic.innertube.Prefs): WindowSize {
        val width = clampWidth(prefs.get(PREF_WIDTH)?.trim()?.toIntOrNull())
        val height = clampHeight(prefs.get(PREF_HEIGHT)?.trim()?.toIntOrNull())
        return WindowSize(width, height)
    }

    /** Clamps and stores the window size. Non-positive sizes are ignored (the previous value is kept). */
    fun save(prefs: win.milmanart.xmusic.innertube.Prefs, width: Int, height: Int) {
        if (width <= 0 || height <= 0) return
        val clamped = WindowSize(width.coerceIn(MIN_WIDTH, MAX_WIDTH), height.coerceIn(MIN_HEIGHT, MAX_HEIGHT))
        prefs.put(PREF_WIDTH, clamped.width.toString())
        prefs.put(PREF_HEIGHT, clamped.height.toString())
    }
}
