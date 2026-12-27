package win.milmanart.xmusic.app

import win.milmanart.xmusic.Lang
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.ml.Accelerator
import win.milmanart.xmusic.ml.ActualPlacement
import win.milmanart.xmusic.ml.AndroidFocusBridge
import win.milmanart.xmusic.ml.AndroidFocusEngineState
import win.milmanart.xmusic.ml.AndroidFocusSnapshot
import win.milmanart.xmusic.ml.Backend
import win.milmanart.xmusic.ml.PlacementEvidence
import win.milmanart.xmusic.ml.PlacementEvidenceKind
import win.milmanart.xmusic.ml.PlacementReport
import win.milmanart.xmusic.ml.PlacementStatus
import win.milmanart.xmusic.ml.RequestedPlacement
import win.milmanart.xmusic.offload.FocusModelOffer
import win.milmanart.xmusic.offload.FocusOfferKind
import win.milmanart.xmusic.offload.LocalFocusState
import win.milmanart.xmusic.ui.canConfigureFocus
import win.milmanart.xmusic.ui.capabilityStatusText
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
        moduleEnabled: Boolean? = true,
        artifactsChecked: Boolean = true,
        benchmarking: Boolean = false,
        hostFailed: Boolean = false,
        hostServiceReady: Boolean = true,
        hostConnected: Boolean = true,
        hostBusy: Boolean = false,
        placement: PlacementReport? = null,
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
        moduleEnabled = moduleEnabled,
        artifactsChecked = artifactsChecked,
        benchmarking = benchmarking,
        hostFailed = hostFailed,
        hostServiceReady = hostServiceReady,
        hostConnected = hostConnected,
        hostBusy = hostBusy,
    ).copy(placement = placement)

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
        val prev = Lang.current
        Lang.set("ru")
        try {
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
            assertEquals(ReasonCode.DISABLED_BY_USER, local.reasonCode)
        } finally {
            Lang.set(prev)
        }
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

    @Test
    fun declineThenEnableRestoresSetupAndConsent() {
        val prev = Lang.current
        Lang.set("en")
        try {
            val declined = snap(
                LocalFocusState.Unavailable("model download declined", "Пользователь отказался"),
                npuProbe = false,
                modelInstalled = false,
                moduleEnabled = true,
            )
            val declinedLocal = assertIs<FeatureState.Unavailable>(bridge.capabilityStates(declined)[FeatureKey.FOCUS_LOCAL])
            assertEquals(ReasonCode.DISABLED_BY_USER, declinedLocal.reasonCode)
            assertEquals("Download declined", declinedLocal.message)
            assertTrue(canConfigureFocus(declinedLocal, wired = true), "declined setup stays recoverable")

            val enabled = snap(
                LocalFocusState.NeedsConsent(FocusModelOffer(9_000_000L, FocusOfferKind.GPU, "SoC", false)),
                npuProbe = false,
                modelInstalled = false,
                moduleEnabled = true,
            )
            val consent = bridge.capabilityStates(enabled)[FeatureKey.FOCUS_LOCAL]
            assertIs<FeatureState.NeedsConsent>(consent)
            assertTrue(capabilityStatusText(consent, langRu = false).isNotBlank())
            assertEquals("", consent.summary, "consent prose lives in the offer dialog, not the capability row")
        } finally {
            Lang.set(prev)
        }
    }

    @Test
    fun offOverridesCachedAndActiveModel() {
        val off = snap(
            LocalFocusState.Active("NPU (QNN)", npu = true),
            npuProbe = true,
            modelInstalled = true,
            moduleEnabled = false,
        )
        val states = bridge.capabilityStates(off)
        val local = assertIs<FeatureState.Unavailable>(states[FeatureKey.FOCUS_LOCAL])
        assertEquals(ReasonCode.DISABLED_BY_USER, local.reasonCode)
        assertFalse(states.getValue(FeatureKey.FOCUS_LOCAL).isUsable)
        assertEquals(ReasonCode.DISABLED_BY_USER, assertIs<FeatureState.Unavailable>(states[FeatureKey.FOCUS_NPU]).reasonCode)
        assertEquals(ReasonCode.DISABLED_BY_USER, assertIs<FeatureState.Unavailable>(states[FeatureKey.FOCUS_GPU]).reasonCode)

        val undecided = bridge.capabilityStates(snap(LocalFocusState.Idle, moduleEnabled = null, modelInstalled = true))
        assertEquals(FeatureState.Unknown, undecided[FeatureKey.FOCUS_LOCAL])
    }

    @Test
    fun liteOnlyAndCpuOnlyPinsAreUsableAtColdStart() {
        // LiteRT NPU and GPU pins need only the installed LiteRT model on a supported ABI.
        assertTrue(pinnedArtifactsReady(LocalFocusEngine.PIN_LITE_NPU, true, lite = true, cpu = false, qnnRuntime = false, quantized = false))
        assertTrue(pinnedArtifactsReady(LocalFocusEngine.PIN_LITE_GPU, true, lite = true, cpu = false, qnnRuntime = false, quantized = false))
        assertFalse(pinnedArtifactsReady(LocalFocusEngine.PIN_LITE_GPU, true, lite = false, cpu = true, qnnRuntime = true, quantized = true))
        // CPU pin needs the verified raw CPU source; static copy alone is insufficient.
        assertTrue(pinnedArtifactsReady(LocalFocusEngine.PIN_CPU, true, lite = false, cpu = true, qnnRuntime = false, quantized = false))
        assertFalse(pinnedArtifactsReady(LocalFocusEngine.PIN_CPU, true, lite = true, cpu = false, qnnRuntime = true, quantized = true))

        // A LiteRT-only idle cold start has no QNN pack ONNX model yet still reports Ready.
        val liteCold = snap(
            state = LocalFocusState.Idle,
            npuProbe = false,
            modelInstalled = true,
            moduleEnabled = true,
            artifactsChecked = true,
            benchmarking = false,
        )
        val local = bridge.capabilityStates(liteCold).getValue(FeatureKey.FOCUS_LOCAL)
        assertIs<FeatureState.Ready>(local)
        assertEquals("", local.detail, "verified idle has no idle suffix")

        val cpuCold = liteCold.copy(state = AndroidFocusEngineState.IDLE, npuProbe = null)
        assertIs<FeatureState.Ready>(bridge.capabilityStates(cpuCold)[FeatureKey.FOCUS_LOCAL])
    }

    @Test
    fun qnnTiersRequireTheirOwnArtifactsAndCompatibleFingerprint() {
        val u16u8 = LocalFocusEngine.PIN_U16U8
        val fp16 = LocalFocusEngine.PIN_HTP_FP16
        val hybrid = LocalFocusEngine.PIN_HYBRID
        // U16/U8 requires runtime prepare/skels AND the quantized model.
        assertTrue(pinnedArtifactsReady(u16u8, true, lite = false, cpu = false, qnnRuntime = true, quantized = true))
        assertFalse(pinnedArtifactsReady(u16u8, true, lite = true, cpu = true, qnnRuntime = true, quantized = false))
        assertFalse(pinnedArtifactsReady(u16u8, true, lite = false, cpu = true, qnnRuntime = false, quantized = true))
        // HTP FP16/hybrid need the CPU source plus the QNN runtime; no quantized model prerequisite.
        assertTrue(pinnedArtifactsReady(fp16, true, lite = false, cpu = true, qnnRuntime = true, quantized = false))
        assertTrue(pinnedArtifactsReady(hybrid, true, lite = false, cpu = true, qnnRuntime = true, quantized = false))
        assertFalse(pinnedArtifactsReady(fp16, true, lite = false, cpu = false, qnnRuntime = true, quantized = true))
        assertFalse(pinnedArtifactsReady(hybrid, true, lite = false, cpu = true, qnnRuntime = false, quantized = true))
        // Stale fingerprint / incompatible candidate is never ready, regardless of artifacts.
        for (pin in listOf(u16u8, fp16, hybrid, LocalFocusEngine.PIN_LITE_NPU, LocalFocusEngine.PIN_LITE_GPU, LocalFocusEngine.PIN_CPU)) {
            assertFalse(pinnedArtifactsReady(pin, compatible = false, lite = true, cpu = true, qnnRuntime = true, quantized = true))
        }
        assertFalse(pinnedArtifactsReady(null, true, lite = true, cpu = true, qnnRuntime = true, quantized = true))
        assertFalse(pinnedArtifactsReady("unknown", true, lite = true, cpu = true, qnnRuntime = true, quantized = true))

        // Failure classifications are mapped from stable reason codes, never from translated hint prose.
        val stale = snap(LocalFocusState.Unavailable("no working model", "legacy translated hint"), moduleEnabled = true)
        val staleLocal = assertIs<FeatureState.Unavailable>(bridge.capabilityStates(stale)[FeatureKey.FOCUS_LOCAL])
        assertEquals(ReasonCode.MODEL_MISSING, staleLocal.reasonCode)
        assertEquals("", staleLocal.message)

        val pinnedFailed = snap(LocalFocusState.Unavailable("pinned backend failed", "Модель Фокуса не отвечает"), moduleEnabled = true)
        val failedLocal = assertIs<FeatureState.Unavailable>(bridge.capabilityStates(pinnedFailed)[FeatureKey.FOCUS_LOCAL])
        assertEquals(ReasonCode.PROBE_FAILED, failedLocal.reasonCode)
        assertEquals("", failedLocal.message)

        val moduleOff = snap(LocalFocusState.Unavailable("module off", "The noise-cancelling module is not enabled"), moduleEnabled = true)
        val offLocal = assertIs<FeatureState.Unavailable>(bridge.capabilityStates(moduleOff)[FeatureKey.FOCUS_LOCAL])
        assertEquals(ReasonCode.DISABLED_BY_USER, offLocal.reasonCode)
        assertEquals("", offLocal.message)

        // Unknown runtime errors never surface raw exception prose.
        val raw = snap(LocalFocusState.Unavailable("IllegalStateException: secret path /data/file", "raw error"), moduleEnabled = true)
        val rawLocal = assertIs<FeatureState.Unavailable>(bridge.capabilityStates(raw)[FeatureKey.FOCUS_LOCAL])
        assertEquals(ReasonCode.PROBE_FAILED, rawLocal.reasonCode)
        assertEquals("", rawLocal.message)
    }

    @Test
    fun focusStatusesFollowLanguageAndNeverClaimUnverifiedPlacement() {
        val prev = Lang.current
        try {
            Lang.set("ru")
            val consent = bridge.capabilityStates(
                snap(LocalFocusState.NeedsConsent(FocusModelOffer(1_000_000L, FocusOfferKind.GPU, "SoC", false)))
            ).getValue(FeatureKey.FOCUS_LOCAL)
            val missingRu = bridge.capabilityStates(
                snap(LocalFocusState.Idle, npuProbe = false, modelInstalled = false, moduleEnabled = true)
            ).getValue(FeatureKey.FOCUS_LOCAL)
            val declinedRu = bridge.capabilityStates(
                snap(LocalFocusState.Unavailable("model download declined"))
            ).getValue(FeatureKey.FOCUS_LOCAL)
            val fallbackRu = bridge.capabilityStates(
                snap(LocalFocusState.Active("CPU (XNNPACK)", npu = false), npuProbe = true)
            ).getValue(FeatureKey.FOCUS_NPU)
            val ruConsentText = capabilityStatusText(consent, langRu = true)
            val ruMissingText = capabilityStatusText(missingRu, langRu = true)
            val ruDeclinedText = capabilityStatusText(declinedRu, langRu = true)
            val ruFallbackText = capabilityStatusText(fallbackRu, langRu = true)
            assertTrue(ruConsentText.contains("разрешение"), ruConsentText)
            assertTrue(ruMissingText.contains("модел"), ruMissingText)
            assertTrue(ruDeclinedText.contains("Пользователь отказался"), ruDeclinedText)
            assertTrue(ruFallbackText.contains("упрощённый"), ruFallbackText)

            Lang.set("en")
            val consentEn = bridge.capabilityStates(
                snap(LocalFocusState.NeedsConsent(FocusModelOffer(1_000_000L, FocusOfferKind.GPU, "SoC", false)))
            ).getValue(FeatureKey.FOCUS_LOCAL)
            val missingEn = bridge.capabilityStates(
                snap(LocalFocusState.Idle, npuProbe = false, modelInstalled = false, moduleEnabled = true)
            ).getValue(FeatureKey.FOCUS_LOCAL)
            val declinedEn = bridge.capabilityStates(
                snap(LocalFocusState.Unavailable("model download declined"))
            ).getValue(FeatureKey.FOCUS_LOCAL)
            val fallbackEn = bridge.capabilityStates(
                snap(LocalFocusState.Active("CPU (XNNPACK)", npu = false), npuProbe = true)
            ).getValue(FeatureKey.FOCUS_NPU)
            assertTrue(capabilityStatusText(consentEn, langRu = false).contains("Permission"), capabilityStatusText(consentEn, false))
            assertTrue(capabilityStatusText(missingEn, langRu = false).contains("model"), capabilityStatusText(missingEn, false))
            assertTrue(capabilityStatusText(declinedEn, langRu = false).contains("Download declined"))
            assertTrue(capabilityStatusText(fallbackEn, langRu = false).contains("fallback"))
            assertTrue(capabilityStatusText(fallbackEn, langRu = false).contains("NPU") || capabilityStatusText(fallbackEn, false).contains("CPU"))
            assertFalse(capabilityStatusText(consentEn, false).anyCyrillic())
            assertFalse(capabilityStatusText(missingEn, false).anyCyrillic())
            assertFalse(capabilityStatusText(declinedEn, false).anyCyrillic())
            assertFalse(capabilityStatusText(fallbackEn, false).anyCyrillic())

            // A verified placement report (recomputed Verified) is the only way to claim NPU Ready.
            val verifiedPlacement = PlacementReport.assess(
                RequestedPlacement("android", Accelerator.NPU, Backend.ORT_QNN_HTP, strict = true),
                ActualPlacement(),
                listOf(PlacementEvidence(PlacementEvidenceKind.STRICT_NO_CPU_FALLBACK, "strict run")),
            )
            assertEquals(PlacementStatus.Verified, verifiedPlacement.status)
            assertEquals(PlacementStatus.Verified, verifiedPlacement.recomputedStatus())
            val activeNpu = snap(
                LocalFocusState.Active("NPU (QNN)", npu = true),
                npuProbe = true,
                modelInstalled = true,
                placement = verifiedPlacement,
            )
            assertIs<FeatureState.Ready>(bridge.capabilityStates(activeNpu)[FeatureKey.FOCUS_NPU])
            // Without matching recomputed placement evidence it stays Degraded.
            val unverifiedPlacement = snap(
                LocalFocusState.Active("NPU (QNN)", npu = true),
                npuProbe = true,
                modelInstalled = true,
            )
            val degraded = assertIs<FeatureState.Degraded>(bridge.capabilityStates(unverifiedPlacement)[FeatureKey.FOCUS_NPU])
            assertEquals(ReasonCode.PLACEMENT_UNVERIFIED, degraded.reasonCode)
        } finally {
            Lang.set(prev)
        }
    }
}

private fun String.anyCyrillic(): Boolean = any { it in '\u0400'..'\u04FF' }
