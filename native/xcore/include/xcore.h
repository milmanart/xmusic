/*
 * xcore — the xMusic mobile audio core (C ABI, shared by Android JNI and iOS cinterop).
 *
 * Everything lives in RAM: compressed stream bytes in a sparse ByteStore, decoded PCM in pages around the
 * playhead. Nothing is ever written to disk.
 *
 * Threads:
 *   - control: any thread calling this API (calls are thread-safe);
 *   - audio:   miniaudio's device callback (lock-free, never blocks);
 *   - decoder: one worker per engine (demux + Opus decode, page eviction).
 *
 * Timeline: samples at the track's sample rate (48000 for Opus). Sample 0 is the first sample after the
 * OpusHead pre-skip; a block with timecode T ms starts at round((T * 48 + pre_skip) / 960) * 960 - pre_skip
 * (the 20 ms Opus frame grid, not a free-running rounding).
 */
#ifndef XCORE_H
#define XCORE_H

#include <stddef.h>
#include <stdint.h>
#ifdef _WIN32
#include <wchar.h>
#endif

#ifdef __cplusplus
extern "C" {
#endif

#define XC_OK 0
#define XC_ERR_ARG -1
#define XC_ERR_STATE -2
#define XC_ERR_DEVICE -3
#define XC_ERR_FORMAT -4
#define XC_ERR_IO -5          /* local cached-file I/O failure (file removed/denied/in-page fault) */
#define XC_ERR_UNSUPPORTED -6 /* recognized local media but unsupported codec/profile/container variant */

typedef struct xc_engine xc_engine;
typedef struct xc_track xc_track;

typedef enum xc_play_state {
    XC_STOPPED = 0,   /* no track */
    XC_PAUSED = 1,
    XC_PLAYING = 2,
    XC_ENDED = 3      /* reached the end of the current track and no next track was set */
} xc_play_state;

typedef enum xc_event_type {
    XC_EV_NONE = 0,
    XC_EV_TRACK_ENDED = 1,    /* track = the track that ended; nothing follows it */
    XC_EV_TRACK_CHANGED = 2,  /* track = the new current track (the "next" track started gaplessly) */
    XC_EV_BUFFERING = 3,      /* arg = 1 started waiting for data, 0 data arrived again */
    XC_EV_DEVICE_ERROR = 4    /* arg = miniaudio result code */
} xc_event_type;

typedef struct xc_event {
    int32_t type;
    int64_t arg;
    int64_t track_id;         /* xc_track_id() of the track the event is about */
} xc_event;

typedef struct xc_engine_status {
    int32_t state;            /* xc_play_state */
    int32_t buffering;        /* 1 while the playhead waits for decoded audio */
    int64_t cursor;           /* playhead of the current track, samples */
    int64_t frames_played;    /* total frames written to the device */
    int64_t underruns;        /* output blocks that had to be (partly) silent while playing */
    int32_t sample_rate;      /* device rate */
    int32_t vocal_mix;        /* current instrumental gain g * 1000 (0 = original, 1000 = instrumental) */
    int64_t track_id;         /* current track (xc_track_id) or 0 */
    int64_t soft_pauses;      /* smooth pauses because data ran low (§4.3) */
    int32_t output_latency_ms;/* written -> heard (AAudio timestamps, incl. Bluetooth); -1 while unknown */
} xc_engine_status;

typedef struct xc_track_info {
    int32_t header_ready;     /* EBML header, Tracks and Cues parsed */
    int32_t error;            /* 0 or typed XC_ERR_FORMAT / XC_ERR_IO / XC_ERR_UNSUPPORTED / XC_ERR_STATE */
    int32_t sample_rate;
    int32_t channels;
    int32_t pre_skip;
    int32_t clusters;
    int64_t duration_samples; /* 0 while unknown */
    int64_t content_length;
    int64_t bytes_resident;   /* compressed bytes in RAM */
    int64_t pcm_bytes;        /* decoded PCM in RAM (original + instrumental) */
    int64_t decoded_until;    /* first sample at/after the playhead that is not decoded yet */
} xc_track_info;

#define XC_DEVICE_ID_MAX 256
#define XC_DEVICE_NAME_MAX 256

/* A playback (output) device as enumerated by the platform backend. */
typedef struct xc_output_device {
    char id[XC_DEVICE_ID_MAX];     /* stable device id to pass to xc_engine_set_output_device */
    char name[XC_DEVICE_NAME_MAX]; /* human-readable device name */
    int32_t is_default;            /* 1 = system default device */
} xc_output_device;

/* ---- engine ---- */

/* sample_rate: device rate (48000 recommended); period_ms: 0 = backend default. */
xc_engine* xc_engine_create(int32_t sample_rate, int32_t period_ms);
void xc_engine_destroy(xc_engine* e);
int xc_engine_start(xc_engine* e);    /* opens + starts the output device */
int xc_engine_stop(xc_engine* e);     /* stops and closes it (e.g. app fully paused for a long time) */

/* Makes `t` the current track starting at `start_sample` (playback state is kept: playing stays playing). */
int xc_engine_set_track(xc_engine* e, xc_track* t, int64_t start_sample);
/* Track to start gaplessly after the current one ends (NULL clears). */
int xc_engine_set_next(xc_engine* e, xc_track* t);
int xc_engine_play(xc_engine* e, int32_t fade_ms);
int xc_engine_pause(xc_engine* e, int32_t fade_ms);
int xc_engine_seek(xc_engine* e, int64_t sample);
void xc_engine_set_volume(xc_engine* e, float volume);       /* 0..1, smoothed over 20 ms */
void xc_engine_set_vocal_off(xc_engine* e, int32_t on);      /* instrumental when ready, 1000 ms vocal ramp */
/* Debug capture of the next `frames` output frames (6 floats each: outL outR origL origR g host_mix). */
void xc_engine_tap_start(xc_engine* e, int64_t frames);
/* Copies the capture once full and returns its frames; while filling returns minus the frames so far. */
int64_t xc_engine_tap_read(xc_engine* e, float* dst, int64_t max_frames);
int xc_engine_status_get(xc_engine* e, xc_engine_status* out);
/* Returns 1 and fills `out` if an event was pending, 0 otherwise. */
int xc_engine_poll_event(xc_engine* e, xc_event* out);

/* Lists playback devices: fills up to `cap` entries (out may be NULL) and returns the total device count,
 * or a negative XC_ERR_* code for a bad handle. */
int32_t xc_engine_list_output_devices(xc_engine* e, xc_output_device* out, int32_t cap);
/* Selects the playback device by its stable id (NULL or "" = system default). The running device is
 * reopened with the new selection; a missing saved device falls back to the system default. */
int xc_engine_set_output_device(xc_engine* e, const char* device_id);
/* Installs the FIR equalizer impulse response (taps == NULL or count == 0 disables it). The curve change
 * crossfades over 50 ms; invalid taps (not a power of two in [64, 4096], non-finite) return XC_ERR_ARG
 * and keep the current filter. */
int xc_engine_set_eq_ir(xc_engine* e, const float* taps, int32_t count);

/* ---- tracks ---- */

/* content_length: exact byte size of the stream; index_end: end (exclusive) of the WebM Cues if known
 * (InnerTube indexRange.end + 1), else 0. The engine keeps its own reference while the track is current/next. */
xc_track* xc_track_create(xc_engine* e, int64_t content_length, int64_t index_end);
#if defined(_WIN32)
/* Creates a local cached private-file track (Windows local decoders). `path` is a UTF-16 absolute private
 * cache path and `expected_bytes` its exact size (<= 128 MiB). Accepted `kind` bits: ADTS_LC (8), WAV (16),
 * FLAC (32), MP3 (64), OGG_OPUS (128), OGG_VORBIS (256 when compiled/proven). WebM/MP4 private copies use the
 * sparse range loader (xc_track_create). File opening, validation, indexing and handle ownership run on a
 * native preparation worker; typed failures surface through xc_track_info.error. Returns NULL for invalid
 * arguments or unsupported kinds. */
xc_track* xc_track_create_cached(xc_engine* e, const wchar_t* path, int64_t expected_bytes, uint32_t kind);
#endif
void xc_track_release(xc_track* t);

/* Bytes from the network, any offset, any order. Returns XC_OK or an error. */
int xc_track_feed(xc_track* t, int64_t offset, const uint8_t* data, size_t len);
/* Next byte range the loader should fetch: [*from, *to). Returns 1 if something is needed, 0 if not. */
int xc_track_next_fetch(xc_track* t, int32_t max_len, int64_t* from, int64_t* to);
/* Limits fetching to the first `ms` of audio (preloading the next track); 0 = no limit. */
void xc_track_set_fetch_limit_ms(xc_track* t, int64_t ms);
int xc_track_info_get(xc_track* t, xc_track_info* out);
/* Stable id of the track (never reused in the process), used by events and status. */
int64_t xc_track_id(xc_track* t);

/* ---- offload / NPU (M3/M4) ---- */

/* Copies compressed bytes [offset, offset+len) if all present; returns bytes copied (0 if any missing). */
size_t xc_track_read_bytes(xc_track* t, int64_t offset, uint8_t* dst, size_t len);
/* Byte offset and first sample of the WebM cluster that contains `sample`. Returns XC_OK or XC_ERR_STATE. */
int xc_track_cluster_at(xc_track* t, int64_t sample, int64_t* offset, int64_t* cluster_sample, int64_t* cluster_end);
/* Byte length of the WebM init region (EBML .. Cues, up to the first Cluster). 0 while unknown. */
int64_t xc_track_init_size(xc_track* t);
/* Instrumental PCM from the local separator: s16 interleaved, track channels, on the track timeline.
 * Frames written with an epoch older than the current one are dropped. */
int xc_track_inst_write(xc_track* t, uint32_t epoch, int64_t first_sample, const int16_t* pcm, size_t frames);
/* Starts a new instrumental epoch (seek/skip/cancel): drops all instrumental audio. Returns the epoch. */
uint32_t xc_track_inst_reset(xc_track* t);
/* First sample >= from that has no instrumental yet (== from if none ready). */
int64_t xc_track_inst_ready_until(xc_track* t, int64_t from);
/* The PC writes to a separate buffer while the audio callback still plays local instrumental. */
int xc_track_host_inst_write(xc_track* t, uint32_t epoch, int64_t first_sample, const int16_t* pcm, size_t frames);
uint32_t xc_track_host_inst_reset(xc_track* t);
int64_t xc_track_host_inst_ready_until(xc_track* t, int64_t from);
int xc_track_host_inst_selected(xc_track* t);
/* Copies decoded original PCM (s16 stereo, 48 kHz) over [first_sample, first_sample+frames), zero-filling
 * out-of-bounds (< 0 or >= end_samples). Returns `frames` if all in-bounds samples are decoded, else 0. */
size_t xc_track_orig_read(xc_track* t, int64_t first_sample, int16_t* dst, size_t frames);
/* On-device MDX-Net Inst HQ 4 STFT/iSTFT + 48 kHz <-> 44.1 kHz resampler. */
int xc_mdx_forward(const int16_t* pcm48, size_t n48, float* spec_out);
int xc_mdx_inverse(const float* spec_in, float compensate, int16_t* pcm48_out, size_t n48_out);

/* ---- Focus host (headless track: no engine, no audio device) ---- */

/* A track that belongs to no engine (Focus host): bytes in, decoded PCM out, no audio device. */
xc_track* xc_host_track_create(int64_t content_length, int64_t index_end);
/* Decodes toward [from, to) on the calling thread (blocking, bounded work). Returns the first sample in [from, to)
 * that is still not decoded (== to when the range is complete; clipped to the track end once known), or a negative
 * XC_ERR_* code. Stops early when bytes are missing. */
int64_t xc_host_track_decode(xc_track* t, int64_t from, int64_t to);
/* Frees decoded PCM outside [keep_from, keep_to) immediately (no audio callback can hold it). */
void xc_host_track_evict(xc_track* t, int64_t keep_from, int64_t keep_to);

/* ---- local / desktop decoder capability and cached-file probe ---- */

/* Decoder capability mask: WEBM_OPUS=1, MP4_LC=2, MP4_HE=4, ADTS_LC=8, WAV=16, FLAC=32, MP3=64,
 * OGG_OPUS=128, OGG_VORBIS=256. Portable builds report WEBM_OPUS only. MP4_HE is never set without a
 * separately verified HE fixture. */
typedef struct xc_media_probe {
    int32_t kind;       /* exactly one bit on success, 0 on failure */
    int32_t rate;       /* source sample rate */
    int32_t channels;   /* source channel count */
    int64_t frames48;   /* presentation frames at 48 kHz */
} xc_media_probe;

uint32_t xc_decoder_mask(void);

#if defined(_WIN32)
/* Probes an already staged regular private file at `path` (UTF-16) with exact size `expected_bytes`:
 * validates the container/sample map and decodes first and last audio blocks in a private context.
 * Never opens a URL or touches any playback device. Releases every file handle before returning.
 * Returns 0 (ok) or 1 invalid, 2 unsupported, 3 runtime missing, 4 I/O. `out` is zeroed on failure. */
int xc_probe_cached_audio(const wchar_t* path, int64_t expected_bytes, xc_media_probe* out);
#endif

const char* xc_version(void);

#ifdef __cplusplus
}
#endif

#endif /* XCORE_H */
