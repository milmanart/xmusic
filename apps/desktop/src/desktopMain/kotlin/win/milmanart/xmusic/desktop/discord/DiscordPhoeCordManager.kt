package win.milmanart.xmusic.desktop.discord

import win.milmanart.xmusic.desktop.DesktopPathSafety
import java.nio.charset.StandardCharsets
import java.nio.file.AtomicMoveNotSupportedException
import java.nio.file.Files
import java.nio.file.LinkOption
import java.nio.file.Path
import java.nio.file.StandardCopyOption
import java.util.UUID

data class PhoeCordStatus(
    val cliPresent: Boolean,
    val dataPresent: Boolean,
    val pluginState: DiscordPluginState,
    val configSupported: Boolean,
    val enabled: DiscordFact,
    val inPluginsOff: Boolean,
    val allowedAppIds: List<String>,
    val keepCustomStatus: Boolean?,
    val debugLog: Boolean?,
    val compatibility: String = "PHOENIX_PHOECORD",
    val coverage: DiscordFilterCoverage = DiscordFilterCoverage.UNSUPPORTED,
    val reason: String? = "NO_LOCAL_HOOK",
)

data class PhoeCordRemoveOutcome(val ok: Boolean, val state: DiscordPluginState, val reason: String?)

/**
 * Safe PhoeCord inventory/cleanup. The existing xmusic_only_presence WASM is
 * recognized as a legacy Gateway-frame filter; xMusic does not silently adopt,
 * install or delete it. Cleanup verifies ownership/hashes and strips only our
 * config entries, leaving ca.pem and unrelated plugins untouched.
 */
class DiscordPhoeCordManager(
    private val roots: DiscordRoots,
    private val fs: DiscordFileSystem = RealDiscordFileSystem(),
    private val mutex: DiscordMutex = WindowsDiscordMutex(),
    private val clock: DiscordClock = SystemDiscordClock,
) {
    companion object {
        const val PLUGIN_ID = PhoeCordToml.PLUGIN_ID
        const val KNOWN_LEGACY_WASM_SHA256 = "ea87f22011c2357bd1785c4a22b63b037a8245dd2d97a62a709a9cabb989e0c5"
        val KNOWN_FILES = setOf(
            "plugin.toml", "plugin.wasm", "LICENSE", "README.md", "i18n/en.ftl", "i18n/ru.ftl",
        )
        private const val MAX_CONFIG_BYTES = 1_048_576
    }

    private val exe: Path get() = roots.localAppData.resolve("PhoeCord").resolve("phoecord.exe")
    private val dataDir: Path get() = roots.roamingAppData.resolve("phoecord")
    private val configPath: Path get() = dataDir.resolve("config.toml")
    private val pluginDir: Path get() = dataDir.resolve("plugins").resolve(PLUGIN_ID)

    fun inspect(): PhoeCordStatus {
        val cliPresent = fs.isRegularFile(exe)
        val dataPresent = fs.exists(dataDir)
        val hasToml = fs.isRegularFile(pluginDir.resolve("plugin.toml"))
        val hasWasm = fs.isRegularFile(pluginDir.resolve("plugin.wasm"))
        val pluginState = when {
            !fs.exists(pluginDir) -> DiscordPluginState.ABSENT
            hasToml && hasWasm -> DiscordPluginState.LEGACY
            else -> DiscordPluginState.FOREIGN
        }
        val size = fs.size(configPath)
        val configTooLarge = size != null && size > MAX_CONFIG_BYTES
        val configText = if (configTooLarge) null else fs.readTextBounded(configPath, MAX_CONFIG_BYTES)
        val summary = if (configText != null) PhoeCordToml.inspect(configText) else PhoeCordToml.Summary()
        if (configTooLarge) {
            return PhoeCordStatus(
                cliPresent, dataPresent, pluginState, configSupported = false, enabled = DiscordFact.UNKNOWN,
                inPluginsOff = false, allowedAppIds = emptyList(), keepCustomStatus = null, debugLog = null,
                reason = "CONFIG_TOO_LARGE",
            )
        }
        if (summary.unsupported) {
            return PhoeCordStatus(
                cliPresent, dataPresent, pluginState, configSupported = false, enabled = DiscordFact.UNKNOWN,
                inPluginsOff = false, allowedAppIds = emptyList(), keepCustomStatus = null, debugLog = null,
                reason = summary.unsupportedReason,
            )
        }
        val inOff = PLUGIN_ID in summary.pluginsOff
        val enabled = when {
            summary.hasPluginTable && !inOff -> DiscordFact.YES
            inOff -> DiscordFact.NO
            pluginState == DiscordPluginState.ABSENT -> DiscordFact.NO
            else -> DiscordFact.UNKNOWN
        }
        return PhoeCordStatus(
            cliPresent = cliPresent,
            dataPresent = dataPresent,
            pluginState = pluginState,
            configSupported = true,
            enabled = enabled,
            inPluginsOff = inOff,
            allowedAppIds = summary.allowedAppIds,
            keepCustomStatus = summary.keepCustomStatus,
            debugLog = summary.debugLog,
        )
    }

    fun removePlugin(allowDrift: Boolean = false): PhoeCordRemoveOutcome {
        val outcome = mutex.withLock("Local\\xMusic.PhoeCordPresence", 2000L) {
            removeLocked(allowDrift)
        }
        return outcome ?: PhoeCordRemoveOutcome(false, DiscordPluginState.UNKNOWN, "BUSY")
    }

    private fun removeLocked(allowDrift: Boolean): PhoeCordRemoveOutcome {
        if (fs.hasReparsePoint(dataDir) || fs.hasReparsePoint(pluginDir) || fs.hasReparsePoint(configPath)) {
            return PhoeCordRemoveOutcome(false, DiscordPluginState.DRIFT, "REPARSE_POINT")
        }
        val hadConfig = fs.isRegularFile(configPath)
        var strippedText: String? = null
        if (hadConfig) {
            val raw = fs.readTextBounded(configPath, MAX_CONFIG_BYTES)
                ?: return PhoeCordRemoveOutcome(false, DiscordPluginState.UNKNOWN, "CONFIG_UNREADABLE")
            val stripped = PhoeCordToml.stripPlugin(raw)
            if (!stripped.ok) {
                return PhoeCordRemoveOutcome(false, DiscordPluginState.UNKNOWN, stripped.reason ?: "CONFIG_UNSUPPORTED_TOML")
            }
            strippedText = stripped.text
        }
        var removedDir = false
        if (fs.exists(pluginDir)) {
            val files = listFilesRecursive(pluginDir)
            if (files == null) return PhoeCordRemoveOutcome(false, DiscordPluginState.DRIFT, "PLUGIN_TREE_UNREADABLE")
            val unknown = files.map { pluginDir.relativize(it).toString().replace('\\', '/') }.toSet() - KNOWN_FILES
            val tomlPresent = files.any { it.fileName.toString() == "plugin.toml" }
            val wasmPresent = files.any { it.fileName.toString() == "plugin.wasm" }
            if (!tomlPresent || !wasmPresent) {
                if (!allowDrift) return PhoeCordRemoveOutcome(false, DiscordPluginState.FOREIGN, "PLUGIN_DIR_FOREIGN")
            }
            if (unknown.isNotEmpty() && !allowDrift) {
                return PhoeCordRemoveOutcome(false, DiscordPluginState.DRIFT, "UNKNOWN_PLUGIN_FILES")
            }
            val wasm = pluginDir.resolve("plugin.wasm")
            if (fs.isRegularFile(wasm)) {
                val bytes = fs.readBounded(wasm, 10_000_000)
                if (bytes != null) {
                    val hash = DiscordVencordManager.sha256Hex(bytes)
                    if (hash != KNOWN_LEGACY_WASM_SHA256 && !allowDrift) {
                        return PhoeCordRemoveOutcome(false, DiscordPluginState.DRIFT, "PLUGIN_HASH_DRIFT")
                    }
                } else if (!allowDrift) {
                    return PhoeCordRemoveOutcome(false, DiscordPluginState.DRIFT, "PLUGIN_HASH_UNREADABLE")
                }
            }
            if (!deleteTreeNoFollow(pluginDir)) {
                return PhoeCordRemoveOutcome(false, DiscordPluginState.DRIFT, "DELETE_FAILED")
            }
            removedDir = true
        }
        if (hadConfig && strippedText != null) {
            if (!atomicWrite(configPath, strippedText.toByteArray(StandardCharsets.UTF_8))) {
                return PhoeCordRemoveOutcome(false, if (removedDir) DiscordPluginState.ABSENT else DiscordPluginState.LEGACY, "CONFIG_WRITE_FAILED")
            }
        }
        val stillExists = fs.exists(pluginDir)
        return if (stillExists) {
            PhoeCordRemoveOutcome(false, DiscordPluginState.DRIFT, "PLUGIN_DIR_REMAINS")
        } else {
            PhoeCordRemoveOutcome(true, DiscordPluginState.ABSENT, "REMOVED")
        }
    }

    private fun listFilesRecursive(dir: Path): List<Path>? = try {
        if (fs.hasReparsePoint(dir)) return null
        val out = ArrayList<Path>()
        Files.walk(dir).use { stream ->
            val iter = stream.iterator()
            while (iter.hasNext()) {
                val p = iter.next()
                if (Files.isSymbolicLink(p) || DesktopPathSafety.isLinkOrReparsePoint(p)) return null
                if (Files.isRegularFile(p, LinkOption.NOFOLLOW_LINKS)) out.add(p)
            }
        }
        out
    } catch (_: Throwable) {
        null
    }

    private fun deleteTreeNoFollow(dir: Path): Boolean = try {
        val entries = Files.walk(dir).use { it.sorted(Comparator.reverseOrder()).toList() }
        for (p in entries) {
            if (Files.isSymbolicLink(p)) return false
            Files.deleteIfExists(p)
        }
        true
    } catch (_: Throwable) {
        false
    }

    private fun atomicWrite(target: Path, bytes: ByteArray): Boolean {
        var temp: Path? = null
        return try {
            Files.createDirectories(target.parent)
            temp = target.resolveSibling(target.fileName.toString() + ".tmp-" + UUID.randomUUID())
            Files.write(temp, bytes)
            try {
                Files.move(temp, target, StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            } catch (_: AtomicMoveNotSupportedException) {
                Files.move(temp, target, StandardCopyOption.REPLACE_EXISTING)
            }
            temp = null
            true
        } catch (_: Throwable) {
            false
        } finally {
            if (temp != null) runCatching { Files.deleteIfExists(temp!!) }
        }
    }
}
