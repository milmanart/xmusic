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
    val installPath: String,
    val running: DiscordFact,
    val evidence: String,
)

data class DiscordLoader(
    val id: String,
    val kind: String,
    val build: String?,
    val footprint: String,
    val dataId: String?,
    val active: DiscordFact,
)

data class DiscordBinding(
    val hostId: String?,
    val loaderId: String,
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
