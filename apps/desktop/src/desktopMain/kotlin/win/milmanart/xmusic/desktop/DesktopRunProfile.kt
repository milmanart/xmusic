package win.milmanart.xmusic.desktop

import java.io.File
import java.io.IOException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime

/**
 * Runtime profile selection for one desktop process.
 *
 * Production resolves [DesktopProfile] exactly once and is never disposable. Smoke mode never opens or creates the
 * configured profile: it creates a unique empty temporary directory after proving that the temp parent is outside the
 * normal profile, the configured override and the legacy Python profile trees (including canonical ancestors).
 *
 * A disposable directory is deleted by [finish] only after the caller has completed (or safely unwound) graph
 * shutdown, and only while the exact created root and its parent still have the recorded identity. Links, Windows
 * reparse points and changed roots/parents are never traversed or deleted; the temp directory is left in place and
 * `finish` reports `false`.
 */
internal class DesktopRunProfile private constructor(
    val dir: Path,
    val disposable: Boolean,
    private val rootRealPath: Path? = null,
    private val rootFileKey: Any? = null,
    private val rootCreationTime: FileTime? = null,
    private val parentRealPath: Path? = null,
    private val parentFileKey: Any? = null,
    private val parentCreationTime: FileTime? = null,
) {
    private val monitor = Any()
    private var finished = false
    private var finishResult = false

    /**
     * Idempotent finish. Production never deletes anything and always returns `true`. For a disposable smoke profile
     * the owned tree is removed only when [shutdownComplete] is `true`; an uncertain shutdown or changed identity
     * leaves the directory in place and reports `false`. Once a destructive finish has decided its result, later
     * calls return that same result without touching the filesystem again.
     */
    fun finish(shutdownComplete: Boolean): Boolean {
        if (!disposable) return true
        synchronized(monitor) {
            if (finished) return finishResult
            if (!shutdownComplete) return false
            val ok = try {
                deleteOwnedTree()
            } catch (_: Throwable) {
                false
            }
            finished = true
            finishResult = ok
            return ok
        }
    }

    private fun deleteOwnedTree(): Boolean {
        val root = dir
        val parent = root.parent ?: return false
        val expectedParentReal = parentRealPath ?: return false
        val expectedRootReal = rootRealPath ?: return false

        if (!Files.exists(parent, LinkOption.NOFOLLOW_LINKS)) return false
        if (DesktopPathSafety.isLinkOrReparsePoint(parent)) return false
        val parentAttrs = Files.readAttributes(parent, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!parentAttrs.isDirectory || parentAttrs.isOther || parentAttrs.isSymbolicLink) return false
        if (!matchesIdentity(parentFileKey, parentCreationTime, parentAttrs)) return false
        if (parent.toRealPath() != expectedParentReal) return false

        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return true
        if (DesktopPathSafety.isLinkOrReparsePoint(root)) return false
        val rootAttrs = Files.readAttributes(root, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
        if (!rootAttrs.isDirectory || rootAttrs.isOther || rootAttrs.isSymbolicLink) return false
        if (!matchesIdentity(rootFileKey, rootCreationTime, rootAttrs)) return false
        if (root.toRealPath() != expectedRootReal) return false
        if (root.parent != parent) return false

        val order = ArrayList<Path>()
        if (!collectWithoutLinks(root, order)) return false
        for (entry in order) {
            if (DesktopPathSafety.isLinkOrReparsePoint(entry)) return false
            Files.deleteIfExists(entry)
        }
        return !Files.exists(root, LinkOption.NOFOLLOW_LINKS)
    }

    /** Collects regular files and directories in post-order (children first) without following any links. */
    private fun collectWithoutLinks(current: Path, order: MutableList<Path>): Boolean {
        val children = try {
            Files.newDirectoryStream(current).use { stream -> stream.toList() }
        } catch (_: Throwable) {
            return false
        }
        for (child in children) {
            if (DesktopPathSafety.isLinkOrReparsePoint(child)) return false
            val attrs = try {
                Files.readAttributes(child, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: Throwable) {
                return false
            }
            if (attrs.isSymbolicLink || attrs.isOther) return false
            if (attrs.isDirectory) {
                if (!collectWithoutLinks(child, order)) return false
            } else if (attrs.isRegularFile) {
                order.add(child)
            } else {
                return false
            }
        }
        order.add(current)
        return true
    }

    private fun matchesIdentity(recordedKey: Any?, recordedCreation: FileTime?, attrs: BasicFileAttributes): Boolean {
        val currentKey = attrs.fileKey()
        if (recordedKey != null || currentKey != null) {
            return recordedKey != null && currentKey != null && recordedKey == currentKey
        }
        return recordedCreation != null && attrs.creationTime() == recordedCreation
    }

    companion object {
        fun open(smoke: Boolean): DesktopRunProfile {
            if (!smoke) {
                // Resolve the production profile exactly once; finish() never deletes it.
                val dir = DesktopProfile.resolveProfileDir()
                return DesktopRunProfile(dir = dir, disposable = false)
            }
            val tempBase = smokeTempBase()
            verifySmokeTempOutsideProfiles(tempBase)
            if (!Files.isDirectory(tempBase)) throw IOException("system temp directory is unavailable")
            val created = Files.createTempDirectory(tempBase, "xmusic-smoke-").toAbsolutePath().normalize()
            try {
                val createdReal = created.toRealPath()
                verifySmokeTempOutsideProfiles(createdReal)
                val rootAttrs = Files.readAttributes(createdReal, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (!rootAttrs.isDirectory || rootAttrs.isOther || rootAttrs.isSymbolicLink) {
                    throw IOException("smoke temp directory is not a real directory")
                }
                val parent = createdReal.parent ?: throw IOException("smoke temp directory has no parent")
                val parentAttrs = Files.readAttributes(parent, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
                if (!parentAttrs.isDirectory || parentAttrs.isOther || parentAttrs.isSymbolicLink) {
                    throw IOException("smoke temp parent is not a real directory")
                }
                val parentReal = parent.toRealPath()
                return DesktopRunProfile(
                    dir = createdReal,
                    disposable = true,
                    rootRealPath = createdReal,
                    rootFileKey = rootAttrs.fileKey(),
                    rootCreationTime = rootAttrs.creationTime(),
                    parentRealPath = parentReal,
                    parentFileKey = parentAttrs.fileKey(),
                    parentCreationTime = parentAttrs.creationTime(),
                )
            } catch (t: Throwable) {
                runCatching { Files.deleteIfExists(created) }
                throw t
            }
        }

        private fun smokeTempBase(): Path {
            val raw = System.getProperty("java.io.tmpdir")?.trim().orEmpty()
            if (raw.isEmpty()) throw IOException("system temp directory is not configured")
            return Paths.get(raw).toAbsolutePath().normalize()
        }

        private fun forbiddenProfileTrees(): List<Path> {
            val trees = LinkedHashSet<Path>()
            runCatching { DesktopProfile.defaultProfileDir() }
                .getOrNull()
                ?.let { trees.add(it.toAbsolutePath().normalize()) }
            val override = System.getProperty(DesktopProfile.PROFILE_DIR_PROPERTY)?.trim().orEmpty()
            if (override.isNotEmpty()) {
                runCatching { Paths.get(override).toAbsolutePath().normalize() }.getOrNull()?.let { trees.add(it) }
            }
            val env = System.getenv()
            for (key in listOf("APPDATA", "LOCALAPPDATA")) {
                val base = env[key]?.trim().orEmpty()
                if (base.isNotEmpty()) {
                    runCatching { Paths.get(base, "xMusic").toAbsolutePath().normalize() }.getOrNull()?.let { trees.add(it) }
                }
            }
            return trees.toList()
        }

        internal fun verifySmokeTempOutsideProfiles(candidate: Path) {
            val normalized = candidate.toAbsolutePath().normalize()
            val canonical = DesktopPathSafety.canonicalizePath(normalized)
            val trees = forbiddenProfileTrees()
            for (tree in trees) {
                val canonicalTree = DesktopPathSafety.canonicalizePath(tree)
                if (DesktopPathSafety.isSameOrDescendantPath(normalized, tree) ||
                    DesktopPathSafety.isSameOrDescendantPath(canonical, tree) ||
                    DesktopPathSafety.isSameOrDescendantPath(normalized, canonicalTree) ||
                    DesktopPathSafety.isSameOrDescendantPath(canonical, canonicalTree) ||
                    DesktopProfile.isLegacyPythonProfileDir(normalized) ||
                    DesktopProfile.isLegacyPythonProfileDir(canonical)
                ) {
                    throw IOException("smoke temp directory overlaps a configured profile")
                }
            }
        }
    }
}

/** Filesystem identity helpers shared by the W6 profile/export safety code. */
internal object DesktopPathSafety {
    /** True for symbolic links and Windows reparse points/junctions, checked without following the entry. */
    fun isLinkOrReparsePoint(path: Path): Boolean {
        return try {
            if (Files.isSymbolicLink(path)) return true
            val attrs = Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            attrs.isSymbolicLink || attrs.isOther
        } catch (_: java.nio.file.NoSuchFileException) {
            false
        } catch (_: IOException) {
            true
        }
    }

    /** Lexical, case-aware (Windows) containment check: [candidate] equals [tree] or lives below it. */
    fun isSameOrDescendantPath(candidate: Path, tree: Path): Boolean {
        val c = comparisonKey(candidate)
        val t = comparisonKey(tree)
        if (c == t) return true
        val sep = File.separator
        val prefix = if (t.endsWith(sep)) t else t + sep
        return c.startsWith(prefix)
    }

    /**
     * Resolves links of the nearest existing ancestor (and the path itself when it exists), appending any missing
     * trailing components. Throws on dangling links or unreadable ancestors (fail closed).
     */
    fun canonicalizePath(path: Path): Path {
        val absolute = path.toAbsolutePath().normalize()
        var existing: Path? = absolute
        val missing = ArrayList<Path>()
        while (existing != null && !Files.exists(existing, LinkOption.NOFOLLOW_LINKS)) {
            val name = existing.fileName
            if (name != null) missing.add(0, name)
            existing = existing.parent
        }
        if (existing == null) return absolute
        var base = existing.toRealPath()
        for (index in missing.indices) base = base.resolve(missing[index])
        return base.normalize()
    }

    private fun comparisonKey(path: Path): String {
        val normalized = path.toAbsolutePath().normalize()
        var text = normalized.toString()
        val rootLength = normalized.root?.toString()?.length ?: 0
        while (text.length > rootLength && (text.endsWith("\\") || text.endsWith("/"))) {
            text = text.dropLast(1)
        }
        if (DesktopOs.current() == DesktopOs.WINDOWS) text = text.lowercase()
        return text
    }
}
