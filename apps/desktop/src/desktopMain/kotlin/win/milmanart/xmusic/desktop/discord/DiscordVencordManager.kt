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

        fun fromDirectory(root: Path): VencordPluginBundle {
            val files = LinkedHashMap<String, String>()
            val hashes = LinkedHashMap<String, String>()
            val manifestText = Files.readString(root.resolve(MANIFEST_FILE), StandardCharsets.UTF_8)
            val manifest = Json.parseToJsonElement(manifestText).jsonObject
            val names = LinkedHashSet<String>()
            names += REQUIRED_FILES
            (manifest["files"] as? kotlinx.serialization.json.JsonArray)?.forEach { el ->
                (el as? JsonPrimitive)?.takeIf { it.isString }?.content?.let { names += it }
            }
            for (name in names) {
                if (name == MANIFEST_FILE) continue
                val file = root.resolve(name)
                require(Files.isRegularFile(file)) { "missing plugin file $name" }
                val text = Files.readString(file, StandardCharsets.UTF_8)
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
) {
    private val receipts = DiscordReceipts(roots.profileDir)
    private val json = Json { ignoreUnknownKeys = true }

    data class Checkout(val ok: Boolean, val canonical: Path? = null, val reason: String? = null)

    fun validateCheckout(root: Path): Checkout {
        val profileCheck = DiscordPathSafety.validateDirectory(root, listOf(roots.profileDir), fs)
        if (!profileCheck.ok) return Checkout(false, reason = profileCheck.reason)
        val canonical = profileCheck.canonical!!
        val pkg = canonical.resolve("package.json")
        if (!fs.isRegularFile(pkg) || fs.hasReparsePoint(pkg)) return Checkout(false, reason = "MISSING_PACKAGE_JSON")
        val pkgText = fs.readTextBounded(pkg, 65_536) ?: return Checkout(false, reason = "UNREADABLE_PACKAGE_JSON")
        val pkgName = try {
            (Json.parseToJsonElement(pkgText).jsonObject["name"] as? JsonPrimitive)?.takeIf { it.isString }?.content
        } catch (_: Throwable) {
            null
        }
        if (pkgName != "vencord") return Checkout(false, reason = "NOT_VENCORD_CHECKOUT")
        if (!fs.isRegularFile(canonical.resolve("pnpm-lock.yaml"))) return Checkout(false, reason = "MISSING_LOCKFILE")
        if (!fs.isDirectory(canonical.resolve("src").resolve("plugins"))) return Checkout(false, reason = "MISSING_SRC_PLUGINS")
        if (!fs.isDirectory(canonical.resolve("scripts").resolve("build"))) return Checkout(false, reason = "MISSING_BUILD_SCRIPTS")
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

    fun status(checkout: Path, bundle: VencordPluginBundle? = null): VencordStatus {
        val check = validateCheckout(checkout)
        if (!check.ok) {
            return VencordStatus(DiscordPluginState.UNKNOWN, false, DiscordFact.UNKNOWN, false, null, null, check.reason)
        }
        val canonical = check.canonical!!
        val settings = readSettings()
        val target = canonical.resolve("src").resolve("userplugins").resolve("xmusicOnlyPresence")
        if (!fs.exists(target) || !fs.isDirectory(target)) {
            return settings.copy(state = DiscordPluginState.ABSENT)
        }
        val receipt = receipts.readVencord()
        val actual = fileHashes(target)
        val matchesReceipt = receipt != null &&
            receipt.targetPath.equals(target.toString(), ignoreCase = true) &&
            actual == receipt.files
        val matchesBundle = bundle != null && actual == bundle.sha256
        if (!matchesReceipt && !matchesBundle) {
            return settings.copy(state = DiscordPluginState.FOREIGN, reason = "PLUGIN_DIR_DRIFT_OR_FOREIGN")
        }
        val renderer = canonical.resolve("dist").resolve("renderer.js")
        val built = rendererContains(renderer, "XMusicOnlyPresence")
        val state = when {
            !built -> DiscordPluginState.SOURCE_STAGED
            settings.enabled == DiscordFact.YES -> DiscordPluginState.INSTALLED
            settings.enabled == DiscordFact.NO -> DiscordPluginState.DISABLED
            else -> DiscordPluginState.DISABLED
        }
        return settings.copy(
            state = state,
            built = built,
            reason = when {
                !built -> "BUILD_NOT_FOUND"
                settings.enabled == DiscordFact.UNKNOWN -> "VENCORD_SETTING_MISSING"
                else -> null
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
            VencordStatus(
                state = DiscordPluginState.ABSENT,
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

    private fun rendererContains(renderer: Path, needle: String): Boolean {
        if (!fs.isRegularFile(renderer) || fs.hasReparsePoint(renderer)) return false
        val size = fs.size(renderer) ?: return false
        if (size <= 0 || size > 64L * 1024 * 1024) return false
        val text = fs.readTextBounded(renderer, 8 * 1024 * 1024) ?: return false
        return text.contains(needle)
    }

    private fun fileHashes(dir: Path): Map<String, String> {
        val out = LinkedHashMap<String, String>()
        val files = try {
            Files.walk(dir).use { stream ->
                stream.filter { Files.isRegularFile(it, LinkOption.NOFOLLOW_LINKS) }.toList()
            }
        } catch (_: Throwable) {
            emptyList()
        }
        for (f in files) {
            val rel = dir.relativize(f).toString().replace('\\', '/')
            val bytes = try { Files.readAllBytes(f) } catch (_: Throwable) { continue }
            out[rel] = sha256Hex(bytes)
        }
        return out
    }

    private fun deleteTreeNoFollow(dir: Path): Boolean = try {
        if (fs.hasReparsePoint(dir)) return false
        val entries = Files.walk(dir).use { it.sorted(Comparator.reverseOrder()).toList() }
        for (p in entries) {
            if (Files.isSymbolicLink(p)) return false
            Files.deleteIfExists(p)
        }
        true
    } catch (_: Throwable) {
        false
    }

    companion object {
        fun sha256Hex(bytes: ByteArray): String =
            MessageDigest.getInstance("SHA-256").digest(bytes).joinToString("") { "%02x".format(it) }
    }
}
