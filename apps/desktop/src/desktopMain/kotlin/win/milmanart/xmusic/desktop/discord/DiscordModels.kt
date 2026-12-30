package win.milmanart.xmusic.desktop.discord

import kotlinx.coroutines.flow.StateFlow

enum class DiscordGeneration { ELECTRON, PHOENIX, UNKNOWN }

enum class DiscordChannel { STABLE, PTB, CANARY, OTHER }

enum class DiscordFact { YES, NO, UNKNOWN }

enum class DiscordPluginState { ABSENT, SOURCE_STAGED, INSTALLED, DISABLED, DRIFT, FOREIGN, LEGACY, UNKNOWN }

enum class DiscordFilterCoverage { UNVERIFIED, LOCAL_HOOK_READY, LEGACY_NETWORK_MODE, UNSUPPORTED, CONFLICT }

enum class DiscordCompleteness { COMPLETE, PARTIAL }

enum class DiscordRpcStatus {
    OFF, INVALID_ID, NO_PIPE, CHOOSE_PIPE, CONNECTING, CONNECTED, SENT, CLEARED,
    PEER_UNKNOWN, TIMEOUT, REJECTED,
}

data class DiscordIssue(val code: String, val severity: String = "warning", val targetId: String? = null)

data class DiscordHost(
    val id: String,
    val generation: DiscordGeneration,
    val channel: DiscordChannel,
    val build: String,
    /** Opaque internal locator token; never a raw filesystem path. */
    val installPath: String,
    val running: DiscordFact,
    val evidence: String,
    /** True only when local binary/process evidence verified this host; layout-only rows are candidates. */
    val verified: Boolean = false,
)

data class DiscordLoader(
    val id: String,
    val kind: String,
    val build: String?,
    /** Opaque internal locator token; never a raw filesystem path. */
    val footprint: String,
    val dataId: String?,
    val active: DiscordFact,
)

data class DiscordBinding(
    val hostId: String?,
    val loaderId: String,
    /** Opaque destination identity (not a raw filesystem path). */
    val targetId: String,
    val compatibility: String,
    val plugin: DiscordPluginState,
    val enabled: DiscordFact,
    val loaded: DiscordFact,
    val coverage: DiscordFilterCoverage,
    val reason: String? = null,
)

data class DiscordPipe(val index: Int)

data class DiscordInventory(
    val revision: Long,
    val checkedAtUtcMs: Long,
    val durationMs: Long,
    val completeness: DiscordCompleteness,
    val hosts: List<DiscordHost> = emptyList(),
    val loaders: List<DiscordLoader> = emptyList(),
    val bindings: List<DiscordBinding> = emptyList(),
    val pipes: List<DiscordPipe> = emptyList(),
    val issues: List<DiscordIssue> = emptyList(),
)

data class DiscordState(
    val inventory: DiscordInventory? = null,
    val scanning: Boolean = false,
    val rpcStatus: DiscordRpcStatus = DiscordRpcStatus.OFF,
    val lastError: String? = null,
)

/** Read-only inventory entry point; optional RPC/filter services stay independent of this contract. */
interface DiscordService {
    val state: StateFlow<DiscordState>
    suspend fun refresh(): DiscordInventory
    suspend fun close()
}

/** Monotonic-time-free wall clock for inventory staleness policy (callers also have mono in ports). */
fun DiscordInventory.isStale(nowMonoMs: Long, checkedMonoMs: Long, maxAgeMs: Long = 30_000L): Boolean =
    nowMonoMs - checkedMonoMs > maxAgeMs

private val OPAQUE_ID = Regex("^[A-Za-z0-9._:-]{1,160}$")

private fun isOpaqueSafe(raw: String): Boolean {
    if (!OPAQUE_ID.matches(raw)) return false
    if (raw.length >= 2 && raw[0].isLetter() && raw[1] == ':') return false
    return !raw.startsWith("\\") && !raw.startsWith("//")
}

internal fun opaqueDiscordToken(prefix: String, raw: String): String {
    if (isOpaqueSafe(raw)) return raw
    val digest = try {
        java.security.MessageDigest.getInstance("SHA-256")
            .digest(raw.toByteArray(Charsets.UTF_8))
            .take(12)
            .joinToString("") { "%02x".format(it) }
    } catch (_: Throwable) {
        "redacted"
    }
    return "$prefix:$digest"
}

/** Public boundary projection: raw filesystem locators never leave the private service. */
internal fun sanitizeDiscordInventory(inventory: DiscordInventory): DiscordInventory = inventory.copy(
    hosts = inventory.hosts.map { host ->
        val safeEvidence = if (host.evidence.any { it == '\\' || it == '/' || it == ':' }) {
            opaqueDiscordToken("evidence", host.evidence)
        } else {
            host.evidence
        }
        host.copy(
            installPath = if (host.installPath.isEmpty()) "" else opaqueDiscordToken("host", host.installPath),
            evidence = safeEvidence,
        )
    },
    loaders = inventory.loaders.map { loader ->
        loader.copy(footprint = if (loader.footprint.isEmpty()) "" else opaqueDiscordToken("loader", loader.footprint))
    },
    bindings = inventory.bindings.map { binding ->
        binding.copy(targetId = if (binding.targetId.isEmpty()) "" else opaqueDiscordToken("target", binding.targetId))
    },
    issues = inventory.issues.map { issue ->
        val target = issue.targetId
        if (target == null) issue else issue.copy(
            targetId = if (isOpaqueSafe(target)) target else opaqueDiscordToken("target", target),
        )
    },
)
