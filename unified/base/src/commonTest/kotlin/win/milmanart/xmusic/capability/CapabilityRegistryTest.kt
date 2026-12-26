package win.milmanart.xmusic.capability

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.launch
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.platformLocked
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class CapabilityRegistryTest {

    @Test
    fun missingKeyReadsAsUnknown() {
        val registry = CapabilityRegistry()
        for (key in FeatureKey.entries) {
            assertEquals(FeatureState.Unknown, registry.get(key), "initial $key")
            assertEquals(FeatureState.Unknown, registry.snapshot.value[key], "snapshot $key")
        }
        assertEquals(0L, registry.snapshot.value.revision)
        assertFalse(registry.snapshot.value.contains(FeatureKey.FOCUS_NPU))
        assertFalse(registry.get(FeatureKey.FOCUS_NPU).isUsable)
    }

    @Test
    fun initialUnknownEntriesAreNormalizedAway() {
        val registry = CapabilityRegistry(
            mapOf(
                FeatureKey.EQUALIZER to FeatureState.Unknown,
                FeatureKey.UPDATES to FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED, "not built yet"),
            )
        )
        assertFalse(registry.snapshot.value.contains(FeatureKey.EQUALIZER))
        assertEquals(FeatureState.Unknown, registry.get(FeatureKey.EQUALIZER))
        assertIs<FeatureState.Unavailable>(registry.get(FeatureKey.UPDATES))
        assertEquals(setOf(FeatureKey.UPDATES), registry.snapshot.value.knownKeys)
    }

    @Test
    fun stateTransitionsIncrementRevisionAndPublishSnapshot() {
        val registry = CapabilityRegistry()
        val key = FeatureKey.FOCUS_NPU

        assertTrue(registry.set(key, FeatureState.Probing))
        assertEquals(FeatureState.Probing, registry.get(key))
        assertEquals(1L, registry.snapshot.value.revision)

        assertTrue(registry.set(key, FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING, "No NPU", "Details")))
        assertEquals(
            FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING, "No NPU", "Details"),
            registry.snapshot.value[key],
        )
        assertEquals(2L, registry.snapshot.value.revision)

        val consent = FeatureState.NeedsConsent("Download 85 MB Focus pack", actionLabel = "Download")
        assertTrue(registry.set(key, consent))
        assertTrue(registry.get(key).requiresConsent)
        assertEquals(consent, registry.snapshot.value[key])
        assertEquals(ReasonCode.CONSENT_REQUIRED, registry.get(key).reasonCodeOrNull)

        assertTrue(registry.set(key, FeatureState.Ready("NPU (QNN)")))
        assertEquals("NPU (QNN)", (registry.get(key) as FeatureState.Ready).detail)
        assertTrue(registry.get(key).isUsable)
        assertTrue(registry.get(key).isReady)

        assertTrue(registry.set(key, FeatureState.Degraded(ReasonCode.SLOW_DEVICE, "Slow", "CPU XNNPACK")))
        val degraded = assertIs<FeatureState.Degraded>(registry.get(key))
        assertEquals("CPU XNNPACK", degraded.fallbackDetail)
        assertTrue(degraded.isUsable)
        assertFalse(degraded.isReady)
        assertEquals(5L, registry.snapshot.value.revision)
    }

    @Test
    fun settingSameStateIsNoOp() {
        val registry = CapabilityRegistry()
        val events = mutableListOf<FeatureKey>()
        val sub = registry.addListener { key, _, _ -> events.add(key) }
        val ready = FeatureState.Ready("xcore")

        assertTrue(registry.set(FeatureKey.AUDIO_ENGINE, ready))
        assertEquals(1L, registry.snapshot.value.revision)
        assertFalse(registry.set(FeatureKey.AUDIO_ENGINE, FeatureState.Ready("xcore")))
        assertEquals(1L, registry.snapshot.value.revision)
        assertEquals(listOf(FeatureKey.AUDIO_ENGINE), events)

        assertFalse(registry.set(FeatureKey.AUDIO_ENGINE, ready))
        // Setting Unknown on a missing key is also a no-op.
        assertFalse(registry.set(FeatureKey.MEDIA_SESSION, FeatureState.Unknown))
        assertEquals(1L, registry.snapshot.value.revision)
        sub.cancel()
    }

    @Test
    fun settingUnknownRemovesKeyButStillReadsUnknown() {
        val registry = CapabilityRegistry()
        registry.set(FeatureKey.TRACK_VIDEO, FeatureState.Unavailable(ReasonCode.PLATFORM_UNSUPPORTED, "no video"))
        assertTrue(registry.snapshot.value.contains(FeatureKey.TRACK_VIDEO))
        assertTrue(registry.set(FeatureKey.TRACK_VIDEO, FeatureState.Unknown))
        assertFalse(registry.snapshot.value.contains(FeatureKey.TRACK_VIDEO))
        assertEquals(FeatureState.Unknown, registry.get(FeatureKey.TRACK_VIDEO))
        assertEquals(2L, registry.snapshot.value.revision)
    }

    @Test
    fun updateTransformsCurrentState() {
        val registry = CapabilityRegistry()
        registry.set(FeatureKey.SYSTEM_TRAY, FeatureState.Unavailable(ReasonCode.ADAPTER_NOT_WIRED, "tray not wired"))

        val seen = mutableListOf<FeatureState>()
        val changed = registry.update(FeatureKey.SYSTEM_TRAY) { old ->
            seen.add(old)
            FeatureState.Degraded(ReasonCode.ADAPTER_NOT_WIRED, "partial", "window close exits")
        }
        assertTrue(changed)
        assertEquals(1, seen.size)
        assertIs<FeatureState.Unavailable>(seen.single())
        assertIs<FeatureState.Degraded>(registry.get(FeatureKey.SYSTEM_TRAY))

        // Updating a missing key sees Unknown.
        val changedMissing = registry.update(FeatureKey.WIDGETS) { old ->
            seen.add(old)
            old // no change
        }
        assertFalse(changedMissing)
        assertEquals(FeatureState.Unknown, seen.last())
        assertEquals(2L, registry.snapshot.value.revision)

        // Returning Unknown removes the key.
        assertTrue(registry.update(FeatureKey.SYSTEM_TRAY) { FeatureState.Unknown })
        assertFalse(registry.snapshot.value.contains(FeatureKey.SYSTEM_TRAY))
    }

    @Test
    fun setAllIsAtomicSingleRevision() {
        val registry = CapabilityRegistry()
        val events = mutableListOf<Triple<FeatureKey, FeatureState, Long>>()
        val sub = registry.addListener { key, state, snap -> events.add(Triple(key, state, snap.revision)) }

        val batch = mapOf(
            FeatureKey.AUDIO_ENGINE to FeatureState.Ready("xcore"),
            FeatureKey.EQUALIZER to FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED, "no DSP"),
            FeatureKey.SYSTEM_TRAY to FeatureState.Ready(),
        )
        assertTrue(registry.setAll(batch))
        assertEquals(1L, registry.snapshot.value.revision)
        assertEquals(3, events.size)
        assertEquals(setOf(FeatureKey.AUDIO_ENGINE, FeatureKey.EQUALIZER, FeatureKey.SYSTEM_TRAY), events.map { it.first }.toSet())
        assertTrue(events.all { it.third == 1L })
        // Listener sees the final snapshot containing every batched change.
        val listenerSnapshots = mutableListOf<CapabilitySnapshot>()
        val sub2 = registry.addListener { _, _, snap -> listenerSnapshots.add(snap) }
        assertEquals(2, registry.listenerCount())

        // Partially overlapping batch: only changed keys trigger a revision, snapshot stays atomic.
        assertTrue(
            registry.setAll(
                mapOf(
                    FeatureKey.AUDIO_ENGINE to FeatureState.Ready("xcore"), // same -> no change
                    FeatureKey.EQUALIZER to FeatureState.Probing,           // changed
                )
            )
        )
        assertEquals(2L, registry.snapshot.value.revision)
        assertEquals(1, listenerSnapshots.size)
        assertEquals(2L, listenerSnapshots.single().revision)
        assertEquals(FeatureState.Probing, listenerSnapshots.single()[FeatureKey.EQUALIZER])
        assertEquals(FeatureState.Ready("xcore"), listenerSnapshots.single()[FeatureKey.AUDIO_ENGINE])

        // All-no-op batch does nothing.
        assertFalse(registry.setAll(mapOf(FeatureKey.EQUALIZER to FeatureState.Probing, FeatureKey.SYSTEM_TRAY to FeatureState.Ready())))
        assertEquals(2L, registry.snapshot.value.revision)
        assertEquals(1, listenerSnapshots.size)

        sub.cancel()
        sub2.cancel()
    }

    @Test
    fun listenersReceiveUpdatesAndCancellationStopsThem() {
        val registry = CapabilityRegistry()
        val receivedA = mutableListOf<Pair<FeatureKey, FeatureState>>()
        val receivedSnapshots = mutableListOf<CapabilitySnapshot>()
        val subA = registry.addListener { key, state, snap ->
            receivedA.add(key to state)
            receivedSnapshots.add(snap)
        }
        var bCalls = 0
        val subB = registry.addListener { _, _, _ -> bCalls++ }
        assertEquals(2, registry.listenerCount())

        registry.set(FeatureKey.CONNECT_SYNC, FeatureState.Unavailable(ReasonCode.SERVICE_UNAVAILABLE, "broker off"))
        assertEquals(1, receivedA.size)
        assertEquals(FeatureKey.CONNECT_SYNC, receivedA.single().first)
        assertEquals(1, bCalls)
        assertEquals(registry.snapshot.value, receivedSnapshots.single())
        assertEquals(1L, receivedSnapshots.single().revision)

        subA.cancel()
        subA.cancel() // idempotent
        assertEquals(1, registry.listenerCount())
        registry.set(FeatureKey.CONNECT_SYNC, FeatureState.Ready("connected"))
        assertEquals(1, receivedA.size)
        assertEquals(2, bCalls)
        subB.cancel()
        assertEquals(0, registry.listenerCount())
    }

    @Test
    fun throwingListenerDoesNotBreakOtherListenersOrUpdate() {
        val registry = CapabilityRegistry()
        val good = mutableListOf<FeatureState>()
        registry.addListener { _, _, _ -> error("boom") }
        registry.addListener { _, state, _ -> good.add(state) }

        assertTrue(registry.set(FeatureKey.MEDIA_SESSION, FeatureState.Ready("SMTC")))
        assertEquals(listOf<FeatureState>(FeatureState.Ready("SMTC")), good)
        assertEquals(FeatureState.Ready("SMTC"), registry.get(FeatureKey.MEDIA_SESSION))
    }

    @Test
    fun listenerMayReenterRegistrySafely() {
        val registry = CapabilityRegistry()
        val followUp = mutableListOf<FeatureState>()
        registry.addListener { key, state, _ ->
            if (key == FeatureKey.FOCUS_LOCAL && state is FeatureState.NeedsConsent) {
                registry.set(FeatureKey.FOCUS_NPU, FeatureState.NeedsConsent(state.summary))
            } else if (key == FeatureKey.FOCUS_NPU) {
                followUp.add(state)
            }
        }
        // Listener snapshot for a reentrant call must contain the reentrant change when it runs.
        registry.set(FeatureKey.FOCUS_LOCAL, FeatureState.NeedsConsent("85 MB"))
        assertEquals(listOf<FeatureState>(FeatureState.NeedsConsent("85 MB")), followUp)
        assertIs<FeatureState.NeedsConsent>(registry.get(FeatureKey.FOCUS_NPU))
        assertEquals(2L, registry.snapshot.value.revision)
    }

    @Test
    fun resetClearsAllCapabilitiesAndNotifies() {
        val registry = CapabilityRegistry()
        registry.setAll(
            mapOf(
                FeatureKey.AUDIO_ENGINE to FeatureState.Ready("xcore"),
                FeatureKey.GLOBAL_HOTKEYS to FeatureState.Unavailable(ReasonCode.ADAPTER_NOT_WIRED),
            )
        )
        val notified = mutableListOf<FeatureKey>()
        val revisions = mutableListOf<Long>()
        registry.addListener { key, _, snap ->
            notified.add(key)
            revisions.add(snap.revision)
        }
        assertTrue(registry.reset())
        assertEquals(setOf(FeatureKey.AUDIO_ENGINE, FeatureKey.GLOBAL_HOTKEYS), notified.toSet())
        assertEquals(listOf(2L, 2L), revisions)
        assertTrue(registry.snapshot.value.states.isEmpty())
        assertEquals(2L, registry.snapshot.value.revision)
        assertFalse(registry.reset())
        assertEquals(2L, registry.snapshot.value.revision)
    }

    @Test
    fun stateHelpersAreConsistent() {
        val states: List<FeatureState> = listOf(
            FeatureState.Unknown,
            FeatureState.Probing,
            FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED),
            FeatureState.NeedsConsent("offer"),
            FeatureState.Ready("detail"),
            FeatureState.Degraded(ReasonCode.SLOW_DEVICE, "slow", "cpu"),
        )
        assertEquals(listOf(false, false, false, false, true, true), states.map { it.isUsable })
        assertEquals(listOf(false, false, false, false, true, false), states.map { it.isReady })
        assertEquals(listOf(false, false, false, true, false, false), states.map { it.requiresConsent })
        assertEquals(
            listOf(null, null, ReasonCode.NOT_IMPLEMENTED, ReasonCode.CONSENT_REQUIRED, null, ReasonCode.SLOW_DEVICE),
            states.map { it.reasonCodeOrNull },
        )
        assertEquals("hardware_missing", ReasonCode.HARDWARE_MISSING.value)
        assertEquals("hardware_missing", ReasonCode.HARDWARE_MISSING.toString())
    }

    @Test
    fun concurrentUpdatesRemainConsistent() {
        val registry = CapabilityRegistry()
        val keys = FeatureKey.entries
        val iterations = 40
        val errorLock = Any()
        val errors = mutableListOf<Throwable>()
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val jobs = keys.map { key ->
            scope.launch {
                try {
                    for (i in 0 until iterations) {
                        registry.set(key, FeatureState.Ready("v$i"))
                        registry.set(key, FeatureState.Degraded(ReasonCode.SLOW_DEVICE, "m$i", "f$i"))
                        registry.set(key, FeatureState.Unavailable(ReasonCode.BENCHMARK_PENDING, "p$i"))
                    }
                } catch (t: Throwable) {
                    platformLocked(errorLock) { errors.add(t) }
                }
            }
        }
        val deadline = Platform.nowMs() + 15_000
        while (jobs.any { !it.isCompleted } && Platform.nowMs() < deadline) {
            // Busy wait on the test thread; coroutines run on Dispatchers.Default worker threads.
        }
        assertTrue(jobs.all { it.isCompleted }, "concurrent updates did not finish in time")
        assertTrue(platformLocked(errorLock) { errors.isEmpty() }, "errors: ${errors.map { it.message }}")

        assertEquals(keys.size.toLong() * iterations * 3, registry.snapshot.value.revision)
        for (key in keys) {
            val expected = FeatureState.Unavailable(ReasonCode.BENCHMARK_PENDING, "p${iterations - 1}")
            assertEquals(expected, registry.get(key), "final state of $key")
            assertEquals(expected, registry.snapshot.value[key], "snapshot state of $key")
        }
    }

    @Test
    fun concurrentConflatedListenersAndUpdatesStayOrdered() {
        val registry = CapabilityRegistry()
        val lock = Any()
        val snapshots = mutableListOf<CapabilitySnapshot>()
        registry.addListener { _, _, snap -> platformLocked(lock) { snapshots.add(snap) } }
        val key = FeatureKey.FOCUS_NPU
        val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
        val jobs = (0 until 8).map { worker ->
            scope.launch {
                repeat(25) { i ->
                    registry.set(key, FeatureState.Ready("w$worker-$i"))
                }
            }
        }
        val deadline = Platform.nowMs() + 15_000
        while (jobs.any { !it.isCompleted } && Platform.nowMs() < deadline) {
        }
        assertTrue(jobs.all { it.isCompleted })
        val copy = platformLocked(lock) { snapshots.toList() }
        assertEquals(200, copy.size)
        // Revisions strictly increase and each listener snapshot is the value published at that moment.
        assertEquals((1L..200L).toList(), copy.map { it.revision })
        assertEquals(copy.last(), registry.snapshot.value)
    }
}
