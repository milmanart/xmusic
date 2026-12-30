package win.milmanart.xmusic.desktop.discord

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.security.MessageDigest
import java.util.UUID

data class VencordPluginBundle(
    val pluginDirName: String = "xmusicOnlyPresence",
    val pluginName: String = "XMusicOnlyPresence",
    val version: String = "0.1.0",
    val files: Map<String, String>,
    val sha256: Map<String, String>,
) {
    companion object {
        const val MANIFEST_FILE = "plugin-manifest.json"
        val REQUIRED_FILES = listOf("index.ts", "policy.js", "policy.d.ts", "plugin-manifest.json", "README.md", "LICENSE")

        private const val MAX_FILE_BYTES = 1024 * 1024L
        private const val MAX_FILES = 16

        fun fromDirectory(root: Path): VencordPluginBundle {
            val files = LinkedHashMap<String, String>()
            val hashes = LinkedHashMap<String, String>()
            fun readSafe(name: String): String {
                require(name == MANIFEST_FILE || name in REQUIRED_FILES || !name.contains('/') && !name.contains('\\') && name != ".." && name.isNotBlank()) {
                    "unsafe plugin file $name"
                }
                val file = root.resolve(name)
                require(Files.isRegularFile(file)) { "missing plugin file $name" }
                val size = Files.size(file)
                require(size in 0..MAX_FILE_BYTES) { "plugin file size out of bounds: $name" }
                val out = java.io.ByteArrayOutputStream(size.coerceAtMost(MAX_FILE_BYTES).toInt())
                Files.newInputStream(file).use { input ->
                    val buffer = ByteArray(4096)
                    var total = 0L
                    while (true) {
                        val read = input.read(buffer)
                        if (read < 0) break
                        total += read
                        require(total <= MAX_FILE_BYTES) { "plugin file too large: $name" }
                        out.write(buffer, 0, read)
                    }
                }
                return String(out.toByteArray(), StandardCharsets.UTF_8)
            }
            val manifestText = readSafe(MANIFEST_FILE)
            val manifest = Json.parseToJsonElement(manifestText).jsonObject
            val names = LinkedHashSet<String>()
            names += REQUIRED_FILES
            (manifest["files"] as? kotlinx.serialization.json.JsonArray)?.forEach { el ->
                (el as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { if (names.size < MAX_FILES) names += it }
            }
            require(names.size <= MAX_FILES) { "too many plugin files" }
            for (name in names) {
                if (name == MANIFEST_FILE) continue
                val text = readSafe(name)
                files[name] = text
                hashes[name] = DiscordVencordManager.sha256Hex(text.toByteArray(StandardCharsets.UTF_8))
            }
            files[MANIFEST_FILE] = manifestText
            hashes[MANIFEST_FILE] = DiscordVencordManager.sha256Hex(manifestText.toByteArray(StandardCharsets.UTF_8))
            return VencordPluginBundle(
                version = (manifest["version"] as? JsonPrimitive)?.content ?: "0.0.0",
                files = files,
                sha256 = hashes,
            )
        }
    }
}

data class VencordActionOutcome(
    val ok: Boolean,
    val state: DiscordPluginState,
    val reason: String? = null,
)

data class VencordStatus(
    val state: DiscordPluginState,
    val built: Boolean,
    val enabled: DiscordFact,
    val ignoreActivitiesEnabled: Boolean,
    val allowedAppId: String?,
    val keepCustomStatus: Boolean?,
    val reason: String? = null,
)

data class VencordPrebuiltInfo(val present: Boolean, val sourceBuildRequired: Boolean = true)

/**
 * Detects Vencord, stages our userplugin source into a verified checkout with
 * an ownership receipt, and inspects/removes it. Never executes git/pnpm and
 * never writes Vencord's settings.json.
 */
class DiscordVencordManager(
    private val roots: DiscordRoots,
    private val fs: DiscordFileSystem = RealDiscordFileSystem(),
    private val mutex: DiscordMutex = WindowsDiscordMutex(),
    private val clock: DiscordClock = SystemDiscordClock,
    private val reviewedBundle: VencordPluginBundle? = null,
) {
    private val receipts = DiscordReceipts(roots.profileDir)
    private val json = Json { ignoreUnknownKeys = true }
    private val effectiveReviewedBundle: VencordPluginBundle? = reviewedBundle ?: DEFAULT_REVIEWED_BUNDLE

    companion object {
        /**
         * Reviewed source manifest hashes for this build (matches discord/vencord/xmusicOnlyPresence/plugin-manifest.json).
         * Used read-only for status comparison even when the source bundle is not packaged alongside the app.
         */
        val DEFAULT_REVIEWED_BUNDLE: VencordPluginBundle = VencordPluginBundle(
            files = emptyMap(),
            sha256 = mapOf(
                "index.ts" to "9e4a76f7ad702febffa467ec2e4d988f672fd47b5375879e6cd15c1371ec0f8e",
                "policy.js" to "27bfe72f43f2627bdc272ef8567447f8b2b51e78607c889adbede738f105969f",
                "policy.d.ts" to "f08434cba240a2f8675106737658fc1fa21ade3104b1ad6332c02cd8e3b992a3",
                "README.md" to "386904fb45931dab82d8f189e3d0e3ed7dc6b0fd64880e5dc750d5bb0fd21312",
                "LICENSE" to "58e62d1ac8cd98a45f8c78e4be0ebde60d8dca226357eb7ca454d6440dec8da5",
                "plugin-manifest.json" to "a5bafc749ff4d5eb3eec636f1d4d951bb8aedd0ff2420f9e76da2eb5efb03954",
            ),
        )
        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }

    data class Checkout(val ok: Boolean, val canonical: Path? = null, val reason: String? = null)

    fun validateCheckout(root: Path): Checkout =
        validateCheckout(root, DiscordBoundedTraversal.deadline(clock))

    private fun validateCheckout(root: Path, deadlineMonoMs: Long): Checkout {
        if (clock.monoMs > deadlineMonoMs) return Checkout(false, reason = "INSPECTION_TIMEOUT")
        val profileCheck = DiscordPathSafety.validateDirectory(root, listOf(roots.profileDir), fs)
        if (!profileCheck.ok) return Checkout(false, reason = profileCheck.reason)
        val canonical = profileCheck.canonical!!
        fun child(name: String): Path? {
            if (clock.monoMs > deadlineMonoMs) return null
            val p = canonical.resolve(name)
            val c = DiscordPathSafety.validateChild(p, canonical, fs)
            return if (c.ok) c.canonical else null
        }
        val pkg = child("package.json") ?: return Checkout(false, reason = "MISSING_PACKAGE_JSON")
        if (!fs.isRegularFile(pkg) || fs.hasReparsePoint(pkg)) return Checkout(false, reason = "MISSING_PACKAGE_JSON")
        val pkgText = fs.readTextBounded(pkg, 65_536) ?: return Checkout(false, reason = "UNREADABLE_PACKAGE_JSON")
        if (clock.monoMs > deadlineMonoMs) return Checkout(false, reason = "INSPECTION_TIMEOUT")
        val pkgName = try {
            (Json.parseToJsonElement(pkgText).jsonObject["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        } catch (_: Throwable) {
            null
        }
        if (pkgName != "vencord") return Checkout(false, reason = "NOT_VENCORD_CHECKOUT")
        val lock = child("pnpm-lock.yaml") ?: return Checkout(false, reason = "MISSING_LOCKFILE")
        if (!fs.isRegularFile(lock) || fs.hasReparsePoint(lock)) return Checkout(false, reason = "MISSING_LOCKFILE")
        val srcDir = canonical.resolve("src").resolve("plugins")
        val srcCheck = child("src")?.let { DiscordPathSafety.validateChild(srcDir, canonical, fs) }
        if (srcCheck == null || !srcCheck.ok || !fs.isDirectory(srcDir) || fs.hasReparsePoint(srcDir)) {
            return Checkout(false, reason = "MISSING_SRC_PLUGINS")
        }
        val buildDir = canonical.resolve("scripts").resolve("build")
        val buildCheck = child("scripts")?.let { DiscordPathSafety.validateChild(buildDir, canonical, fs) }
        if (buildCheck == null || !buildCheck.ok || !fs.isDirectory(buildDir) || fs.hasReparsePoint(buildDir)) {
            return Checkout(false, reason = "MISSING_BUILD_SCRIPTS")
        }
        if (clock.monoMs > deadlineMonoMs) return Checkout(false, reason = "INSPECTION_TIMEOUT")
        return Checkout(true, canonical)
    }

    fun prebuiltInfo(): VencordPrebuiltInfo {
        val data = roots.roamingAppData.resolve("Vencord")
        val present = fs.exists(data) || fs.exists(data.resolve("dist").resolve("patcher.js")) ||
            fs.exists(data.resolve("settings").resolve("settings.json"))
        return VencordPrebuiltInfo(present = present, sourceBuildRequired = true)
    }

    fun stage(checkout: Path, bundle: VencordPluginBundle): VencordActionOutcome {
        val check = validateCheckout(checkout)
        if (!check.ok) return VencordActionOutcome(false, DiscordPluginState.UNKNOWN, check.reason)
        val canonical = check.canonical!!
        val result = mutex.withLock("Local\\xMusic.DiscordVencordStage", 2000L) {
            stageLocked(canonical, bundle)
        }
        return result ?: VencordActionOutcome(false, DiscordPluginState.UNKNOWN, "BUSY")
    }

    private fun stageLocked(checkout: Path, bundle: VencordPluginBundle): VencordActionOutcome {
        val userplugins = checkout.resolve("src").resolve("userplugins")
        val target = userplugins.resolve(bundle.pluginDirName)
        val targetCheck = DiscordPathSafety.validateChild(target, checkout, fs)
        if (!targetCheck.ok) return VencordActionOutcome(false, DiscordPluginState.FOREIGN, targetCheck.reason)
        val receipt = receipts.readVencord()
        if (fs.exists(target)) {
            val existing = fileHashes(target)
                ?: return VencordActionOutcome(false, DiscordPluginState.UNKNOWN, "PLUGIN_INSPECTION_LIMIT")
            val matchesBundle = existing == bundle.sha256
            val matchesReceipt = receipt != null &&
                receipt.targetPath.equals(target.toString(), ignoreCase = true) &&
                existing == receipt.files
            if (!matchesBundle && !matchesReceipt) {
                return VencordActionOutcome(false, DiscordPluginState.FOREIGN, "PLUGIN_DIR_FOREIGN")
            }
            if (!matchesBundle && matchesReceipt) {
                // Ours, older version: replace below only after staging new files.
            }
        }
        if (!fs.exists(userplugins)) {
            try {
                Files.createDirectories(userplugins)
            } catch (_: Throwable) {
                return VencordActionOutcome(false, DiscordPluginState.UNKNOWN, "IO_ERROR")
            }
        }
        if (fs.hasReparsePoint(userplugins)) {
            return VencordActionOutcome(false, DiscordPluginState.FOREIGN, "REPARSE_POINT")
        }
        val temp = userplugins.resolve(".xmusicOnlyPresence.tmp-" + UUID.randomUUID())
        try {
            Files.createDirectory(temp)
            for ((name, content) in bundle.files) {
                if (name.contains('/') || name.contains('\\') || name == "..") {
                    return VencordActionOutcome(false, DiscordPluginState.UNKNOWN, "INVALID_BUNDLE_FILE")
                }
                val bytes = content.toByteArray(StandardCharsets.UTF_8)
                val expected = bundle.sha256[name] ?: sha256Hex(bytes)
                if (sha256Hex(bytes) != expected) {
                    return VencordActionOutcome(false, DiscordPluginState.DRIFT, "BUNDLE_HASH_MISMATCH")
                }
                Files.write(temp.resolve(name), bytes)
            }
            if (fs.exists(target)) {
                if (!deleteTreeNoFollow(target)) {
                    return VencordActionOutcome(false, DiscordPluginState.DRIFT, "DELETE_FAILED")
                }
            }
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, target)
            }
            val hashes = fileHashes(target)
                ?: return VencordActionOutcome(false, DiscordPluginState.UNKNOWN, "PLUGIN_INSPECTION_LIMIT")
            val receiptOk = receipts.writeVencord(
                VencordReceipt(
                    pluginDir = bundle.pluginDirName,
                    targetPath = target.toString(),
                    files = hashes,
                ),
            )
            if (!receiptOk) {
                return VencordActionOutcome(false, DiscordPluginState.SOURCE_STAGED, "RECEIPT_WRITE_FAILED")
            }
            return VencordActionOutcome(true, DiscordPluginState.SOURCE_STAGED, null)
        } catch (_: Throwable) {
            runCatching { if (Files.exists(temp, LinkOption.NOFOLLOW_LINKS)) deleteTreeNoFollow(temp) }
            return VencordActionOutcome(false, DiscordPluginState.UNKNOWN, "STAGE_FAILED")
        }
    }

    fun status(checkout: Path?, bundle: VencordPluginBundle? = null): VencordStatus {
        val settings = readSettings()
        if (checkout == null) {
            return settings.copy(built = false)
        }
        val deadlineMonoMs = DiscordBoundedTraversal.deadline(clock)
        val check = validateCheckout(checkout, deadlineMonoMs)
        if (!check.ok) {
            return settings.copy(
                state = DiscordPluginState.UNKNOWN,
                built = false,
                reason = check.reason,
            )
        }
        val canonical = check.canonical!!
        val target = canonical.resolve("src").resolve("userplugins").resolve("xmusicOnlyPresence")
        val targetCheck = DiscordPathSafety.validateChild(target, canonical, fs)
        if (!targetCheck.ok) {
            return settings.copy(state = DiscordPluginState.UNKNOWN, built = false, reason = targetCheck.reason)
        }
        if (!fs.exists(target) || !fs.isDirectory(target)) {
            return settings.copy(state = DiscordPluginState.ABSENT)
        }
        val receipt = receipts.readVencord()
        val actual = fileHashes(target, deadlineMonoMs) ?: return settings.copy(
            state = DiscordPluginState.UNKNOWN,
            built = false,
            reason = "PLUGIN_INSPECTION_LIMIT",
        )
        val matchesReceipt = receipt != null &&
            receipt.targetPath.equals(target.toString(), ignoreCase = true) &&
            actual == receipt.files
        val reviewed = bundle ?: effectiveReviewedBundle
        val matchesBundle = reviewed != null && actual == reviewed.sha256
        if (!matchesReceipt && !matchesBundle) {
            return settings.copy(state = DiscordPluginState.FOREIGN, reason = "PLUGIN_DIR_DRIFT_OR_FOREIGN")
        }
        val renderer = canonical.resolve("dist").resolve("renderer.js")
        val built = rendererContains(renderer, canonical, "XMusicOnlyPresence", deadlineMonoMs)
        val state = when {
            !built -> DiscordPluginState.SOURCE_STAGED
            settings.enabled == DiscordFact.YES -> DiscordPluginState.INSTALLED
            settings.enabled == DiscordFact.NO -> DiscordPluginState.DISABLED
            else -> DiscordPluginState.UNKNOWN
        }
        return settings.copy(
            state = state,
            built = built,
            reason = when {
                !built -> "BUILD_NOT_FOUND"
                settings.enabled == DiscordFact.UNKNOWN -> "VENCORD_SETTING_MISSING"
                else -> settings.reason
            },
        )
    }

    fun remove(checkout: Path, forceDrift: Boolean = false): VencordActionOutcome {
        val check = validateCheckout(checkout)
        if (!check.ok) return VencordActionOutcome(false, DiscordPluginState.UNKNOWN, check.reason)
        val canonical = check.canonical!!
        val outcome = mutex.withLock("Local\\xMusic.DiscordVencordStage", 2000L) {
            val target = canonical.resolve("src").resolve("userplugins").resolve("xmusicOnlyPresence")
            if (!fs.exists(target)) {
                receipts.deleteVencord()
                return@withLock VencordActionOutcome(true, DiscordPluginState.ABSENT, "ABSENT")
            }
            val receipt = receipts.readVencord()
            val actual = fileHashes(target)
                ?: return@withLock VencordActionOutcome(false, DiscordPluginState.UNKNOWN, "PLUGIN_INSPECTION_LIMIT")
            val ours = receipt != null &&
                receipt.targetPath.equals(target.toString(), ignoreCase = true) &&
                actual == receipt.files
            if (!ours && !forceDrift) {
                return@withLock VencordActionOutcome(false, DiscordPluginState.DRIFT, "PLUGIN_DIR_DRIFT")
            }
            val child = DiscordPathSafety.validateChild(target, canonical, fs)
            if (!child.ok) return@withLock VencordActionOutcome(false, DiscordPluginState.FOREIGN, child.reason)
            if (!deleteTreeNoFollow(target)) {
                return@withLock VencordActionOutcome(false, DiscordPluginState.DRIFT, "DELETE_FAILED")
            }
            receipts.deleteVencord()
            VencordActionOutcome(true, DiscordPluginState.ABSENT, "REMOVED")
        }
        return outcome ?: VencordActionOutcome(false, DiscordPluginState.UNKNOWN, "BUSY")
    }

    private fun readSettings(): VencordStatus {
        val settingsFile = roots.roamingAppData.resolve("Vencord").resolve("settings").resolve("settings.json")
        val text = fs.readTextBounded(settingsFile, 1_048_576)
        if (text == null) {
            return VencordStatus(DiscordPluginState.ABSENT, false, DiscordFact.UNKNOWN, false, null, null, null)
        }
        return try {
            val root = Json.parseToJsonElement(text).jsonObject
            val plugins = root["plugins"] as? JsonObject
            val ours = plugins?.get("XMusicOnlyPresence") as? JsonObject
            val ignore = plugins?.get("IgnoreActivities") as? JsonObject
            val enabled = (ours?.get("enabled") as? JsonPrimitive)?.booleanOrNull
            val configuredState = when {
                ours == null -> DiscordPluginState.ABSENT
                enabled == true -> DiscordPluginState.INSTALLED
                enabled == false -> DiscordPluginState.DISABLED
                else -> DiscordPluginState.UNKNOWN
            }
            VencordStatus(
                state = configuredState,
                built = false,
                enabled = when (enabled) { true -> DiscordFact.YES; false -> DiscordFact.NO; null -> DiscordFact.UNKNOWN },
                ignoreActivitiesEnabled = (ignore?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true,
                allowedAppId = (ours?.get("allowedAppId") as? JsonPrimitive)?.takeIf { it.isString }?.content,
                keepCustomStatus = (ours?.get("keepCustomStatus") as? JsonPrimitive)?.booleanOrNull,
            )
        } catch (_: Throwable) {
            VencordStatus(DiscordPluginState.ABSENT, false, DiscordFact.UNKNOWN, false, null, null, "SETTINGS_INVALID")
        }
    }

    private fun rendererContains(
        renderer: Path,
        checkoutRoot: Path,
        needle: String,
        deadlineMonoMs: Long = DiscordBoundedTraversal.deadline(clock),
    ): Boolean {
        if (clock.monoMs > deadlineMonoMs) return false
        val childCheck = DiscordPathSafety.validateChild(renderer, checkoutRoot, fs)
        if (!childCheck.ok) return false
        if (!fs.isRegularFile(renderer) || fs.hasReparsePoint(renderer)) return false
        val size = fs.size(renderer) ?: return false
        if (size <= 0 || size > 64L * 1024 * 1024) return false
        val text = fs.readTextBounded(renderer, DiscordBoundedTraversal.MAX_FILE_BYTES.toInt()) ?: return false
        if (clock.monoMs > deadlineMonoMs) return false
        return text.contains(needle)
    }

    private fun fileHashes(
        dir: Path,
        deadlineMonoMs: Long = DiscordBoundedTraversal.deadline(clock),
    ): Map<String, String>? {
        val files = DiscordBoundedTraversal.collectFiles(dir, fs, clock, deadlineMonoMs) ?: return null
        val out = LinkedHashMap<String, String>()
        for (entry in files) {
            if (clock.monoMs > deadlineMonoMs) return null
            val bytes = fs.readBounded(entry.path, entry.size.coerceIn(1L, DiscordBoundedTraversal.MAX_FILE_BYTES.toLong()).toInt())
                ?: return null
            if (bytes.size.toLong() != entry.size) return null
            out[entry.relative] = sha256Hex(bytes)
        }
        return out
    }

    private fun deleteTreeNoFollow(dir: Path): Boolean =
        DiscordBoundedTraversal.deleteTreeNoFollow(dir, fs, clock)
}
