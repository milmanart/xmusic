package win.milmanart.xmusic.desktop.discord

import kotlinx.serialization.json.Json
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.booleanOrNull
import kotlinx.serialization.json.jsonObject
import kotlinx.coroutines.sync.withLock
import java.nio.file.Path
import kotlin.math.max

/**
 * Read-only inventory reducer. All filesystem/process/pipe access goes through
 * injected ports; the scanner never opens Discord IPC pipes and never runs
 * Discord, Vencord or PhoeCord binaries.
 */
class DiscordInventoryScanner(
    private val roots: DiscordRoots,
    private val fs: DiscordFileSystem = RealDiscordFileSystem(),
    private val processes: DiscordProcessSource = WindowsDiscordProbes.processSource(),
    private val pipes: DiscordPipeSource = WindowsDiscordProbes.pipeSource(),
    private val clock: DiscordClock = SystemDiscordClock,
    private val vencordCheckout: Path? = null,
) {
    companion object {
        const val MAX_VERSION_ENTRIES = 32
        const val MAX_CONFIG_BYTES = 1_048_576
        const val MAX_BOOTSTRAP_BYTES = 65_536
        private val CHANNELS = listOf(
            Triple("Discord", DiscordChannel.STABLE, "Discord.exe"),
            Triple("DiscordPTB", DiscordChannel.PTB, "DiscordPTB.exe"),
            Triple("DiscordCanary", DiscordChannel.CANARY, "DiscordCanary.exe"),
        )
        private val PREFIX = "app-"
    }

    fun scan(revision: Long): DiscordInventory {
        val startedMono = clock.monoMs
        val issues = ArrayList<DiscordIssue>()
        var completeness = DiscordCompleteness.COMPLETE
        fun partial(code: String, target: String? = null) {
            completeness = DiscordCompleteness.PARTIAL
            issues += DiscordIssue(code, targetId = target)
        }

        val procSnapshot = try { processes.snapshot() } catch (_: Throwable) { emptyList() }
        val hosts = ArrayList<DiscordHost>()
        val loaders = ArrayList<DiscordLoader>()
        val bindings = ArrayList<DiscordBinding>()

        fun isRunning(exe: Path): DiscordFact {
            val target = normalizedPath(exe.toString()) ?: return DiscordFact.UNKNOWN
            val hit = procSnapshot.any { p ->
                val image = p.imagePath ?: return@any false
                normalizedPath(image) == target
            }
            return if (hit) DiscordFact.YES else DiscordFact.NO
        }

        // 1. Electron releases: <LocalAppData>\<Channel>\app-<version>\resources\app.asar
        for ((dirName, channel, exeName) in CHANNELS) {
            val base = roots.localAppData.resolve(dirName)
            if (!fs.exists(base) || !fs.isDirectory(base) || fs.hasReparsePoint(base)) continue
            val versions = fs.list(base)
                .filter { fs.isDirectory(it) && !fs.hasReparsePoint(it) }
                .filter { it.fileName?.toString()?.startsWith(PREFIX) == true }
                .sortedBy { it.fileName?.toString().orEmpty() }
            if (versions.size > MAX_VERSION_ENTRIES) partial("VERSION_CAP_EXCEEDED", base.toString())
            val selected = if (versions.size > MAX_VERSION_ENTRIES) versions.takeLast(MAX_VERSION_ENTRIES) else versions
            for (versionDir in selected.asReversed()) {
                val name = versionDir.fileName?.toString().orEmpty()
                val build = name.removePrefix(PREFIX)
                if (build.isBlank()) continue
                val exe = versionDir.resolve(exeName)
                val asar = versionDir.resolve("resources").resolve("app.asar")
                if (!fs.isRegularFile(exe) || fs.hasReparsePoint(exe)) continue
                if (!fs.isRegularFile(asar) || fs.hasReparsePoint(asar)) continue
                val id = "electron:${channel.name.lowercase()}:$build"
                hosts += DiscordHost(
                    id = id,
                    generation = DiscordGeneration.ELECTRON,
                    channel = channel,
                    build = build,
                    installPath = versionDir.toAbsolutePath().normalize().toString(),
                    running = isRunning(exe),
                    evidence = "layout+exe+app.asar",
                )
            }
        }

        // 2. Discord Phoenix native candidates: <LocalAppData>\phoenix-<ver>\Discord.exe
        val localChildren = try { fs.list(roots.localAppData) } catch (_: Throwable) { emptyList() }
        val phoenixDirs = localChildren.filter { child ->
            val n = child.fileName?.toString().orEmpty()
            fs.isDirectory(child) && !fs.hasReparsePoint(child) && (n.startsWith("phoenix-") || n.equals("DiscordPhoenix", true))
        }.sortedBy { it.fileName?.toString().orEmpty() }
        if (phoenixDirs.size > MAX_VERSION_ENTRIES) partial("VERSION_CAP_EXCEEDED", roots.localAppData.toString())
        for (dir in phoenixDirs.takeLast(MAX_VERSION_ENTRIES).asReversed()) {
            val n = dir.fileName?.toString().orEmpty()
            val candidateExe = if (n.startsWith("phoenix-")) dir.resolve("Discord.exe") else dir.resolve("app").resolve("Discord.exe")
            if (!fs.isRegularFile(candidateExe) || fs.hasReparsePoint(candidateExe)) continue
            val build = if (n.startsWith("phoenix-")) n.removePrefix("phoenix-") else (n + "/app")
            hosts += DiscordHost(
                id = "phoenix:${build.lowercase()}",
                generation = DiscordGeneration.PHOENIX,
                channel = DiscordChannel.OTHER,
                build = build,
                installPath = dir.toAbsolutePath().normalize().toString(),
                running = isRunning(candidateExe),
                evidence = "layout+exe",
            )
        }

        // 3. IPC pipe names only.
        val rawPipes = try { pipes.names() } catch (_: Throwable) { emptyList() }
        val pipeScan = DiscordPipeRules.parseAndSort(rawPipes)
        if (pipeScan.truncated) partial("PIPE_CAP_EXCEEDED")
        val pipeRows = pipeScan.indices.map { DiscordPipe(it) }

        // 4. Vencord inventory.
        val vencordData = roots.roamingAppData.resolve("Vencord")
        val vencordPatcher = vencordData.resolve("dist").resolve("patcher.js")
        val vencordSettings = vencordData.resolve("settings").resolve("settings.json")
        val hasVencordData = fs.exists(vencordData) && (fs.exists(vencordPatcher) || fs.exists(vencordSettings) || fs.isDirectory(vencordData))
        var vencordPluginState = DiscordPluginState.ABSENT
        var vencordEnabled = DiscordFact.UNKNOWN
        var ignoreActivities = false
        var vencordAllowedId: String? = null
        var vencordKeepCustom: Boolean? = null
        if (hasVencordData) {
            loaders += DiscordLoader(
                id = "vencord:data",
                kind = "VENCORD",
                build = if (vencordCheckout != null) "source-staged" else "installed-data",
                footprint = vencordData.toAbsolutePath().normalize().toString(),
                dataId = "vencord",
                active = DiscordFact.UNKNOWN,
            )
            val text = readTextCapped(vencordSettings, MAX_CONFIG_BYTES, ::partial)
            if (text != null) {
                try {
                    val root = Json.parseToJsonElement(text).jsonObject
                    val plugins = root["plugins"] as? JsonObject
                    val ours = plugins?.get("XMusicOnlyPresence") as? JsonObject
                    val enabled = (ours?.get("enabled") as? JsonPrimitive)?.booleanOrNull
                    vencordEnabled = when (enabled) {
                        true -> DiscordFact.YES
                        false -> DiscordFact.NO
                        null -> DiscordFact.UNKNOWN
                    }
                    val idRaw = (ours?.get("allowedAppId") as? JsonPrimitive)?.takeIf { it.isString }?.content
                    if (idRaw != null) vencordAllowedId = idRaw
                    vencordKeepCustom = (ours?.get("keepCustomStatus") as? JsonPrimitive)?.booleanOrNull
                    val ignore = plugins?.get("IgnoreActivities") as? JsonObject
                    ignoreActivities = (ignore?.get("enabled") as? JsonPrimitive)?.booleanOrNull == true
                } catch (_: Throwable) {
                    partial("CONFIG_INVALID", vencordSettings.toString())
                }
            }
        }

        val checkoutValid = vencordCheckout?.let { validateCheckoutDir(it) }
        if (hasVencordData && vencordCheckout == null) {
            vencordPluginState = when (vencordEnabled) {
                DiscordFact.YES -> DiscordPluginState.INSTALLED
                DiscordFact.NO -> DiscordPluginState.DISABLED
                else -> DiscordPluginState.ABSENT
            }
        }
        if (vencordCheckout != null) {
            if (checkoutValid == true) {
                val target = vencordCheckout.resolve("src").resolve("userplugins").resolve("xmusicOnlyPresence")
                val staged = fs.exists(target.resolve("index.ts")) && fs.exists(target.resolve("policy.js"))
                val renderer = vencordCheckout.resolve("dist").resolve("renderer.js")
                val built = rendererContains(renderer, "XMusicOnlyPresence")
                vencordPluginState = when {
                    !staged -> DiscordPluginState.ABSENT
                    !built -> DiscordPluginState.SOURCE_STAGED
                    vencordEnabled == DiscordFact.YES -> DiscordPluginState.INSTALLED
                    vencordEnabled == DiscordFact.NO -> DiscordPluginState.DISABLED
                    else -> DiscordPluginState.SOURCE_STAGED
                }
                if (!loaders.any { it.kind == "VENCORD" }) {
                    loaders += DiscordLoader(
                        id = "vencord:source",
                        kind = "VENCORD",
                        build = "source-checkout",
                        footprint = vencordCheckout.toAbsolutePath().normalize().toString(),
                        dataId = "vencord-source",
                        active = DiscordFact.UNKNOWN,
                    )
                }
            } else {
                issues += DiscordIssue("VENCORD_CHECKOUT_INVALID", targetId = vencordCheckout.toString())
            }
        }
        if (hasVencordData || checkoutValid == true) {
            val vencordLoader = loaders.firstOrNull { it.kind == "VENCORD" }
            val electronHosts = hosts.filter { it.generation == DiscordGeneration.ELECTRON }
            val targets: List<DiscordHost?> = if (electronHosts.isEmpty()) listOf(null) else electronHosts
            val coverage: DiscordFilterCoverage
            val compat: String
            val reason: String?
            when {
                checkoutValid == true && vencordPluginState in setOf(
                    DiscordPluginState.INSTALLED, DiscordPluginState.DISABLED, DiscordPluginState.SOURCE_STAGED,
                ) -> {
                    compat = "SOURCE_BUILD_STAGED"
                    coverage = DiscordFilterCoverage.UNVERIFIED
                    reason = "HOOK_UNVERIFIED"
                }
                vencordCheckout != null && checkoutValid != true -> {
                    compat = "INVALID_CHECKOUT"
                    coverage = DiscordFilterCoverage.UNSUPPORTED
                    reason = "VENCORD_CHECKOUT_INVALID"
                }
                else -> {
                    compat = "SOURCE_BUILD_REQUIRED"
                    coverage = DiscordFilterCoverage.UNSUPPORTED
                    reason = "VENCORD_SOURCE_BUILD_REQUIRED"
                }
            }
            for (host in targets) {
                if (vencordLoader != null) {
                    bindings += DiscordBinding(
                        hostId = host?.id,
                        loaderId = vencordLoader.id,
                        targetId = (vencordCheckout ?: vencordData).toAbsolutePath().normalize().toString(),
                        compatibility = compat,
                        plugin = vencordPluginState,
                        enabled = vencordEnabled,
                        loaded = DiscordFact.UNKNOWN,
                        coverage = coverage,
                        reason = reason,
                    )
                }
            }
            if (ignoreActivities && vencordPluginState == DiscordPluginState.INSTALLED) {
                issues += DiscordIssue("OVERLAPPING_FILTERS", targetId = "vencord")
            }
        }

        // 5. PhoeCord inventory (existing xmusic_only_presence is legacy Gateway-frame filtering).
        val phoecordCli = roots.localAppData.resolve("PhoeCord").resolve("phoecord.exe")
        val phoeData = roots.roamingAppData.resolve("phoecord")
        val phoeConfig = phoeData.resolve("config.toml")
        val phoePluginDir = phoeData.resolve("plugins").resolve(PhoeCordToml.PLUGIN_ID)
        val hasPhoecord = fs.exists(phoecordCli) || fs.exists(phoeData)
        if (hasPhoecord) {
            val configText = readTextCapped(phoeConfig, MAX_CONFIG_BYTES, ::partial)
            val summary = if (configText != null) PhoeCordToml.inspect(configText) else PhoeCordToml.Summary()
            if (summary.unsupported) issues += DiscordIssue("CONFIG_UNSUPPORTED_TOML", targetId = "phoecord")
            val hasToml = fs.exists(phoePluginDir.resolve("plugin.toml"))
            val hasWasm = fs.exists(phoePluginDir.resolve("plugin.wasm"))
            val pluginState = when {
                !fs.exists(phoePluginDir) -> DiscordPluginState.ABSENT
                hasToml && hasWasm -> DiscordPluginState.LEGACY
                else -> DiscordPluginState.FOREIGN
            }
            val enabled = when {
                summary.hasPluginTable && PhoeCordToml.PLUGIN_ID !in summary.pluginsOff -> DiscordFact.YES
                PhoeCordToml.PLUGIN_ID in summary.pluginsOff -> DiscordFact.NO
                pluginState == DiscordPluginState.ABSENT -> DiscordFact.NO
                else -> DiscordFact.UNKNOWN
            }
            val loaderId = "phoecord:data"
            loaders += DiscordLoader(
                id = loaderId,
                kind = "PHOECORD",
                build = "existing",
                footprint = phoeData.toAbsolutePath().normalize().toString(),
                dataId = "phoecord",
                active = DiscordFact.UNKNOWN,
            )
            val phoenixHosts = hosts.filter { it.generation == DiscordGeneration.PHOENIX }
            val targets: List<DiscordHost?> = if (phoenixHosts.isEmpty()) listOf(null) else phoenixHosts
            for (host in targets) {
                bindings += DiscordBinding(
                    hostId = host?.id,
                    loaderId = loaderId,
                    targetId = phoeData.toAbsolutePath().normalize().toString(),
                    compatibility = "PHOENIX_PHOECORD",
                    plugin = pluginState,
                    enabled = enabled,
                    loaded = DiscordFact.UNKNOWN,
                    coverage = DiscordFilterCoverage.UNSUPPORTED,
                    reason = "NO_LOCAL_HOOK",
                )
            }
            // Classic Electron + PhoeCord is inventory only; network transport alone does not qualify.
            for (host in hosts.filter { it.generation == DiscordGeneration.ELECTRON }) {
                bindings += DiscordBinding(
                    hostId = host.id,
                    loaderId = loaderId,
                    targetId = phoeData.toAbsolutePath().normalize().toString(),
                    compatibility = "CLASSIC_DISCORD_UNSUPPORTED",
                    plugin = pluginState,
                    enabled = enabled,
                    loaded = DiscordFact.UNKNOWN,
                    coverage = DiscordFilterCoverage.UNSUPPORTED,
                    reason = "PHOECORD_CLASSIC_UNSUPPORTED",
                )
            }
        }

        // 6. Overlapping effective filters on one host.
        val enabledBindings = bindings.filter {
            it.enabled == DiscordFact.YES && it.plugin in setOf(DiscordPluginState.INSTALLED, DiscordPluginState.LEGACY)
        }
        val byHost = enabledBindings.groupBy { it.hostId }
        for ((hostId, rows) in byHost) {
            if (hostId != null && rows.map { it.loaderId }.distinct().size > 1) {
                issues += DiscordIssue("OVERLAPPING_FILTERS", targetId = hostId)
            }
        }

        return DiscordInventory(
            revision = revision,
            checkedAtUtcMs = clock.utcMs,
            durationMs = max(0L, clock.monoMs - startedMono),
            completeness = completeness,
            hosts = hosts,
            loaders = loaders,
            bindings = bindings,
            pipes = pipeRows,
            issues = issues,
        )
    }

    private fun readTextCapped(path: Path, maxBytes: Int, onPartial: (String, String?) -> Unit): String? {
        val size = fs.size(path)
        if (size != null && size > maxBytes) {
            onPartial("CONFIG_CAP_EXCEEDED", path.toString())
            return null
        }
        return try {
            fs.readTextBounded(path, maxBytes)
        } catch (_: Throwable) {
            onPartial("READ_FAILED", path.toString())
            null
        }
    }

    private fun validateCheckoutDir(root: Path): Boolean {
        if (!fs.exists(root) || !fs.isDirectory(root) || fs.hasReparsePoint(root)) return false
        val pkg = root.resolve("package.json")
        val text = fs.readTextBounded(pkg, MAX_BOOTSTRAP_BYTES) ?: return false
        val name = try {
            (Json.parseToJsonElement(text).jsonObject["name"] as? JsonPrimitive)?.content
        } catch (_: Throwable) {
            null
        }
        if (name != "vencord") return false
        if (!fs.isRegularFile(root.resolve("pnpm-lock.yaml"))) return false
        if (!fs.isDirectory(root.resolve("src").resolve("plugins"))) return false
        if (!fs.isDirectory(root.resolve("scripts").resolve("build"))) return false
        return true
    }

    private fun rendererContains(renderer: Path, needle: String): Boolean {
        if (!fs.isRegularFile(renderer) || fs.hasReparsePoint(renderer)) return false
        val size = fs.size(renderer) ?: return false
        if (size <= 0 || size > 64L * 1024 * 1024) return false
        // Bounded static scan: read small tail? Full renderer may be large; use injected
        // file system's bounded text read only up to 8 MiB to avoid huge allocations.
        val text = fs.readTextBounded(renderer, 8 * 1024 * 1024) ?: return false
        return text.contains(needle)
    }

    private fun normalizedPath(raw: String): String? = try {
        Path.of(raw).toAbsolutePath().normalize().toString().lowercase()
    } catch (_: Throwable) {
        null
    }
}

/** Convenience wrapper used by tests and future graph wiring. */
class ReadOnlyDiscordService(
    private val clock: DiscordClock,
    private val scanner: DiscordInventoryScanner,
    private val scope: kotlinx.coroutines.CoroutineScope? = null,
) : DiscordService {
    private val _state = kotlinx.coroutines.flow.MutableStateFlow(DiscordState())
    override val state: kotlinx.coroutines.flow.StateFlow<DiscordState> = _state
    private val mutex = kotlinx.coroutines.sync.Mutex()
    private var revision = 0L
    private var lastMono = 0L

    override suspend fun refresh(): DiscordInventory = mutex.withLock {
        _state.value = _state.value.copy(scanning = true, lastError = null)
        try {
            val inv = scanner.scan(++revision)
            lastMono = clock.monoMs
            _state.value = _state.value.copy(inventory = inv, scanning = false)
            inv
        } catch (e: kotlinx.coroutines.CancellationException) {
            _state.value = _state.value.copy(scanning = false)
            throw e
        } catch (e: Throwable) {
            _state.value = _state.value.copy(scanning = false, lastError = e.javaClass.simpleName)
            throw e
        }
    }

    override suspend fun close() {
        _state.value = _state.value.copy(scanning = false)
    }
}
