/* miniaudio: playback devices only (AAudio/OpenSL ES on Android, Core Audio on iOS, WASAPI/DirectSound/WinMM on Windows). */
#define MA_NO_DECODING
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
