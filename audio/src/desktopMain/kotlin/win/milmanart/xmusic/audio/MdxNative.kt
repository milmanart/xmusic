package win.milmanart.xmusic.audio

/**
 * Public Android bridge to xcore's C++ MDX-Net STFT/iSTFT and 48 <-> 44.1 kHz resampler (M4).
 * Keeps [XCoreNative] internal while allowing `:androidApp`'s ONNX Runtime engine to transform chunks.
 */
object MdxNative {
    const val TRIM_48: Int = 2787
    const val STEP_48: Int = 278_640
    const val CHUNK_48: Int = STEP_48 + 2 * TRIM_48 // 284,214 frames (~5.92s at 48 kHz)
    const val SPEC_FLOATS: Int = 4 * 2560 * 256

    fun forward(pcm48: ShortArray, n48: Int, specOut: FloatArray): Boolean =
        XCoreNative.mdxForward(pcm48, n48, specOut)

    fun inverse(specIn: FloatArray, compensate: Float, pcm48Out: ShortArray, n48Out: Int): Boolean =
        XCoreNative.mdxInverse(specIn, compensate, pcm48Out, n48Out)
}
