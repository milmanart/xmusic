/* miniaudio: playback devices only (AAudio/OpenSL ES on Android, Core Audio on iOS). */
#define MA_NO_DECODING
#define MA_NO_ENCODING
#define MA_NO_GENERATION
#define MA_NO_RESOURCE_MANAGER
#define MA_NO_NODE_GRAPH
#define MA_NO_ENGINE
#define MA_ENABLE_ONLY_SPECIFIC_BACKENDS
#define MA_ENABLE_AAUDIO
#define MA_ENABLE_OPENSL
#define MA_ENABLE_COREAUDIO
#define MINIAUDIO_IMPLEMENTATION
#include "miniaudio.h"
