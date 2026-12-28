package win.milmanart.xmusic.desktop.discord

import win.milmanart.xmusic.desktop.DesktopPathSafety
import java.nio.file.Path

/** Path validation shared by Vencord staging and PhoeCord cleanup. */
object DiscordPathSafety {
    data class Check(val ok: Boolean, val canonical: Path? = null, val reason: String? = null)

    fun isDisallowedPathForm(path: Path): Boolean = isDisallowedPathForm(path.toString())

    fun isDisallowedPathForm(raw: String): Boolean {
        if (raw.isBlank() || raw.indexOf('\u0000') >= 0) return true
        if (raw.startsWith("\\\\?\\") || raw.startsWith("\\\\.\\")) return true
        if (raw.startsWith("\\\\")) return true // UNC / mapped share form
        val colon = raw.indexOf(':')
        if (colon >= 0 && colon != 1) return true // alternate data stream / device prefix
        if (raw.length > 2 && raw.indexOf(':', 2) >= 0) return true
        return false
    }

    fun validateDirectory(
        root: Path,
        forbiddenRoots: List<Path>,
        fs: DiscordFileSystem,
        mustExist: Boolean = true,
    ): Check {
        if (isDisallowedPathForm(root)) return Check(false, reason = "UNSAFE_PATH_FORM")
        val normalized = root.toAbsolutePath().normalize()
        if (fs.hasReparsePoint(normalized)) return Check(false, reason = "REPARSE_POINT")
        if (mustExist) {
            if (!fs.exists(normalized) || !fs.isDirectory(normalized)) return Check(false, reason = "NOT_DIRECTORY")
        }
        val canonical = try {
            DesktopPathSafety.canonicalizePath(normalized)
        } catch (_: Throwable) {
            return Check(false, reason = "CANONICALIZE_FAILED")
        }
        if (fs.hasReparsePoint(canonical)) return Check(false, reason = "REPARSE_POINT")
        for (forbidden in forbiddenRoots) {
            val f = forbidden.toAbsolutePath().normalize()
            if (isSameOrDescendant(normalized, f) || isSameOrDescendant(canonical, f) ||
                isSameOrDescendant(f, canonical)
            ) {
                return Check(false, reason = "OVERLAPS_PROFILE_OR_CACHE")
            }
        }
        return Check(true, canonical)
    }

    fun validateChild(child: Path, parentCanonical: Path, fs: DiscordFileSystem): Check {
        if (isDisallowedPathForm(child)) return Check(false, reason = "UNSAFE_PATH_FORM")
        val parent = parentCanonical.toAbsolutePath().normalize()
        val normalized = child.toAbsolutePath().normalize()
        if (!isSameOrDescendant(normalized, parent)) return Check(false, reason = "OUTSIDE_PARENT")
        if (fs.hasReparsePoint(normalized)) return Check(false, reason = "REPARSE_POINT")
        return Check(true, normalized)
    }

    fun isSameOrDescendant(candidate: Path, tree: Path): Boolean {
        val c = candidate.toAbsolutePath().normalize().toString().lowercase().trimEnd('\\', '/')
        val t = tree.toAbsolutePath().normalize().toString().lowercase().trimEnd('\\', '/')
        return c == t || c.startsWith("$t\\") || c.startsWith("$t/")
    }
}
