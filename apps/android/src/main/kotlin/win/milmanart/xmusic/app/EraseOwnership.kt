package win.milmanart.xmusic.app

import win.milmanart.xmusic.personalization.PersonalizationStore

/**
 * Outcome of a history erase evaluated inside the durable store lock. The store distinguishes an exact owned erase
 * (which may create a pending server clear for that exact owner) from a local-only erase of untrusted/unowned history
 * (which must never schedule a server clear) and from a rejected erase that must leave another owner's data untouched.
 */
sealed class EraseOutcome {
    abstract val generation: Long

    /** Nothing was mutated because the lifecycle guard or durable ownership validation failed. */
    data class Preserved(override val generation: Long) : EraseOutcome()

    /** Local history was erased, but no trusted owners matched; no server pending clear was created. */
    data class LocalOnly(override val generation: Long) : EraseOutcome()

    /** Owned history was erased and a pending server clear was recorded for exactly this owner. */
    data class Owned(
        override val generation: Long,
        val pendingClearEpoch: Long,
        val ownerAccountId: String,
        val ownerBrokerOwnerId: String,
    ) : EraseOutcome()
}

/**
 * Optional ownership-aware erase capability for durable stores. [eraseAllForOwner] must validate the lifecycle
 * guard and durable account/broker ownership inside the store lock and transaction; returning [EraseOutcome.Preserved]
 * means ownership validation failed and no mutation was committed.
 */
interface EraseGuardedPersonalizationStore {
    fun eraseAllForOwner(
        guard: () -> Boolean,
        ownerAccountId: String?,
        ownerBrokerOwnerId: String?,
    ): EraseOutcome = eraseAllForOwner(guard, ownerAccountId, ownerBrokerOwnerId, false)

    fun eraseAllForOwner(
        guard: () -> Boolean,
        ownerAccountId: String?,
        ownerBrokerOwnerId: String?,
        ownerLinked: Boolean,
    ): EraseOutcome = eraseAllForOwner(guard, ownerAccountId, ownerBrokerOwnerId)
}

/** Stable owner identity captured at erase acceptance, even while a linked account is offline without a live ticket. */
internal data class CapturedEraseIdentity(
    val accountId: String?,
    val brokerOwnerId: String?,
    val linked: Boolean,
) {
    companion object {
        val UNOWNED = CapturedEraseIdentity(null, null, linked = false)
    }
}

/**
 * Captures the accepted erase identity from either the live session ticket or the linked Connect UI/binding.
 * A linked-but-offline account keeps its stable account ID and endpoint-derived broker identity; genuinely
 * signed-out/unlinked history remains unowned/local-only.
 */
internal fun capturedHistoryEraseIdentity(
    linked: Boolean,
    uiAccountId: String?,
    endpointId: String?,
    endpointUrl: String?,
    liveAccountId: String? = null,
    liveBrokerOwnerId: String? = null,
): CapturedEraseIdentity {
    if (!liveAccountId.isNullOrBlank() && !liveBrokerOwnerId.isNullOrBlank()) {
        return CapturedEraseIdentity(liveAccountId, liveBrokerOwnerId, linked = true)
    }
    if (!linked) return CapturedEraseIdentity.UNOWNED
    val account = uiAccountId?.trim()?.takeIf { it.isNotEmpty() }
    return CapturedEraseIdentity(
        accountId = account,
        brokerOwnerId = encodeBrokerOwnerId(endpointId, endpointUrl),
        linked = true,
    )
}

/** Thrown when ownership is lost during a guarded local history erase so the coordinator does not reset its state. */
internal class EraseOwnershipLostException : RuntimeException()

/**
 * Android-side delegating store used by [win.milmanart.xmusic.personalization.HomeSessionCoordinator]. The
 * copy-mode coordinator stays byte-identical to upstream and calls `eraseAll()`; this wrapper carries the accepted
 * session ownership guard into the durable erase transaction and aborts without mutating or resetting state when the
 * originating owner is no longer current or does not own the durable history.
 */
internal class OwnershipGuardedPersonalizationStore(
    private val delegate: PersonalizationStore,
) : PersonalizationStore by delegate {
    internal class EraseScope(
        val guard: () -> Boolean,
        val ownerAccountId: String?,
        val ownerBrokerOwnerId: String?,
        val ownerLinked: Boolean = false,
    ) {
        var outcome: EraseOutcome? = null
    }

    private val activeScope = ThreadLocal<EraseScope?>()

    fun <T> withOwnershipGuard(scope: EraseScope, block: () -> T): T {
        val previous = activeScope.get()
        activeScope.set(scope)
        try {
            return block()
        } finally {
            if (previous == null) activeScope.remove() else activeScope.set(previous)
        }
    }

    fun <T> withOwnershipGuard(guard: () -> Boolean, block: () -> T): T =
        withOwnershipGuard(EraseScope(guard, null, null), block)

    override fun eraseAll(): Long {
        val scope = activeScope.get() ?: return delegate.eraseAll()
        if (!scope.guard()) {
            scope.outcome = EraseOutcome.Preserved(runCatching { delegate.dataGeneration() }.getOrDefault(0L))
            throw EraseOwnershipLostException()
        }
        val guarded = delegate as? EraseGuardedPersonalizationStore
        val outcome = if (guarded != null) {
            guarded.eraseAllForOwner(scope.guard, scope.ownerAccountId, scope.ownerBrokerOwnerId, scope.ownerLinked)
        } else {
            val generation = delegate.eraseAll()
            if (scope.guard()) {
                EraseOutcome.LocalOnly(generation)
            } else {
                EraseOutcome.Preserved(runCatching { delegate.dataGeneration() }.getOrDefault(generation))
            }
        }
        scope.outcome = outcome
        if (outcome is EraseOutcome.Preserved) throw EraseOwnershipLostException()
        return outcome.generation
    }
}
