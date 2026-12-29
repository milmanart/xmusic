package win.milmanart.xmusic.offload.host

import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.cancel
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.JsonPrimitive
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.contentOrNull
import kotlinx.serialization.json.put
import win.milmanart.xmusic.offload.LinkState
import win.milmanart.xmusic.offload.XaFrame
import kotlin.math.abs
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertTrue
import kotlin.test.fail
import kotlin.time.TimeSource

/** Protocol budgets shrunk so the suite runs in a second or two; the production numbers are [HostTiming]'s defaults. */
private fun fastTiming(
    earlyMaxBytes: Int = 8 * 1024 * 1024,
    idleGcMs: Long = 60_000L,
) = HostTiming(
    jobWaitMs = 20L,
    bufferPollMs = 2L,
    needIdleMs = 30L,
    needRepeatMs = 150L,
    earlyHoldMs = 100L,
    earlyMaxBytes = earlyMaxBytes,
    idleCloseMs = 200L,
    idleGcMs = idleGcMs,
)

private val FAST = fastTiming()

private val STEP = HostGrid.STEP_48.toLong()
private val TRIM = HostGrid.TRIM_48.toLong()

private fun JsonObject.strOf(name: String): String? = (this[name] as? JsonPrimitive)?.contentOrNull

private fun JsonObject.longOf(name: String): Long? =
    (this[name] as? JsonPrimitive)?.contentOrNull?.toLongOrNull()

/** A core, its fake link and the sources it made, with helpers to speak the protocol of docs/ARCHITECTURE.md §7. */
private class Harness(
    val total: Long = 3 * STEP,
    timing: HostTiming = FAST,
) {
    val link = HostTestLink()
    val separator = HostTestSeparator()
    val sources = mutableListOf<HostTestSource>()

    /** Applied to every source at creation, on the core's lane (a gap must exist before the first decode). */
    var sourceConfig: (HostTestSource) -> Unit = {}

    private val supervisor = SupervisorJob()
    private val scope = CoroutineScope(Dispatchers.Default + supervisor)
    private val started = TimeSource.Monotonic.markNow()

    /** The host's monotonic clock, without Android's `Platform.monoMs` (not mocked in host tests). */
    fun now(): Long = started.elapsedNow().inWholeMilliseconds

    val core = FocusHostCore(
        scope = scope,
        sourceFactory = HostSourceFactory { contentLength, _ ->
            HostTestSource(total, contentLength, bytesPerSample = 1).also {
                sourceConfig(it)
                sources.add(it)
            }
        },
        separator = separator,
        clock = { now() },
        dispatcher = Dispatchers.Unconfined,
        log = {},
        timing = timing,
    )

    fun attach(link: HostTestLink = this.link, sid: String = "s1") = core.attach("dev-$sid", sid, link)

    fun close() = supervisor.cancel()

    suspend fun awaitLoop() {
        core.onLoop { }
    }

    fun open(
        job: Int = 1,
        epoch: Int = 1,
        from: Long = 0L,
        until: Long = total,
        contentLength: Long = total,
        initSize: Long = 0L,
    ) = link.pushCtrl(openMsg(job, epoch, from, until, contentLength, total, initSize))

    /** The client's clusters: SRC_DATA frames covering [from, to) of the content. */
    fun feed(
        job: Int = 1,
        epoch: Int = 1,
        from: Long = 0L,
        to: Long = total,
        kind: Int = XaFrame.KIND_SRC_DATA,
        chunk: Int = 30_000,
    ) {
        var at = from
        var seq = 0
        while (at < to) {
            val n = minOf(chunk.toLong(), to - at).toInt()
            val last = at + n >= to
            link.push(
                XaFrame(kind, if (last) XaFrame.FLAG_LAST else 0, job, epoch, at, seq++, ByteArray(n)),
            )
            at += n
        }
    }

    /** Left-channel samples by absolute track offset, from the INST_PCM frames of [epoch]. */
    fun leftSamples(epoch: Int = 1): Map<Long, Int> {
        val out = HashMap<Long, Int>()
        for (frame in link.frames.value) {
            if (frame.kind != XaFrame.KIND_INST_PCM || frame.epoch != epoch) continue
            val frames = frame.payload.size / 4
            for (i in 0 until frames) {
                val lo = frame.payload[4 * i].toInt() and 0xFF
                val hi = frame.payload[4 * i + 1].toInt()
                out[frame.offset + i] = (hi shl 8) or lo
            }
        }
        return out
    }

    fun messages(type: String): List<JsonObject> = link.ctrl.value.filter { it.strOf("t") == type }

    fun lastReadyUntil(): Long = messages("job.ready").lastOrNull()?.longOf("until") ?: -1L

    /** One past the last sample the host has sent for [epoch]. */
    fun emittedEnd(epoch: Int = 1): Long = link.frames.value
        .filter { it.kind == XaFrame.KIND_INST_PCM && it.epoch == epoch }
        .maxOfOrNull { it.offset + it.payload.size / 4 } ?: -1L
}

private fun openMsg(
    job: Int,
    epoch: Int = 1,
    from: Long = 0,
    until: Long,
    contentLength: Long,
    duration: Long,
    initSize: Long = 0,
    codec: String = "opus",
    container: String = "webm",
    sr: Long = 48_000,
    channels: Long = 2,
    omit: Set<String> = emptySet(),
): JsonObject = buildJsonObject {
    put("t", "job.open")
    if ("job" !in omit) put("job", job)
    if ("epoch" !in omit) put("epoch", epoch)
    put("track_id", "track")
    if ("codec" !in omit) put("codec", codec)
    if ("container" !in omit) put("container", container)
    if ("sr" !in omit) put("sr", sr)
    if ("channels" !in omit) put("channels", channels)
    if ("content_length" !in omit) put("content_length", contentLength)
    if ("init_size" !in omit) put("init_size", initSize)
    if ("duration_samples" !in omit) put("duration_samples", duration)
    put("from", from)
    put("until", until)
}

private fun windowMsg(job: Int, epoch: Int, from: Long, until: Long, seek: Boolean = false): JsonObject =
    buildJsonObject {
        put("t", if (seek) "job.seek" else "job.window")
        put("job", job)
        put("epoch", epoch)
        put("from", from)
        put("until", until)
    }

private suspend fun waitUntil(timeoutMs: Long = 10_000, what: String = "condition", cond: () -> Boolean) {
    val mark = TimeSource.Monotonic.markNow()
    while (!cond()) {
        if (mark.elapsedNow().inWholeMilliseconds > timeoutMs) fail("timeout waiting for $what")
        delay(2)
    }
}

class FocusHostCoreTest {

    // ---- AC-B2-1 -------------------------------------------------------------------------------------------------

    @Test
    fun acB2_1_instrumentalIsHalfTheSourceOnTheSameSamples() = runBlocking {
        val h = Harness(total = 3 * STEP)
        try {
            h.attach()
            h.awaitLoop()
            val from = 1_000L
            val until = 2 * STEP + 5_000
            h.open(from = from, until = until)
            h.awaitLoop()
            h.feed(to = h.total)
            waitUntil(what = "two finished segments") { h.messages("job.ready").size >= 2 }

            val pcm = h.leftSamples()
            for (i in from until until) assertTrue(pcm.containsKey(i), "sample $i was not sent")

            var bestLag = 0
            var bestError = Double.MAX_VALUE
            for (lag in -3..3) {
                var maxError = 0.0
                for (i in from until until) {
                    val got = pcm[i] ?: continue
                    val expected = HostTestSource.pcmAt(i + lag).toInt() / 2
                    maxError = maxOf(maxError, abs(got - expected).toDouble())
                }
                if (maxError < bestError) {
                    bestError = maxError
                    bestLag = lag
                }
            }
            assertEquals(0, bestLag, "best lag must be 0, got $bestLag (max error $bestError)")
            assertTrue(bestError < 0.01 * 32_768, "max abs error $bestError exceeds 0.01 full scale")

            val pcmFrames = h.link.frames.value.filter { it.kind == XaFrame.KIND_INST_PCM }
            assertTrue(pcmFrames.all { it.payload.size <= 32 * 1024 && it.payload.size % 4 == 0 })
            assertTrue(pcmFrames.count { it.flags and XaFrame.FLAG_LAST != 0 } >= 2, "each segment ends with FLAG_LAST")
        } finally {
            h.close()
        }
    }

    // ---- AC-B2-2 -------------------------------------------------------------------------------------------------

    @Test
    fun acB2_2_ackOncePerEpochAndReadyUntilIsTheContiguousEnd() = runBlocking {
        val h = Harness(total = 3 * STEP)
        try {
            h.attach()
            h.awaitLoop()
            val until = 2 * STEP + 100
            h.open(until = until)
            h.awaitLoop()
            h.feed(to = h.total)
            waitUntil(what = "the window is ready") { h.lastReadyUntil() >= until }

            val acks = h.messages("job.ack")
            assertEquals(1, acks.size, "one ack per epoch")
            assertEquals("inst_hq_4", acks[0].strOf("model"))
            assertEquals("Mock", acks[0].strOf("device"))
            assertEquals(1L, acks[0].longOf("epoch"))

            val readies = h.messages("job.ready").map { it.longOf("until") ?: -1L }
            assertTrue(readies.size >= 2, "one ready per segment")
            for (i in 1 until readies.size) assertTrue(readies[i] > readies[i - 1], "ready must only grow: $readies")

            val pcm = h.leftSamples()
            for (i in 0L until readies.last()) assertTrue(pcm.containsKey(i), "gap at $i before ready ${readies.last()}")
            assertEquals((pcm.keys.maxOrNull() ?: -1L) + 1, readies.last(), "last ready is the contiguous end")

            h.link.pushCtrl(windowMsg(job = 1, epoch = 1, from = 0, until = until))
            h.awaitLoop()
            delay(60)
            assertEquals(1, h.messages("job.ack").size, "a window of the same epoch never aks again")
        } finally {
            h.close()
        }
    }

    // ---- AC-B2-3 -------------------------------------------------------------------------------------------------

    @Test
    fun acB2_3_seekStopsTheOldEpochAtOnce() = runBlocking {
        val h = Harness(total = 4 * STEP)
        try {
            // The second separation blocks, so the old epoch has sent something and then stops mid-model.
            h.separator.gateAfterCalls = 2
            h.attach()
            h.awaitLoop()
            h.open(until = 3 * STEP)
            h.awaitLoop()
            h.feed(to = h.total)
            waitUntil(what = "the separator blocks in the second segment") { h.separator.blocked.value }

            val beforeSeek = h.link.frames.value
            assertTrue(beforeSeek.isNotEmpty(), "epoch 1 must have sent its first segment")
            assertTrue(beforeSeek.all { it.epoch == 1 })

            h.link.pushCtrl(windowMsg(job = 1, epoch = 2, from = 2 * STEP, until = 2 * STEP + 1_000, seek = true))
            h.awaitLoop()
            delay(60)
            assertEquals(beforeSeek.size, h.link.frames.value.size, "no old-epoch frame after the seek is processed")

            h.separator.release()
            waitUntil(what = "epoch 2 output") { h.link.frames.value.any { it.epoch == 2 } }
            val after = h.link.frames.value.drop(beforeSeek.size)
            assertTrue(after.all { it.epoch == 2 }, "only the new epoch is sent")
            assertEquals(2 * STEP, after.first().offset, "the new epoch starts at its window")
            waitUntil(what = "the new epoch finishes its segment") {
                h.messages("job.ready").any { it.longOf("epoch") == 2L }
            }
        } finally {
            h.separator.release()
            h.close()
        }
    }

    // ---- AC-B2-4 -------------------------------------------------------------------------------------------------

    @Test
    fun acB2_4_needOncePerIntervalAndOutputResumesOnBytes() = runBlocking {
        val h = Harness(total = 3 * STEP)
        try {
            // Install the real send clock before the loop starts: the initial gap request can be sent
            // before feed() returns, and polling-observation time lags under parallel Gradle load.
            h.link.stampClock = { h.now() }
            val gapStart = 2 * STEP + 1_000
            val gapEnd = gapStart + 5_000
            h.sourceConfig = { it.gap = gapStart until gapEnd }
            h.attach()
            h.awaitLoop()
            h.open(until = 3 * STEP - 1_000)
            h.awaitLoop()
            h.feed(to = gapEnd)

            val expectedFrom = gapStart - TRIM - 3_840
            // The feed loop can interleave with the core lane and legitimately request bytes for an earlier
            // partially-fed segment; focus on the repeated gap requests the test is pinning down.
            waitUntil(what = "three stamped job.need for the gap") {
                h.link.stampedCtrl.value.count {
                    it.second.strOf("t") == "job.need" && it.second.longOf("from") == expectedFrom
                } >= 3
            }
            val seen = h.link.stampedCtrl.value.filter {
                it.second.strOf("t") == "job.need" && it.second.longOf("from") == expectedFrom
            }
            assertTrue(seen.size >= 3, "expected at least three stamped job.need messages, got ${seen.size}")
            for (i in 1 until seen.size) {
                // The core and the link stamp use the same monotonic clock, but elapsedNow().inWholeMilliseconds
                // truncates independently at each call, so a correctly throttled 150 ms interval can measure 149.
                assertTrue(
                    seen[i].first - seen[i - 1].first >= FAST.needRepeatMs - 2,
                    "need #$i came ${seen[i].first - seen[i - 1].first} ms after the previous one",
                )
            }
            for ((_, msg) in seen) {
                assertEquals(expectedFrom, msg.longOf("from"), "need asks for m − TRIM − 3840")
                assertTrue((msg.longOf("from") ?: -1L) <= gapStart - TRIM)
                assertEquals(1L, msg.longOf("epoch"), "need belongs to the running epoch")
            }

            // The client answers: the missing bytes arrive, the window completes and the output resumes.
            h.sources[0].gap = null
            h.feed(from = gapEnd, to = h.total)
            waitUntil(what = "output past the gap") { h.emittedEnd() > gapStart }
            assertTrue(h.emittedEnd() > 2 * STEP, "the window after the gap is sent")
        } finally {
            h.close()
        }
    }

    // ---- AC-B2-5 -------------------------------------------------------------------------------------------------

    @Test
    fun acB2_5_earlyFramesAreAppliedThenCappedAndExpired() = runBlocking {
        val h = Harness(total = 3 * STEP, timing = fastTiming(earlyMaxBytes = 1024))
        try {
            h.attach()
            h.awaitLoop()

            // Applied: a source frame that beats its job.open reaches the source once the job opens.
            h.link.push(XaFrame(XaFrame.KIND_SRC_DATA, 0, 10, 1, 0, 0, ByteArray(500)))
            h.awaitLoop()
            h.open(job = 10, until = 4_000)
            h.awaitLoop()
            assertEquals(1, h.sources.size)
            assertEquals(500L, h.sources[0].fed.value, "the early frame was applied on open")

            // Capped: 3 × 512 B is more than the 1 KiB a peer may hold.
            h.link.push(XaFrame(XaFrame.KIND_SRC_DATA, 0, 7, 1, 0, 0, ByteArray(512)))
            h.link.push(XaFrame(XaFrame.KIND_SRC_DATA, 0, 7, 1, 512, 1, ByteArray(512)))
            h.link.push(XaFrame(XaFrame.KIND_SRC_DATA, 0, 7, 1, 1024, 2, ByteArray(512)))
            h.awaitLoop()
            h.open(job = 7, until = 4_000)
            h.awaitLoop()
            assertEquals(2, h.sources.size)
            assertEquals(1024L, h.sources[1].fed.value, "the third early frame was dropped by the 16 MiB-style cap")

            // Expired: older than the hold window; the next held frame of another job prunes it.
            h.link.push(XaFrame(XaFrame.KIND_SRC_DATA, 0, 8, 1, 0, 0, ByteArray(512)))
            h.awaitLoop()
            delay(FAST.earlyHoldMs + 80)
            h.link.push(XaFrame(XaFrame.KIND_SRC_DATA, 0, 99, 1, 0, 0, ByteArray(128)))
            h.awaitLoop()
            h.open(job = 8, until = 4_000)
            h.awaitLoop()
            assertEquals(3, h.sources.size)
            assertEquals(0L, h.sources[2].fed.value, "an expired early frame is dropped")
        } finally {
            h.close()
        }
    }

    // ---- AC-B2-6 -------------------------------------------------------------------------------------------------

    @Test
    fun acB2_6_badJobOpensAndGarbageFramesAreRefusedWithoutCrash() = runBlocking {
        val h = Harness(total = 3 * STEP)
        try {
            h.attach()
            h.awaitLoop()
            val total = h.total
            val bad = listOf(
                openMsg(1, until = 1_000, contentLength = total, duration = total, codec = "aac"),
                openMsg(1, until = 1_000, contentLength = total, duration = total, container = "mp4"),
                openMsg(1, until = 1_000, contentLength = total, duration = total, sr = 44_100),
                openMsg(1, until = 1_000, contentLength = total, duration = total, channels = 1),
                openMsg(1, until = 1_000, contentLength = total, duration = total, omit = setOf("content_length")),
                openMsg(1, until = 1_000, contentLength = 0, duration = total),
                openMsg(1, until = 1_000, contentLength = 513L * 1024 * 1024, duration = total),
                openMsg(1, until = 1_000, contentLength = total, duration = total, initSize = -1),
                openMsg(1, until = 1_000, contentLength = total, duration = total, initSize = total + 1),
                openMsg(1, until = 1_000, contentLength = total, duration = -1),
                openMsg(1, until = 1_000, contentLength = total, duration = 6L * 3600 * 48_000 + 1),
                openMsg(1, until = 1_000, contentLength = total, duration = total, omit = setOf("sr")),
            )
            for (msg in bad) h.link.pushCtrl(msg)
            h.awaitLoop()

            val errors = h.messages("job.error")
            assertEquals(bad.size, errors.size, "every bad job.open answers with job.error")
            assertTrue(errors.all { it.strOf("code") == "bad_job" })
            assertTrue(errors.all { (it.strOf("message") ?: "").isNotEmpty() && (it.strOf("message") ?: "").length <= 200 })
            assertEquals(0, h.core.jobsActive.value, "a refused job leaves nothing running")
            assertEquals(0, h.sources.size, "no source is created for a refused job")

            // Garbage on both channels: never a crash.
            h.link.pushRaw(ByteArray(10))
            val good = XaFrame.pack(XaFrame.KIND_SRC_DATA, 0, 1, 1, 0, 0, ByteArray(0))
            h.link.pushRaw(good + ByteArray(33 * 1024))       // oversized payload
            h.link.pushRaw(good.copyOf().also { it[0] = 0x59.toByte() })  // foreign magic
            h.link.pushRaw(good.copyOf().also { it[1] = 2 })             // foreign version
            h.link.push(XaFrame(99, 0, 1, 1, 0, 0, ByteArray(16)))        // unknown kind
            h.link.push(XaFrame(XaFrame.KIND_SRC_DATA, 0, 1, 1, -5, 0, ByteArray(16)))  // negative offset
            h.link.push(XaFrame(XaFrame.KIND_SRC_DATA, 0, 1, 1, total, 0, ByteArray(16)))  // past content_length
            h.link.pushText("not json")
            h.link.pushText("[1,2,3]")
            h.link.pushText("{\"t\":\"job.open\",\"job\":1} " + " ".repeat(9_000))
            h.link.pushText("{\"t\":\"job.window\",\"job\":424242,\"epoch\":1,\"from\":0,\"until\":10}")
            h.awaitLoop()
            assertEquals(0, h.core.jobsActive.value)
            assertEquals(1, h.core.peers)

            // The core still speaks the protocol afterwards.
            h.open(job = 42, until = 4_000)
            h.awaitLoop()
            h.feed(job = 42, to = total)
            waitUntil(what = "a valid job after the garbage") {
                h.link.frames.value.any { it.job == 42 && it.kind == XaFrame.KIND_INST_PCM }
            }
        } finally {
            h.close()
        }
    }

    // ---- AC-B2-7 -------------------------------------------------------------------------------------------------

    @Test
    fun acB2_7_thirdJobClosesTheOldest() = runBlocking {
        val h = Harness(total = 3 * STEP)
        try {
            h.attach()
            h.awaitLoop()
            for (job in 1..3) {
                h.open(job = job, until = 1_000)
                h.awaitLoop()
            }
            assertEquals(3, h.sources.size)
            assertTrue(h.sources[0].closed.value, "the oldest job is closed")
            assertTrue(!h.sources[1].closed.value && !h.sources[2].closed.value)
            assertEquals(2, h.core.jobsActive.value, "MAX_JOBS is 2 per peer")
        } finally {
            h.close()
        }
    }

    // ---- AC29-2: the host-wide memory budget ----------------------------------------------------------------

    @Test
    fun ac29_2_hostWideBudgetEvictsTheOldestAndRefusesAnOversizedJob() = runBlocking {
        val h = Harness(total = 3 * STEP)
        try {
            h.attach()
            h.awaitLoop()
            // 30 MiB of source plus its PCM is ~43 MiB: two such jobs do not fit the 64 MiB host budget.
            val big = 30L * 1024 * 1024
            h.open(job = 1, until = 1_000, contentLength = big)
            h.awaitLoop()
            h.open(job = 2, until = 1_000, contentLength = big)
            h.awaitLoop()
            assertEquals(2, h.sources.size)
            assertTrue(h.sources[0].closed.value, "the oldest job makes room for the new one")
            assertTrue(!h.sources[1].closed.value, "the job being opened stays open")
            assertEquals(1, h.core.jobsActive.value, "an evicted job is not active any more")
            // The evicted client learns it at once ("busy"); the new job gets no error.
            val evicted = h.messages("job.error")
            assertEquals(1, evicted.size)
            assertEquals("busy", evicted[0].strOf("code"))
            assertEquals(1, evicted[0].longOf("job")?.toInt(), "only the evicted job 1 is told")

            // A single job over MAX_CONTENT (48 MiB) is refused: its content alone cannot fit the budget.
            h.open(job = 3, until = 1_000, contentLength = 48L * 1024 * 1024 + 1)
            h.awaitLoop()
            val errors = h.messages("job.error")
            assertEquals(2, errors.size)
            assertEquals("bad_job", errors[1].strOf("code"))
            assertEquals(2, h.sources.size, "a refused job creates no source")
            assertEquals(1, h.core.jobsActive.value)
        } finally {
            h.close()
        }
    }

    @Test
    fun ac29_2_jobsThatFitTheBudgetAreNotEvicted() = runBlocking {
        val h = Harness(total = 3 * STEP)
        try {
            h.attach()
            h.awaitLoop()
            val small = 10L * 1024 * 1024  // ~22 MiB with its PCM: two of them fit into 64 MiB
            h.open(job = 1, until = 1_000, contentLength = small)
            h.awaitLoop()
            h.open(job = 2, until = 1_000, contentLength = small)
            h.awaitLoop()
            assertEquals(2, h.sources.size)
            assertTrue(h.sources.none { it.closed.value }, "nothing is evicted while the budget has room")
            assertEquals(2, h.core.jobsActive.value)
        } finally {
            h.close()
        }
    }

    // ---- AC-B2-8 -------------------------------------------------------------------------------------------------

    @Test
    fun acB2_8_flowControlStopsAboveOneMiBAndResumes() = runBlocking {
        val h = Harness(total = 3 * STEP)
        try {
            h.attach()
            h.awaitLoop()
            h.open(until = STEP)
            h.awaitLoop()
            h.feed(to = h.total)
            waitUntil(what = "the first frames") { h.link.frames.value.size >= 3 }

            h.link.setBuffered(2L * 1024 * 1024)
            h.link.pushCtrl(windowMsg(job = 1, epoch = 1, from = 0, until = 3 * STEP))
            h.awaitLoop()
            delay(40)
            val paused = h.link.frames.value.size
            delay(150)
            assertEquals(paused, h.link.frames.value.size, "nothing is sent while xaBuffered > 1 MiB")

            h.link.setBuffered(0)
            waitUntil(what = "sending resumes") { h.link.frames.value.size > paused }
        } finally {
            h.close()
        }
    }

    // ---- the rest of §7.2 that the brief pins down ---------------------------------------------------------------

    @Test
    fun separationFailureThreeTimesStopsTheJob() = runBlocking {
        val h = Harness(total = 3 * STEP)
        try {
            h.separator.healthy = false
            h.attach()
            h.awaitLoop()
            h.open(until = 1_000)
            h.awaitLoop()
            h.feed(to = h.total)
            waitUntil(what = "job.error model") { h.messages("job.error").any { it.strOf("code") == "model" } }
            assertEquals(0, h.core.jobsActive.value, "a broken model stops the job")
            assertTrue(h.messages("job.error").all { it.strOf("code") == "model" })
        } finally {
            h.close()
        }
    }

    @Test
    fun peerClosesWhenIdleAndWhenTheLinkFails() = runBlocking {
        val h = Harness(total = 3 * STEP, timing = fastTiming(idleGcMs = 50))
        try {
            h.attach()
            h.awaitLoop()
            assertEquals(1, h.core.peers)
            assertTrue(h.messages("host.state").isNotEmpty(), "host.state on open")
            assertTrue(h.messages("host.state").first().strOf("t") == "host.state")
            // closePeerLocked() closes the link before removing the peer/counting it out: wait for both.
            waitUntil(what = "the idle peer is closed") { h.link.closed.value && h.core.peers == 0 }
            assertTrue(h.link.closed.value)
            assertEquals(0, h.core.peers)

            val second = HostTestLink()
            h.core.attach("dev-2", "s2", second)
            h.awaitLoop()
            assertEquals(1, h.core.peers)
            second.state.value = LinkState.FAILED
            waitUntil(what = "a failed link is dropped") { second.closed.value && h.core.peers == 0 }
            assertTrue(second.closed.value)
            assertEquals(0, h.core.peers)
        } finally {
            h.close()
        }
    }

    @Test
    fun windowOfTheSameEpochKeepsTheSourceAndSendsOn() = runBlocking {
        val h = Harness(total = 4 * STEP)
        try {
            h.attach()
            h.awaitLoop()
            h.open(until = STEP)
            h.awaitLoop()
            h.feed(to = h.total)
            waitUntil(what = "the first segment") { h.messages("job.ready").isNotEmpty() }
            val ready = h.lastReadyUntil()
            h.link.pushCtrl(windowMsg(job = 1, epoch = 1, from = 0, until = 3 * STEP))
            waitUntil(what = "the longer window") { h.lastReadyUntil() > ready }
            assertEquals(1, h.sources.size, "a window never recreates the source")
            assertTrue(!h.sources[0].closed.value)
        } finally {
            h.close()
        }
    }

    @Test
    fun protocolTimingDefaultsAreTheSpecNumbers() {
        val t = HostTiming()
        assertEquals(600L, t.jobWaitMs)
        assertEquals(10L, t.bufferPollMs)
        assertEquals(500L, t.needIdleMs)
        assertEquals(1_000L, t.needRepeatMs)
        assertEquals(10_000L, t.earlyHoldMs)
        assertEquals(16 * 1024 * 1024, t.earlyMaxBytes)
        assertEquals(60_000L, t.idleCloseMs)
        assertEquals(HostGrid.CHUNK_48.toLong(), STEP + 2 * TRIM)
    }

    // ---- regression: a track that is not a whole number of segments -------------------------------------------

    @Test
    fun lastPartialSegmentIsComputedOnceAndTheLaneStaysFree() = runBlocking {
        val total = STEP + 33_360L  // 6.5 s: the second segment is cut by the end of the track
        val h = Harness(total = total)
        try {
            h.attach()
            h.awaitLoop()
            h.open(from = 0L, until = total)
            h.awaitLoop()
            h.feed(to = h.total)
            waitUntil(what = "the whole track sent") {
                h.messages("job.ready").any { (it.longOf("until") ?: 0L) >= total }
            }
            val calls = h.separator.calls.value
            delay(1_500)
            assertEquals(calls, h.separator.calls.value, "the last segment must not be computed again")
            assertEquals(2, calls, "two segments for 6.5 s")
            // The lane still answers control messages: a bad job.open gets its error.
            h.link.pushCtrl(buildJsonObject {
                put("t", "job.open"); put("job", 9); put("codec", "aac")
            })
            waitUntil(what = "bad_job error") { h.messages("job.error").any { it.strOf("code") == "bad_job" } }
        } finally {
            h.close()
        }
    }

    @Test
    fun stalledOpenJobTimesOutAndFutureEpochFrameIsIgnored() = runBlocking {
        val timing = HostTiming(
            jobWaitMs = 20L,
            bufferPollMs = 2L,
            needIdleMs = 30L,
            needRepeatMs = 150L,
            earlyHoldMs = 100L,
            earlyMaxBytes = 8 * 1024 * 1024,
            idleCloseMs = 5_000L,
            idleGcMs = 30L,
            jobStallMs = 80L,
        )
        val h = Harness(total = 3 * STEP, timing = timing)
        try {
            h.attach()
            h.awaitLoop()
            h.open(until = STEP)
            h.awaitLoop()
            assertEquals(1, h.core.jobsActive.value)
            // Future epoch (2 instead of 1) must not feed data into job 1.
            h.link.push(XaFrame(XaFrame.KIND_SRC_DATA, 0, job = 1, epoch = 2, offset = 0L, seq = 0, payload = ByteArray(100)))
            h.awaitLoop()
            assertEquals(0, h.separator.calls.value)
            waitUntil(what = "stalled job closes and sends timeout") {
                h.core.jobsActive.value == 0 && h.messages("job.error").any { it.strOf("code") == "timeout" }
            }
        } finally {
            h.close()
        }
    }

}
