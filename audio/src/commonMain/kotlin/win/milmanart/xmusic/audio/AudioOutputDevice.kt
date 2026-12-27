package win.milmanart.xmusic.audio

/** A playback device reported by the platform audio backend. */
data class AudioOutputDevice(val id: String, val name: String, val isDefault: Boolean = false)
