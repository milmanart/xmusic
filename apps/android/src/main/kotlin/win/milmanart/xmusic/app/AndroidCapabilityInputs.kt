package win.milmanart.xmusic.app

import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.distinctUntilChanged
import kotlinx.coroutines.flow.map
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.ml.AndroidFocusBridge
import win.milmanart.xmusic.offload.LocalFocusState
import win.milmanart.xmusic.ui.FocusHostUi

internal data class LocalFocusSignals(
    val state: LocalFocusState,
    val npuProbe: Boolean?,
    val moduleChoice: String?,
    val runtime: FocusRuntime,
)

internal data class HostConnectSignals(
    val hostUi: FocusHostUi,
    val readiness: HostReadiness,
    val connectUi: ConnectUi,
)

internal data class CapabilityPublishInputs(
    val focus: LocalFocusSignals,
    val host: HostConnectSignals,
    val audioDeviceError: Int?,
    val historyEnabled: Boolean,
    val language: String,
)

/** Fixed facts outside the observed flows, provided by the app on each publish. */
internal data class CapabilityEnvironment(
    val audioEngineVersion: String?,
    val downloadsIdentityMatches: Boolean = true,
    val releaseSigned: Boolean = false,
    val subtitleTranslationAvailable: Boolean = false,
)

private val capabilityBridge = AndroidFocusBridge(null)

internal fun focusSnapshot(inputs: CapabilityPublishInputs): win.milmanart.xmusic.ml.AndroidFocusSnapshot {
    val focus = inputs.focus
    val runtime = focus.runtime
    val host = inputs.host
    return localFocusSnapshot(
        state = focus.state,
        npuProbe = focus.npuProbe,
        gpuProbe = null,
        modelInstalled = runtime.checked && runtime.installed,
        rtcReady = host.readiness.rtcReady,
        hostEnabled = host.hostUi.enabled,
        hostModelReady = runtime.sessionReady && !runtime.benchmarking,
        hostDevice = runtime.device,
        otherHostName = host.hostUi.otherHostName,
        moduleEnabled = when (focus.moduleChoice) {
            "1" -> true
            "0" -> false
            else -> null
        },
        artifactsChecked = runtime.checked,
        benchmarking = runtime.benchmarking,
        hostFailed = runtime.hostFailed,
        hostServiceReady = host.readiness.serviceReady,
        hostConnected = host.connectUi.linked && host.connectUi.ready,
        hostBusy = host.readiness.busy,
    )
}

/**
 * Production combine: nested typed combines avoid heterogeneous vararg arrays, and one collector
 * publishes the complete capability map per distinct input.
 */
internal fun capabilityPublishInputsFlow(
    localFocusState: StateFlow<LocalFocusState>,
    npuAvailableFlow: StateFlow<Boolean?>,
    moduleChoice: StateFlow<String?>,
    runtime: StateFlow<FocusRuntime>,
    hostUi: StateFlow<FocusHostUi>,
    readiness: StateFlow<HostReadiness>,
    connectUi: StateFlow<ConnectUi>,
    audioDeviceError: Flow<Int?>,
    historyEnabledFlow: StateFlow<Boolean>,
    language: Flow<String>,
): Flow<CapabilityPublishInputs> {
    val local = combine(localFocusState, npuAvailableFlow, moduleChoice, runtime) { state, npu, module, rt ->
        LocalFocusSignals(state, npu, module, rt)
    }
    val host = combine(hostUi, readiness, connectUi) { ui, ready, connect ->
        HostConnectSignals(ui, ready, connect)
    }
    return combine(local, host, audioDeviceError, historyEnabledFlow, language) { l, h, error, history, lang ->
        CapabilityPublishInputs(l, h, error, history, lang)
    }.distinctUntilChanged()
}

internal fun capabilityStatesFlow(
    localFocusState: StateFlow<LocalFocusState>,
    npuAvailableFlow: StateFlow<Boolean?>,
    moduleChoice: StateFlow<String?>,
    runtime: StateFlow<FocusRuntime>,
    hostUi: StateFlow<FocusHostUi>,
    readiness: StateFlow<HostReadiness>,
    connectUi: StateFlow<ConnectUi>,
    audioDeviceError: Flow<Int?>,
    historyEnabledFlow: StateFlow<Boolean>,
    language: Flow<String>,
    environment: () -> CapabilityEnvironment,
): Flow<Map<FeatureKey, FeatureState>> =
    capabilityPublishInputsFlow(
        localFocusState,
        npuAvailableFlow,
        moduleChoice,
        runtime,
        hostUi,
        readiness,
        connectUi,
        audioDeviceError,
        historyEnabledFlow,
        language,
    ).map { capabilityStates(it, environment()) }.distinctUntilChanged()

private fun loc(lang: String, ru: String, en: String): String = if (lang == "ru") ru else en

/** Pure mapping from one immutable input snapshot to the complete capability state map. */
internal fun capabilityStates(
    inputs: CapabilityPublishInputs,
    env: CapabilityEnvironment,
): Map<FeatureKey, FeatureState> {
    val connectUi = inputs.host.connectUi
    val lang = inputs.language
    val states = LinkedHashMap<FeatureKey, FeatureState>()
    val audioOutputError = loc(lang, "Аудиовыход недоступен", "Audio output unavailable")
    val audioEngineError = loc(lang, "Аудиодвижок недоступен", "Audio engine unavailable")
    if (inputs.audioDeviceError != null) {
        states[FeatureKey.AUDIO_ENGINE] = FeatureState.Unavailable(ReasonCode.PROBE_FAILED, audioOutputError)
    } else if (env.audioEngineVersion != null) {
        states[FeatureKey.AUDIO_ENGINE] = FeatureState.Ready(env.audioEngineVersion)
    } else {
        states[FeatureKey.AUDIO_ENGINE] = FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING, audioEngineError)
    }
    states[FeatureKey.AUDIO_FEATURES] = FeatureState.Ready("DSP/mel96")
    states[FeatureKey.EQUALIZER] = FeatureState.Unavailable(
        ReasonCode.NOT_IMPLEMENTED,
        loc(lang, "Обработка эквалайзера ещё не подключена", "Equalizer DSP is not wired yet"),
    )
    states.putAll(capabilityBridge.capabilityStates(focusSnapshot(inputs)))
    states[FeatureKey.AUDIO_MOOD] = FeatureState.Ready("Streaming DSP")
    states[FeatureKey.PERSONALIZATION_SYNC] = when {
        !inputs.historyEnabled -> FeatureState.Unavailable(
            ReasonCode.DISABLED_BY_USER,
            loc(lang, "История рекомендаций выключена", "Recommendation history is off"),
        )
        connectUi.linked && connectUi.ready -> FeatureState.Ready("Connect CRDT")
        connectUi.linked -> FeatureState.Unavailable(
            ReasonCode.SERVICE_UNAVAILABLE,
            loc(lang, "Синхронизация рекомендаций ждёт сервер", "Recommendation sync is waiting for the server"),
        )
        else -> FeatureState.Unavailable(
            ReasonCode.SIGN_IN_REQUIRED,
            loc(
                lang,
                "Привяжите устройство к Connect для синхронизации рекомендаций",
                "Pair this device with Connect to sync recommendations",
            ),
        )
    }
    states[FeatureKey.CONNECT_SYNC] = when {
        connectUi.ready && connectUi.linked -> FeatureState.Ready("Connect proto 2")
        connectUi.linked -> FeatureState.Unavailable(
            ReasonCode.SERVICE_UNAVAILABLE,
            loc(lang, "Сервер Connect недоступен; переподключение", "Connect broker is unreachable; reconnecting"),
        )
        else -> FeatureState.Unavailable(
            ReasonCode.SIGN_IN_REQUIRED,
            loc(
                lang,
                "Привяжите это устройство, введя 6-значный код с другого устройства",
                "Pair this device using a 6-digit code from your other device",
            ),
        )
    }
    states[FeatureKey.YOUTUBE_SIGN_IN] = FeatureState.Ready("Google / YouTube")
    states[FeatureKey.OFFLINE_DOWNLOADS] = if (inputs.audioDeviceError != null) {
        FeatureState.Unavailable(ReasonCode.PROBE_FAILED, audioOutputError)
    } else if (env.audioEngineVersion == null) {
        FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING, audioEngineError)
    } else if (!env.downloadsIdentityMatches) {
        FeatureState.Unavailable(
            ReasonCode.ADAPTER_NOT_WIRED,
            loc(lang, "Загрузки недоступны на этом устройстве", "Downloads are unavailable on this device"),
        )
    } else {
        FeatureState.Ready("Local WebM/Opus")
    }
    states[FeatureKey.TRACK_VIDEO] = FeatureState.Ready("MediaPlayer")
    states[FeatureKey.SUBTITLE_TRANSLATION] = if (env.subtitleTranslationAvailable) {
        FeatureState.Ready("ML Kit")
    } else {
        FeatureState.Unavailable(
            ReasonCode.ADAPTER_NOT_WIRED,
            loc(lang, "Перевод субтитров недоступен на устройстве", "On-device subtitle translation is unavailable"),
        )
    }
    states[FeatureKey.UPDATES] = if (env.releaseSigned) {
        FeatureState.Ready("Signed in-app updates")
    } else {
        FeatureState.Unavailable(
            ReasonCode.ADAPTER_NOT_WIRED,
            loc(lang, "Для обновлений нужна подпись релиза", "Updates require a release-signed build"),
        )
    }
    states[FeatureKey.SYSTEM_TRAY] = FeatureState.Unavailable(
        ReasonCode.PLATFORM_UNSUPPORTED,
        loc(lang, "Системный трей не поддерживается на Android", "System tray is not supported on Android"),
    )
    states[FeatureKey.GLOBAL_HOTKEYS] = FeatureState.Unavailable(
        ReasonCode.PLATFORM_UNSUPPORTED,
        loc(lang, "Глобальные горячие клавиши не поддерживаются на Android", "Global hotkeys are not supported on Android"),
    )
    states[FeatureKey.MEDIA_SESSION] = FeatureState.Ready("MediaSessionCompat")
    states[FeatureKey.SLEEP_INHIBIT] = FeatureState.Unavailable(
        ReasonCode.ADAPTER_NOT_WIRED,
        loc(lang, "Удержание сна во время воспроизведения не подключено", "Sleep inhibition during playback is not wired"),
    )
    states[FeatureKey.WIDGETS] = FeatureState.Ready("AppWidget")
    return states
}
