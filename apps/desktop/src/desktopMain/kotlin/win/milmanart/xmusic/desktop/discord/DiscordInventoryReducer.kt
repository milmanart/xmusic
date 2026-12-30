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
        const val MAX_DIRECTORY_ENTRIES = 256
        const val MAX_CONFIG_BYTES = 1_048_576
        const val MAX_BOOTSTRAP_BYTES = 65_536
        const val MAX_RENDERER_BYTES = 8 * 1024 * 1024
        const val SCAN_BUDGET_MS = 2_000L
        private val CHANNELS = listOf(
            Triple("Discord", DiscordChannel.STABLE, "Discord.exe"),
            Triple("DiscordPTB", DiscordChannel.PTB, "DiscordPTB.exe"),
            Triple("DiscordCanary", DiscordChannel.CANARY, "DiscordCanary.exe"),
        )
        private val PREFIX = "app-"
    }

    fun scan(revision: Long): DiscordInventory {
        val startedMono = clock.monoMs
        val deadlineMono = startedMono + SCAN_BUDGET_MS
        val issues = ArrayList<DiscordIssue>()
        var completeness = DiscordCompleteness.COMPLETE
        var deadlineHit = false
        fun partial(code: String, target: String? = null) {
            completeness = DiscordCompleteness.PARTIAL
            issues += DiscordIssue(code, targetId = target)
        }
        fun expired(): Boolean = clock.monoMs > deadlineMono
        fun checkDeadline(): Boolean {
            if (!expired()) return false
            if (!deadlineHit) {
                deadlineHit = true
                partial("SCAN_DEADLINE_EXCEEDED")
            }
            return true
        }

        val procObs = try {
            processes.snapshotComplete()
        } catch (_: Throwable) {
            DiscordProcessSnapshot(emptyList(), complete = false)
        }
        if (!procObs.complete) partial("PROCESS_SNAPSHOT_INCOMPLETE")
        val procSnapshot = procObs.processes
        val hosts = ArrayList<DiscordHost>()
        val loaders = ArrayList<DiscordLoader>()
        val bindings = ArrayList<DiscordBinding>()

        fun isRunning(exe: Path): DiscordFact {
            if (!procObs.complete) return DiscordFact.UNKNOWN
            val target = normalizedPath(exe.toString()) ?: return DiscordFact.UNKNOWN
            val hit = procSnapshot.any { p ->
                val image = p.imagePath ?: return@any false
                normalizedPath(image) == target
            }
            return if (hit) DiscordFact.YES else DiscordFact.NO
        }

        fun addHost(
            id: String,
            generation: DiscordGeneration,
            channel: DiscordChannel,
            build: String,
            versionDir: Path,
            exe: Path,
            evidence: String,
        ) {
            val local = DiscordPathSafety.validateDirectory(versionDir, emptyList(), fs)
            if (!local.ok) {
                partial("LOCAL_PATH_REJECTED", opaqueDiscordToken("target", versionDir.toString()))
                return
            }
            val running = isRunning(exe)
            hosts += DiscordHost(
                id = id,
                generation = generation,
                channel = channel,
                build = build,
                installPath = opaqueDiscordToken("host", versionDir.toAbsolutePath().normalize().toString()),
                running = running,
                evidence = evidence,
                verified = procObs.complete && running == DiscordFact.YES,
            )
        }

        val localRootCheck = DiscordPathSafety.validateDirectory(roots.localAppData, emptyList(), fs, mustExist = false)
        val localRootOk = localRootCheck.ok
        if (!localRootOk) partial("LOCAL_PATH_REJECTED", "discord:local")
        val roamingRootCheck = DiscordPathSafety.validateDirectory(roots.roamingAppData, emptyList(), fs, mustExist = false)
        val roamingRootOk = roamingRootCheck.ok
        if (!roamingRootOk) partial("LOCAL_PATH_REJECTED", "discord:roaming")

        // 1. Electron releases: <LocalAppData>\<Channel>\app-<version>\resources\app.asar
        if (localRootOk && !checkDeadline()) {
            for ((dirName, channel, exeName) in CHANNELS) {
                if (checkDeadline()) break
                val base = roots.localAppData.resolve(dirName)
                if (!fs.exists(base) || !fs.isDirectory(base) || fs.hasReparsePoint(base)) continue
                val listing = fs.listBounded(base, MAX_DIRECTORY_ENTRIES) { expired() }
                if (listing.expired) {
                    checkDeadline()
                    break
                }
                if (listing.truncated) partial("VERSION_CAP_EXCEEDED", "discord:${channel.name.lowercase()}")
                val versionDirs = listing.entries
                    .filter { fs.isDirectory(it) && !fs.hasReparsePoint(it) }
                    .filter { it.fileName?.toString()?.startsWith(PREFIX) == true }
                    .sortedBy { it.fileName?.toString().orEmpty() }
                if (versionDirs.size > MAX_VERSION_ENTRIES) partial("VERSION_CAP_EXCEEDED", "discord:${channel.name.lowercase()}")
                val selected = if (versionDirs.size > MAX_VERSION_ENTRIES) versionDirs.takeLast(MAX_VERSION_ENTRIES) else versionDirs
                for (versionDir in selected.asReversed()) {
                    if (checkDeadline()) break
                    val name = versionDir.fileName?.toString().orEmpty()
                    val build = name.removePrefix(PREFIX)
                    if (build.isBlank()) continue
                    val exe = versionDir.resolve(exeName)
                    val asar = versionDir.resolve("resources").resolve("app.asar")
                    if (!fs.isRegularFile(exe) || fs.hasReparsePoint(exe)) continue
                    if (!fs.isRegularFile(asar) || fs.hasReparsePoint(asar)) continue
                    addHost(
                        id = "electron:${channel.name.lowercase()}:$build",
                        generation = DiscordGeneration.ELECTRON,
                        channel = channel,
                        build = build,
                        versionDir = versionDir,
                        exe = exe,
                        evidence = "layout+exe+app.asar",
                    )
                }
            }
        }

        // 2. Discord Phoenix native candidates: <LocalAppData>\phoenix-<ver>\Discord.exe
        if (localRootOk && !checkDeadline()) {
            val localListing = fs.listBounded(roots.localAppData, MAX_DIRECTORY_ENTRIES) { expired() }
            if (localListing.expired) checkDeadline()
            if (localListing.truncated) partial("VERSION_CAP_EXCEEDED", "discord:phoenix")
            val phoenixDirs = localListing.entries.filter { child ->
                val n = child.fileName?.toString().orEmpty()
                fs.isDirectory(child) && !fs.hasReparsePoint(child) &&
                    (n.startsWith("phoenix-") || n.equals("DiscordPhoenix", true))
            }.sortedBy { it.fileName?.toString().orEmpty() }
            if (phoenixDirs.size > MAX_VERSION_ENTRIES) partial("VERSION_CAP_EXCEEDED", "discord:phoenix")
            for (dir in phoenixDirs.takeLast(MAX_VERSION_ENTRIES).asReversed()) {
                if (checkDeadline()) break
                val n = dir.fileName?.toString().orEmpty()
                val candidateExe = if (n.startsWith("phoenix-")) dir.resolve("Discord.exe") else dir.resolve("app").resolve("Discord.exe")
                if (!fs.isRegularFile(candidateExe) || fs.hasReparsePoint(candidateExe)) continue
                val build = if (n.startsWith("phoenix-")) n.removePrefix("phoenix-") else (n + "/app")
                addHost(
                    id = "phoenix:${build.lowercase()}",
                    generation = DiscordGeneration.PHOENIX,
                    channel = DiscordChannel.OTHER,
                    build = build,
                    versionDir = dir,
                    exe = candidateExe,
                    evidence = "layout+exe",
                )
            }
        }

        // 3. IPC pipe names only.
        val pipeObs = try {
            pipes.observe()
        } catch (_: Throwable) {
            DiscordPipeObservation(emptyList(), complete = false)
        }
        if (!pipeObs.complete) partial("PIPE_OBSERVATION_INCOMPLETE")
        val pipeScan = DiscordPipeRules.parseAndSort(pipeObs.names)
        if (pipeScan.truncated) partial("PIPE_CAP_EXCEEDED")
        val pipeRows = pipeScan.indices.map { DiscordPipe(it) }

        // 4. Vencord inventory.
        val vencordData = roots.roamingAppData.resolve("Vencord")
        val vencordPatcher = vencordData.resolve("dist").resolve("patcher.js")
        val vencordSettings = vencordData.resolve("settings").resolve("settings.json")
        val hasVencordData = roamingRootOk && fs.exists(vencordData) &&
            (fs.exists(vencordPatcher) || fs.exists(vencordSettings) || fs.isDirectory(vencordData))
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
                footprint = opaqueDiscordToken("loader", vencordData.toAbsolutePath().normalize().toString()),
                dataId = "vencord",
                active = DiscordFact.UNKNOWN,
            )
            val text = if (checkDeadline()) null else readTextCapped(vencordSettings, MAX_CONFIG_BYTES) { code, target -> partial(code, target) }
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
                    partial("CONFIG_INVALID", opaqueDiscordToken("target", vencordSettings.toString()))
                }
            }
        }

        val checkoutCanonical: Path? = if (roamingRootOk && vencordCheckout != null && !checkDeadline()) {
            validateCheckoutDir(vencordCheckout) { expired() }
        } else {
            null
        }
        val checkoutValid = checkoutCanonical != null
        if (hasVencordData && vencordCheckout == null) {
            vencordPluginState = when (vencordEnabled) {
                DiscordFact.YES -> DiscordPluginState.INSTALLED
                DiscordFact.NO -> DiscordPluginState.DISABLED
                else -> DiscordPluginState.UNKNOWN
            }
        }
        if (vencordCheckout != null) {
            if (checkoutCanonical != null) {
                val target = checkoutCanonical.resolve("src").resolve("userplugins").resolve("xmusicOnlyPresence")
                val targetCheck = DiscordPathSafety.validateChild(target, checkoutCanonical, fs)
                val staged = targetCheck.ok &&
                    fs.isRegularFile(target.resolve("index.ts")) && fs.isRegularFile(target.resolve("policy.js")) &&
                    !fs.hasReparsePoint(target.resolve("index.ts")) && !fs.hasReparsePoint(target.resolve("policy.js"))
                val renderer = checkoutCanonical.resolve("dist").resolve("renderer.js")
                val rendererSize = fs.size(renderer)
                if (rendererSize != null && rendererSize > MAX_RENDERER_BYTES) {
                    partial("CONFIG_CAP_EXCEEDED", opaqueDiscordToken("target", renderer.toString()))
                }
                val built = rendererContains(renderer, checkoutCanonical, "XMusicOnlyPresence") { expired() }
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
                        footprint = opaqueDiscordToken("loader", checkoutCanonical.toString()),
                        dataId = "vencord-source",
                        active = DiscordFact.UNKNOWN,
                    )
                }
            } else {
                issues += DiscordIssue("VENCORD_CHECKOUT_INVALID", targetId = opaqueDiscordToken("target", vencordCheckout.toString()))
            }
        }
        if (hasVencordData || checkoutValid) {
            val vencordLoader = loaders.firstOrNull { it.kind == "VENCORD" }
            val electronHosts = hosts.filter { it.generation == DiscordGeneration.ELECTRON }
            val targets: List<DiscordHost?> = when {
                electronHosts.isEmpty() -> listOf(null)
                electronHosts.size == 1 && electronHosts[0].verified && electronHosts[0].running == DiscordFact.YES -> listOf(electronHosts[0])
                else -> listOf(null)
            }
            val coverage: DiscordFilterCoverage
            val compat: String
            val reason: String?
            when {
                checkoutValid && vencordPluginState in setOf(
                    DiscordPluginState.INSTALLED, DiscordPluginState.DISABLED, DiscordPluginState.SOURCE_STAGED,
                ) -> {
                    compat = "SOURCE_BUILD_STAGED"
                    coverage = DiscordFilterCoverage.UNVERIFIED
                    reason = "HOOK_UNVERIFIED"
                }
                vencordCheckout != null && !checkoutValid -> {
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
                    val loaderId = if (checkoutValid && vencordLoader.id == "vencord:data" && loaders.any { it.id == "vencord:source" }) {
                        "vencord:source"
                    } else {
                        vencordLoader.id
                    }
                    bindings += DiscordBinding(
                        hostId = host?.id,
                        loaderId = loaderId,
                        targetId = loaderId,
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
        val hasPhoecord = roamingRootOk && (fs.exists(phoecordCli) || fs.exists(phoeData))
        if (hasPhoecord && !checkDeadline()) {
            val configText = readTextCapped(phoeConfig, MAX_CONFIG_BYTES) { code, target -> partial(code, target) }
            val summary = if (configText != null) PhoeCordToml.inspect(configText) else PhoeCordToml.Summary()
            if (summary.unsupported) issues += DiscordIssue("CONFIG_UNSUPPORTED_TOML", targetId = "phoecord")
            val hasToml = fs.exists(phoePluginDir.resolve("plugin.toml"))
            val hasWasm = fs.exists(phoePluginDir.resolve("plugin.wasm"))
            val pluginState = when {
                !fs.exists(phoePluginDir) -> DiscordPluginState.ABSENT
                hasToml && hasWasm -> DiscordPluginState.LEGACY
                else -> DiscordPluginState.FOREIGN
            }
            val inOff = PhoeCordToml.PLUGIN_ID in summary.pluginsOff
            val enabled = when {
                summary.unsupported -> DiscordFact.UNKNOWN
                inOff -> DiscordFact.NO
                pluginState == DiscordPluginState.ABSENT -> DiscordFact.NO
                summary.hasPluginTable && summary.enabledInTable == true -> DiscordFact.YES
                summary.hasPluginTable && summary.enabledInTable == false -> DiscordFact.NO
                summary.hasPluginTable -> DiscordFact.UNKNOWN
                else -> DiscordFact.UNKNOWN
            }
            val loaderId = "phoecord:data"
            loaders += DiscordLoader(
                id = loaderId,
                kind = "PHOECORD",
                build = "existing",
                footprint = opaqueDiscordToken("loader", phoeData.toAbsolutePath().normalize().toString()),
                dataId = "phoecord",
                active = DiscordFact.UNKNOWN,
            )
            val phoenixHosts = hosts.filter { it.generation == DiscordGeneration.PHOENIX }
            val targets: List<DiscordHost?> = when {
                phoenixHosts.isEmpty() -> listOf(null)
                phoenixHosts.size == 1 && phoenixHosts[0].verified && phoenixHosts[0].running == DiscordFact.YES -> listOf(phoenixHosts[0])
                else -> listOf(null)
            }
            for (host in targets) {
                bindings += DiscordBinding(
                    hostId = host?.id,
                    loaderId = loaderId,
                    targetId = loaderId,
                    compatibility = "PHOENIX_PHOECORD",
                    plugin = pluginState,
                    enabled = enabled,
                    loaded = DiscordFact.UNKNOWN,
                    coverage = DiscordFilterCoverage.UNSUPPORTED,
                    reason = "NO_LOCAL_HOOK",
                )
            }
            // Classic Electron + PhoeCord is inventory only; network transport alone does not qualify.
            val electronHosts = hosts.filter { it.generation == DiscordGeneration.ELECTRON }
            val classicTargets: List<DiscordHost?> = when {
                electronHosts.isEmpty() -> emptyList()
                electronHosts.size == 1 && electronHosts[0].verified && electronHosts[0].running == DiscordFact.YES -> listOf(electronHosts[0])
                else -> listOf(null)
            }
            for (host in classicTargets) {
                bindings += DiscordBinding(
                    hostId = host?.id,
                    loaderId = loaderId,
                    targetId = loaderId,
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
            it.hostId != null &&
                it.enabled == DiscordFact.YES &&
                it.plugin in setOf(DiscordPluginState.INSTALLED, DiscordPluginState.LEGACY)
        }
        val byHost = enabledBindings.groupBy { it.hostId }
        for ((hostId, rows) in byHost) {
            if (hostId != null && rows.map { it.loaderId }.distinct().size > 1) {
                issues += DiscordIssue("OVERLAPPING_FILTERS", targetId = hostId)
            }
        }

        checkDeadline()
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
            onPartial("CONFIG_CAP_EXCEEDED", opaqueDiscordToken("target", path.toString()))
            return null
        }
        return try {
            fs.readTextBounded(path, maxBytes)
        } catch (_: Throwable) {
            onPartial("READ_FAILED", opaqueDiscordToken("target", path.toString()))
            null
        }
    }

    private fun validateCheckoutDir(root: Path, expired: () -> Boolean): Path? {
        if (expired()) return null
        val check = DiscordPathSafety.validateDirectory(root, listOf(roots.profileDir), fs)
        if (!check.ok) return null
        val canonical = check.canonical ?: return null
        fun child(name: String): Path? {
            if (expired()) return null
            val child = canonical.resolve(name)
            val childCheck = DiscordPathSafety.validateChild(child, canonical, fs)
            if (!childCheck.ok) return null
            return childCheck.canonical
        }
        val pkg = child("package.json") ?: return null
        if (!fs.isRegularFile(pkg) || fs.hasReparsePoint(pkg)) return null
        val text = fs.readTextBounded(pkg, MAX_BOOTSTRAP_BYTES) ?: return null
        val name = try {
            (Json.parseToJsonElement(text).jsonObject["name"] as? JsonPrimitive)?.content
        } catch (_: Throwable) {
            null
        }
        if (name != "vencord") return null
        val lock = child("pnpm-lock.yaml") ?: return null
        if (!fs.isRegularFile(lock) || fs.hasReparsePoint(lock)) return null
        val srcPlugins = canonical.resolve("src").resolve("plugins")
        val srcCheck = if (expired()) null else DiscordPathSafety.validateChild(srcPlugins, canonical, fs)
        if (srcCheck == null || !srcCheck.ok || !fs.isDirectory(srcPlugins)) return null
        val buildScripts = canonical.resolve("scripts").resolve("build")
        val buildCheck = if (expired()) null else DiscordPathSafety.validateChild(buildScripts, canonical, fs)
        if (buildCheck == null || !buildCheck.ok || !fs.isDirectory(buildScripts)) return null
        return canonical
    }

    private fun rendererContains(renderer: Path, checkoutRoot: Path, needle: String, expired: () -> Boolean): Boolean {
        if (expired()) return false
        val childCheck = DiscordPathSafety.validateChild(renderer, checkoutRoot, fs)
        if (!childCheck.ok) return false
        if (!fs.isRegularFile(renderer) || fs.hasReparsePoint(renderer)) return false
        val size = fs.size(renderer) ?: return false
        if (size <= 0 || size > 64L * 1024 * 1024) return false
        val text = fs.readTextBounded(renderer, MAX_RENDERER_BYTES) ?: return false
        if (expired()) return false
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
            _state.value = _state.value.copy(inventory = sanitizeDiscordInventory(inv), scanning = false)
            _state.value.inventory!!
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
