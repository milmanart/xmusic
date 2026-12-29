// C ABI wrappers around xc::Engine / xc::Track.
#include "xcore.h"

#include <atomic>
#include <memory>
#include <new>

#include "engine.h"
#include "local_decoder.h"
#include "mdx_stft.h"
#include "track.h"

struct xc_engine {
    std::unique_ptr<xc::Engine> e;
};

struct xc_track {
    std::shared_ptr<xc::Track> t;
    xc_engine* owner;
};

namespace {
// Host tracks belong to no engine, so their ids come from a process-wide counter that never repeats.
std::atomic<int64_t> g_host_track_ids{0};
}  // namespace

extern "C" {

xc_engine* xc_engine_create(int32_t sample_rate, int32_t period_ms) {
    try {
        const uint64_t local_sig = (static_cast<uint64_t>(XCORE_ENGINE_ABI_VERSION) << 56) ^
                                   (static_cast<uint64_t>(sizeof(xc::Engine)) & 0x00FFFFFFFFFFFFFFull);
        if (local_sig != xc::engine_abi_signature()) return nullptr;  // stale object / mismatched layout
        auto h = std::make_unique<xc_engine>();
        h->e = std::make_unique<xc::Engine>(sample_rate, period_ms);
        return h.release();
    } catch (...) {
        return nullptr;
    }
}

void xc_engine_destroy(xc_engine* e) { delete e; }
int xc_engine_start(xc_engine* e) { return e ? e->e->start() : XC_ERR_ARG; }
int xc_engine_stop(xc_engine* e) { return e ? e->e->stop() : XC_ERR_ARG; }

int xc_engine_set_track(xc_engine* e, xc_track* t, int64_t start_sample) {
    if (!e) return XC_ERR_ARG;
    if (t && t->owner != e) return XC_ERR_ARG;  // reject foreign-engine tracks (per-engine id collision)
    return e->e->set_track(t ? t->t : nullptr, start_sample);
}

int xc_engine_set_next(xc_engine* e, xc_track* t) {
    if (!e) return XC_ERR_ARG;
    if (t && t->owner != e) return XC_ERR_ARG;
    return e->e->set_next(t ? t->t : nullptr);
}

int xc_engine_play(xc_engine* e, int32_t fade_ms) { return e ? e->e->play(fade_ms) : XC_ERR_ARG; }
int xc_engine_pause(xc_engine* e, int32_t fade_ms) { return e ? e->e->pause(fade_ms) : XC_ERR_ARG; }
int xc_engine_seek(xc_engine* e, int64_t sample) { return e ? e->e->seek(sample) : XC_ERR_ARG; }
void xc_engine_set_volume(xc_engine* e, float volume) { if (e) e->e->set_volume(volume); }
void xc_engine_set_vocal_off(xc_engine* e, int32_t on) { if (e) e->e->set_vocal_off(on != 0); }
void xc_engine_tap_start(xc_engine* e, int64_t frames) { if (e && frames > 0) e->e->tap_start(frames); }
int64_t xc_engine_tap_read(xc_engine* e, float* dst, int64_t max_frames) {
    return (e && dst) ? e->e->tap_read(dst, max_frames) : 0;
}

int xc_engine_status_get(xc_engine* e, xc_engine_status* out) {
    if (!e || !out) return XC_ERR_ARG;
    e->e->status(out);
    return XC_OK;
}

int xc_engine_poll_event(xc_engine* e, xc_event* out) {
    if (!e || !out) return 0;
    return e->e->poll_event(out) ? 1 : 0;
}

int32_t xc_engine_list_output_devices(xc_engine* e, xc_output_device* out, int32_t cap) {
    if (!e) return XC_ERR_ARG;
    return e->e->list_output_devices(out, cap);
}

int xc_engine_set_output_device(xc_engine* e, const char* device_id) {
    if (!e) return XC_ERR_ARG;
    return e->e->set_output_device(device_id);
}

int xc_engine_set_eq_ir(xc_engine* e, const float* taps, int32_t count) {
    if (!e) return XC_ERR_ARG;
    return e->e->set_eq_ir(taps, count);
}

xc_track* xc_track_create(xc_engine* e, int64_t content_length, int64_t index_end) {
    // C2: enforce the 8 GiB addressable-resource cap at the public MP4-enabled entry BEFORE constructing
    // ByteStore/page tables; exactly 8 GiB is accepted, +1 and Long.MAX_VALUE are rejected without allocation.
    if (!e || content_length <= 0 || content_length > (8ll << 30)) return nullptr;
    try {
        auto h = std::make_unique<xc_track>();
#if defined(_WIN32)
        constexpr bool allow_mp4 = true;
#else
        constexpr bool allow_mp4 = false;  // H17: MP4 routing is Windows-only; portable builds keep WebM only.
#endif
        h->t = std::make_shared<xc::Track>(e->e->next_track_id(), e->e->shared(), content_length, index_end, allow_mp4);
        h->owner = e;
        return h.release();
    } catch (...) {
        return nullptr;
    }
}

void xc_track_release(xc_track* t) { delete t; }

#if defined(_WIN32)
xc_track* xc_track_create_cached(xc_engine* e, const wchar_t* path, int64_t expected_bytes, uint32_t kind) {
    if (!e || !path || expected_bytes <= 0 || expected_bytes > (128ll << 20)) return nullptr;
    if (!xc::local_kind_supported(static_cast<int>(kind))) return nullptr;
    size_t len = 0;
    while (len <= 32767 && path[len] != 0) ++len;
    if (len == 0 || len > 32767) return nullptr;
    try {
        auto h = std::make_unique<xc_track>();
        std::wstring wpath(path, len);
        h->t = std::make_shared<xc::Track>(e->e->next_track_id(), e->e->shared(), wpath, expected_bytes,
                                           static_cast<int>(kind));
        h->owner = e;
        return h.release();
    } catch (...) {
        return nullptr;
    }
}
#endif

int xc_track_feed(xc_track* t, int64_t offset, const uint8_t* data, size_t len) {
    return t ? t->t->feed(offset, data, len) : XC_ERR_ARG;
}

// Internal preflight used by the chunked desktop JNI trackFeed bridge (not part of the public C header):
// validates the complete range/kind/error state before the first chunk is copied or ingested.
int xc_track_feed_preflight(xc_track* t, int64_t offset, size_t len) {
    return t ? t->t->feed_preflight(offset, len) : XC_ERR_ARG;
}

int xc_track_next_fetch(xc_track* t, int32_t max_len, int64_t* from, int64_t* to) {
    if (!t || !from || !to) return 0;
    return t->t->next_fetch(max_len, from, to) ? 1 : 0;
}

void xc_track_set_fetch_limit_ms(xc_track* t, int64_t ms) { if (t) t->t->set_fetch_limit_ms(ms); }

int xc_track_info_get(xc_track* t, xc_track_info* out) {
    if (!t || !out) return XC_ERR_ARG;
    t->t->info(out);
    return XC_OK;
}

int64_t xc_track_id(xc_track* t) { return t ? t->t->id : 0; }

size_t xc_track_read_bytes(xc_track* t, int64_t offset, uint8_t* dst, size_t len) {
    return t && dst ? t->t->read_bytes(offset, dst, len) : 0;
}

int xc_track_cluster_at(xc_track* t, int64_t sample, int64_t* offset, int64_t* cluster_sample, int64_t* cluster_end) {
    if (!t || !offset || !cluster_sample || !cluster_end) return XC_ERR_ARG;
    return t->t->cluster_at(sample, offset, cluster_sample, cluster_end);
}

int64_t xc_track_init_size(xc_track* t) { return t ? t->t->init_size() : 0; }

int xc_track_inst_write(xc_track* t, uint32_t epoch, int64_t first_sample, const int16_t* pcm, size_t frames) {
    if (!t || !pcm) return XC_ERR_ARG;
    return t->t->inst_write(epoch, first_sample, pcm, frames);
}

uint32_t xc_track_inst_reset(xc_track* t) { return t ? t->t->inst_reset() : 0; }
int64_t xc_track_inst_ready_until(xc_track* t, int64_t from) { return t ? t->t->inst_ready_until(from) : from; }

int xc_track_host_inst_write(xc_track* t, uint32_t epoch, int64_t first_sample, const int16_t* pcm, size_t frames) {
    if (!t || !pcm) return XC_ERR_ARG;
    return t->t->inst_write(epoch, first_sample, pcm, frames, true);
}

uint32_t xc_track_host_inst_reset(xc_track* t) { return t ? t->t->inst_reset(true) : 0; }
int64_t xc_track_host_inst_ready_until(xc_track* t, int64_t from) { return t ? t->t->inst_ready_until(from, true) : from; }
int xc_track_host_inst_selected(xc_track* t) { return t && t->t->host_inst_selected.load(std::memory_order_relaxed); }

size_t xc_track_orig_read(xc_track* t, int64_t first_sample, int16_t* dst, size_t frames) {
    return t ? t->t->orig_read(first_sample, dst, frames) : 0;
}

int xc_mdx_forward(const int16_t* pcm48, size_t n48, float* spec_out) {
    return xc::mdx::forward(pcm48, n48, spec_out) ? XC_OK : XC_ERR_ARG;
}

int xc_mdx_inverse(const float* spec_in, float compensate, int16_t* pcm48_out, size_t n48_out) {
    return xc::mdx::inverse(spec_in, compensate, pcm48_out, n48_out) ? XC_OK : XC_ERR_ARG;
}

xc_track* xc_host_track_create(int64_t content_length, int64_t index_end) {
    // Host WebM tracks keep their existing semantics; only reject lengths that would overflow ByteStore's
    // length + page - 1 page-table arithmetic.
    if (content_length <= 0 || content_length > INT64_MAX - (262144 - 1)) return nullptr;
    try {
        auto h = std::make_unique<xc_track>();
        // Its own Shared: callback_idle stays true and wake() is a no-op (no engine, no decoder worker).
        auto sh = std::make_shared<xc::Shared>();
        h->t = std::make_shared<xc::Track>(g_host_track_ids.fetch_add(1) + 1, sh, content_length, index_end);
        h->owner = nullptr;
        return h.release();
    } catch (...) {
        return nullptr;
    }
}

int64_t xc_host_track_decode(xc_track* t, int64_t from, int64_t to) {
    if (!t) return XC_ERR_ARG;
    if (from < 0) from = 0;
    if (to < from) return XC_ERR_ARG;
    return t->t->host_decode(from, to, 64);
}

void xc_host_track_evict(xc_track* t, int64_t keep_from, int64_t keep_to) {
    if (t) t->t->evict_range(keep_from, keep_to);
}

const char* xc_version(void) { return "xcore 0.1.0 (opus 1.6.1, miniaudio 0.11.26)"; }

}  // extern "C"
