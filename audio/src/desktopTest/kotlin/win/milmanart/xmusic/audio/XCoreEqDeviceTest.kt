package win.milmanart.xmusic.audio

import win.milmanart.xmusic.audio.dsp.EqPresets
import win.milmanart.xmusic.audio.dsp.EqProfile
import java.io.File
import kotlin.test.Test
import kotlin.test.assertFalse
import kotlin.test.assertTrue
import kotlin.test.fail

/**
 * JNI coverage for the W1-A native audio core additions on desktop: output device enumeration/selection
 * (P6.3) and FIR EQ installation (P8).
 */
class XCoreEqDeviceTest {
    private fun requireNativeLibrary() {
        val rawDir = System.getProperty("xmusic.xcore.dir")?.trim()?.takeIf { it.isNotEmpty() }
            ?: fail(
                "xmusic.xcore.dir is not set: run from unified/ with " +
                    "`-PxcoreDir=native/xcore/build/windows-x64` (the root build forwards it to desktopTest)",
            )
        val os = System.getProperty("os.name").orEmpty()
        val libName = when {
            os.contains("Mac", ignoreCase = true) || os.contains("Darwin", ignoreCase = true) -> "libxcore.dylib"
            os.contains("Win", ignoreCase = true) -> "xcore.dll"
            else -> "libxcore.so"
        }
        val file = File(rawDir, libName)
        assertTrue(
            file.isFile,
            "xcore native library is missing at ${file.absolutePath}; build it with " +
                "native/xcore/scripts/build_windows.cmd or pass -PxcoreDir=<dir containing $libName>",
        )
    }

    @Test
    fun listOutputDevicesReturnsWellFormedEntriesAndNoThrow() {
        requireNativeLibrary()
        val engine = createAudioEngine()
        try {
            val devices = engine.listOutputDevices()
            for (d in devices) {
                assertTrue(d.id.isNotBlank(), "device id must not be blank: $d")
                assertTrue(d.name.isNotBlank(), "device name must not be blank: $d")
            }
            assertTrue(devices.count { it.isDefault } <= 1, "at most one default device: $devices")
        } finally {
            engine.close()
        }
    }

    @Test
    fun setOutputDeviceUnknownFallsBackCleanly() {
        requireNativeLibrary()
        val engine = createAudioEngine()
        try {
            // An unknown id is stored and only resolved when the device is (re)opened, where it falls back
            // to the system default instead of throwing.
            engine.setOutputDevice("non-existent-device-id")
            assertTrue(engine.setOutputDevice(null), "selecting the system default device must succeed")
        } finally {
            engine.close()
        }
    }

    @Test
    fun repeatedEngineCreateDestroyAndEqToggles() {
        requireNativeLibrary()
        repeat(12) { i ->
            val engine = createAudioEngine()
            try {
                when (i % 3) {
                    0 -> {
                        assertTrue(engine.setEqProfile(EqProfile.preset(EqPresets.BASS)))
                        assertTrue(engine.setEqProfile(EqProfile.preset(EqPresets.FLAT)))
                    }
                    1 -> {
                        if (i % 6 == 1) engine.listOutputDevices()
                        assertTrue(engine.setOutputDevice("non-existent-device-id"))
                        assertTrue(engine.setOutputDevice(null))
                    }
                    else -> assertFalse(engine.setEqTaps(FloatArray(123)))
                }
            } finally {
                engine.close()
            }
        }
    }

    @Test
    fun setEqProfileAppliesAndClearsWithoutError() {
        requireNativeLibrary()
        val engine = createAudioEngine()
        try {
            assertTrue(engine.setEqProfile(EqProfile.preset(EqPresets.BASS)), "bass FIR must be accepted")
            assertTrue(engine.setEqProfile(EqProfile.preset(EqPresets.FLAT)), "flat profile must disable the EQ")
            assertFalse(engine.setEqTaps(FloatArray(123)), "non power-of-two taps must be rejected")
            assertFalse(engine.setEqTaps(FloatArray(4097)), "taps above 4096 must be rejected before allocation")
        } finally {
            engine.close()
        }
        // Calls after close must be safe no-ops that report failure instead of crashing.
        assertFalse(engine.setEqProfile(EqProfile.preset(EqPresets.BASS)))
        assertFalse(engine.setEqTaps(FloatArray(64)))
        assertFalse(engine.setOutputDevice(null))
        assertTrue(engine.listOutputDevices().isEmpty())
    }
}
