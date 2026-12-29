// Desktop JNI bridge: win.milmanart.xmusic.audio.XCoreNative <-> xcore C API. Handles are raw pointers in jlong.
// Port of android/xcore_jni.cpp with the same exported symbols; only platform logging differs.
#include <jni.h>
#include <algorithm>
#include <cstdint>
#include <cstdio>
#include <cstring>
#include <vector>

#include "xcore.h"

#define FN(name) Java_win_milmanart_xmusic_audio_XCoreNative_##name

// Internal C entry point defined in src/xcore.cpp (not exported from the DLL on Windows; linked into the same
// shared library) so JNI can preflight the complete feed range before copying the first bounded chunk.
extern "C" int xc_track_feed_preflight(xc_track* t, int64_t offset, size_t len);

static inline xc_engine* E(jlong h) { return reinterpret_cast<xc_engine*>(h); }
static inline xc_track* T(jlong h) { return reinterpret_cast<xc_track*>(h); }

// Array outputs are only writable when the caller passed a non-null array of at least `need` elements.
static inline bool has_longs(JNIEnv* env, jlongArray out, jsize need) {
    return out != nullptr && env->GetArrayLength(out) >= need;
}

// Device names are arbitrary UTF-8 (possibly 4-byte code points/emoji). NewStringUTF expects Modified UTF-8 and
// aborts under CheckJNI on raw 4-byte sequences, so decode to UTF-16 and create a standard Java String.
static jstring new_string_utf8(JNIEnv* env, const char* s) {
    if (s == nullptr) s = "";
    const unsigned char* p = reinterpret_cast<const unsigned char*>(s);
    const unsigned char* end = p + std::strlen(s);
    std::vector<jchar> out;
    out.reserve(std::strlen(s));
    while (p < end) {
        uint32_t cp = 0xFFFD;
        const unsigned char b0 = *p;
        if (b0 < 0x80) {
            cp = b0;
            ++p;
        } else if ((b0 & 0xE0) == 0xC0 && p + 1 < end && (p[1] & 0xC0) == 0x80) {
            cp = ((static_cast<uint32_t>(b0) & 0x1F) << 6) | (static_cast<uint32_t>(p[1]) & 0x3F);
            p += 2;
            if (cp < 0x80) cp = 0xFFFD;
        } else if ((b0 & 0xF0) == 0xE0 && p + 2 < end && (p[1] & 0xC0) == 0x80 && (p[2] & 0xC0) == 0x80) {
            cp = ((static_cast<uint32_t>(b0) & 0x0F) << 12) | ((static_cast<uint32_t>(p[1]) & 0x3F) << 6) |
                 (static_cast<uint32_t>(p[2]) & 0x3F);
            p += 3;
            if (cp < 0x800) cp = 0xFFFD;
        } else if ((b0 & 0xF8) == 0xF0 && p + 3 < end && (p[1] & 0xC0) == 0x80 && (p[2] & 0xC0) == 0x80 &&
                   (p[3] & 0xC0) == 0x80) {
            cp = ((static_cast<uint32_t>(b0) & 0x07) << 18) | ((static_cast<uint32_t>(p[1]) & 0x3F) << 12) |
                 ((static_cast<uint32_t>(p[2]) & 0x3F) << 6) | (static_cast<uint32_t>(p[3]) & 0x3F);
            p += 4;
            if (cp < 0x10000 || cp > 0x10FFFF) cp = 0xFFFD;
        } else {
            ++p;  // invalid byte: replacement character
        }
        if (cp <= 0xFFFF) {
            if (cp >= 0xD800 && cp <= 0xDFFF) cp = 0xFFFD;
            out.push_back(static_cast<jchar>(cp));
        } else {
            cp -= 0x10000;
            out.push_back(static_cast<jchar>(0xD800 + (cp >> 10)));
            out.push_back(static_cast<jchar>(0xDC00 + (cp & 0x3FF)));
        }
    }
    if (out.empty()) return env->NewStringUTF("");
    return env->NewString(out.data(), static_cast<jsize>(out.size()));
}

// A C++ exception must never cross the JNI boundary: it would abort the process. A call that throws returns the
// value the Kotlin side already reads as "nothing happened" — 0 for handles and counts, JNI_FALSE, nullptr, or the
// negative status / (void)0 for the functions that only report an int.
#define XC_GUARD_IMPL(fail, oom, ...)                                                                    \
    try {                                                                                                \
        __VA_ARGS__                                                                                      \
    } catch (const std::bad_alloc&) {                                                                    \
        std::fprintf(stderr, "xcore: %s: out of memory\n", __func__);                                    \
        return oom;                                                                                      \
    } catch (...) {                                                                                      \
        std::fprintf(stderr, "xcore: %s: exception\n", __func__);                                        \
        return fail;                                                                                     \
    }

/** Guard for a function that reports a status: -12 when an allocation failed, -1 for any other exception. */
#define XC_GUARD_STATUS(...) XC_GUARD_IMPL(-1, -12, __VA_ARGS__)
/** Guard for everything else: handles/ids/counts 0, JNI_FALSE, nullptr, or `(void)0` for a void function. */
#define XC_GUARD(fail, ...) XC_GUARD_IMPL(fail, fail, __VA_ARGS__)
/** Cached probe reports allocation failure as runtime missing (3), other exceptions as invalid (1). */
#define XC_GUARD_PROBE(...) XC_GUARD_IMPL(1, 3, __VA_ARGS__)

static int probe_cached_audio_jni(const wchar_t* path, int64_t expected_bytes, xc_media_probe* out) {
#if defined(_WIN32)
    return xc_probe_cached_audio(path, expected_bytes, out);
#else
    (void)path;
    (void)expected_bytes;
    if (out) {
        out->kind = 0;
        out->rate = 0;
        out->channels = 0;
        out->frames48 = 0;
    }
    return 3;
#endif
}

static int probe_cached_audio_chars(const jchar* chars, int64_t expected_bytes, xc_media_probe* out) {
#if defined(_WIN32)
    return probe_cached_audio_jni(reinterpret_cast<const wchar_t*>(chars), expected_bytes, out);
#else
    (void)chars;
    return probe_cached_audio_jni(nullptr, expected_bytes, out);
#endif
}

static jlong track_create_cached_chars(jlong e, const jchar* chars, jlong expected_bytes, jint kind) {
#if defined(_WIN32)
    return reinterpret_cast<jlong>(xc_track_create_cached(
        reinterpret_cast<xc_engine*>(e), reinterpret_cast<const wchar_t*>(chars),
        static_cast<int64_t>(expected_bytes), static_cast<uint32_t>(kind)));
#else
    (void)e;
    (void)chars;
    (void)expected_bytes;
    (void)kind;
    return 0;
#endif
}

extern "C" {

JNIEXPORT jstring JNICALL FN(version)(JNIEnv* env, jobject) {
    XC_GUARD(nullptr, return env->NewStringUTF(xc_version());)
}

JNIEXPORT jlong JNICALL FN(engineCreate)(JNIEnv*, jobject, jint sr, jint period_ms) {
    XC_GUARD(0, return reinterpret_cast<jlong>(xc_engine_create(sr, period_ms));)
}
JNIEXPORT void JNICALL FN(engineDestroy)(JNIEnv*, jobject, jlong e) {
    XC_GUARD((void)0, xc_engine_destroy(E(e));)
}
JNIEXPORT jint JNICALL FN(engineStart)(JNIEnv*, jobject, jlong e) {
    XC_GUARD_STATUS(return xc_engine_start(E(e));)
}
JNIEXPORT jint JNICALL FN(engineStop)(JNIEnv*, jobject, jlong e) {
    XC_GUARD_STATUS(return xc_engine_stop(E(e));)
}
JNIEXPORT jint JNICALL FN(engineSetTrack)(JNIEnv*, jobject, jlong e, jlong t, jlong start) {
    XC_GUARD_STATUS(return xc_engine_set_track(E(e), T(t), start);)
}
JNIEXPORT jint JNICALL FN(engineSetNext)(JNIEnv*, jobject, jlong e, jlong t) {
    XC_GUARD_STATUS(return xc_engine_set_next(E(e), T(t));)
}
JNIEXPORT jint JNICALL FN(enginePlay)(JNIEnv*, jobject, jlong e, jint fade) {
    XC_GUARD_STATUS(return xc_engine_play(E(e), fade);)
}
JNIEXPORT jint JNICALL FN(enginePause)(JNIEnv*, jobject, jlong e, jint fade) {
    XC_GUARD_STATUS(return xc_engine_pause(E(e), fade);)
}
JNIEXPORT jint JNICALL FN(engineSeek)(JNIEnv*, jobject, jlong e, jlong s) {
    XC_GUARD_STATUS(return xc_engine_seek(E(e), s);)
}
JNIEXPORT void JNICALL FN(engineSetVolume)(JNIEnv*, jobject, jlong e, jfloat v) {
    XC_GUARD((void)0, xc_engine_set_volume(E(e), v);)
}
JNIEXPORT void JNICALL FN(engineSetVocalOff)(JNIEnv*, jobject, jlong e, jboolean on) {
    XC_GUARD((void)0, xc_engine_set_vocal_off(E(e), on ? 1 : 0);)
}

JNIEXPORT void JNICALL FN(engineTapStart)(JNIEnv*, jobject, jlong e, jlong frames) {
    XC_GUARD((void)0, xc_engine_tap_start(E(e), frames);)
}
JNIEXPORT jlong JNICALL FN(engineTapRead)(JNIEnv* env, jobject, jlong e, jfloatArray dst) {
    XC_GUARD(0, {
        if (!dst) return 0;
        const jsize n = env->GetArrayLength(dst);
        std::vector<float> buf(static_cast<size_t>(n));
        const int64_t got = xc_engine_tap_read(E(e), buf.data(), n / 6);
        if (got > 0) env->SetFloatArrayRegion(dst, 0, static_cast<jsize>(got * 6), buf.data());
        return got;
    })
}

// out: [state, buffering, cursor, framesPlayed, underruns, sampleRate, vocalMix, trackId, softPauses, outputLatencyMs]
JNIEXPORT void JNICALL FN(engineStatus)(JNIEnv* env, jobject, jlong e, jlongArray out) {
    XC_GUARD((void)0, {
        if (!has_longs(env, out, 10)) return;
        xc_engine_status s;
        if (xc_engine_status_get(E(e), &s) != XC_OK) return;
        jlong v[10] = {s.state, s.buffering, s.cursor, s.frames_played, s.underruns, s.sample_rate, s.vocal_mix, s.track_id,
                       s.soft_pauses, s.output_latency_ms};
        env->SetLongArrayRegion(out, 0, 10, v);
    })
}

// out: [type, arg, trackId]
JNIEXPORT jboolean JNICALL FN(enginePollEvent)(JNIEnv* env, jobject, jlong e, jlongArray out) {
    XC_GUARD(JNI_FALSE, {
        if (!has_longs(env, out, 3)) return JNI_FALSE;
        xc_event ev;
        if (!xc_engine_poll_event(E(e), &ev)) return JNI_FALSE;
        jlong v[3] = {ev.type, ev.arg, ev.track_id};
        env->SetLongArrayRegion(out, 0, 3, v);
        return JNI_TRUE;
    })
}

// Flat array of triples [id, name, "1"|"0", ...] for every playback device.
JNIEXPORT jobjectArray JNICALL FN(engineListOutputDevices)(JNIEnv* env, jobject, jlong e) {
    XC_GUARD(nullptr, {
        jclass strClass = env->FindClass("java/lang/String");
        if (strClass == nullptr) return nullptr;
        int32_t count = xc_engine_list_output_devices(E(e), nullptr, 0);
        if (count < 0) count = 0;
        std::vector<xc_output_device> devices;
        int32_t n = 0;
        if (count > 0) {
            devices.resize(static_cast<size_t>(count));
            n = xc_engine_list_output_devices(E(e), devices.data(), count);
            if (n < 0) n = 0;
            if (n > count) n = count;
        }
        jobjectArray result = env->NewObjectArray(n * 3, strClass, nullptr);
        if (result == nullptr) return nullptr;
        for (int32_t i = 0; i < n; ++i) {
            const xc_output_device& d = devices[static_cast<size_t>(i)];
            const jint base = i * 3;
            jstring id = new_string_utf8(env, d.id);
            jstring name = new_string_utf8(env, d.name);
            jstring def = env->NewStringUTF(d.is_default ? "1" : "0");
            if (id == nullptr || name == nullptr || def == nullptr) return nullptr;
            env->SetObjectArrayElement(result, base, id);
            env->SetObjectArrayElement(result, base + 1, name);
            env->SetObjectArrayElement(result, base + 2, def);
            env->DeleteLocalRef(id);
            env->DeleteLocalRef(name);
            env->DeleteLocalRef(def);
        }
        return result;
    })
}

JNIEXPORT jint JNICALL FN(engineSetOutputDevice)(JNIEnv* env, jobject, jlong e, jstring deviceId) {
    XC_GUARD_STATUS({
        if (deviceId == nullptr) return xc_engine_set_output_device(E(e), nullptr);
        const char* utf = env->GetStringUTFChars(deviceId, nullptr);
        if (utf == nullptr) return XC_ERR_ARG;
        const int rc = xc_engine_set_output_device(E(e), utf);
        env->ReleaseStringUTFChars(deviceId, utf);
        return rc;
    })
}

JNIEXPORT jint JNICALL FN(engineSetEqIr)(JNIEnv* env, jobject, jlong e, jfloatArray taps) {
    XC_GUARD_STATUS({
        if (taps == nullptr) return xc_engine_set_eq_ir(E(e), nullptr, 0);
        const jsize n = env->GetArrayLength(taps);
        if (n <= 0) return xc_engine_set_eq_ir(E(e), nullptr, 0);
        if (n > 4096) return XC_ERR_ARG;  // reject before allocating (EqFir::kMaxTaps)
        std::vector<float> buf(static_cast<size_t>(n));
        env->GetFloatArrayRegion(taps, 0, n, buf.data());
        if (env->ExceptionCheck()) return XC_ERR_ARG;
        return xc_engine_set_eq_ir(E(e), buf.data(), static_cast<int32_t>(n));
    })
}

JNIEXPORT jlong JNICALL FN(trackCreate)(JNIEnv*, jobject, jlong e, jlong len, jlong index_end) {
    XC_GUARD(0, return reinterpret_cast<jlong>(xc_track_create(E(e), len, index_end));)
}
// Local cached private-file track: path UTF-16 private cache path, exact expected size and one kind bit.
// Returns 0 for invalid arguments/unsupported kinds or a missing old-DLL symbol (LinkageError surfaces to Kotlin).
JNIEXPORT jlong JNICALL FN(trackCreateCached)(JNIEnv* env, jobject, jlong e, jstring path, jlong expectedBytes,
                                             jint kind) {
    XC_GUARD(0, {
        if (!path || expectedBytes <= 0 || expectedBytes > (128LL << 20) || kind <= 0) return 0;
        const jsize len = env->GetStringLength(path);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return 0;
        }
        if (len <= 0 || len > 32767) return 0;
        std::vector<jchar> chars(static_cast<size_t>(len) + 1, 0);
        env->GetStringRegion(path, 0, len, chars.data());
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return 0;
        }
        for (jsize i = 0; i < len; ++i) {
            if (chars[static_cast<size_t>(i)] == 0) return 0;
        }
        chars[static_cast<size_t>(len)] = 0;
        return track_create_cached_chars(e, chars.data(), expectedBytes, kind);
    })
}
JNIEXPORT void JNICALL FN(trackRelease)(JNIEnv*, jobject, jlong t) {
    XC_GUARD((void)0, xc_track_release(T(t));)
}
JNIEXPORT jlong JNICALL FN(trackId)(JNIEnv*, jobject, jlong t) {
    XC_GUARD(0, return xc_track_id(T(t));)
}

JNIEXPORT jint JNICALL FN(trackFeed)(JNIEnv* env, jobject, jlong t, jlong offset, jbyteArray data, jint off, jint len) {
    XC_GUARD_STATUS({
        if (!data || off < 0 || len <= 0) return XC_ERR_ARG;
        const jsize arrLen = env->GetArrayLength(data);
        if (off > arrLen || len > arrLen - off) return XC_ERR_ARG;
        // Validate offset + len before chunk arithmetic so extreme jlong offsets cannot overflow.
        if (offset < 0 || offset > INT64_MAX - static_cast<int64_t>(len)) return XC_ERR_ARG;
        // Preflight the complete native range/kind/state before copying the first chunk, so an invalid
        // oversized/nonzero-offset request never mutates or parses any part of the track.
        const int pre = xc_track_feed_preflight(T(t), offset, static_cast<size_t>(len));
        if (pre != XC_OK) return pre;
        // Copy in ByteStore::kPage (256 KiB) slices so JNI ingress is bounded and a native
        // range/format/state error stops copying the remaining Java bytes.
        constexpr jsize kChunk = 256 * 1024;
        const jsize bufLen = len < kChunk ? len : kChunk;
        std::vector<uint8_t> buf(static_cast<size_t>(bufLen));
        jint done = 0;
        while (done < len) {
            const jsize n = (len - done) < kChunk ? (len - done) : kChunk;
            env->GetByteArrayRegion(data, off + done, n, reinterpret_cast<jbyte*>(buf.data()));
            if (env->ExceptionCheck()) return XC_ERR_ARG;
            const int rc = xc_track_feed(T(t), offset + static_cast<int64_t>(done), buf.data(),
                                          static_cast<size_t>(n));
            if (rc != XC_OK) return rc;
            done += n;
        }
        return XC_OK;
    })
}

// out: [from, to]
JNIEXPORT jboolean JNICALL FN(trackNextFetch)(JNIEnv* env, jobject, jlong t, jint max_len, jlongArray out) {
    XC_GUARD(JNI_FALSE, {
        if (!has_longs(env, out, 2)) return JNI_FALSE;
        int64_t from = 0, to = 0;
        if (!xc_track_next_fetch(T(t), max_len, &from, &to)) return JNI_FALSE;
        jlong v[2] = {from, to};
        env->SetLongArrayRegion(out, 0, 2, v);
        return JNI_TRUE;
    })
}

JNIEXPORT void JNICALL FN(trackSetFetchLimitMs)(JNIEnv*, jobject, jlong t, jlong ms) {
    XC_GUARD((void)0, xc_track_set_fetch_limit_ms(T(t), ms);)
}

// Bounded desktop-only error cause for a track (0 or typed XC_ERR_FORMAT/IO/UNSUPPORTED/STATE).
JNIEXPORT jint JNICALL FN(trackErrorCode)(JNIEnv*, jobject, jlong t) {
    XC_GUARD_STATUS({
        if (!t) return 0;
        xc_track_info i{};
        if (xc_track_info_get(T(t), &i) != XC_OK) return 0;
        return i.error;
    })
}

// out: [headerReady, error, sampleRate, channels, preSkip, clusters, durationSamples, contentLength,
//       bytesResident, pcmBytes, decodedUntil]
JNIEXPORT void JNICALL FN(trackInfo)(JNIEnv* env, jobject, jlong t, jlongArray out) {
    XC_GUARD((void)0, {
        if (!has_longs(env, out, 11)) return;
        xc_track_info i;
        if (xc_track_info_get(T(t), &i) != XC_OK) return;
        jlong v[11] = {i.header_ready, i.error, i.sample_rate, i.channels, i.pre_skip, i.clusters,
                       i.duration_samples, i.content_length, i.bytes_resident, i.pcm_bytes, i.decoded_until};
        env->SetLongArrayRegion(out, 0, 11, v);
    })
}

JNIEXPORT jint JNICALL FN(trackReadBytes)(JNIEnv* env, jobject, jlong t, jlong offset, jbyteArray dst, jint len) {
    XC_GUARD(0, {
        if (!dst || len <= 0 || len > env->GetArrayLength(dst)) return 0;
        std::vector<uint8_t> buf(static_cast<size_t>(len));
        const size_t n = xc_track_read_bytes(T(t), offset, buf.data(), buf.size());
        if (n > 0) env->SetByteArrayRegion(dst, 0, static_cast<jsize>(n), reinterpret_cast<const jbyte*>(buf.data()));
        return static_cast<jint>(n);
    })
}

// out: [offset, clusterSample, clusterEnd]
JNIEXPORT jboolean JNICALL FN(trackClusterAt)(JNIEnv* env, jobject, jlong t, jlong sample, jlongArray out) {
    XC_GUARD(JNI_FALSE, {
        if (!has_longs(env, out, 3)) return JNI_FALSE;
        int64_t off = 0, cs = 0, ce = 0;
        if (xc_track_cluster_at(T(t), sample, &off, &cs, &ce) != XC_OK) return JNI_FALSE;
        jlong v[3] = {off, cs, ce};
        env->SetLongArrayRegion(out, 0, 3, v);
        return JNI_TRUE;
    })
}

JNIEXPORT jlong JNICALL FN(trackInitSize)(JNIEnv*, jobject, jlong t) {
    XC_GUARD(0, return xc_track_init_size(T(t));)
}

JNIEXPORT jint JNICALL FN(trackInstWrite)(JNIEnv* env, jobject, jlong t, jint epoch, jlong first, jshortArray pcm, jint frames, jboolean host) {
    XC_GUARD_STATUS({
        if (!pcm || frames <= 0 || frames > env->GetArrayLength(pcm) / 2) return XC_ERR_ARG;
        std::vector<int16_t> buf(static_cast<size_t>(frames) * 2);
        env->GetShortArrayRegion(pcm, 0, frames * 2, buf.data());
        if (env->ExceptionCheck()) return XC_ERR_ARG;
        auto write = host ? xc_track_host_inst_write : xc_track_inst_write;
        return write(T(t), static_cast<uint32_t>(epoch), first, buf.data(), static_cast<size_t>(frames));
    })
}

JNIEXPORT jint JNICALL FN(trackInstReset)(JNIEnv*, jobject, jlong t, jboolean host) {
    XC_GUARD_STATUS(return static_cast<jint>(host ? xc_track_host_inst_reset(T(t)) : xc_track_inst_reset(T(t)));)
}

JNIEXPORT jlong JNICALL FN(trackInstReadyUntil)(JNIEnv*, jobject, jlong t, jlong from, jboolean host) {
    XC_GUARD(0, return host ? xc_track_host_inst_ready_until(T(t), from) : xc_track_inst_ready_until(T(t), from);)
}

JNIEXPORT jboolean JNICALL FN(trackHostInstSelected)(JNIEnv*, jobject, jlong t) {
    XC_GUARD(JNI_FALSE, return xc_track_host_inst_selected(T(t)) ? JNI_TRUE : JNI_FALSE;)
}

JNIEXPORT jint JNICALL FN(trackOrigRead)(JNIEnv* env, jobject, jlong t, jlong first, jshortArray dst, jint frames) {
    XC_GUARD(0, {
        if (!dst || frames <= 0 || frames > env->GetArrayLength(dst) / 2) return 0;
        std::vector<int16_t> buf(static_cast<size_t>(frames) * 2);
        size_t n = xc_track_orig_read(T(t), first, buf.data(), static_cast<size_t>(frames));
        if (n > 0) env->SetShortArrayRegion(dst, 0, static_cast<jsize>(n * 2), buf.data());
        return static_cast<jint>(n);
    })
}

// Focus host: a headless track (no engine). The track handle is used with trackFeed/trackInfo/trackOrigRead/
// trackRelease as well; only creation, synchronous decoding and eviction are host-specific.
JNIEXPORT jlong JNICALL FN(hostTrackCreate)(JNIEnv*, jobject, jlong contentLength, jlong indexEnd) {
    XC_GUARD(0, return reinterpret_cast<jlong>(xc_host_track_create(contentLength, indexEnd));)
}

JNIEXPORT jlong JNICALL FN(hostTrackDecode)(JNIEnv*, jobject, jlong t, jlong from, jlong to) {
    // A negative result is what xcore itself reports on error: the host reads it as "nothing decoded".
    XC_GUARD(-1, return xc_host_track_decode(T(t), from, to);)
}

JNIEXPORT void JNICALL FN(hostTrackEvict)(JNIEnv*, jobject, jlong t, jlong keepFrom, jlong keepTo) {
    XC_GUARD((void)0, xc_host_track_evict(T(t), keepFrom, keepTo);)
}

JNIEXPORT jint JNICALL FN(decoderMask)(JNIEnv*, jobject) {
    XC_GUARD(0, return static_cast<jint>(xc_decoder_mask());)
}

// path UTF-16; expectedBytes exact regular-file size; out: [kind, rate, channels, frames48].
// Returns 0 ok or 1 invalid, 2 unsupported, 3 runtime missing, 4 I/O. No borrowed JNI string pointer is kept
// across allocations; pending JVM exceptions are cleared and reported as invalid instead of escaping (L1).
JNIEXPORT jint JNICALL FN(probeCachedAudio)(JNIEnv* env, jobject, jstring path, jlong expectedBytes, jlongArray out) {
    XC_GUARD_PROBE({
        if (!path || !has_longs(env, out, 4)) return 1;
        jlong zeros[4] = {0, 0, 0, 0};
        env->SetLongArrayRegion(out, 0, 4, zeros);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return 1;
        }
        if (expectedBytes <= 0 || expectedBytes > (8LL << 30)) return 1;
        const jsize len = env->GetStringLength(path);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return 1;
        }
        if (len <= 0 || len > 32767) return 1;
        std::vector<jchar> chars(static_cast<size_t>(len) + 1, 0);
        env->GetStringRegion(path, 0, len, chars.data());
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return 1;
        }
        chars[static_cast<size_t>(len)] = 0;
        bool embedded_nul = false;
        for (jsize i = 0; i < len; ++i) {
            if (chars[static_cast<size_t>(i)] == 0) {
                embedded_nul = true;
                break;
            }
        }
        if (embedded_nul) return 1;
        xc_media_probe probe{};
        const int rc = probe_cached_audio_chars(chars.data(), static_cast<int64_t>(expectedBytes), &probe);
        jlong v[4] = {probe.kind, probe.rate, probe.channels, probe.frames48};
        env->SetLongArrayRegion(out, 0, 4, v);
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            return 1;
        }
        return rc;
    })
}

JNIEXPORT jboolean JNICALL FN(mdxForward)(JNIEnv* env, jobject, jshortArray pcm48, jint n48, jfloatArray specOut) {
    XC_GUARD(JNI_FALSE, {
        constexpr jint kSpecFloats = 4 * 2560 * 256;
        if (!pcm48 || !specOut || n48 <= 0 || n48 > env->GetArrayLength(pcm48) / 2
            || env->GetArrayLength(specOut) < kSpecFloats) return JNI_FALSE;
        std::vector<int16_t> in(static_cast<size_t>(n48) * 2);
        env->GetShortArrayRegion(pcm48, 0, n48 * 2, in.data());
        if (env->ExceptionCheck()) return JNI_FALSE;
        std::vector<float> spec(kSpecFloats);
        if (xc_mdx_forward(in.data(), static_cast<size_t>(n48), spec.data()) != XC_OK) return JNI_FALSE;
        env->SetFloatArrayRegion(specOut, 0, kSpecFloats, spec.data());
        return JNI_TRUE;
    })
}

JNIEXPORT jboolean JNICALL FN(mdxInverse)(JNIEnv* env, jobject, jfloatArray specIn, jfloat compensate, jshortArray pcm48Out, jint n48Out) {
    XC_GUARD(JNI_FALSE, {
        constexpr jint kSpecFloats = 4 * 2560 * 256;
        if (!specIn || !pcm48Out || n48Out <= 0 || env->GetArrayLength(specIn) < kSpecFloats
            || n48Out > env->GetArrayLength(pcm48Out) / 2) return JNI_FALSE;
        std::vector<float> spec(kSpecFloats);
        env->GetFloatArrayRegion(specIn, 0, kSpecFloats, spec.data());
        if (env->ExceptionCheck()) return JNI_FALSE;
        std::vector<int16_t> out(static_cast<size_t>(n48Out) * 2);
        if (xc_mdx_inverse(spec.data(), compensate, out.data(), static_cast<size_t>(n48Out)) != XC_OK) return JNI_FALSE;
        env->SetShortArrayRegion(pcm48Out, 0, n48Out * 2, out.data());
        return JNI_TRUE;
    })
}

}  // extern "C"
