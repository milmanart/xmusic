package win.milmanart.xmusic.offload

import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.runBlocking
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audio.AudioTrack
import win.milmanart.xmusic.audio.ClusterInfo
import win.milmanart.xmusic.audio.TrackInfo
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertTrue

class OffloadClientFocusTest {
    private class FakeControlledFocus(
        override val backendLabel: String = "GPU (DirectML)",
    ) : DesktopLocalFocusControl {
        val stateFlow = MutableStateFlow<LocalFocusState>(LocalFocusState.Idle)
        override val state: StateFlow<LocalFocusState> = stateFlow
        val activeCalls = ArrayList<Boolean>()
        var seekCalls = 0
        var trackChanges = 0

        override fun setActive(active: Boolean, now: () -> OffloadNow?) {
            activeCalls.add(active)
        }
        override fun onSeek() { seekCalls++ }
        override fun onTrackChanged() { trackChanges++ }
    }

    private class PlainFocus : LocalFocus {
        val stateFlow = MutableStateFlow<LocalFocusState>(LocalFocusState.Idle)
        override val state: StateFlow<LocalFocusState> = stateFlow
        override fun setActive(active: Boolean, now: () -> OffloadNow?) = Unit
        override fun onSeek() = Unit
        override fun onTrackChanged() = Unit
    }

    private fun track(): AudioTrack = object : AudioTrack {
        override val id: Long = 1L
        override fun feed(offset: Long, data: ByteArray, off: Int, len: Int): Int = 0
        override fun nextFetch(maxLen: Int): LongRange? = null
        override fun setFetchLimitMs(ms: Long) = Unit
        override fun info(): TrackInfo = TrackInfo(
            headerReady = true, error = false, sampleRate = 48_000, channels = 2, preSkip = 0,
            clusters = 1, durationSamples = 96_000L, contentLength = 1_000L,
            bytesResident = 1_000L, pcmBytes = 0L, decodedUntil = 96_000L,
        )
        override fun release() = Unit
        override fun readBytes(offset: Long, dst: ByteArray, len: Int): Int = 0
        override fun clusterAt(sample: Long): ClusterInfo? = null
        override fun instWrite(epoch: Int, firstSample: Long, pcm: ShortArray, frames: Int, host: Boolean): Boolean = false
        override fun instReset(host: Boolean): Int = 1
        override fun instReadyUntil(from: Long, host: Boolean): Long = from
        override fun hostInstSelected(): Boolean = false
    }

    private suspend fun awaitTrue(timeoutMs: Long = 2_000L, condition: () -> Boolean): Boolean {
        val deadline = Platform.monoMs() + timeoutMs
        while (Platform.monoMs() < deadline) {
            if (condition()) return true
            delay(10)
        }
        return condition()
    }

    @Test
    fun transientBadgesUseTruthfulBackendLabelsInsteadOfHardcodedNpu() = runBlocking {
        val focus = FakeControlledFocus("CPU (ONNX Runtime)")
        val client = OffloadClient(connect = { null }, localFocus = focus)
        try {
            client.setEnabled(true)
            assertTrue(awaitTrue { client.focusBadge() != null })
            focus.stateFlow.value = LocalFocusState.Downloading(42, 42L, 100L)
            val downloading = assertNotNull(client.focusBadge())
            assertTrue(downloading.contains("CPU (ONNX Runtime)"), downloading)
            assertTrue(downloading.contains("42%"), downloading)
            assertFalse(downloading.contains("НПУ") || downloading.contains("NPU"), downloading)
            focus.stateFlow.value = LocalFocusState.Loading
            val loading = assertNotNull(client.focusBadge())
            assertTrue(loading.contains("CPU (ONNX Runtime)"), loading)
            assertFalse(loading.contains("НПУ") || loading.contains("NPU"), loading)
            focus.stateFlow.value = LocalFocusState.Compiling
            val compiling = assertNotNull(client.focusBadge())
            assertTrue(compiling.contains("CPU (ONNX Runtime)"), compiling)
            assertFalse(compiling.contains("НПУ") || compiling.contains("NPU"), compiling)
            focus.stateFlow.value = LocalFocusState.Active("GPU (DirectML)", npu = false)
            assertEquals("GPU (DirectML)", client.focusBadge())
        } finally {
            client.close()
        }
    }

    @Test
    fun plainLocalFocusWithoutDesktopLabelUsesNeutralTransientBadge() = runBlocking {
        val focus = PlainFocus()
        val client = OffloadClient(connect = { null }, localFocus = focus)
        try {
            client.setEnabled(true)
            assertTrue(awaitTrue { client.focusBadge() != null })
            focus.stateFlow.value = LocalFocusState.Downloading(7, 7L, 100L)
            val badge = assertNotNull(client.focusBadge())
            assertFalse(badge.contains("НПУ") || badge.contains("NPU"), badge)
            assertTrue(badge.contains("7%"), badge)
            focus.stateFlow.value = LocalFocusState.Loading
            val loading = assertNotNull(client.focusBadge())
            assertFalse(loading.contains("НПУ") || loading.contains("NPU"), loading)
        } finally {
            client.close()
        }
    }

    @Test
    fun localOnlyTrackRunsLocalFocusWithoutConnectOrHostTransport() = runBlocking {
        val focus = FakeControlledFocus("CPU (ONNX Runtime)")
        val client = OffloadClient(connect = { null }, localFocus = focus)
        val t = track()
        try {
            focus.stateFlow.value = LocalFocusState.Active("CPU (ONNX Runtime)", npu = false)
            client.now = {
                OffloadNow(
                    track = t,
                    trackId = "aac1",
                    itag = "140",
                    durationSamples = 96_000L,
                    cursor = 0L,
                    playing = true,
                    transportEligible = false,
                    localFocusEligible = true,
                )
            }
            client.setEnabled(true)
            assertTrue(awaitTrue { focus.activeCalls.contains(true) }, "local Focus must activate without Connect: ${focus.activeCalls}")
            assertTrue(awaitTrue { client.status.value == OffloadStatus.ACTIVE })
        } finally {
            client.close()
        }
    }
}
