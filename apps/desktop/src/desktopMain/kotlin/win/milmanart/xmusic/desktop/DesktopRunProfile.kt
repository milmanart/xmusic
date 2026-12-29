package win.milmanart.xmusic.desktop

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonNull
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.doubleOrNull
import java.io.File
import java.io.IOException
import java.nio.channels.FileChannel
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.Paths
import java.nio.file.StandardCopyOption
import java.nio.file.StandardOpenOption
import java.nio.file.attribute.BasicFileAttributes
import java.nio.file.attribute.FileTime
import kotlin.math.floor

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
    val installedLaunch: InstalledLaunch? = null,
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
                val installed = runCatching { DesktopLauncherProtocol.detectInstalledLaunch() }.getOrNull()
                return DesktopRunProfile(dir = dir, disposable = false, installedLaunch = installed)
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


/** Parsed `current.json` state used by the installed-launcher confirmation protocol. */
internal data class InstalledReleaseState(
    val version: String,
    val previous: String = "",
    val pending: Boolean = false,
    val tries: Int = 0,
    val startedAt: Long = 0L,
    val rolledBackFrom: String = "",
)

/**
 * A detected installed/versioned launch: bytes were started by the stable `xMusic.exe` launcher from
 * `<root>/runtime` with cwd `<root>/versions/<version>/app`. Portable ZIPs and dev checkouts that do not have a
 * launcher layout return `null` from detection and are left completely untouched.
 */
internal data class InstalledLaunch(
    val root: Path,
    val runningVersion: String,
    val currentJson: Path,
    val state: InstalledReleaseState?,
    val stateError: String?,
)

internal data class ConfirmStartedOutcome(
    val ok: Boolean,
    val stateChanged: Boolean = false,
    val removedVersions: List<String> = emptyList(),
    val removedStaging: List<String> = emptyList(),
    val keptVersions: List<String> = emptyList(),
    val error: String? = null,
)

/**
 * Runtime side of the launcher protocol in `packaging/windows/README.md`.
 *
 * Detection is passive and never creates or repairs files. Confirmation is only called by Main after the graph
 * is ready and the first window frame rendered; it verifies that `current.json` still selects the running
 * version, atomically clears `pending`/`tries` (old state stays byte-identical on failure), and safely prunes old
 * complete versions except `{version, previous, runningVersion}` plus stale `.`/`.tmp` staging directories.
 * Missing/corrupt/mismatched `current.json` is reported honestly without rewriting or pruning (the native
 * launcher owns recovery before launch). Links/reparse points and unrelated files are never followed or deleted.
 */
internal object DesktopLauncherProtocol {
    const val INSTALL_ROOT_PROPERTY = "xmusic.install.root"
    const val CURRENT_FILE_NAME = "current.json"
    const val CURRENT_TMP_NAME = "current.json.tmp"
    const val MAX_CURRENT_JSON_BYTES = 64 * 1024
    const val MAX_JVM_ARGS_BYTES = 256 * 1024

    private val VERSION_CHARS = Regex("^[A-Za-z0-9][A-Za-z0-9._+-]{0,95}$")
    private val RESERVED_DEVICE_NAMES = setOf("CON", "PRN", "AUX", "NUL") +
        (1..9).flatMap { listOf("COM$it", "LPT$it") }

    /** Mirrors launcher_core.cpp isSafeVersionName: single safe path component, no staging names or devices. */
    fun isSafeVersionName(name: String): Boolean {
        if (name.isEmpty() || name.length > 96) return false
        if (!VERSION_CHARS.matches(name)) return false
        if (name.endsWith(".")) return false
        if (name.endsWith(".tmp", ignoreCase = true)) return false
        val base = name.substringBefore('.').uppercase()
        return base !in RESERVED_DEVICE_NAMES
    }

    fun detectInstalledLaunch(
        cwd: Path? = System.getProperty("user.dir")?.let { runCatching { Paths.get(it) }.getOrNull() },
        javaHome: Path? = System.getProperty("java.home")?.let { runCatching { Paths.get(it) }.getOrNull() },
        overrideRoot: String? = System.getProperty(INSTALL_ROOT_PROPERTY),
        os: DesktopOs = DesktopOs.current(),
    ): InstalledLaunch? {
        val candidates = ArrayList<Pair<Path, String?>>()
        val seen = LinkedHashSet<String>()

        fun addCandidate(root: Path, knownVersion: String?) {
            val normalized = root.toAbsolutePath().normalize()
            if (!looksLikeInstallRoot(normalized)) return
            val key = normalized.toString().let { if (os == DesktopOs.WINDOWS) it.lowercase() else it }
            if (!seen.add(key)) return
            candidates.add(normalized to knownVersion)
        }

        cwd?.let { rawCwd ->
            val cwdAbs = runCatching { rawCwd.toAbsolutePath().normalize() }.getOrNull()
            if (cwdAbs != null && cwdAbs.fileName?.toString() == "app") {
                val versionDir = cwdAbs.parent
                val versionsDir = versionDir?.parent
                val root = versionsDir?.parent
                val version = versionDir?.fileName?.toString()
                if (root != null && versionsDir?.fileName?.toString() == "versions" &&
                    version != null && isSafeVersionName(version)
                ) {
                    addCandidate(root, version)
                }
            }
        }
        javaHome?.let { rawJavaHome ->
            val homeAbs = runCatching { rawJavaHome.toAbsolutePath().normalize() }.getOrNull()
            if (homeAbs != null && homeAbs.fileName?.toString() == "runtime") {
                homeAbs.parent?.let { root -> addCandidate(root, null) }
            }
        }
        overrideRoot?.trim()?.takeIf { it.isNotEmpty() }?.let { raw ->
            runCatching { Paths.get(raw).toAbsolutePath().normalize() }.getOrNull()?.let { root ->
                addCandidate(root, null)
            }
        }

        for ((root, knownVersion) in candidates) {
            val (state, stateError) = readCurrentState(root)
            val runningVersion = knownVersion
                ?: state?.version?.takeIf { isSafeVersionName(it) }
                ?: ""
            if (runningVersion.isEmpty() && stateError == null && state == null) return null
            return InstalledLaunch(
                root = root,
                runningVersion = runningVersion,
                currentJson = root.resolve(CURRENT_FILE_NAME),
                state = state,
                stateError = stateError,
            )
        }
        return null
    }

    private fun looksLikeInstallRoot(root: Path): Boolean = runCatching {
        if (!Files.isDirectory(root)) return false
        val current = root.resolve(CURRENT_FILE_NAME)
        val javaw = root.resolve("runtime").resolve("bin").resolve("javaw.exe")
        Files.exists(current, LinkOption.NOFOLLOW_LINKS) ||
            Files.exists(javaw, LinkOption.NOFOLLOW_LINKS) ||
            Files.exists(root.resolve("versions"), LinkOption.NOFOLLOW_LINKS)
    }.getOrDefault(false)

    private fun isPlainDirectory(path: Path): Boolean = runCatching {
        !DesktopPathSafety.isLinkOrReparsePoint(path) &&
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).let {
                it.isDirectory && !it.isSymbolicLink && !it.isOther
            }
    }.getOrDefault(false)

    private fun isPlainRegularFile(path: Path): Boolean = runCatching {
        !DesktopPathSafety.isLinkOrReparsePoint(path) &&
            Files.readAttributes(path, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS).let {
                it.isRegularFile && !it.isSymbolicLink && !it.isOther
            }
    }.getOrDefault(false)

    private fun isCompleteVersionDir(root: Path, version: String): Boolean {
        if (!isSafeVersionName(version)) return false
        val versionsDir = root.resolve("versions")
        if (!isPlainDirectory(versionsDir)) return false
        val versionDir = versionsDir.resolve(version)
        if (!isPlainDirectory(versionDir)) return false
        val appDir = versionDir.resolve("app")
        if (!isPlainDirectory(appDir)) return false
        val argFile = appDir.resolve("jvmArgs.txt")
        if (!isPlainRegularFile(argFile)) return false
        val bytes = runCatching { Files.readAllBytes(argFile) }.getOrNull() ?: return false
        if (bytes.size > MAX_JVM_ARGS_BYTES) return false
        return bytes.any { byte ->
            val c = byte.toInt() and 0xFF
            c != ' '.code && c != '\t'.code && c != '\r'.code && c != '\n'.code
        }
    }

    private fun readCurrentState(root: Path): Pair<InstalledReleaseState?, String?> {
        val current = root.resolve(CURRENT_FILE_NAME)
        if (!Files.exists(current, LinkOption.NOFOLLOW_LINKS)) {
            return null to "current.json is missing"
        }
        if (!isPlainRegularFile(current)) {
            return null to "current.json is not a plain regular file"
        }
        val size = runCatching { Files.size(current) }.getOrNull() ?: return null to "cannot read current.json"
        if (size > MAX_CURRENT_JSON_BYTES) return null to "current.json exceeds size limit"
        val raw = runCatching {
            String(Files.readAllBytes(current), Charsets.UTF_8)
        }.getOrNull() ?: return null to "cannot read current.json"
        return parseCurrentJson(raw)
    }

    internal fun parseCurrentJson(rawInput: String): Pair<InstalledReleaseState?, String?> {
        if (rawInput.toByteArray(Charsets.UTF_8).size > MAX_CURRENT_JSON_BYTES) {
            return null to "current.json exceeds size limit"
        }
        val body = rawInput.removePrefix("\uFEFF")
        val element = try {
            Json.parseToJsonElement(body)
        } catch (_: Throwable) {
            return null to "current.json is not valid JSON"
        }
        val obj = element as? JsonObject ?: return null to "current.json must be a JSON object"

        fun stringField(name: String, required: Boolean): Pair<String?, String?> {
            val value = obj[name]
            if (value == null) {
                return if (required) (null to "current.json.$name is required") else ("" to null)
            }
            if (value is JsonNull) {
                return if (required) (null to "current.json.$name must be a string") else ("" to null)
            }
            val primitive = value as? JsonPrimitive ?: return null to "current.json.$name must be a string"
            if (!primitive.isString) return null to "current.json.$name must be a string"
            return primitive.content to null
        }

        val (versionRaw, versionError) = stringField("version", required = true)
        if (versionError != null) return null to versionError
        val version = versionRaw.orEmpty()
        if (!isSafeVersionName(version)) return null to "current.json.version is not a safe version name"

        val (previousRaw, previousError) = stringField("previous", required = false)
        if (previousError != null) return null to previousError
        val previous = previousRaw.orEmpty()
        if (previous.isNotEmpty() && !isSafeVersionName(previous)) {
            return null to "current.json.previous is not a safe version name"
        }
        val (rolledBackRaw, rolledBackError) = stringField("rolledBackFrom", required = false)
        if (rolledBackError != null) return null to rolledBackError
        val rolledBackFrom = rolledBackRaw.orEmpty()
        if (rolledBackFrom.isNotEmpty() && !isSafeVersionName(rolledBackFrom)) {
            return null to "current.json.rolledBackFrom is not a safe version name"
        }

        var pending = false
        val pendingValue = obj["pending"]
        if (pendingValue != null) {
            if (pendingValue is JsonNull) return null to "current.json.pending must be a boolean"
            val primitive = pendingValue as? JsonPrimitive
                ?: return null to "current.json.pending must be a boolean"
            if (primitive.isString) return null to "current.json.pending must be a boolean"
            val parsed = primitive.booleanOrNull ?: return null to "current.json.pending must be a boolean"
            pending = parsed
        }

        var tries = 0
        val triesValue = obj["tries"]
        if (triesValue != null) {
            if (triesValue is JsonNull) return null to "current.json.tries must be an integer"
            val primitive = triesValue as? JsonPrimitive
                ?: return null to "current.json.tries must be an integer"
            if (primitive.isString) return null to "current.json.tries must be an integer"
            val parsed = primitive.doubleOrNull
            if (parsed == null || !parsed.isFinite() || parsed < 0.0 || parsed > 1000.0 || floor(parsed) != parsed) {
                return null to "current.json.tries must be an integer in 0..1000"
            }
            tries = parsed.toInt()
        }

        var startedAt = 0L
        val startedValue = obj["started_at"]
        if (startedValue != null) {
            if (startedValue is JsonNull) return null to "current.json.started_at must be a number"
            val primitive = startedValue as? JsonPrimitive
                ?: return null to "current.json.started_at must be a number"
            if (primitive.isString) return null to "current.json.started_at must be a number"
            val parsed = primitive.doubleOrNull
            if (parsed == null || !parsed.isFinite() || parsed < 0.0 || parsed > 9007199254740991.0) {
                return null to "current.json.started_at is out of range"
            }
            startedAt = parsed.toLong()
        }

        return InstalledReleaseState(
            version = version,
            previous = previous,
            pending = pending,
            tries = tries,
            startedAt = startedAt,
            rolledBackFrom = rolledBackFrom,
        ) to null
    }

    internal fun serializeCurrentJson(state: InstalledReleaseState): String = JsonObject(
        linkedMapOf(
            "version" to JsonPrimitive(state.version),
            "previous" to JsonPrimitive(state.previous),
            "pending" to JsonPrimitive(state.pending),
            "tries" to JsonPrimitive(state.tries),
            "started_at" to JsonPrimitive(state.startedAt),
            "rolledBackFrom" to JsonPrimitive(state.rolledBackFrom),
        ),
    ).toString() + "\n"

    private fun writeCurrentJsonAtomic(root: Path, state: InstalledReleaseState): String? {
        val rootDir = root
        if (!runCatching { Files.isDirectory(rootDir) }.getOrDefault(false)) return "install root is not a directory"
        val target = rootDir.resolve(CURRENT_FILE_NAME)
        if (Files.exists(target, LinkOption.NOFOLLOW_LINKS) && !isPlainRegularFile(target)) {
            return "current.json is not a plain regular file"
        }
        val tmp = rootDir.resolve(CURRENT_TMP_NAME)
        if (Files.exists(tmp, LinkOption.NOFOLLOW_LINKS)) {
            if (!isPlainRegularFile(tmp)) return "current.json.tmp is not a plain regular file"
            runCatching { Files.delete(tmp) }.onFailure { return "cannot remove stale current.json.tmp" }
        }
        val data = serializeCurrentJson(state).toByteArray(Charsets.UTF_8)
        try {
            FileChannel.open(tmp, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE).use { channel ->
                var buffer = java.nio.ByteBuffer.wrap(data)
                while (buffer.hasRemaining()) channel.write(buffer)
                channel.force(true)
            }
            Files.move(tmp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            return null
        } catch (t: Throwable) {
            runCatching { Files.deleteIfExists(tmp) }
            return "atomic current.json write failed: ${t::class.simpleName ?: "error"}"
        }
    }

    /** Deletes a plain directory tree post-order without following any link/reparse point. Pre-scans first. */
    private fun deletePlainTree(root: Path): Boolean {
        if (!Files.exists(root, LinkOption.NOFOLLOW_LINKS)) return true
        if (!isPlainDirectory(root)) return false
        val dirs = ArrayList<Path>()
        val files = ArrayList<Path>()
        fun collect(current: Path): Boolean {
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
                    dirs.add(child)
                    if (!collect(child)) return false
                } else if (attrs.isRegularFile) {
                    files.add(child)
                } else {
                    return false
                }
            }
            return true
        }
        dirs.add(root)
        if (!collect(root)) return false
        try {
            for (file in files) Files.deleteIfExists(file)
            for (dir in dirs.asReversed()) Files.deleteIfExists(dir)
        } catch (_: Throwable) {
            return false
        }
        return !Files.exists(root, LinkOption.NOFOLLOW_LINKS)
    }

    /**
     * Confirms a pending start after graph/window readiness. Never throws; returns honest failure for missing,
     * corrupt, or mismatched state without mutating it.
     */
    fun confirmStarted(installed: InstalledLaunch): ConfirmStartedOutcome {
        if (installed.state == null || installed.stateError != null) {
            return ConfirmStartedOutcome(ok = false, error = installed.stateError ?: "current.json state unavailable")
        }
        val root = installed.root
        // Re-read current.json on every call so confirmation is idempotent and never overwrites a newer
        // launcher state written by another launch/update.
        val (state, freshError) = readCurrentState(root)
        if (state == null || freshError != null) {
            return ConfirmStartedOutcome(ok = false, error = freshError ?: "current.json state unavailable")
        }
        val runningVersion = installed.runningVersion
        if (!isSafeVersionName(runningVersion) || runningVersion != state.version) {
            return ConfirmStartedOutcome(
                ok = false,
                error = "current.json selects a different version (${state.version})",
            )
        }
        val versionsDir = root.resolve("versions")
        if (!isPlainDirectory(versionsDir)) {
            return ConfirmStartedOutcome(ok = false, error = "versions/ is missing or not a plain directory")
        }
        if (!isCompleteVersionDir(root, runningVersion)) {
            return ConfirmStartedOutcome(ok = false, error = "running version is not complete")
        }
        val current = root.resolve(CURRENT_FILE_NAME)
        if (!isPlainRegularFile(current)) {
            return ConfirmStartedOutcome(ok = false, error = "current.json is not a plain regular file")
        }

        var confirmed = state
        var stateChanged = false
        if (state.pending || state.tries != 0) {
            confirmed = state.copy(pending = false, tries = 0)
            val writeError = writeCurrentJsonAtomic(root, confirmed)
            if (writeError != null) {
                return ConfirmStartedOutcome(ok = false, error = writeError)
            }
            stateChanged = true
        }

        val keep = linkedSetOf(confirmed.version, runningVersion)
        if (confirmed.previous.isNotEmpty()) keep.add(confirmed.previous)
        val removedVersions = ArrayList<String>()
        val removedStaging = ArrayList<String>()
        val kept = ArrayList<String>()
        val entries = try {
            Files.newDirectoryStream(versionsDir).use { stream -> stream.toList() }
        } catch (_: Throwable) {
            return ConfirmStartedOutcome(ok = true, stateChanged = stateChanged)
        }
        for (entry in entries) {
            if (DesktopPathSafety.isLinkOrReparsePoint(entry)) continue
            val name = entry.fileName?.toString() ?: continue
            val attrs = try {
                Files.readAttributes(entry, BasicFileAttributes::class.java, LinkOption.NOFOLLOW_LINKS)
            } catch (_: Throwable) {
                continue
            }
            if (!attrs.isDirectory || attrs.isSymbolicLink || attrs.isOther) continue
            if (name in keep) {
                kept.add(name)
                continue
            }
            val staging = name.startsWith(".") || name.endsWith(".tmp", ignoreCase = true)
            if (!staging && (!isSafeVersionName(name) || !isCompleteVersionDir(root, name))) continue
            if (!staging && name == confirmed.previous) continue
            if (deletePlainTree(entry)) {
                if (staging) removedStaging.add(name) else removedVersions.add(name)
            }
        }
        return ConfirmStartedOutcome(
            ok = true,
            stateChanged = stateChanged,
            removedVersions = removedVersions,
            removedStaging = removedStaging,
            keptVersions = kept,
        )
    }
}
