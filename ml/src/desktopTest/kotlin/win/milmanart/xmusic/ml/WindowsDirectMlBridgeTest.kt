package win.milmanart.xmusic.ml

import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.capability.FeatureKey
import win.milmanart.xmusic.capability.FeatureState
import win.milmanart.xmusic.capability.ReasonCode
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertIs
import kotlin.test.assertTrue

class WindowsDirectMlBridgeTest {

    @Test
    fun unwiredBridgeReportsHonestUnavailableStatus(): Unit = runBlocking {
        val bridge = UnwiredWindowsDirectMlBridge
        assertEquals("windows-directml-unwired", bridge.id)
        assertEquals("0.0.0-stub", bridge.version)

        val status = bridge.adapterStatus()
        assertFalse(status.wired)
        assertFalse(status.ortAvailable)
        assertFalse(status.directMlProviderAvailable)
        assertFalse(status.ready)
        assertEquals(ReasonCode.ADAPTER_NOT_WIRED, status.reasonCode)
        assertTrue(status.message.contains("DirectML"))

        val probe = bridge.probe()
        assertFalse(probe.available)
        assertTrue(probe.devices.isEmpty())
        assertTrue(probe.unavailableReason.contains("DirectML"))
        assertTrue(bridge.devices().isEmpty())

        val device = testDevice(accelerator = Accelerator.GPU, backend = Backend.ORT_DML, os = "windows-11")
        val descriptor = testDescriptor()
        assertIs<RuntimeSupport.Unsupported>(bridge.supports(descriptor, device))
    }

    @Test
    fun unwiredBridgeRejectsLoadWithRuntimeUnavailable(): Unit = runBlocking {
        val device = testDevice()
        val descriptor = testDescriptor()
        val registry = MlModelRegistry(ModelManifest(models = listOf(descriptor)))
        val installed = registry.install(
            descriptor.id, descriptor.version, device, consent = true,
            source = MapArtifactSource(mapOf("model.onnx" to byteArrayOf(1, 2, 3, 4, 5, 6, 7, 8))),
        )
        assertTrue(installed is InstallResult.Installed, "expected Installed, got $installed")
        val model = (installed as InstallResult.Installed).model
        val error = try {
            UnwiredWindowsDirectMlBridge.load(model, device)
            null
        } catch (e: MlException) {
            e
        }
        assertTrue(error != null)
        assertEquals(MlErrorCode.RUNTIME_UNAVAILABLE, error.code)
    }

    @Test
    fun capabilitiesAreUnavailableNotReady() {
        val states = UnwiredWindowsDirectMlBridge.capabilityStates()
        assertEquals(setOf(FeatureKey.FOCUS_LOCAL, FeatureKey.FOCUS_GPU, FeatureKey.FOCUS_NPU), states.keys)
        val isWindows = Platform.name.lowercase().let { it.contains("windows") || it.contains("win") }
        for ((key, state) in states) {
            assertFalse(state.isUsable, "$key must not be usable while the bridge is unwired: $state")
            assertIs<FeatureState.Unavailable>(state)
        }
        val gpu = assertIs<FeatureState.Unavailable>(states.getValue(FeatureKey.FOCUS_GPU))
        assertEquals(if (isWindows) ReasonCode.ADAPTER_NOT_WIRED else ReasonCode.PLATFORM_UNSUPPORTED, gpu.reasonCode)
        val local = assertIs<FeatureState.Unavailable>(states.getValue(FeatureKey.FOCUS_LOCAL))
        assertEquals(ReasonCode.ADAPTER_NOT_WIRED, local.reasonCode)
        val npu = assertIs<FeatureState.Unavailable>(states.getValue(FeatureKey.FOCUS_NPU))
        assertEquals(ReasonCode.PLATFORM_UNSUPPORTED, npu.reasonCode)
    }
}
