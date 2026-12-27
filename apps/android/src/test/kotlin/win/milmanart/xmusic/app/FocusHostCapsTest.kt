package win.milmanart.xmusic.app

import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import win.milmanart.xmusic.ml.AndroidFocusBridge
import win.milmanart.xmusic.offload.LocalFocusState
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

/** Spec B4-5: the `host_available`/`host_load` caps the broker sees. */
class FocusHostCapsTest {
    @Test
    fun roundLoadIsRoundedToFivePercent() {
        assertEquals(0.0, FocusHostCaps.roundLoad(0.0))
        assertEquals(0.05, FocusHostCaps.roundLoad(0.03))
        assertEquals(0.05, FocusHostCaps.roundLoad(0.07))
        assertEquals(0.1, FocusHostCaps.roundLoad(0.08))
        assertEquals(0.95, FocusHostCaps.roundLoad(0.96))
        assertEquals(1.0, FocusHostCaps.roundLoad(1.0))
        // Out-of-range inputs never exceed the broker's 0..1.
        assertEquals(0.0, FocusHostCaps.roundLoad(-1.0))
        assertEquals(1.0, FocusHostCaps.roundLoad(3.0))
    }

    @Test
    fun availableNeedsEnabledModelOrMockAndHeadroom() {
        assertFalse(FocusHostCaps.available(enabled = false, modelReady = true, mock = false, load = 0.0))
        assertFalse(FocusHostCaps.available(enabled = true, modelReady = false, mock = false, load = 0.0))
        assertFalse(FocusHostCaps.available(enabled = true, modelReady = true, mock = false, load = 0.9))
        assertTrue(FocusHostCaps.available(enabled = true, modelReady = true, mock = false, load = 0.85))
        // The QA mock has no model but must still advertise availability.
        assertTrue(FocusHostCaps.available(enabled = true, modelReady = false, mock = true, load = 0.0))
    }

    @Test
    fun hostWarmupFailureAndServiceLossNeverClaimReady() {
        val bridge = AndroidFocusBridge(null)
        fun host(
            hostEnabled: Boolean = true,
            hostModelReady: Boolean = true,
            hostDevice: String? = "NPU (QNN)",
            moduleEnabled: Boolean? = true,
            artifactsChecked: Boolean = true,
            modelInstalled: Boolean = true,
            benchmarking: Boolean = false,
            hostFailed: Boolean = false,
            hostServiceReady: Boolean = true,
            hostConnected: Boolean = true,
            hostBusy: Boolean = false,
            rtcReady: Boolean = true,
        ): FeatureState = bridge.capabilityStates(
            localFocusSnapshot(
                state = LocalFocusState.Idle,
                npuProbe = true,
                gpuProbe = null,
                modelInstalled = modelInstalled,
                rtcReady = rtcReady,
                hostEnabled = hostEnabled,
                hostModelReady = hostModelReady,
                hostDevice = hostDevice,
                otherHostName = "PC",
                moduleEnabled = moduleEnabled,
                artifactsChecked = artifactsChecked,
                benchmarking = benchmarking,
                hostFailed = hostFailed,
                hostServiceReady = hostServiceReady,
                hostConnected = hostConnected,
                hostBusy = hostBusy,
            ),
        ).getValue(FeatureKey.FOCUS_HOST)

        // Off is honest and wired.
        assertEquals(ReasonCode.DISABLED_BY_USER, assertIs<FeatureState.Unavailable>(host(hostEnabled = false)).reasonCode)
        // Missing RTC wins over everything.
        assertEquals(ReasonCode.RUNTIME_MISSING, assertIs<FeatureState.Unavailable>(host(rtcReady = false)).reasonCode)
        // Service refusal/deferred and loss never claim readiness.
        assertEquals(ReasonCode.SERVICE_UNAVAILABLE, assertIs<FeatureState.Unavailable>(host(hostServiceReady = false)).reasonCode)
        // Disconnected / deferred / busy are SERVICE_UNAVAILABLE and recover to Ready.
        assertEquals(ReasonCode.SERVICE_UNAVAILABLE, assertIs<FeatureState.Unavailable>(host(hostConnected = false)).reasonCode)
        assertEquals(ReasonCode.SERVICE_UNAVAILABLE, assertIs<FeatureState.Unavailable>(host(hostBusy = true)).reasonCode)
        assertEquals("NPU (QNN) -> PC", assertIs<FeatureState.Ready>(host()).detail)
        assertEquals("NPU (QNN) -> PC", assertIs<FeatureState.Ready>(host(hostConnected = true, hostBusy = false)).detail)
        // Missing/disabled module or failed/closed model is MODEL_MISSING.
        assertEquals(ReasonCode.MODEL_MISSING, assertIs<FeatureState.Unavailable>(host(moduleEnabled = false)).reasonCode)
        assertEquals(ReasonCode.MODEL_MISSING, assertIs<FeatureState.Unavailable>(host(moduleEnabled = null)).reasonCode)
        assertEquals(ReasonCode.MODEL_MISSING, assertIs<FeatureState.Unavailable>(host(hostFailed = true)).reasonCode)
        assertEquals(
            ReasonCode.MODEL_MISSING,
            assertIs<FeatureState.Unavailable>(host(hostModelReady = false, modelInstalled = false, hostDevice = null)).reasonCode,
        )
        // Warming, benchmark candidate sessions, unchecked artifacts and blank device stay Probing.
        assertEquals(FeatureState.Probing, host(hostModelReady = false, hostDevice = null))
        assertEquals(FeatureState.Probing, host(hostModelReady = false, benchmarking = true))
        assertEquals(FeatureState.Probing, host(hostModelReady = true, benchmarking = true))
        assertEquals(FeatureState.Probing, host(hostModelReady = true, hostDevice = null))
        assertEquals(FeatureState.Probing, host(hostModelReady = true, hostDevice = "  "))
        assertEquals(FeatureState.Probing, host(hostModelReady = false, modelInstalled = false, artifactsChecked = false, hostDevice = null))
        // Headroom boundary uses the existing FocusHostCaps threshold.
        assertTrue(FocusHostCaps.available(enabled = true, modelReady = true, mock = false, load = 0.89))
        assertFalse(FocusHostCaps.available(enabled = true, modelReady = true, mock = false, load = 0.9))
    }
}
