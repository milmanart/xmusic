package win.milmanart.xmusic.capability

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import win.milmanart.xmusic.platformLocked

/**
 * Immutable snapshot of all known capabilities.
 *
 * A missing key reads as [FeatureState.Unknown]. The snapshot is a value type: compare snapshots
 * by [revision] (monotonic per registry) or by content; `states` never stores [FeatureState.Unknown]
 * entries (they are normalized to absent keys).
 *
 * @property states feature states keyed by [FeatureKey]; never contains [FeatureState.Unknown].
 * @property revision monotonically increasing change counter, starting at `0`.
 */
data class CapabilitySnapshot(
    val states: Map<FeatureKey, FeatureState> = emptyMap(),
    val revision: Long = 0L,
) {
    /** Returns the state of [key], or [FeatureState.Unknown] when the key was never set. */
    operator fun get(key: FeatureKey): FeatureState = states[key] ?: FeatureState.Unknown

    /** Alias of [get] for callers that prefer a named method. */
    fun stateOf(key: FeatureKey): FeatureState = get(key)

    /** True when [key] has an explicit non-Unknown state. */
    fun contains(key: FeatureKey): Boolean = states.containsKey(key)

    /** Keys that currently have an explicit non-Unknown state. */
    val knownKeys: Set<FeatureKey> get() = states.keys

    /** True when [key] is [FeatureState.Ready] or [FeatureState.Degraded]. */
    fun isUsable(key: FeatureKey): Boolean = get(key).isUsable

    companion object {
        val EMPTY: CapabilitySnapshot = CapabilitySnapshot()
    }
}

/**
 * Callback invoked synchronously on a thread that changed the registry, after the new snapshot
 * has been published to [CapabilityRegistry.snapshot]. Listeners run outside the registry lock,
 * in registration order, and notifications are delivered in commit (revision) order. An exception
 * from one listener does not prevent other listeners from running and never breaks state updates.
 */
fun interface CapabilityListener {
    fun onCapabilityChanged(key: FeatureKey, state: FeatureState, snapshot: CapabilitySnapshot)
}

/** Handle returned by [CapabilityRegistry.addListener]; [cancel] is idempotent and thread-safe. */
interface CapabilitySubscription {
    fun cancel()
}

/**
 * Central, thread-safe capability registry shared by all modules.
 *
 * Typical usage:
 * - Platform bootstrap creates one registry, fills it with [setAll] or [set]/[update], and keeps
 *   the reference in its dependency graph.
 * - Compose UI observes `registry.snapshot` (e.g. `collectAsState()`), or collects
 *   `registry.observe(FeatureKey.FOCUS_NPU)`.
 * - Non-Compose consumers register a [CapabilityListener] (e.g. desktop tray/hotkeys integration).
 *
 * Guarantees:
 * - all reads/writes are thread-safe (state mutations and listener queue are serialized through
 *   `platformLocked`);
 * - a no-op write (`set(key, existingState)`) does not bump [CapabilitySnapshot.revision] and does
 *   not notify listeners or emit on [snapshot];
 * - [setAll] applies all changes atomically as one snapshot/revision and emits once;
 * - listeners run after the lock is released, so they may safely call back into the registry;
 * - listener notifications preserve commit order even under concurrent writers;
 * - setting [FeatureState.Unknown] removes the key (reading it still yields [FeatureState.Unknown]);
 * - there is no Android/JVM dependency in this file beyond coroutines-core [StateFlow].
 *
 * @param initial optional initial states; [FeatureState.Unknown] values are dropped.
 */
class CapabilityRegistry(initial: Map<FeatureKey, FeatureState> = emptyMap()) {
    private class PendingNotification(
        val changes: List<Pair<FeatureKey, FeatureState>>,
        val snapshot: CapabilitySnapshot,
    )

    private val lock = Any()
    private val _snapshot = MutableStateFlow(normalizeInitial(initial))
    private var nextSubscriptionId = 0L
    private val listeners = LinkedHashMap<Long, CapabilityListener>()
    private val pending = ArrayDeque<PendingNotification>()
    private var notifying = false

    /** Observable immutable snapshot; the current value is always [snapshot].value. */
    val snapshot: StateFlow<CapabilitySnapshot> = _snapshot.asStateFlow()

    /** Current state of [key]; missing keys read as [FeatureState.Unknown]. */
    fun get(key: FeatureKey): FeatureState = _snapshot.value[key]

    /**
     * Sets [key] to [state]. Returns `true` when the effective state changed, `false` for a no-op.
     */
    fun set(key: FeatureKey, state: FeatureState): Boolean = setAll(mapOf(key to state))

    /**
     * Atomically transforms the state of [key] with [transform]. The transform is invoked under the
     * registry lock with the current state ([FeatureState.Unknown] if missing) and must be pure and
     * non-blocking (do not call registry methods from it). Returns `true` when the state changed.
     */
    fun update(key: FeatureKey, transform: (FeatureState) -> FeatureState): Boolean {
        var changed = false
        platformLocked(lock) {
            val cur = _snapshot.value
            val old = cur[key]
            val next = transform(old)
            if (next == old) return@platformLocked
            val nextStates = LinkedHashMap<FeatureKey, FeatureState>(cur.states.size + 1)
            nextStates.putAll(cur.states)
            if (next is FeatureState.Unknown) nextStates.remove(key) else nextStates[key] = next
            val snap = CapabilitySnapshot(nextStates.toMap(), cur.revision + 1)
            _snapshot.value = snap
            pending.addLast(PendingNotification(listOf(key to next), snap))
            changed = true
        }
        if (changed) drainNotifications()
        return changed
    }

    /**
     * Applies all entries of [states] as one atomic change set: either every effective change is
     * published together under a single incremented revision (and listeners are notified once per
     * changed key with the same final snapshot), or nothing changes if all entries are no-ops.
     */
    fun setAll(states: Map<FeatureKey, FeatureState>): Boolean {
        if (states.isEmpty()) return false
        var changed = false
        platformLocked(lock) {
            val cur = _snapshot.value
            val nextStates = LinkedHashMap<FeatureKey, FeatureState>(cur.states.size + states.size)
            nextStates.putAll(cur.states)
            val diff = ArrayList<Pair<FeatureKey, FeatureState>>()
            for ((key, value) in states) {
                val old = cur[key]
                if (old == value) continue
                if (value is FeatureState.Unknown) nextStates.remove(key) else nextStates[key] = value
                diff.add(key to value)
            }
            if (diff.isEmpty()) return@platformLocked
            val snap = CapabilitySnapshot(nextStates.toMap(), cur.revision + 1)
            _snapshot.value = snap
            pending.addLast(PendingNotification(diff, snap))
            changed = true
        }
        if (changed) drainNotifications()
        return changed
    }

    /**
     * Resets every explicit state back to [FeatureState.Unknown]. Notifies listeners for each key
     * that was previously present with the final empty snapshot. Returns `true` if anything changed.
     */
    fun reset(): Boolean {
        var changed = false
        platformLocked(lock) {
            val cur = _snapshot.value
            if (cur.states.isEmpty()) return@platformLocked
            val removed = cur.states.keys.toList()
            val snap = CapabilitySnapshot(emptyMap(), cur.revision + 1)
            _snapshot.value = snap
            pending.addLast(PendingNotification(removed.map { it to FeatureState.Unknown }, snap))
            changed = true
        }
        if (changed) drainNotifications()
        return changed
    }

    /**
     * Flow of the state of one feature, distinct until changed. Starts with the current state
     * (possibly [FeatureState.Unknown]). Implemented on top of [snapshot] (StateFlow conflates).
     */
    fun observe(key: FeatureKey): Flow<FeatureState> =
        snapshot.map { it[key] }.distinctUntilChanged()

    /**
     * Registers [listener]. Returns a handle; call [CapabilitySubscription.cancel] to unregister.
     * The listener is not invoked for the current snapshot at registration time.
     */
    fun addListener(listener: CapabilityListener): CapabilitySubscription {
        val id = platformLocked(lock) {
            val assigned = nextSubscriptionId++
            listeners[assigned] = listener
            assigned
        }
        return object : CapabilitySubscription {
            override fun cancel() {
                platformLocked(lock) { listeners.remove(id) }
            }
        }
    }

    /** Number of currently registered listeners (diagnostics/tests). */
    fun listenerCount(): Int = platformLocked(lock) { listeners.size }

    /**
     * Drains queued listener notifications in commit order. Only one thread delivers at a time;
     * a listener that mutates the registry enqueues a follow-up notification that the active
     * drainer delivers after the current callback returns.
     */
    private fun drainNotifications() {
        val shouldDrain = platformLocked(lock) {
            if (notifying) false else {
                notifying = true
                true
            }
        }
        if (!shouldDrain) return
        while (true) {
            val next = platformLocked<PendingNotification?>(lock) {
                if (pending.isEmpty()) {
                    notifying = false
                    null
                } else {
                    pending.removeFirst()
                }
            } ?: return
            val listenerCopy = platformLocked(lock) { listeners.values.toList() }
            for ((key, state) in next.changes) {
                for (listener in listenerCopy) {
                    // A buggy listener must not corrupt registry state or starve other listeners.
                    try {
                        listener.onCapabilityChanged(key, state, next.snapshot)
                    } catch (_: Throwable) {
                        // Intentionally ignored: capability updates must stay reliable.
                    }
                }
            }
        }
    }

    private companion object {
        fun normalizeInitial(initial: Map<FeatureKey, FeatureState>): CapabilitySnapshot {
            if (initial.isEmpty()) return CapabilitySnapshot.EMPTY
            val map = LinkedHashMap<FeatureKey, FeatureState>(initial.size)
            for ((key, value) in initial) {
                if (value !is FeatureState.Unknown) map[key] = value
            }
            return if (map.isEmpty()) CapabilitySnapshot.EMPTY else CapabilitySnapshot(map.toMap(), 0L)
        }
    }
}
