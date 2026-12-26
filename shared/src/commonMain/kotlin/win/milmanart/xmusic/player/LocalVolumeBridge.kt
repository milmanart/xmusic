package win.milmanart.xmusic.player

/**
 * Platform output volume of this device, normalized to 0..1.
 *
 * On Android the bridge is backed by `AudioManager.STREAM_MUSIC` (the engine gain stays at 1.0), so hardware
 * volume keys, Bluetooth AVRCP absolute volume and the shared in-app slider always mean the same thing.
 */
interface LocalVolumeBridge {
    fun get(): Float
    /** Sets the output volume and returns the value that actually took effect (steps may quantize it). */
    fun set(volume: Float): Float
}
