package win.milmanart.xmusic.app.audiomood

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.os.Process
import java.io.File
import java.nio.FloatBuffer
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.delay
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import win.milmanart.xmusic.Platform
import win.milmanart.xmusic.audiomood.AudioDsp
import win.milmanart.xmusic.audiomood.MelFrontend96
import win.milmanart.xmusic.audiomood.StreamingMoodAggregator
import win.milmanart.xmusic.crashLogger
import win.milmanart.xmusic.diagnostics.DiagCode
import win.milmanart.xmusic.diagnostics.DiagSeverity
import win.milmanart.xmusic.diagnostics.StructuredLog
import win.milmanart.xmusic.innertube.Prefs
import win.milmanart.xmusic.personalization.PersonalizationStore
import win.milmanart.xmusic.personalization.TrackAudioFeatureRecord
import win.milmanart.xmusic.player.Player

/**
 * Safe incremental original-PCM AudioMood analyzer:
 * - Reads `AudioTrack.origRead` in 250 ms blocks (`12_000` frames @ 48 kHz) strictly outside DSP & audio callback.
 * - Immediately yields whenever local Focus or Focus host is busy.
 * - Resets stream state on seek / track change / epoch bump.
 * - Enforces `historyEnabled` and `dataGeneration` before writing to SQLite.
 * - Feature-flagged ONNX (`audiomood.onnx.enabled`, default FALSE): never bundles Essentia weights in APK;
 *   uses a separate lazy 1-thread CPU-only OrtSession ONLY if dev-provisioned `.onnx` files exist in `filesDir/dev_audiomood/`.
 */
class AndroidAudioMoodAnalyzer(
    private val context: Context,
    private val prefs: Prefs,
    private val store: PersonalizationStore,
    private val player: Player,
    private val isFocusBusy: () -> Boolean,
) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default + crashLogger("audioMood"))
    private var loopJob: Job? = null
    private var ortEnv: OrtEnvironment? = null
    private var backbone: OrtSession? = null
    private var head: OrtSession? = null

    fun start() {
        if (loopJob?.isActive == true) return
        loopJob = scope.launch {
            runCatching { Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND) }
            val blockBuf = ShortArray(BLOCK_FRAMES_48K * 2)
            var currentTrackId: String? = null
            var currentEpoch = -1L
            var currentGen = -1L
            var nextSample48k = 0L
            var monoAccum = FloatArray(0)
            var aggregator: StreamingMoodAggregator? = null

            while (isActive) {
                delay(POLL_MS)
                if (!store.historyEnabled() || isFocusBusy()) continue
                val src = player.activePcmSource() ?: continue
                val (trackId, audioTrack, epoch) = src
                val gen = store.dataGeneration()

                if (trackId != currentTrackId || epoch != currentEpoch || gen != currentGen) {
                    currentTrackId = trackId
                    currentEpoch = epoch
                    currentGen = gen
                    nextSample48k = (player.currentCursorMs() * 48L).coerceAtLeast(0L)
                    monoAccum = FloatArray(0)
                    val durMs = (audioTrack.info().durationSamples / 48L).coerceAtLeast(0L)
                    aggregator = StreamingMoodAggregator(durMs)
                    continue
                }

                // Skip work once track already has a cached mood record.
                if (store.getTrackMood(trackId) != null) continue
                if (monoAccum.size >= MAX_ACCUM_16K) continue

                // Read 250 ms block (lock held ONLY inside native origRead copy).
                val readFrames = audioTrack.origRead(nextSample48k, blockBuf, BLOCK_FRAMES_48K)
                if (readFrames <= 0) continue
                // Yield before DSP if Focus kicked in during the copy.
                if (isFocusBusy() || !store.historyEnabled() || store.dataGeneration() != gen) continue

                val mono16k = AudioDsp.decimate48kStereoTo16kMono(blockBuf, readFrames)
                if (mono16k.isEmpty()) continue
                val startMs = nextSample48k / 48L
                nextSample48k += readFrames.toLong()
                val endMs = nextSample48k / 48L

                // Ignore pure silence / EOF padding.
                if (AudioDsp.windowRmsDbfs(mono16k, 0, mono16k.size) < MelFrontend96.SILENCE_DBFS) continue

                val prev = monoAccum
                monoAccum = FloatArray(prev.size + mono16k.size)
                prev.copyInto(monoAccum)
                monoAccum.let { mono16k.copyInto(it, prev.size) }

                val agg = aggregator ?: continue
                val dsp = AudioDsp.extractDsp48(mono16k)
                val dspAro = AudioDsp.heuristicArousal(dsp)
                agg.addWindow(startMs, endMs, dspAro)

                // Once >=15 s of valid audio accumulated, persist DSP-48 features + mood (or dev ONNX if enabled).
                if (monoAccum.size >= MIN_ANALYZE_16K) {
                    val fullDsp = AudioDsp.extractDsp48(monoAccum)
                    val now = Platform.nowMs()
                    val feat = TrackAudioFeatureRecord(
                        featureId = "dsp48_${trackId}_$gen",
                        trackId = trackId,
                        extractorVersion = "dsp48-v1",
                        windowPolicyVersion = "block250ms-v1",
                        intervalsJson = "[[0,${agg.uniqueCoveredMs()}]]",
                        validDurationMs = agg.uniqueCoveredMs(),
                        representationKind = "dsp48",
                        dimension = fullDsp.size,
                        quality = (agg.uniqueCoveredMs().toFloat() / 15_000f).coerceIn(0f, 1f),
                        features = fullDsp.toList(),
                        computedAtUtcMs = now,
                    )
                    store.saveAudioFeatures(feat, gen)

                    val onnxPred = if (prefs.get(PREF_ONNX_ENABLED) == "1" && !isFocusBusy()) {
                        runCatching { runDevOnnx(monoAccum) }
                            .onFailure {
                                StructuredLog.record(
                                    DiagCode.AUDIOMOOD_ERR, DiagSeverity.WARN,
                                    mapOf("stage" to "onnx", "cls" to (it::class.simpleName ?: "Err")),
                                    Platform.monoMs(), now,
                                )
                            }.getOrNull()
                    } else null

                    val mood = if (onnxPred != null) {
                        val (vNorm, aNorm) = onnxPred
                        StreamingMoodAggregator(maxOf(1L, audioTrack.info().durationSamples / 48L)).apply {
                            addWindow(0L, agg.uniqueCoveredMs(), aNorm, vNorm)
                        }.buildRecord(trackId, MelFrontend96.FRONTEND_VERSION, "msd-musicnn-1", "deam-msd-musicnn-2", "uncal-v1", now)
                    } else {
                        agg.buildRecord(trackId, "dsp48-v1", "heuristic", "heuristic-v1", "uncal-v1", now)
                    }
                    store.saveTrackMood(mood, gen)
                }
            }
        }
    }

    fun stop() {
        loopJob?.cancel()
        loopJob = null
        closeOnnx()
    }

    private fun runDevOnnx(audio16k: FloatArray): Pair<Float, Float>? {
        val dir = File(context.filesDir, "dev_audiomood")
        val bbFile = File(dir, "msd-musicnn-1.onnx")
        val hdFile = File(dir, "deam-msd-musicnn-2.onnx")
        if (!bbFile.isFile || !hdFile.isFile) return null
        val env = ortEnv ?: OrtEnvironment.getEnvironment().also { ortEnv = it }
        if (backbone == null || head == null) {
            val opts = OrtSession.SessionOptions().apply {
                setIntraOpNumThreads(1)
                setInterOpNumThreads(1)
            }
            backbone = env.createSession(bbFile.absolutePath, opts)
            head = env.createSession(hdFile.absolutePath, opts)
        }
        val bb = backbone ?: return null
        val hd = head ?: return null
        val patches = MelFrontend96.extractPatches(audio16k)
        if (patches.isEmpty()) return null
        var sumV = 0.0; var sumA = 0.0
        val bbIn = bb.inputNames.first()
        val bbOut = if ("embeddings" in bb.outputNames) "embeddings" else bb.outputNames.last()
        val hdIn = hd.inputNames.first()
        for (p in patches) {
            val tMel = OnnxTensor.createTensor(env, FloatBuffer.wrap(p.data), longArrayOf(1, 187, 96))
            try {
                bb.run(mapOf(bbIn to tMel), setOf(bbOut)).use { bbRes ->
                    val emb = (bbRes[0].value as Array<FloatArray>)[0]
                    val tEmb = OnnxTensor.createTensor(env, FloatBuffer.wrap(emb), longArrayOf(1, emb.size.toLong()))
                    try {
                        hd.run(mapOf(hdIn to tEmb)).use { hdRes ->
                            val out = (hdRes[0].value as Array<FloatArray>)[0]
                            sumV += ((out[0] - 1.0) / 8.0).coerceIn(0.0, 1.0)
                            sumA += ((out[1] - 1.0) / 8.0).coerceIn(0.0, 1.0)
                        }
                    } finally {
                        tEmb.close()
                    }
                }
            } finally {
                tMel.close()
            }
        }
        return (sumV / patches.size).toFloat() to (sumA / patches.size).toFloat()
    }

    private fun closeOnnx() {
        runCatching { head?.close() }; head = null
        runCatching { backbone?.close() }; backbone = null
    }

    companion object {
        const val PREF_ONNX_ENABLED = "audiomood.onnx.enabled"
        private const val BLOCK_FRAMES_48K = 12_000 // 250 ms @ 48 kHz
        private const val POLL_MS = 350L
        private const val MIN_ANALYZE_16K = 15 * 16_000
        private const val MAX_ACCUM_16K = 35 * 16_000
    }
}
