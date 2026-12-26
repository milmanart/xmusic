package win.milmanart.xmusic.audiomood

import kotlin.math.log10
import kotlin.math.max

/**
 * Exact Essentia MusiCNN frontend in pure Kotlin:
 * mono 16 kHz, FFT/window 512, hop 256, 96 Slaney mel bands (unit_tri), log10(1 + 10000 * mel).
 * Produces `[187, 96]` patches (~3.0 s) with hop 93 frames (~1.49 s), excluding silent/padding windows.
 */
object MelFrontend96 {
    const val FRONTEND_VERSION = "musicnn-mel96-v1"
    const val N_MELS = 96
    const val PATCH_FRAMES = 187
    const val PATCH_HOP = 93
    const val LOG_C = 10_000.0
    const val SILENCE_DBFS = -50.0

    private val fb96: Array<FloatArray> by lazy { AudioDsp.buildSlaneyFilterbank(N_MELS, AudioDsp.SAMPLE_RATE) }

    data class MelPatch(val startSample: Int, val endSample: Int, val data: FloatArray) // size = 187 * 96

    /** Returns row-major `(numFrames, 96)` flattened float array and `numFrames`. */
    fun logMelSpectrogram(audio: FloatArray): Pair<Int, FloatArray> {
        if (audio.size < AudioDsp.N_FFT) return 0 to FloatArray(0)
        val nFrames = 1 + (audio.size - AudioDsp.N_FFT) / AudioDsp.HOP
        val out = FloatArray(nFrames * N_MELS)
        val reBuf = FloatArray(AudioDsp.N_FFT)
        val imBuf = FloatArray(AudioDsp.N_FFT)
        val mag = FloatArray(AudioDsp.N_FREQS)
        for (f in 0 until nFrames) {
            AudioDsp.frameMagnitude(audio, f * AudioDsp.HOP, mag, reBuf, imBuf)
            val base = f * N_MELS
            for (m in 0 until N_MELS) {
                var sum = 0.0
                val row = fb96[m]
                for (k in 0 until AudioDsp.N_FREQS) sum += mag[k] * row[k]
                out[base + m] = log10(1.0 + LOG_C * max(sum, 0.0)).toFloat()
            }
        }
        return nFrames to out
    }

    fun extractPatches(audio: FloatArray, silenceDbfs: Double = SILENCE_DBFS): List<MelPatch> {
        val (nFrames, mel) = logMelSpectrogram(audio)
        if (nFrames < PATCH_FRAMES) return emptyList()
        val patches = mutableListOf<MelPatch>()
        var f0 = 0
        while (f0 + PATCH_FRAMES <= nFrames) {
            val s0 = f0 * AudioDsp.HOP
            val s1 = (f0 + PATCH_FRAMES - 1) * AudioDsp.HOP + AudioDsp.N_FFT
            if (AudioDsp.windowRmsDbfs(audio, s0, s1) >= silenceDbfs) {
                val dst = FloatArray(PATCH_FRAMES * N_MELS)
                mel.copyInto(dst, 0, f0 * N_MELS, (f0 + PATCH_FRAMES) * N_MELS)
                patches += MelPatch(s0, s1, dst)
            }
            f0 += PATCH_HOP
        }
        return patches
    }
}
