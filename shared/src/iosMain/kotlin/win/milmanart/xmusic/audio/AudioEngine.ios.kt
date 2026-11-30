package win.milmanart.xmusic.audio

// Phase M5: xcore is linked as a static library through cinterop (xcore.h) on macOS.
actual fun createAudioEngine(): AudioEngine = throw UnsupportedOperationException("xcore on iOS arrives in phase M5")
