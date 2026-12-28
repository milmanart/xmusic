package win.milmanart.xmusic.player

import win.milmanart.xmusic.innertube.AudioFormat
import win.milmanart.xmusic.innertube.FileIdentity
import win.milmanart.xmusic.innertube.Song
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotEquals
import kotlin.test.assertNull
import kotlin.test.assertTrue

class DownloadRepresentationTest {
    private fun identity(
        videoId: String = "vid",
        itag: Int = 251,
        codec: String = "opus",
        container: String = "webm",
        profile: String = "",
        contentLength: Long = 1000L,
        indexEnd: Long = 100L,
        lastModified: String? = "v1",
    ) = FileIdentity(videoId, itag, codec, container, profile, contentLength, indexEnd, lastModified)

    @Test
    fun rangeDecisionValid206And200() {
        assertEquals(
            DownloadRangeDecision.Ok(1_000L),
            evaluateDownloadRange(206, "bytes 0-999/5000", 0L, 999L, 5000L),
        )
        assertEquals(
            DownloadRangeDecision.Ok(500L),
            evaluateDownloadRange(206, "bytes 0-499/5000", 0L, 999L, 5000L),
        )
        assertEquals(
            DownloadRangeDecision.Ok(5000L),
            evaluateDownloadRange(200, null, 0L, 999L, 5000L),
        )
        assertEquals(
            DownloadRangeDecision.Ok(5000L),
            evaluateDownloadRange(200, "bytes 0-4999/5000", 0L, 999L, 5000L),
        )
    }

    @Test
    fun mismatchedTotalAndRangeAreRepresentationLoss() {
        assertEquals(
            DownloadRangeDecision.Lost("range_total_mismatch"),
            evaluateDownloadRange(206, "bytes 0-999/4999", 0L, 999L, 5000L),
        )
        assertEquals(
            DownloadRangeDecision.Lost("range_start_mismatch"),
            evaluateDownloadRange(206, "bytes 10-999/5000", 0L, 999L, 5000L),
        )
        assertEquals(
            DownloadRangeDecision.Lost("range_end_mismatch"),
            evaluateDownloadRange(206, "bytes 0-1200/5000", 0L, 999L, 5000L),
        )
        assertEquals(
            DownloadRangeDecision.Lost("missing_content_range"),
            evaluateDownloadRange(206, null, 0L, 999L, 5000L),
        )
        assertEquals(
            DownloadRangeDecision.Lost("range_ignored"),
            evaluateDownloadRange(200, null, 1000L, 1999L, 5000L),
        )
        assertEquals(
            DownloadRangeDecision.Lost("range_unsatisfiable"),
            evaluateDownloadRange(416, null, 0L, 999L, 5000L),
        )
    }

    @Test
    fun refusalAndTransportStatusesAreDistinct() {
        for (code in listOf(401, 403, 410)) {
            assertEquals(DownloadRangeDecision.Refused(code), evaluateDownloadRange(code, null, 0L, 999L, 5000L))
        }
        assertEquals(DownloadRangeDecision.Retryable(500), evaluateDownloadRange(500, null, 0L, 999L, 5000L))
        assertEquals(DownloadRangeDecision.Retryable(429), evaluateDownloadRange(429, null, 0L, 999L, 5000L))
    }

    @Test
    fun truncatedAndEmpty200Or206AreNeverComplete() {
        // A 200 response declares the full total; EOF before it is truncated, an empty body is empty.
        val plan = evaluateDownloadRange(200, null, 0L, 999L, 5000L)
        assertEquals(DownloadRangeDecision.Ok(5000L), plan)
        assertEquals(DownloadBodyState.EMPTY, downloadBodyState(0L, 5000L))
        assertEquals(DownloadBodyState.TRUNCATED, downloadBodyState(4999L, 5000L))
        assertEquals(DownloadBodyState.COMPLETE, downloadBodyState(5000L, 5000L))
        assertEquals(DownloadBodyState.OVERRUN, downloadBodyState(5001L, 5000L))

        val rangePlan = evaluateDownloadRange(206, "bytes 100-199/5000", 100L, 199L, 5000L)
        assertEquals(DownloadRangeDecision.Ok(200L), rangePlan)
        assertEquals(DownloadBodyState.EMPTY, downloadBodyState(0L, 100L))
        assertEquals(DownloadBodyState.TRUNCATED, downloadBodyState(99L, 100L))
        assertEquals(DownloadBodyState.COMPLETE, downloadBodyState(100L, 100L))
    }

    @Test
    fun identityMatchRequiresAllEightFields() {
        val base = identity()
        assertTrue(sameDownloadIdentity(base, identity()))
        val variants = listOf(
            identity(videoId = "other"),
            identity(itag = 250),
            identity(codec = "aac"),
            identity(container = "mp4"),
            identity(profile = "lc"),
            identity(contentLength = 1001L),
            identity(indexEnd = 101L),
            identity(lastModified = "v2"),
            identity(lastModified = null),
        )
        for (variant in variants) {
            assertFalse(sameDownloadIdentity(base, variant), "identity mismatch must be detected: $variant")
            assertNotEquals(base, variant)
        }
        assertFalse(sameDownloadIdentity(identity(lastModified = null), identity(lastModified = "v1")))
    }

    @Test
    fun adWaitHonorsAvailableAtAndExpiry() {
        val future = waveStream("vid", availableAtMs = 5_000L).copy(expiresAtMs = 20_000L)
        assertEquals(5_000L, downloadAdWaitMs(future, 0L))
        assertEquals(0L, downloadAdWaitMs(future, 6_000L))
        val expired = future.copy(expiresAtMs = 4_000L)
        assertNull(downloadAdWaitMs(expired, 4_000L))
        assertTrue(downloadAdWaitMs(future.copy(expiresAtMs = Long.MAX_VALUE), 10_000L) != null)
        assertEquals(0L, downloadAdWaitMs(future.copy(expiresAtMs = Long.MAX_VALUE), 10_000L))
        assertNull(downloadAdWaitMs(future.copy(expiresAtMs = 3_000L), 10_000L))
    }

    @Test
    fun additiveContractsHaveExpectedDefaults() {
        val song = Song("vid", "Title")
        val download = Download(song, bytes = 100L, manual = true)
        assertNull(download.format)
        assertEquals("network", download.source)
        val state = DownloadState()
        assertEquals(0L, state.smartBytes)
        assertEquals(0L, state.manualBytes)
        assertEquals(0, state.manualCount)
        assertEquals(FolderState(), state.folder)
        assertTrue(state.unavailableIds.isEmpty())
        val file = object : OfflineFile {
            override val length: Long = 1L
            override fun read(offset: Long, buffer: ByteArray, count: Int) = Unit
            override fun close() = Unit
        }
        assertNull(file.format)
        assertEquals("network", file.source)
        val lost = DownloadRepresentationLost(identity())
        assertEquals("vid", lost.identity.videoId)
        assertEquals(251, lost.identity.itag)
        val fmt = AudioFormat(codec = "aac", container = "mp4", itag = 141, kbps = 256, profile = "lc")
        assertEquals(fmt, Download(song, 1L, false, format = fmt, source = "folder").format)
    }
}
