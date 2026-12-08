// JNI bridge: win.milmanart.xmusic.audio.XCoreNative <-> xcore C API. Handles are raw pointers in jlong.
#include <jni.h>
#include <vector>

#include "xcore.h"

#define FN(name) Java_win_milmanart_xmusic_audio_XCoreNative_##name

static inline xc_engine* E(jlong h) { return reinterpret_cast<xc_engine*>(h); }
static inline xc_track* T(jlong h) { return reinterpret_cast<xc_track*>(h); }

extern "C" {

JNIEXPORT jstring JNICALL FN(version)(JNIEnv* env, jobject) { return env->NewStringUTF(xc_version()); }

JNIEXPORT jlong JNICALL FN(engineCreate)(JNIEnv*, jobject, jint sr, jint period_ms) {
    return reinterpret_cast<jlong>(xc_engine_create(sr, period_ms));
}
JNIEXPORT void JNICALL FN(engineDestroy)(JNIEnv*, jobject, jlong e) { xc_engine_destroy(E(e)); }
JNIEXPORT jint JNICALL FN(engineStart)(JNIEnv*, jobject, jlong e) { return xc_engine_start(E(e)); }
JNIEXPORT jint JNICALL FN(engineStop)(JNIEnv*, jobject, jlong e) { return xc_engine_stop(E(e)); }
JNIEXPORT jint JNICALL FN(engineSetTrack)(JNIEnv*, jobject, jlong e, jlong t, jlong start) {
    return xc_engine_set_track(E(e), T(t), start);
}
JNIEXPORT jint JNICALL FN(engineSetNext)(JNIEnv*, jobject, jlong e, jlong t) { return xc_engine_set_next(E(e), T(t)); }
JNIEXPORT jint JNICALL FN(enginePlay)(JNIEnv*, jobject, jlong e, jint fade) { return xc_engine_play(E(e), fade); }
JNIEXPORT jint JNICALL FN(enginePause)(JNIEnv*, jobject, jlong e, jint fade) { return xc_engine_pause(E(e), fade); }
JNIEXPORT jint JNICALL FN(engineSeek)(JNIEnv*, jobject, jlong e, jlong s) { return xc_engine_seek(E(e), s); }
JNIEXPORT void JNICALL FN(engineSetVolume)(JNIEnv*, jobject, jlong e, jfloat v) { xc_engine_set_volume(E(e), v); }
JNIEXPORT void JNICALL FN(engineSetVocalOff)(JNIEnv*, jobject, jlong e, jboolean on) {
    xc_engine_set_vocal_off(E(e), on ? 1 : 0);
}

JNIEXPORT void JNICALL FN(engineTapStart)(JNIEnv*, jobject, jlong e, jlong frames) { xc_engine_tap_start(E(e), frames); }
JNIEXPORT jlong JNICALL FN(engineTapRead)(JNIEnv* env, jobject, jlong e, jfloatArray dst) {
    if (!dst) return 0;
    const jsize n = env->GetArrayLength(dst);
    std::vector<float> buf(static_cast<size_t>(n));
    const int64_t got = xc_engine_tap_read(E(e), buf.data(), n / 6);
    if (got > 0) env->SetFloatArrayRegion(dst, 0, static_cast<jsize>(got * 6), buf.data());
    return got;
}

// out: [state, buffering, cursor, framesPlayed, underruns, sampleRate, vocalMix, trackId, softPauses]
JNIEXPORT void JNICALL FN(engineStatus)(JNIEnv* env, jobject, jlong e, jlongArray out) {
    xc_engine_status s;
    if (xc_engine_status_get(E(e), &s) != XC_OK) return;
    jlong v[10] = {s.state, s.buffering, s.cursor, s.frames_played, s.underruns, s.sample_rate, s.vocal_mix, s.track_id, s.soft_pauses,
                   s.output_latency_ms};
    env->SetLongArrayRegion(out, 0, 10, v);
}

// out: [type, arg, trackId]
JNIEXPORT jboolean JNICALL FN(enginePollEvent)(JNIEnv* env, jobject, jlong e, jlongArray out) {
    xc_event ev;
    if (!xc_engine_poll_event(E(e), &ev)) return JNI_FALSE;
    jlong v[3] = {ev.type, ev.arg, ev.track_id};
    env->SetLongArrayRegion(out, 0, 3, v);
    return JNI_TRUE;
}

JNIEXPORT jlong JNICALL FN(trackCreate)(JNIEnv*, jobject, jlong e, jlong len, jlong index_end) {
    return reinterpret_cast<jlong>(xc_track_create(E(e), len, index_end));
}
JNIEXPORT void JNICALL FN(trackRelease)(JNIEnv*, jobject, jlong t) { xc_track_release(T(t)); }
JNIEXPORT jlong JNICALL FN(trackId)(JNIEnv*, jobject, jlong t) { return xc_track_id(T(t)); }

JNIEXPORT jint JNICALL FN(trackFeed)(JNIEnv* env, jobject, jlong t, jlong offset, jbyteArray data, jint off, jint len) {
    if (!data || off < 0 || len <= 0 || off + len > env->GetArrayLength(data)) return XC_ERR_ARG;
    void* p = env->GetPrimitiveArrayCritical(data, nullptr);
    if (!p) return XC_ERR_ARG;
    int r = xc_track_feed(T(t), offset, static_cast<const uint8_t*>(p) + off, static_cast<size_t>(len));
    env->ReleasePrimitiveArrayCritical(data, p, JNI_ABORT);
    return r;
}

// out: [from, to]
JNIEXPORT jboolean JNICALL FN(trackNextFetch)(JNIEnv* env, jobject, jlong t, jint max_len, jlongArray out) {
    int64_t from = 0, to = 0;
    if (!xc_track_next_fetch(T(t), max_len, &from, &to)) return JNI_FALSE;
    jlong v[2] = {from, to};
    env->SetLongArrayRegion(out, 0, 2, v);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL FN(trackSetFetchLimitMs)(JNIEnv*, jobject, jlong t, jlong ms) { xc_track_set_fetch_limit_ms(T(t), ms); }

// out: [headerReady, error, sampleRate, channels, preSkip, clusters, durationSamples, contentLength,
//       bytesResident, pcmBytes, decodedUntil]
JNIEXPORT void JNICALL FN(trackInfo)(JNIEnv* env, jobject, jlong t, jlongArray out) {
    xc_track_info i;
    if (xc_track_info_get(T(t), &i) != XC_OK) return;
    jlong v[11] = {i.header_ready, i.error, i.sample_rate, i.channels, i.pre_skip, i.clusters,
                   i.duration_samples, i.content_length, i.bytes_resident, i.pcm_bytes, i.decoded_until};
    env->SetLongArrayRegion(out, 0, 11, v);
}

JNIEXPORT jint JNICALL FN(trackReadBytes)(JNIEnv* env, jobject, jlong t, jlong offset, jbyteArray dst, jint len) {
    if (!dst || len <= 0 || len > env->GetArrayLength(dst)) return 0;
    void* p = env->GetPrimitiveArrayCritical(dst, nullptr);
    if (!p) return 0;
    size_t n = xc_track_read_bytes(T(t), offset, static_cast<uint8_t*>(p), static_cast<size_t>(len));
    env->ReleasePrimitiveArrayCritical(dst, p, 0);
    return static_cast<jint>(n);
}

// out: [offset, clusterSample, clusterEnd]
JNIEXPORT jboolean JNICALL FN(trackClusterAt)(JNIEnv* env, jobject, jlong t, jlong sample, jlongArray out) {
    int64_t off = 0, cs = 0, ce = 0;
    if (xc_track_cluster_at(T(t), sample, &off, &cs, &ce) != XC_OK) return JNI_FALSE;
    jlong v[3] = {off, cs, ce};
    env->SetLongArrayRegion(out, 0, 3, v);
    return JNI_TRUE;
}

JNIEXPORT jlong JNICALL FN(trackInitSize)(JNIEnv*, jobject, jlong t) { return xc_track_init_size(T(t)); }

JNIEXPORT jint JNICALL FN(trackInstWrite)(JNIEnv* env, jobject, jlong t, jint epoch, jlong first, jshortArray pcm, jint frames, jboolean host) {
    if (!pcm || frames <= 0 || frames * 2 > env->GetArrayLength(pcm)) return XC_ERR_ARG;
    void* p = env->GetPrimitiveArrayCritical(pcm, nullptr);
    if (!p) return XC_ERR_ARG;
    auto write = host ? xc_track_host_inst_write : xc_track_inst_write;
    int r = write(T(t), static_cast<uint32_t>(epoch), first, static_cast<const int16_t*>(p), static_cast<size_t>(frames));
    env->ReleasePrimitiveArrayCritical(pcm, p, JNI_ABORT);
    return r;
}

JNIEXPORT jint JNICALL FN(trackInstReset)(JNIEnv*, jobject, jlong t, jboolean host) {
    return static_cast<jint>(host ? xc_track_host_inst_reset(T(t)) : xc_track_inst_reset(T(t)));
}

JNIEXPORT jlong JNICALL FN(trackInstReadyUntil)(JNIEnv*, jobject, jlong t, jlong from, jboolean host) {
    return host ? xc_track_host_inst_ready_until(T(t), from) : xc_track_inst_ready_until(T(t), from);
}

JNIEXPORT jboolean JNICALL FN(trackHostInstSelected)(JNIEnv*, jobject, jlong t) {
    return xc_track_host_inst_selected(T(t)) ? JNI_TRUE : JNI_FALSE;
}

JNIEXPORT jint JNICALL FN(trackOrigRead)(JNIEnv* env, jobject, jlong t, jlong first, jshortArray dst, jint frames) {
    if (!dst || frames <= 0 || frames * 2 > env->GetArrayLength(dst)) return 0;
    std::vector<int16_t> buf(static_cast<size_t>(frames) * 2);
    size_t n = xc_track_orig_read(T(t), first, buf.data(), static_cast<size_t>(frames));
    if (n > 0) env->SetShortArrayRegion(dst, 0, frames * 2, buf.data());
    return static_cast<jint>(n);
}

// Focus host: a headless track (no engine). The track handle is used with trackFeed/trackInfo/trackOrigRead/
// trackRelease as well; only creation, synchronous decoding and eviction are host-specific.
JNIEXPORT jlong JNICALL FN(hostTrackCreate)(JNIEnv*, jobject, jlong contentLength, jlong indexEnd) {
    return reinterpret_cast<jlong>(xc_host_track_create(contentLength, indexEnd));
}

JNIEXPORT jlong JNICALL FN(hostTrackDecode)(JNIEnv*, jobject, jlong t, jlong from, jlong to) {
    return xc_host_track_decode(T(t), from, to);
}

JNIEXPORT void JNICALL FN(hostTrackEvict)(JNIEnv*, jobject, jlong t, jlong keepFrom, jlong keepTo) {
    xc_host_track_evict(T(t), keepFrom, keepTo);
}

JNIEXPORT jboolean JNICALL FN(mdxForward)(JNIEnv* env, jobject, jshortArray pcm48, jint n48, jfloatArray specOut) {
    constexpr jint kSpecFloats = 4 * 2560 * 256;
    if (!pcm48 || !specOut || n48 <= 0 || n48 * 2 > env->GetArrayLength(pcm48)
        || env->GetArrayLength(specOut) < kSpecFloats) return JNI_FALSE;
    std::vector<int16_t> in(static_cast<size_t>(n48) * 2);
    env->GetShortArrayRegion(pcm48, 0, n48 * 2, in.data());
    std::vector<float> spec(kSpecFloats);
    if (xc_mdx_forward(in.data(), static_cast<size_t>(n48), spec.data()) != XC_OK) return JNI_FALSE;
    env->SetFloatArrayRegion(specOut, 0, kSpecFloats, spec.data());
    return JNI_TRUE;
}

JNIEXPORT jboolean JNICALL FN(mdxInverse)(JNIEnv* env, jobject, jfloatArray specIn, jfloat compensate, jshortArray pcm48Out, jint n48Out) {
    constexpr jint kSpecFloats = 4 * 2560 * 256;
    if (!specIn || !pcm48Out || n48Out <= 0 || env->GetArrayLength(specIn) < kSpecFloats
        || n48Out * 2 > env->GetArrayLength(pcm48Out)) return JNI_FALSE;
    std::vector<float> spec(kSpecFloats);
    env->GetFloatArrayRegion(specIn, 0, kSpecFloats, spec.data());
    std::vector<int16_t> out(static_cast<size_t>(n48Out) * 2);
    if (xc_mdx_inverse(spec.data(), compensate, out.data(), static_cast<size_t>(n48Out)) != XC_OK) return JNI_FALSE;
    env->SetShortArrayRegion(pcm48Out, 0, n48Out * 2, out.data());
    return JNI_TRUE;
}

}  // extern "C"
