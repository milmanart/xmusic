package win.milmanart.xmusic.app

import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.ml.AndroidFocusBridge
import win.milmanart.xmusic.ml.AndroidFocusEngineState
import win.milmanart.xmusic.offload.FocusModelOffer
import win.milmanart.xmusic.offload.FocusOfferKind
import win.milmanart.xmusic.offload.LocalFocusState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class AndroidFocusAdapterTest {
    private val bridge = AndroidFocusBridge(null)

    private fun snap(
        state: LocalFocusState,
        npuProbe: Boolean? = null,
        modelInstalled: Boolean = false,
        hostEnabled: Boolean = false,
        hostModelReady: Boolean = false,
        hostDevice: String? = null,
        otherHostName: String? = null,
    ) = localFocusSnapshot(
        state = state,
        npuProbe = npuProbe,
        gpuProbe = null,
        modelInstalled = modelInstalled,
        rtcReady = true,
        hostEnabled = hostEnabled,
        hostModelReady = hostModelReady,
        hostDevice = hostDevice,
        otherHostName = otherHostName,
    )

    @Test
    fun mapsEveryLocalFocusStateWithoutInventingPlacementEvidence() {
        assertEquals(AndroidFocusEngineState.IDLE, snap(LocalFocusState.Idle).state)
        assertEquals(
            AndroidFocusEngineState.DOWNLOADING,
            snap(LocalFocusState.Downloading(pct = 42, downloadedBytes = 42L, totalBytes = 100L)).state,
        )
        assertEquals(AndroidFocusEngineState.LOADING, snap(LocalFocusState.Loading).state)
        assertEquals(AndroidFocusEngineState.COMPILING, snap(LocalFocusState.Compiling).state)
        assertEquals(
            AndroidFocusEngineState.UNAVAILABLE,
            snap(LocalFocusState.Unavailable(reason = "no-npu", hint = "NPU недоступен")).state,
        )
        val offerState = snap(
            LocalFocusState.NeedsConsent(FocusModelOffer(downloadBytes = 12_000_000L, kind = FocusOfferKind.NPU, chip = "Snapdragon", weakCpu = false)),
        )
        assertEquals(AndroidFocusEngineState.NEEDS_CONSENT, offerState.state)
        assertEquals(12_000_000L, offerState.consentDownloadBytes)
        assertEquals("Snapdragon", offerState.consentChip)
        assertEquals(null, offerState.placement, "no verified placement report exists yet")

        val active = snap(
            LocalFocusState.Active(backend = "NPU (QNN)", npu = true),
            npuProbe = true,
            modelInstalled = true,
        )
        assertEquals(AndroidFocusEngineState.ACTIVE, active.state)
        assertEquals("NPU (QNN)", active.activeBackendLabel)
        assertTrue(active.activeNpu)

        val states = bridge.capabilityStates(active)
        assertIs<FeatureState.Ready>(states[FeatureKey.FOCUS_LOCAL])
        assertEquals("NPU (QNN)", assertIs<FeatureState.Ready>(states[FeatureKey.FOCUS_LOCAL]).detail)
        // Active NPU without a verified PlacementReport must stay Degraded, never Ready.
        val npu = assertIs<FeatureState.Degraded>(states[FeatureKey.FOCUS_NPU])
        assertEquals(ReasonCode.PLACEMENT_UNVERIFIED, npu.reasonCode)
        assertFalse(npu.isReady)
    }

    @Test
    fun needsConsentIsInteractiveAndUnavailableKeepsHint() {
        val consent = bridge.capabilityStates(
            snap(LocalFocusState.NeedsConsent(FocusModelOffer(5_000_000L, FocusOfferKind.GPU, "SoC", false)), npuProbe = false),
        )
        assertIs<FeatureState.NeedsConsent>(consent[FeatureKey.FOCUS_LOCAL])
        assertEquals(ReasonCode.HARDWARE_MISSING, assertIs<FeatureState.Unavailable>(consent[FeatureKey.FOCUS_NPU]).reasonCode)

        val refused = bridge.capabilityStates(
            snap(LocalFocusState.Unavailable("model download declined", "Пользователь отказался"), npuProbe = false, modelInstalled = false),
        )
        val local = assertIs<FeatureState.Unavailable>(refused[FeatureKey.FOCUS_LOCAL])
        assertEquals("Пользователь отказался", local.message)
    }

    @Test
    fun hostCapabilityReflectsEnabledModelAndOtherHost() {
        val off = snap(LocalFocusState.Idle, hostEnabled = false, hostModelReady = true, hostDevice = "NPU (QNN)")
        val disabled = assertIs<FeatureState.Unavailable>(bridge.capabilityStates(off)[FeatureKey.FOCUS_HOST])
        assertEquals(ReasonCode.DISABLED_BY_USER, disabled.reasonCode)

        val missing = snap(LocalFocusState.Idle, hostEnabled = true, hostModelReady = false)
        assertEquals(ReasonCode.MODEL_MISSING, assertIs<FeatureState.Unavailable>(bridge.capabilityStates(missing)[FeatureKey.FOCUS_HOST]).reasonCode)

        val ready = snap(
            LocalFocusState.Active("NPU (QNN)", true),
            hostEnabled = true,
            hostModelReady = true,
            hostDevice = "NPU (QNN)",
            otherHostName = "Phone B",
        )
        val host = assertIs<FeatureState.Ready>(bridge.capabilityStates(ready)[FeatureKey.FOCUS_HOST])
        assertTrue(host.detail.contains("Phone B"))
    }
}
