package win.milmanart.xmusic.desktop

import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CompletableDeferred
import kotlinx.coroutines.CoroutineDispatcher
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.NonCancellable
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import win.milmanart.xmusic.audio.AudioEngine
import win.milmanart.xmusic.audio.AudioOutputDevice
import win.milmanart.xmusic.audio.PlayState
import win.milmanart.xmusic.audio.dsp.EqPresets
import win.milmanart.xmusic.audio.dsp.EqProfile
import win.milmanart.xmusic.audio.dsp.formatGains
import win.milmanart.xmusic.audio.dsp.parseGains
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.tr
import win.milmanart.xmusic.xlog

/** Immutable state published by [DesktopAudioSettings] for the settings UI and capability registry. */
internal data class DesktopAudioState(
    val outputDevices: List<AudioOutputDevice> = emptyList(),
    val selectedOutputDeviceId: String? = null,
    val deviceBusy: Boolean = false,
    val deviceNotice: String? = null,
    val eqProfile: EqProfile = EqProfile(),
    val eqState: FeatureState = FeatureState.Probing,
    val eqNotice: String? = null,
)

/**
 * Serialized owner of desktop output-device selection and the 10-band equalizer (P6.3 / P8).
 *
 * One worker coroutine owns every engine call, FIR design, preferences write and device enumeration, so nothing
 * runs on the EDT and operations never interleave. Every user EQ edit carries a sequence number; stale results
 * after a rapid switch are dropped before they can be published or persisted, and the pending 120 ms drag draft is
 * always flushed on [closeAndDrain].
 */
internal class DesktopAudioSettings(
    private val engine: AudioEngine,
    private val prefs: FilePrefs,
    private val scope: CoroutineScope,
    private val engineFailure: Throwable? = null,
    private val enumerateDevices: Boolean = true,
    private val debounceMs: Long = 120L,
    ioDispatcher: CoroutineDispatcher = Dispatchers.IO,
) {
    private val _state = MutableStateFlow(
        DesktopAudioState(eqState = initialEqState()),
    )
    val state: StateFlow<DesktopAudioState> = _state.asStateFlow()

    /** Localized one-shot notices (volatile save failure, hotkey conflicts, ...). Set by the graph owner. */
    @Volatile var onNotice: ((String) -> Unit)? = null

    /** Called when a failed reopen broke an active local path without an EngineEvent (same downgrade as DeviceError). */
    @Volatile var onAudioPathLost: (() -> Unit)? = null

    private val requestLock = Any()
    private val ops = Channel<suspend () -> Unit>(Channel.UNLIMITED)
    @Volatile private var closed = false
    private val workerJob: Job = scope.launch(ioDispatcher) {
        for (op in ops) {
            try {
                op()
            } catch (ce: CancellationException) {
                throw ce
            } catch (t: Throwable) {
                xlog("desktop: audio settings operation failed (${t::class.simpleName})")
            }
        }
    }

    // Guarded by requestLock (and mutated only on the worker for engine/prefs fields).
    private var lastRequested: EqProfile? = null
    private var latestSeq = 0L
    private var pendingProfile: EqProfile? = null
    private var pendingSeq = 0L
    private var debounceJob: Job? = null

    // Worker-owned state.
    private var devices: List<AudioOutputDevice> = emptyList()
    private var confirmedDeviceId: String? = null
    private var confirmedProfile: EqProfile = EqProfile()
    private var hasConfirmedProfile = false
    private var runtimeDeviceErrorCode: Int? = null

    private fun initialEqState(): FeatureState =
        if (engine is UnavailableAudioEngine) engineUnavailableEqState() else FeatureState.Probing

    private fun engineUnavailableEqState(): FeatureState {
        val unavailable = engine as? UnavailableAudioEngine
        val linkage = isLinkageFailure(engineFailure ?: unavailable?.cause)
        return if (linkage) {
            FeatureState.Unavailable(
                ReasonCode.ABI_INCOMPATIBLE,
                eqFailedMessage(),
            )
        } else {
            FeatureState.Unavailable(
                ReasonCode.RUNTIME_MISSING,
                tr("Эквалайзер недоступен: аудиоядро xcore не найдено", "Equalizer unavailable: xcore audio engine is missing"),
            )
        }
    }

    private fun isLinkageFailure(error: Throwable?): Boolean {
        var cur = error
        while (cur != null) {
            if (cur is LinkageError) return true
            cur = cur.cause
        }
        val reason = (engine as? UnavailableAudioEngine)?.reason.orEmpty()
        return reason.contains("UnsatisfiedLink", ignoreCase = true) ||
            reason.contains("NoSuchMethod", ignoreCase = true) ||
            reason.contains("missing symbol", ignoreCase = true) ||
            reason.contains("symbol not found", ignoreCase = true) ||
            reason.contains("ABI", ignoreCase = true)
    }

    private fun savedDeviceUnavailableMessage(): String =
        tr("Сохранённое устройство недоступно. Используется системное", "Saved device unavailable. Using the system default")

    private fun switchFailedMessage(): String =
        tr("Не удалось переключить устройство", "Could not switch output device")

    private fun eqFailedMessage(): String =
        tr("Не удалось применить эквалайзер", "Could not apply equalizer")

    private fun eqNotSavedMessage(): String =
        tr("Настройка применена, но не сохранена на диске", "Setting applied but not saved to disk")

    private fun deletedDeviceMessage(): String =
        tr("Выбранное устройство вывода пропало", "The selected output device is no longer available")

    private fun notifyNotice(message: String) {
        runCatching { onNotice?.invoke(message) }
    }

    private fun listDevicesSafe(): List<AudioOutputDevice> =
        runCatching { engine.listOutputDevices() }.getOrElse { emptyList() }

    private fun setDeviceSafe(id: String?): Boolean =
        runCatching { engine.setOutputDevice(id) }.getOrDefault(false)

    /** Restores persisted output-device choice and equalizer profile before the player is created. */
    suspend fun restore() {
        if (closed) return
        val done = CompletableDeferred<Unit>()
        val sent = ops.trySend {
            try {
                doRestore()
            } finally {
                done.complete(Unit)
            }
        }.isSuccess
        if (!sent) {
            done.complete(Unit)
            return
        }
        done.await()
    }

    private fun doRestore() {
        val savedProfile = EqProfile.parse(prefs.get(PREF_EQ_PRESET), prefs.get(PREF_EQ_CUSTOM))
        synchronized(requestLock) {
            latestSeq += 1
            lastRequested = savedProfile
        }
        if (enumerateDevices) restoreDevice() else restoreDevicesSkipped()
        applyEqOp(savedProfile, synchronized(requestLock) { latestSeq }, force = true, fromRestore = true)
    }

    private fun restoreDevicesSkipped() {
        devices = emptyList()
        confirmedDeviceId = null
        _state.update { it.copy(outputDevices = emptyList(), selectedOutputDeviceId = null, deviceNotice = null) }
    }

    private fun restoreDevice() {
        if (engine is UnavailableAudioEngine) {
            devices = emptyList()
            confirmedDeviceId = null
            _state.update { it.copy(outputDevices = emptyList(), selectedOutputDeviceId = null, deviceNotice = null) }
            return
        }
        val rawSavedId = prefs.get(PREF_DEVICE)
        val savedId = if (rawSavedId.isNullOrBlank()) null else rawSavedId
        val fresh = listDevicesSafe()
        devices = fresh
        var notice: String? = null
        if (savedId == null) {
            confirmedDeviceId = null
        } else if (fresh.none { it.id == savedId }) {
            // Keep the saved preference; use the system default route without overwriting audio.device.
            confirmedDeviceId = null
            notice = savedDeviceUnavailableMessage()
        } else if (setDeviceSafe(savedId)) {
            confirmedDeviceId = savedId
        } else {
            confirmedDeviceId = null
            runCatching { setDeviceSafe(null) }
            notice = switchFailedMessage()
        }
        _state.update {
            it.copy(
                outputDevices = fresh,
                selectedOutputDeviceId = confirmedDeviceId,
                deviceNotice = notice,
                deviceBusy = false,
            )
        }
    }

    /** Background enumeration only: never switches the device and never writes prefs. */
    fun refreshDevices() {
        if (closed || !enumerateDevices) return
        ops.trySend { doRefreshDevices() }
    }

    private fun doRefreshDevices() {
        if (engine is UnavailableAudioEngine) {
            devices = emptyList()
            _state.update { it.copy(outputDevices = emptyList()) }
            return
        }
        val fresh = listDevicesSafe()
        devices = fresh
        val current = confirmedDeviceId
        val missing = current != null && fresh.none { it.id == current }
        _state.update { s ->
            val notice = when {
                missing -> deletedDeviceMessage()
                current != null && fresh.any { it.id == current } && s.deviceNotice == deletedDeviceMessage() -> null
                else -> s.deviceNotice
            }
            s.copy(outputDevices = fresh, deviceNotice = notice)
        }
    }

    fun selectDevice(id: String?) {
        if (closed || !enumerateDevices) return
        synchronized(requestLock) {
            if (_state.value.deviceBusy) return
            _state.update { it.copy(deviceBusy = true) }
        }
        val sent = ops.trySend {
            try {
                doSelectDevice(id)
            } finally {
                _state.update { it.copy(deviceBusy = false) }
            }
        }.isSuccess
        if (!sent) _state.update { it.copy(deviceBusy = false) }
    }

    private fun doSelectDevice(id: String?) {
        if (engine is UnavailableAudioEngine) {
            _state.update { it.copy(selectedOutputDeviceId = null, deviceNotice = switchFailedMessage()) }
            return
        }
        val previousConfirmed = confirmedDeviceId
        val fresh = listDevicesSafe()
        val wasPlaying = runCatching { engine.status().state == PlayState.PLAYING }.getOrDefault(false)
        val valid = id == null || fresh.any { it.id == id }
        var accepted = false
        var rollbackOk = true
        var notice: String? = null
        var newDevices = fresh
        if (!valid) {
            notice = switchFailedMessage()
        } else {
            val ok = setDeviceSafe(id)
            if (ok) {
                accepted = true
                confirmedDeviceId = id
                // Accepted ID or empty string for the explicit system choice.
                prefs.put(PREF_DEVICE, id ?: "")
                notice = null
                newDevices = listDevicesSafe()
                devices = newDevices
            } else {
                notice = switchFailedMessage()
                rollbackOk = setDeviceSafe(previousConfirmed)
                if (!rollbackOk) notice = switchFailedMessage()
                confirmedDeviceId = previousConfirmed
            }
        }
        if (!accepted) {
            if (valid && (wasPlaying || !rollbackOk)) {
                // A failed reopen broke the working path without an EngineEvent: apply the same downgrade.
                runCatching { onAudioPathLost?.invoke() }
            }
        }
        _state.update {
            it.copy(
                outputDevices = newDevices,
                selectedOutputDeviceId = confirmedDeviceId,
                deviceNotice = notice,
            )
        }
    }

    /** Applies a preset immediately; rapid band-drag edits are coalesced with a trailing 120 ms window. */
    fun changeEq(profile: EqProfile) {
        if (closed) return
        val canonical = profile.copy(
            presetId = profile.effectivePresetId,
            customGains = parseGains(profile.customGains),
        )
        synchronized(requestLock) {
            if (closed) return
            val previous = lastRequested
            if (previous != null && previous.effectivePresetId == canonical.effectivePresetId &&
                previous.customGains == canonical.customGains
            ) {
                return
            }
            val bandEdit = canonical.effectivePresetId == EqPresets.CUSTOM &&
                previous != null && canonical.customGains != previous.customGains
            lastRequested = canonical
            latestSeq += 1
            val seq = latestSeq
            if (bandEdit) {
                pendingProfile = canonical
                pendingSeq = seq
                debounceJob?.cancel()
                debounceJob = scope.launch {
                    delay(debounceMs)
                    val toSend = synchronized(requestLock) {
                        if (closed) {
                            null
                        } else if (pendingSeq == seq && pendingProfile == canonical) {
                            pendingProfile = null
                            pendingSeq = 0
                            canonical to seq
                        } else {
                            null
                        }
                    }
                    if (toSend != null) {
                        ops.trySend { applyEqOp(toSend.first, toSend.second, force = false) }
                    }
                }
            } else {
                pendingProfile = null
                pendingSeq = 0
                debounceJob?.cancel()
                debounceJob = null
                ops.trySend { applyEqOp(canonical, seq, force = false) }
            }
        }
    }

    /** Re-applies the persisted EQ profile after an explicit retry or confirmed audio recovery. */
    fun retryEq() {
        if (closed) return
        ops.trySend { doRetryFromPrefs() }
    }

    private fun doRetryFromPrefs() {
        val saved = EqProfile.parse(prefs.get(PREF_EQ_PRESET), prefs.get(PREF_EQ_CUSTOM))
        val seq = synchronized(requestLock) {
            debounceJob?.cancel()
            debounceJob = null
            pendingProfile = null
            pendingSeq = 0
            latestSeq += 1
            lastRequested = saved
            latestSeq
        }
        applyEqOp(saved, seq, force = true)
    }

    private fun applyEqOp(profile: EqProfile, seq: Long, force: Boolean, fromRestore: Boolean = false) {
        if (!force && synchronized(requestLock) { latestSeq } != seq) return
        if (engine is UnavailableAudioEngine) {
            val state = engineUnavailableEqState()
            _state.update {
                it.copy(
                    eqProfile = profile,
                    eqState = state,
                    eqNotice = null,
                )
            }
            return
        }
        runtimeDeviceErrorCode?.let { code ->
            val state = FeatureState.Unavailable(
                ReasonCode.HARDWARE_MISSING,
                DesktopGraph.audioEngineDeviceErrorMessage(code),
            )
            _state.update { it.copy(eqState = state) }
            return
        }
        val previousConfirmed = confirmedProfile
        val hadConfirmed = hasConfirmedProfile
        var linkageFailure = false
        val ok = try {
            engine.setEqProfile(profile)
        } catch (t: Throwable) {
            if (isLinkageFailure(t)) linkageFailure = true
            false
        }
        if (ok) {
            if (!force && synchronized(requestLock) { latestSeq } != seq) return
            val wasPersisted = prefs.putBatch(
                mapOf(
                    PREF_EQ_PRESET to profile.effectivePresetId,
                    PREF_EQ_CUSTOM to formatGains(profile.customGains),
                ),
                applyInMemoryOnFailure = true,
            )
            val notice = if (wasPersisted) null else eqNotSavedMessage()
            confirmedProfile = profile
            hasConfirmedProfile = true
            _state.update {
                it.copy(
                    eqProfile = profile,
                    eqState = FeatureState.Ready("xcore-fir-4096"),
                    eqNotice = notice,
                )
            }
            if (!wasPersisted) notifyNotice(notice!!)
            return
        }
        if (!force && synchronized(requestLock) { latestSeq } != seq) return
        val message = eqFailedMessage()
        var fallbackState: FeatureState
        var publishedProfile: EqProfile
        if (linkageFailure) {
            fallbackState = FeatureState.Unavailable(ReasonCode.ABI_INCOMPATIBLE, message)
            publishedProfile = previousConfirmed
        } else {
            var restoredPrevious = false
            if (hadConfirmed) {
                restoredPrevious = try {
                    engine.setEqProfile(previousConfirmed)
                } catch (t: Throwable) {
                    if (isLinkageFailure(t)) linkageFailure = true
                    false
                }
            }
            if (restoredPrevious) {
                fallbackState = FeatureState.Degraded(
                    reasonCode = ReasonCode.PROBE_FAILED,
                    message = message,
                    fallbackDetail = "confirmed-profile",
                )
                publishedProfile = previousConfirmed
            } else {
                val bypassOk = try {
                    engine.setEqProfile(EqProfile())
                } catch (t: Throwable) {
                    if (isLinkageFailure(t)) linkageFailure = true
                    false
                }
                if (linkageFailure) {
                    fallbackState = FeatureState.Unavailable(ReasonCode.ABI_INCOMPATIBLE, message)
                    publishedProfile = previousConfirmed
                } else if (bypassOk) {
                    fallbackState = FeatureState.Degraded(
                        reasonCode = ReasonCode.PROBE_FAILED,
                        message = message,
                        fallbackDetail = "bypass",
                    )
                    confirmedProfile = EqProfile()
                    hasConfirmedProfile = true
                    publishedProfile = EqProfile()
                } else {
                    fallbackState = FeatureState.Unavailable(ReasonCode.PROBE_FAILED, message)
                    publishedProfile = previousConfirmed
                }
            }
        }
        if (force || synchronized(requestLock) { latestSeq } == seq) {
            _state.update {
                it.copy(
                    eqProfile = publishedProfile,
                    eqState = fallbackState,
                    eqNotice = message,
                )
            }
            // A failed application never persists the rejected profile; prefs keep the last saved pair.
            synchronized(requestLock) { lastRequested = publishedProfile }
        }
    }

    /** Current EQ capability state with its message localized for the active UI language. */
    fun localizedEqState(): FeatureState {
        val s = _state.value.eqState
        return when (s) {
            is FeatureState.Unavailable -> when (s.reasonCode) {
                ReasonCode.RUNTIME_MISSING -> engineUnavailableEqState()
                ReasonCode.ABI_INCOMPATIBLE -> FeatureState.Unavailable(ReasonCode.ABI_INCOMPATIBLE, eqFailedMessage())
                ReasonCode.HARDWARE_MISSING -> runtimeDeviceErrorCode?.let {
                    FeatureState.Unavailable(ReasonCode.HARDWARE_MISSING, DesktopGraph.audioEngineDeviceErrorMessage(it))
                } ?: s
                ReasonCode.PROBE_FAILED -> FeatureState.Unavailable(ReasonCode.PROBE_FAILED, eqFailedMessage())
                else -> s
            }
            is FeatureState.Degraded -> if (s.reasonCode == ReasonCode.PROBE_FAILED) {
                FeatureState.Degraded(
                    reasonCode = ReasonCode.PROBE_FAILED,
                    message = eqFailedMessage(),
                    fallbackDetail = s.fallbackDetail,
                )
            } else s
            else -> s
        }
    }

    /** Called by the graph when the player reports/clears a hardware device error. */
    fun onAudioDeviceError(code: Int?) {
        if (closed) return
        if (code != null) {
            runtimeDeviceErrorCode = code
            if (engine is UnavailableAudioEngine) {
                _state.update { it.copy(eqState = engineUnavailableEqState()) }
            } else {
                _state.update {
                    it.copy(
                        eqState = FeatureState.Unavailable(
                            ReasonCode.HARDWARE_MISSING,
                            DesktopGraph.audioEngineDeviceErrorMessage(code),
                        ),
                    )
                }
            }
        } else {
            runtimeDeviceErrorCode = null
            if (engine is UnavailableAudioEngine) {
                _state.update { it.copy(eqState = engineUnavailableEqState()) }
                return
            }
            // Never publish Ready on the error reset alone: re-apply the saved EQ and wait for its result.
            _state.update { it.copy(eqState = FeatureState.Probing) }
            ops.trySend { doRetryFromPrefs() }
        }
    }

    /** Flushes a pending drag draft, stops the serialized worker and persists the final preference pair. */
    suspend fun closeAndDrain() {
        val first: Boolean
        val pending: Pair<EqProfile, Long>?
        synchronized(requestLock) {
            first = !closed
            closed = true
            debounceJob?.cancel()
            debounceJob = null
            pending = pendingProfile?.let { profile ->
                val seq = pendingSeq
                pendingProfile = null
                pendingSeq = 0
                profile to seq
            }
        }
        if (pending != null) {
            ops.trySend { applyEqOp(pending.first, pending.second, force = true, fromRestore = false) }
        }
        ops.close()
        withContext(NonCancellable) {
            withTimeoutOrNull(CLOSE_DRAIN_TIMEOUT_MS) { workerJob.join() }
            runCatching { prefs.flush() }
        }
        if (!first) return
    }

    companion object {
        const val PREF_DEVICE = "audio.device"
        const val PREF_EQ_PRESET = "audio.eq_preset"
        const val PREF_EQ_CUSTOM = "audio.eq_custom"
        const val EQ_READY_DETAIL = "xcore-fir-4096"
        const val CLOSE_DRAIN_TIMEOUT_MS = 2_000L
    }
}
