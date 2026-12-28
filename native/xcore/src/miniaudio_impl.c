/* miniaudio: playback devices only on portable hosts (AAudio/OpenSL ES on Android, Core Audio on iOS,
 * WASAPI/DirectSound/WinMM on Windows). On Windows the built-in WAV/FLAC/MP3 decoders of the single
 * implementation translation unit are compiled for the private cached-file local decoder; every other
 * platform keeps MA_NO_DECODING. Encoding/generation/resource-manager/node-graph/engine stay disabled. */
#if !defined(_WIN32)
#define MA_NO_DECODING
#endif
#define MA_NO_ENCODING
#define MA_NO_GENERATION
#define MA_NO_RESOURCE_MANAGER
#define MA_NO_NODE_GRAPH
#define MA_NO_ENGINE
#define MA_ENABLE_ONLY_SPECIFIC_BACKENDS
#if defined(_WIN32)
#define MA_ENABLE_WASAPI
#define MA_ENABLE_DSOUND
#define MA_ENABLE_WINMM
#else
#define MA_ENABLE_AAUDIO
#define MA_ENABLE_OPENSL
#define MA_ENABLE_COREAUDIO
#endif
#define MINIAUDIO_IMPLEMENTATION
#include "miniaudio.h"

/* Compile-time backend availability for the Windows local decoder capability probe. */
#if defined(_WIN32)
int xc_ma_has_wav(void) {
#ifdef MA_HAS_WAV
    return 1;
#else
    return 0;
#endif
}
int xc_ma_has_flac(void) {
#ifdef MA_HAS_FLAC
    return 1;
#else
    return 0;
#endif
}
int xc_ma_has_mp3(void) {
#ifdef MA_HAS_MP3
    return 1;
#else
    return 0;
#endif
}
#endif
