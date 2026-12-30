package win.milmanart.xmusic.ui

import win.milmanart.xmusic.player.Progress
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNotNull
import kotlin.test.assertNull
import kotlin.test.assertTrue

class ClipSyncPolicyTest {

    @Test
    fun heardPositionSubtractsLatencyAndEqDelayAndExtrapolatesBounded() {
        val policy = ClipSyncPolicy()
        val p = Progress(positionMs = 5000, durationMs = 20000, latencyMs = 120, atMs = 1000, seekRevision = 2)
        // 5000 - 120 output latency - 40 EQ delay + (1200 - 1000)
        assertEquals(5040L, policy.heardPositionMs(p, playing = true, nowMs = 1200, eqDelayMs = 40))
        // Paused: no extrapolation.
        assertEquals(4840L, policy.heardPositionMs(p, playing = false, nowMs = 1200, eqDelayMs = 40))
        // Extrapolation is clamped to 1500 ms.
        assertEquals(6340L, policy.heardPositionMs(p, playing = true, nowMs = 10000, eqDelayMs = 40))
        // Never goes below zero.
        val late = p.copy(positionMs = 100, latencyMs = 200)
        assertEquals(0L, policy.heardPositionMs(late, playing = false, nowMs = 0, eqDelayMs = 0))
        // A stale progress read in the future does not extrapolate.
        assertEquals(4840L, policy.heardPositionMs(p, playing = true, nowMs = 900, eqDelayMs = 40))
    }

    @Test
    fun pausedSeeksBeyondToleranceAndShowsFrameAfterSeekLands() {
        val policy = ClipSyncPolicy()
        val p = Progress(positionMs = 1000, durationMs = 10000, seekRevision = 1, atMs = 0)
        val first = policy.decide(p, playing = false, nowMs = 0, clipPositionMs = 0, clipDurationMs = 10000)
        assertEquals(1000L, first.seekToMs)
        assertFalse(first.wantPlaying)
        assertFalse(first.showVideo)
        assertTrue(policy.seeking)
        // While the seek is in flight no duplicate seek is sent.
        assertNull(policy.decide(p, false, 10, 0, 10000).seekToMs)
        // Paused seek frames are accepted under a new epoch; paused seeks do not learn the lead.
        assertEquals(FrameDisposition.ACCEPTED, policy.onFrame(1, 1000, 20, 1000, playing = false))
        assertFalse(policy.seeking)
        assertEquals(250.0, policy.leadMs, 0.0)
        val shown = policy.decide(p, false, 30, 1000, 10000)
        assertNull(shown.seekToMs)
        assertTrue(shown.showVideo)
        assertEquals(1.0, shown.rate, 0.0)
        // Within the 50 ms paused tolerance: no seek.
        val near = Progress(positionMs = 1040, durationMs = 10000, seekRevision = 1, atMs = 0)
        val noSeek = policy.decide(near, false, 40, 1000, 10000)
        assertNull(noSeek.seekToMs)
        assertTrue(noSeek.showVideo)
    }

    @Test
    fun driftWithinThresholdCorrectsRateAndClamps() {
        fun decisionFor(aheadMs: Long): ClipSyncDecision {
            val policy = ClipSyncPolicy()
            val p = Progress(positionMs = 1000, durationMs = 10000, seekRevision = 1, atMs = 0)
            return policy.decide(p, playing = true, nowMs = 0, clipPositionMs = 1000 + aheadMs, clipDurationMs = 10000)
        }
        assertEquals(1.0, decisionFor(0).rate, 1e-9)
        assertEquals(1.0, decisionFor(20).rate, 1e-9)
        // Ahead of heard -> slower, clamped at 0.8.
        assertEquals(0.8, decisionFor(200).rate, 1e-9)
        // Behind heard -> faster, clamped at 1.25.
        assertEquals(1.25, decisionFor(-200).rate, 1e-9)
        assertEquals(0.925, decisionFor(50).rate, 1e-9)
        val drift = decisionFor(50)
        assertNull(drift.seekToMs)
        assertTrue(drift.showVideo)
        assertTrue(drift.wantPlaying)
        // At exactly the seek threshold the rate path is still used; beyond it we seek.
        assertNull(decisionFor(600).seekToMs)
        assertNotNull(decisionFor(601).seekToMs)
        assertNull(decisionFor(-600).seekToMs)
        assertNotNull(decisionFor(-601).seekToMs)
    }

    @Test
    fun bigDriftSeeksAheadByLearnedLeadAndLearnsSeekLatency() {
        val policy = ClipSyncPolicy()
        assertEquals(FrameDisposition.ACCEPTED, policy.onFrame(0, 2000, 900, 1000, playing = true))
        val p = Progress(positionMs = 1000, durationMs = 20000, seekRevision = 1, atMs = 0)
        val first = policy.decide(p, playing = true, nowMs = 1000, clipPositionMs = 2000, clipDurationMs = 20000)
        assertEquals(1250L, first.seekToMs)  // heard 1000 + initial lead 250
        assertTrue(policy.seeking)
        assertTrue(first.wantPlaying)
        // Frames from the old seek epoch are stale while seeking.
        assertEquals(FrameDisposition.STALE_EPOCH, policy.onFrame(0, 1300, 1050, 1050, playing = true))
        // Seek lands after 100 ms -> lead = (250 + 100) / 2 = 175.
        assertEquals(FrameDisposition.ACCEPTED, policy.onFrame(1, 1250, 1100, 1250, playing = true))
        assertFalse(policy.seeking)
        assertEquals(175.0, policy.leadMs, 1e-9)
        val second = policy.decide(p, playing = true, nowMs = 1200, clipPositionMs = 2500, clipDurationMs = 20000)
        assertEquals(1175L, second.seekToMs)  // heard 1000 + learned lead 175
    }

    @Test
    fun seekLeadIsBoundedAndEndGuardPreventsSeekingPastClipEnd() {
        val slow = ClipSyncPolicy()
        slow.onFrame(0, 2000, 0, 1000, playing = true)
        val p = Progress(positionMs = 1000, durationMs = 20000, seekRevision = 1, atMs = 0)
        assertEquals(1250L, slow.decide(p, true, 1000, 2000, 20000).seekToMs)
        // Seek took 99000 ms -> lead clamps to 1000 ms.
        slow.onFrame(1, 1250, 100000, 1250, playing = true)
        assertEquals(1000.0, slow.leadMs, 0.0)
        val clamped = slow.decide(p, true, 100100, 5000, 20000)
        assertEquals(2000L, clamped.seekToMs)  // heard 1000 + 1000

        val fast = ClipSyncPolicy()
        fast.onFrame(0, 2000, 0, 1000, playing = true)
        assertEquals(1250L, fast.decide(p, true, 1000, 2000, 20000).seekToMs)
        fast.onFrame(1, 1250, 1000, 1250, playing = true)  // 0 ms -> (250+0)/2 = 125
        assertEquals(125.0, fast.leadMs, 0.0)
        assertTrue(fast.leadMs >= 50.0 && fast.leadMs <= 1000.0)

        val endGuard = ClipSyncPolicy()
        val nearEnd = Progress(positionMs = 1900, durationMs = 5000, seekRevision = 1, atMs = 0)
        val decision = endGuard.decide(nearEnd, true, 0, 1000, 2000)
        assertEquals(1950L, decision.seekToMs)  // min(heard 1900 + lead 250, duration 2000 - 50)
    }

    @Test
    fun explicitSeekRevisionAndProgressEpochForceCorrection() {
        val policy = ClipSyncPolicy()
        val p0 = Progress(positionMs = 1000, durationMs = 10000, seekRevision = 5, atMs = 0)
        val d0 = policy.decide(p0, playing = true, nowMs = 0, clipPositionMs = 1200, clipDurationMs = 10000)
        assertNull(d0.seekToMs)
        assertFalse(d0.explicitSeek)
        assertEquals(5L, policy.lastAppliedSeekRevision)
        // Same position, new progress epoch: explicit flag set, but drift within paused tolerance doesn't seek.
        val same = p0.copy(seekRevision = 6)
        val dSame = policy.decide(same, true, 0, 1000, 10000)
        assertTrue(dSame.explicitSeek)
        assertNull(dSame.seekToMs)
        assertEquals(6L, policy.lastAppliedSeekRevision)
        // Seek 80 ms away (below 600 ms threshold) with a new epoch: corrected immediately.
        val moved = same.copy(positionMs = 1080, seekRevision = 7)
        val dMoved = policy.decide(moved, true, 0, 1000, 10000)
        assertTrue(dMoved.explicitSeek)
        assertEquals(1330L, dMoved.seekToMs)  // heard 1080 + lead 250
        assertTrue(policy.seeking)

        // A backward position jump (>500 ms) without a revision bump is also an explicit seek.
        val jump = ClipSyncPolicy()
        val before = Progress(positionMs = 5000, durationMs = 10000, seekRevision = 1, atMs = 0)
        jump.decide(before, true, 0, 5000, 10000)
        val after = before.copy(positionMs = 1000)
        val dj = jump.decide(after, true, 0, 5000, 10000)
        assertTrue(dj.explicitSeek)
        assertEquals(1250L, dj.seekToMs)
    }

    @Test
    fun staleLateAndOutOfOrderFramesAreRejected() {
        val policy = ClipSyncPolicy()
        assertEquals(FrameDisposition.ACCEPTED, policy.onFrame(0, 1000, 100, 1000, playing = true))
        assertEquals(FrameDisposition.OUT_OF_ORDER, policy.onFrame(0, 1000, 100, 1000, playing = true))
        assertEquals(FrameDisposition.OUT_OF_ORDER, policy.onFrame(0, 900, 100, 1000, playing = true))
        assertEquals(FrameDisposition.LATE, policy.onFrame(0, 700, 100, 1000, playing = true))  // < 1000 - 250
        assertEquals(FrameDisposition.OUT_OF_ORDER, policy.onFrame(0, 800, 100, 1000, playing = true))
        assertEquals(FrameDisposition.ACCEPTED, policy.onFrame(0, 1200, 100, 1000, playing = true))
        assertEquals(FrameDisposition.ACCEPTED, policy.onFrame(1, 500, 100, 0, playing = false))
        assertEquals(FrameDisposition.STALE_EPOCH, policy.onFrame(0, 900, 100, 0, playing = false))
        // Paused does not drop late frames (a paused seek may land behind a freshly extrapolated read).
        val paused = ClipSyncPolicy()
        assertEquals(FrameDisposition.ACCEPTED, paused.onFrame(0, 100, 100, 1000, playing = false))

        // While seeking, frames from the pre-seek epoch are stale.
        val seeking = ClipSyncPolicy()
        seeking.onFrame(0, 1000, 0, 1000, playing = false)
        val p = Progress(positionMs = 2000, durationMs = 10000, seekRevision = 1, atMs = 0)
        assertEquals(2000L, seeking.decide(p, false, 0, 1000, 10000).seekToMs)
        assertEquals(FrameDisposition.STALE_EPOCH, seeking.onFrame(0, 2000, 10, 2000, playing = false))
        assertEquals(FrameDisposition.ACCEPTED, seeking.onFrame(1, 2000, 20, 2000, playing = false))
        assertFalse(seeking.seeking)
    }

    @Test
    fun pauseResetsLeadAndSeekingState() {
        val policy = ClipSyncPolicy()
        policy.onFrame(0, 2000, 0, 1000, playing = true)
        val p = Progress(positionMs = 1000, durationMs = 10000, seekRevision = 1, atMs = 0)
        assertEquals(1250L, policy.decide(p, true, 1000, 2000, 10000).seekToMs)
        policy.onFrame(1, 1250, 1100, 1250, playing = true)
        assertEquals(175.0, policy.leadMs, 0.0)
        val paused = policy.decide(p, false, 1200, 1250, 10000)
        assertEquals(1000L, paused.seekToMs)
        assertFalse(paused.wantPlaying)
        assertEquals(250.0, policy.leadMs, 0.0)
        assertTrue(policy.seeking)
        policy.onFrame(2, 1000, 1300, 1000, playing = false)
        assertFalse(policy.seeking)
        assertEquals(250.0, policy.leadMs, 0.0)
    }

    @Test
    fun endOfClipHidesVideoAndRequestsPause() {
        val policy = ClipSyncPolicy()
        val p = Progress(positionMs = 10000, durationMs = 20000, seekRevision = 1, atMs = 0)
        val end = policy.decide(p, playing = true, nowMs = 0, clipPositionMs = 9000, clipDurationMs = 5000)
        assertFalse(end.showVideo)
        assertFalse(end.wantPlaying)
        assertNull(end.seekToMs)
        // Seeking back before the clip end makes the video eligible again.
        val back = p.copy(positionMs = 1000, seekRevision = 2)
        val rewind = policy.decide(back, playing = false, nowMs = 0, clipPositionMs = 1000, clipDurationMs = 5000)
        assertEquals(1000L, rewind.seekToMs)
        policy.onFrame(1, 1000, 10, 1000, playing = false)
        val shown = policy.decide(back, playing = false, nowMs = 20, clipPositionMs = 1000, clipDurationMs = 5000)
        assertTrue(shown.showVideo)
    }

    @Test
    fun clipPositionExtrapolatesOnlyWhilePlayingAndIsBounded() {
        val policy = ClipSyncPolicy()
        assertNull(policy.estimateClipPosition(null, 0, 100, true))
        assertEquals(1020L, policy.estimateClipPosition(1000, 500, 520, true, 1.0))
        assertEquals(1022L, policy.estimateClipPosition(1000, 500, 520, true, 1.1))
        assertEquals(1250L, policy.estimateClipPosition(1000, 500, 5000, true, 1.0))
        assertEquals(1000L, policy.estimateClipPosition(1000, 500, 5000, false, 1.0))
        assertEquals(1000L, policy.estimateClipPosition(1000, 500, 400, true, 1.0))
    }

    @Test
    fun explicitSeekWhilePausedAtSamePositionStillSeeks() {
        val policy = ClipSyncPolicy()
        policy.onFrame(0, 5000, 0, 0, playing = false)
        val rev = Progress(positionMs = 5000, durationMs = 10000, seekRevision = 1, atMs = 0)
        val first = policy.decide(rev, false, 0, 5000, 10000)
        assertNull(first.seekToMs)
        val next = policy.decide(rev.copy(seekRevision = 2), false, 0, 5000, 10000)
        assertTrue(next.explicitSeek)
        assertEquals(5000L, next.seekToMs)
        assertTrue(policy.seeking)
    }
}
