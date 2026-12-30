package win.milmanart.xmusic.desktop.discord

import win.milmanart.xmusic.desktop.DesktopPathSafety
import win.milmanart.xmusic.desktop.FolderPathPolicy
import win.milmanart.xmusic.desktop.WinAttributes
import win.milmanart.xmusic.desktop.WinFileBackend
import win.milmanart.xmusic.desktop.WinFileFlags
import java.nio.file.Path
import java.util.Locale

/** Path validation shared by Vencord staging and PhoeCord cleanup. */
object DiscordPathSafety {
    data class Check(val ok: Boolean, val canonical: Path? = null, val reason: String? = null)

    fun isDisallowedPathForm(path: Path): Boolean = isDisallowedPathForm(path.toString())

    fun isDisallowedPathForm(raw: String): Boolean {
        if (raw.isBlank() || raw.length > 4096 || raw.indexOf('\u0000') >= 0) return true
        for (ch in raw) if (ch.code < 0x20 || ch == '\u007f') return true
        if (raw.startsWith("\\\\") || raw.startsWith("//")) return true // UNC / mapped share / device namespace
        if (raw.startsWith("\\")) return true // root-relative Windows path
        val colon = raw.indexOf(':')
        if (colon >= 0) {
            if (colon != 1 || raw.length < 3) return true
            if (!raw[0].isLetter() || raw[1] != ':') return true
            if (raw[2] != '\\' && raw[2] != '/') return true // drive-relative path
            if (raw.indexOf(':', 2) >= 0) return true // alternate data stream / device prefix
        }
        val segments = raw.split('\\', '/')
        for (segment in segments) {
            if (segment == "." || segment == "..") return true
            if (segment.contains('*') || segment.contains('?') || segment.contains('"') ||
                segment.contains('<') || segment.contains('>') || segment.contains('|')
            ) {
                return true
            }
            if (colon == 1 && (segment.endsWith(" ") || segment.endsWith(".")) && segment.isNotEmpty()) return true
        }
        return false
    }

    fun validateDirectory(
        root: Path,
        forbiddenRoots: List<Path>,
        fs: DiscordFileSystem,
        mustExist: Boolean = true,
    ): Check {
        if (!root.isAbsolute || isDisallowedPathForm(root)) return Check(false, reason = "UNSAFE_PATH_FORM")
        fs.validateLocalDirectory(root, forbiddenRoots, mustExist)?.let { return it }
        return validateDirectoryLocal(root, forbiddenRoots, fs, backend = null, mustExist = mustExist)
    }

    /**
     * Local-only volume/component validation: fixed/removable volume, no reparse/cloud/device components, no
     * redirected canonical target, and no overlap with profile/cache roots. Reuses the WindowsMusicFileAccess rules.
     */
    internal fun validateDirectoryLocal(
        root: Path,
        forbiddenRoots: List<Path>,
        fs: DiscordFileSystem,
        backend: WinFileBackend?,
        mustExist: Boolean,
        requireDirectory: Boolean = true,
    ): Check {
        if (!root.isAbsolute || isDisallowedPathForm(root)) return Check(false, reason = "UNSAFE_PATH_FORM")
        val normalized = try {
            root.toAbsolutePath().normalize()
        } catch (_: Throwable) {
            return Check(false, reason = "UNSAFE_PATH_FORM")
        }
        if (isDisallowedPathForm(normalized.toString())) return Check(false, reason = "UNSAFE_PATH_FORM")
        if (backend != null) {
            val rootText = normalized.root?.toString() ?: return Check(false, reason = "UNSAFE_PATH_FORM")
            val driveRoot = if (rootText.endsWith("\\") || rootText.endsWith("/")) rootText else "$rootText\\"
            val drive = try {
                backend.driveType(driveRoot)
            } catch (_: Throwable) {
                return Check(false, reason = "VOLUME_CHECK_FAILED")
            }
            if (drive != WinFileFlags.DRIVE_FIXED && drive != WinFileFlags.DRIVE_REMOVABLE) {
                return Check(false, reason = "NON_LOCAL_VOLUME")
            }
            val chain = FolderPathPolicy.parentChain(normalized)
            for ((index, component) in chain.withIndex()) {
                val attrs = try {
                    backend.pathAttributes(component.toString())
                } catch (_: Throwable) {
                    null
                }
                if (attrs == null) {
                    // Non-existent targets (e.g. a new userplugins directory) may have several missing
                    // trailing components; all must be absent from this component to the leaf.
                    if (!mustExist) break
                    return Check(false, reason = "PATH_UNREADABLE")
                }
                val raw = attrs.rawAttributes
                if (WinAttributes.isReparse(raw)) return Check(false, reason = "REPARSE_POINT")
                if (WinAttributes.isCloudPlaceholder(raw) || WinAttributes.isDevice(raw)) {
                    return Check(false, reason = "NON_LOCAL_PATH")
                }
                if (index == chain.lastIndex && (WinAttributes.isHidden(raw) || WinAttributes.isSystem(raw))) {
                    return Check(false, reason = "HIDDEN_OR_SYSTEM")
                }
                if (WinAttributes.isDirectory(raw)) {
                    // Directory component is expected.
                } else if (index < chain.lastIndex || requireDirectory) {
                    return Check(false, reason = if (requireDirectory) "NOT_DIRECTORY" else "NOT_REGULAR_FILE")
                }
            }
        }
        if (fs.hasReparsePoint(normalized)) return Check(false, reason = "REPARSE_POINT")
        if (mustExist) {
            if (!fs.exists(normalized)) return Check(false, reason = "NOT_FOUND")
            if (requireDirectory && !fs.isDirectory(normalized)) return Check(false, reason = "NOT_DIRECTORY")
        }
        val canonical = try {
            DesktopPathSafety.canonicalizePath(normalized)
        } catch (_: Throwable) {
            return Check(false, reason = "CANONICALIZE_FAILED")
        }
        if (isDisallowedPathForm(canonical)) return Check(false, reason = "UNSAFE_PATH_FORM")
        if (!samePath(canonical, normalized)) return Check(false, reason = "REDIRECTED_PATH")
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
        val reason = fs.validateLocalChild(normalized, parent)
        if (reason != null) return Check(false, reason = reason)
        return Check(true, normalized)
    }

    fun isSameOrDescendant(candidate: Path, tree: Path): Boolean {
        val c = comparisonText(candidate)
        val t = comparisonText(tree)
        return c == t || c.startsWith("$t\\") || c.startsWith("$t/")
    }

    private fun comparisonText(path: Path): String =
        path.toAbsolutePath().normalize().toString().lowercase(Locale.ROOT).trimEnd('\\', '/')

    private fun samePath(first: Path, second: Path): Boolean = comparisonText(first) == comparisonText(second)
}

/** Bounded, cooperative traversal shared by checkout/plugin inspection and read-only inventory. */
internal object DiscordBoundedTraversal {
    const val MAX_ENTRIES = 256
    const val MAX_DEPTH = 8
    const val MAX_FILE_BYTES = 8L * 1024 * 1024
    const val MAX_AGGREGATE_BYTES = 8L * 1024 * 1024
    const val INSPECTION_BUDGET_MS = 2_000L

    data class FileEntry(val path: Path, val relative: String, val size: Long)

    fun deadline(clock: DiscordClock): Long = clock.monoMs + INSPECTION_BUDGET_MS

    fun collectFiles(
        root: Path,
        fs: DiscordFileSystem,
        clock: DiscordClock,
        deadlineMonoMs: Long,
        maxEntries: Int = MAX_ENTRIES,
        maxDepth: Int = MAX_DEPTH,
        maxFileBytes: Long = MAX_FILE_BYTES,
        maxAggregateBytes: Long = MAX_AGGREGATE_BYTES,
        onUnsafe: (() -> Unit)? = null,
    ): List<FileEntry>? {
        if (fs.hasReparsePoint(root) || !fs.isDirectory(root)) return null
        val out = ArrayList<FileEntry>()
        val dirs = ArrayDeque<Pair<Path, Int>>()
        dirs.addLast(root to 0)
        var aggregate = 0L
        while (dirs.isNotEmpty()) {
            if (clock.monoMs > deadlineMonoMs) return null
            val (dir, depth) = dirs.removeFirst()
            if (depth > maxDepth) return null
            val remainingEntries = maxEntries - out.size
            val listing = fs.listBounded(dir, remainingEntries + 32) { clock.monoMs > deadlineMonoMs }
            if (listing.expired) return null
            if (listing.truncated) return null
            for (child in listing.entries) {
                if (clock.monoMs > deadlineMonoMs) return null
                if (DiscordPathSafety.isDisallowedPathForm(child)) return null
                if (fs.hasReparsePoint(child)) {
                    onUnsafe?.invoke()
                    return null
                }
                if (fs.isDirectory(child)) {
                    dirs.addLast(child to (depth + 1))
                    continue
                }
                if (!fs.isRegularFile(child)) continue
                val size = fs.size(child) ?: return null
                if (size < 0 || size > maxFileBytes) return null
                aggregate += size
                if (aggregate > maxAggregateBytes) return null
                if (out.size >= maxEntries) return null
                val rel = try {
                    root.relativize(child).toString().replace('\\', '/')
                } catch (_: Throwable) {
                    return null
                }
                if (rel.isEmpty() || rel.startsWith("..") || rel.contains(':')) return null
                out += FileEntry(child, rel, size)
            }
        }
        return out.sortedBy { it.relative }
    }

    fun deleteTreeNoFollow(root: Path, fs: DiscordFileSystem, clock: DiscordClock): Boolean {
        if (fs.hasReparsePoint(root)) return false
        val deadlineMonoMs = deadline(clock)
        if (!fs.exists(root)) return true
        if (!fs.isDirectory(root)) {
            return try {
                java.nio.file.Files.deleteIfExists(root)
                true
            } catch (_: Throwable) {
                false
            }
        }
        val dirs = ArrayDeque<Pair<Path, Int>>()
        val ordered = ArrayList<Path>()
        dirs.addLast(root to 0)
        while (dirs.isNotEmpty()) {
            if (clock.monoMs > deadlineMonoMs) return false
            val (dir, depth) = dirs.removeFirst()
            if (depth > MAX_DEPTH) return false
            val listing = fs.listBounded(dir, MAX_ENTRIES) { clock.monoMs > deadlineMonoMs }
            if (listing.expired || listing.truncated) return false
            ordered.add(dir)
            for (child in listing.entries) {
                if (fs.hasReparsePoint(child) || DiscordPathSafety.isDisallowedPathForm(child)) return false
                if (fs.isDirectory(child)) {
                    dirs.addLast(child to (depth + 1))
                } else {
                    ordered.add(child)
                }
                if (ordered.size > MAX_ENTRIES) return false
            }
        }
        for (path in ordered.asReversed()) {
            if (clock.monoMs > deadlineMonoMs) return false
            try {
                java.nio.file.Files.deleteIfExists(path)
            } catch (_: Throwable) {
                return false
            }
        }
        return !fs.exists(root)
    }
}
