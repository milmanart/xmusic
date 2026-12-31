package win.milmanart.xmusic.app

import win.milmanart.xmusic.personalization.PersonalizationStore

/**
 * Optional ownership-aware erase capability for durable stores. [eraseAllIfOwned] must check the guard inside the
 * store lock immediately before committing the transaction; returning null means ownership was lost and no mutation
 * was committed.
 */
interface EraseGuardedPersonalizationStore {
    fun eraseAllIfOwned(guard: () -> Boolean): Long?
}

/** Thrown when ownership is lost during a guarded local history erase so the coordinator does not reset its state. */
internal class EraseOwnershipLostException : RuntimeException()

/**
 * Android-side delegating store used by [win.milmanart.xmusic.personalization.HomeSessionCoordinator]. The
 * copy-mode coordinator stays byte-identical to upstream and calls `eraseAll()`; this wrapper carries the accepted
 * session ownership guard into the durable erase transaction and aborts without mutating or resetting state when the
 * originating owner is no longer current.
 */
internal class OwnershipGuardedPersonalizationStore(
    private val delegate: PersonalizationStore,
) : PersonalizationStore by delegate {
    private val activeGuard = ThreadLocal<(() -> Boolean)?>()

    fun <T> withOwnershipGuard(guard: () -> Boolean, block: () -> T): T {
        val previous = activeGuard.get()
        activeGuard.set(guard)
        try {
            return block()
        } finally {
            if (previous == null) activeGuard.remove() else activeGuard.set(previous)
        }
    }

    override fun eraseAll(): Long {
        val guard = activeGuard.get()
        if (guard == null) return delegate.eraseAll()
        if (!guard()) throw EraseOwnershipLostException()
        val guarded = delegate as? EraseGuardedPersonalizationStore
        if (guarded != null) {
            return guarded.eraseAllIfOwned(guard) ?: throw EraseOwnershipLostException()
        }
        val result = delegate.eraseAll()
        if (!guard()) throw EraseOwnershipLostException()
        return result
    }
}
