package win.milmanart.xmusic.app

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.Flow
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.collect
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.joinAll
import kotlinx.coroutines.launch
import kotlinx.coroutines.runBlocking
import kotlinx.coroutines.yield
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.connect.ConnectUi
import win.milmanart.xmusic.offload.LocalFocusState
import win.milmanart.xmusic.ui.FocusHostUi
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AndroidCapabilityInputsTest {
    private class Fixture {
        val localState = MutableStateFlow<LocalFocusState>(LocalFocusState.Idle)
        val npuProbe = MutableStateFlow<Boolean?>(false)
        val moduleChoice = MutableStateFlow<String?>("1")
        val runtime = MutableStateFlow(
            FocusRuntime(
                pin = LocalFocusEngine.PIN_LITE_GPU,
                checked = true,
                installed = true,
                benchmarking = false,
                sessionReady = false,
                hostFailed = false,
                device = null,
            ),
        )
        val hostUi = MutableStateFlow(FocusHostUi(supported = true, enabled = false, otherHostName = null))
        val readiness = MutableStateFlow(HostReadiness(serviceReady = false, rtcReady = true, busy = false))
        val connectUi = MutableStateFlow(ConnectUi(linked = true, ready = true, accountId = "a", deviceId = "d"))
        val audioError = MutableStateFlow<Int?>(null)
        val history = MutableStateFlow(true)
        val language = MutableStateFlow("ru")

        val defaultEnv = CapabilityEnvironment(
            audioEngineVersion = "engine-test",
            downloadsIdentityMatches = true,
            releaseSigned = true,
            subtitleTranslationAvailable = true,
        )

        fun flow(env: CapabilityEnvironment = defaultEnv): Flow<Map<FeatureKey, FeatureState>> = capabilityStatesFlow(
            localFocusState = localState,
            npuAvailableFlow = npuProbe,
            moduleChoice = moduleChoice,
            runtime = runtime,
            hostUi = hostUi,
            readiness = readiness,
            connectUi = connectUi,
            audioDeviceError = audioError,
            historyEnabledFlow = history,
            language = language,
            environment = { env },
        )

        fun states(env: CapabilityEnvironment = defaultEnv): Map<FeatureKey, FeatureState> =
            runBlocking { flow(env).first() }
    }

    private fun assertUnrelatedFixed(states: Map<FeatureKey, FeatureState>) {
        assertEquals(FeatureKey.entries.size, states.size)
        assertEquals(FeatureState.Ready("DSP/mel96"), states[FeatureKey.AUDIO_FEATURES])
        assertEquals(FeatureState.Ready("Streaming DSP"), states[FeatureKey.AUDIO_MOOD])
        assertEquals(FeatureState.Ready("Google / YouTube"), states[FeatureKey.YOUTUBE_SIGN_IN])
        assertEquals(FeatureState.Ready("MediaPlayer"), states[FeatureKey.TRACK_VIDEO])
        assertEquals(FeatureState.Ready("MediaSessionCompat"), states[FeatureKey.MEDIA_SESSION])
        assertEquals(FeatureState.Ready("AppWidget"), states[FeatureKey.WIDGETS])
        assertEquals(
            FeatureState.Unavailable(ReasonCode.NOT_IMPLEMENTED, "Обработка эквалайзера ещё не подключена"),
            states[FeatureKey.EQUALIZER],
        )
        assertEquals(
            FeatureState.Unavailable(ReasonCode.PLATFORM_UNSUPPORTED, "Системный трей не поддерживается на Android"),
            states[FeatureKey.SYSTEM_TRAY],
        )
    }

    @Test
    fun audioErrorAndRecoveryRefreshBothCapabilities() {
        val f = Fixture()
        val initial = f.states()
        assertEquals(FeatureState.Ready("engine-test"), initial[FeatureKey.AUDIO_ENGINE])
        assertEquals(FeatureState.Ready("Local WebM/Opus"), initial[FeatureKey.OFFLINE_DOWNLOADS])
        assertUnrelatedFixed(initial)

        f.audioError.value = 5
        val errored = f.states()
        assertEquals(
            FeatureState.Unavailable(ReasonCode.PROBE_FAILED, "Аудиовыход недоступен"),
            errored[FeatureKey.AUDIO_ENGINE],
        )
        assertEquals(
            FeatureState.Unavailable(ReasonCode.PROBE_FAILED, "Аудиовыход недоступен"),
            errored[FeatureKey.OFFLINE_DOWNLOADS],
        )

        f.language.value = "en"
        val erroredEn = f.states()
        assertEquals(
            FeatureState.Unavailable(ReasonCode.PROBE_FAILED, "Audio output unavailable"),
            erroredEn[FeatureKey.AUDIO_ENGINE],
        )
        assertEquals(
            FeatureState.Unavailable(ReasonCode.PROBE_FAILED, "Audio output unavailable"),
            erroredEn[FeatureKey.OFFLINE_DOWNLOADS],
        )

        f.audioError.value = null
        f.language.value = "ru"
        val recovered = f.states()
        assertEquals(FeatureState.Ready("engine-test"), recovered[FeatureKey.AUDIO_ENGINE])
        assertEquals(FeatureState.Ready("Local WebM/Opus"), recovered[FeatureKey.OFFLINE_DOWNLOADS])

        // Engine failure: AUDIO_ENGINE RUNTIME_MISSING and downloads cannot restore to Ready.
        val failedEngine = f.states(f.defaultEnv.copy(audioEngineVersion = null))
        assertEquals(
            FeatureState.Unavailable(ReasonCode.RUNTIME_MISSING, "Аудиодвижок недоступен"),
            failedEngine[FeatureKey.AUDIO_ENGINE],
        )
        assertTrue(failedEngine[FeatureKey.OFFLINE_DOWNLOADS] !is FeatureState.Ready)

        // Downloads identity mismatch: AUDIO_ENGINE stays Ready, downloads do not.
        val downloadsMismatch = f.states(f.defaultEnv.copy(downloadsIdentityMatches = false))
        assertEquals(FeatureState.Ready("engine-test"), downloadsMismatch[FeatureKey.AUDIO_ENGINE])
        assertTrue(downloadsMismatch[FeatureKey.OFFLINE_DOWNLOADS] !is FeatureState.Ready)
    }

    @Test
    fun historyOffOnPublishesWithoutConnectEmission() = runBlocking {
        val f = Fixture()
        val flow = f.flow()
        val seen = mutableListOf<Map<FeatureKey, FeatureState>>()
        val scope = CoroutineScope(Dispatchers.Unconfined)
        val job = scope.launch { flow.collect { seen += it } }
        try {
            yield()
            assertEquals(FeatureState.Ready("Connect CRDT"), seen.last()[FeatureKey.PERSONALIZATION_SYNC])

            f.history.value = false
            yield()
            assertTrue(seen.size >= 2, "history off must publish without any connect emission")
            assertEquals(
                FeatureState.Unavailable(ReasonCode.DISABLED_BY_USER, "История рекомендаций выключена"),
                seen.last()[FeatureKey.PERSONALIZATION_SYNC],
            )
            // Connect UI never changed while history toggled.
            assertEquals(ConnectUi(linked = true, ready = true, accountId = "a", deviceId = "d"), f.connectUi.value)

            f.history.value = true
            yield()
            assertEquals(FeatureState.Ready("Connect CRDT"), seen.last()[FeatureKey.PERSONALIZATION_SYNC])

            // Linked but not ready and unlinked states follow the live Connect session.
            f.connectUi.value = ConnectUi(linked = true, ready = false)
            yield()
            assertEquals(
                FeatureState.Unavailable(
                    ReasonCode.SERVICE_UNAVAILABLE,
                    "Синхронизация рекомендаций ждёт сервер",
                ),
                seen.last()[FeatureKey.PERSONALIZATION_SYNC],
            )
            f.connectUi.value = ConnectUi(linked = false, ready = false)
            yield()
            assertEquals(
                FeatureState.Unavailable(
                    ReasonCode.SIGN_IN_REQUIRED,
                    "Привяжите устройство к Connect для синхронизации рекомендаций",
                ),
                seen.last()[FeatureKey.PERSONALIZATION_SYNC],
            )
        } finally {
            job.cancel()
        }
    }

    @Test
    fun releaseSignatureControlsUpdatesEvenWhenDebuggable() {
        val f = Fixture()
        val signed = f.states(f.defaultEnv.copy(releaseSigned = true))
        assertEquals(FeatureState.Ready("Signed in-app updates"), signed[FeatureKey.UPDATES])

        val unsignedRu = f.states(f.defaultEnv.copy(releaseSigned = false))
        assertEquals(
            FeatureState.Unavailable(ReasonCode.ADAPTER_NOT_WIRED, "Для обновлений нужна подпись релиза"),
            unsignedRu[FeatureKey.UPDATES],
        )

        f.language.value = "en"
        val unsignedEn = f.states(f.defaultEnv.copy(releaseSigned = false))
        assertEquals(
            FeatureState.Unavailable(ReasonCode.ADAPTER_NOT_WIRED, "Updates require a release-signed build"),
            unsignedEn[FeatureKey.UPDATES],
        )
    }

    @Test
    fun hostModelReadinessChangesWithoutUiEmission() {
        val f = Fixture()
        f.hostUi.value = FocusHostUi(supported = true, enabled = true, otherHostName = null)
        f.readiness.value = HostReadiness(serviceReady = true, rtcReady = true, busy = false)
        f.runtime.value = FocusRuntime(
            pin = LocalFocusEngine.PIN_CPU,
            checked = true,
            installed = true,
            benchmarking = false,
            sessionReady = false,
            hostFailed = false,
            device = null,
        )

        val uiBefore = f.hostUi.value
        val warming = f.states()
        assertEquals(FeatureState.Probing, warming[FeatureKey.FOCUS_HOST])
        assertUnrelatedFixed(warming)

        // Session becomes ready without any FocusHostUi emission.
        f.runtime.value = f.runtime.value.copy(sessionReady = true, device = "CPU")
        assertEquals(uiBefore, f.hostUi.value)
        val ready = f.states()
        assertEquals(FeatureState.Ready("CPU"), ready[FeatureKey.FOCUS_HOST])
        assertUnrelatedFixed(ready)

        // Benchmark candidate sessions never count as host-ready.
        f.runtime.value = f.runtime.value.copy(sessionReady = true, benchmarking = true, device = "CPU")
        assertEquals(FeatureState.Probing, f.states()[FeatureKey.FOCUS_HOST])

        // Failure after readiness is MODEL_MISSING, and recovery restores Ready without a UI change.
        f.runtime.value = f.runtime.value.copy(benchmarking = false, hostFailed = true, sessionReady = true, device = "CPU")
        assertEquals(ReasonCode.MODEL_MISSING, assertIs<FeatureState.Unavailable>(f.states()[FeatureKey.FOCUS_HOST]).reasonCode)

        f.runtime.value = f.runtime.value.copy(hostFailed = false, sessionReady = true, device = "CPU")
        assertEquals(FeatureState.Ready("CPU"), f.states()[FeatureKey.FOCUS_HOST])
        assertEquals(uiBefore, f.hostUi.value)
    }
}
