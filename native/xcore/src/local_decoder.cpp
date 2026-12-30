#include "local_decoder.h"

#include <algorithm>
#include <atomic>
#include <chrono>
#include <cmath>
#include <condition_variable>
#include <cstdlib>
#include <cstring>
#include <functional>
#include <memory>
#include <mutex>
#include <new>
#include <thread>
#include <vector>

#include "adts_index.h"
#include "ogg_decoder.h"

#if defined(_WIN32)
#include "aac_mf_decoder.h"
#include "opus.h"
#include "pcm_convert.h"
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include "miniaudio.h"
#endif

namespace xc {

namespace {
constexpr int64_t kMaxFrames24h = 24ll * 3600 * 48000;
constexpr int64_t kMaxLocalFileBytes = 128ll << 20;  // private cache copy ceiling (§1.5)

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
std::atomic<int> g_test_active_readers{0};
std::atomic<int> g_test_active_mappings{0};
std::atomic<int64_t> g_test_mapping_bytes{0};
std::atomic<int> g_test_active_opus{0};
std::atomic<int> g_test_active_vorbis{0};
std::atomic<int> g_test_total_readers{0};
std::atomic<int64_t> g_test_index_current{0};
std::atomic<int64_t> g_test_index_peak{0};
std::atomic<int> g_test_miniaudio_fail_mask{0};
std::atomic<bool> g_test_fail_track_store{false};
std::atomic<bool> g_test_fail_playback{false};
std::atomic<bool> g_test_fail_read_after_open{false};
std::atomic<bool> g_test_fail_miniaudio_alloc{false};
std::atomic<int> g_test_fail_miniaudio_alloc_call{0};
std::atomic<int> g_test_fail_miniaudio_read_call{0};
std::atomic<int64_t> g_test_vorbis_reads{0};
std::atomic<int64_t> g_test_ogg_pages_loaded{0};
std::atomic<int64_t> g_test_stale_discards{0};
std::atomic<int64_t> g_test_miniaudio_hidden_failures{0};
std::atomic<int64_t> g_test_tracks_destroy_started{0};
std::atomic<int64_t> g_test_tracks_destroyed{0};
std::atomic<bool> g_test_prepare_gate_armed{false};
std::atomic<bool> g_test_prepare_gate_entered{false};
std::atomic<bool> g_test_prepare_gate_release{false};
std::atomic<bool> g_test_read_gate_armed{false};
std::atomic<bool> g_test_read_gate_entered{false};
std::atomic<bool> g_test_read_gate_release{false};
std::atomic<bool> g_test_sticky_read_gate_armed{false};
std::atomic<bool> g_test_sticky_read_gate_entered{false};
std::atomic<bool> g_test_sticky_read_gate_release{false};
std::atomic<bool> g_test_pending_io_gate_armed{false};
std::atomic<bool> g_test_pending_io_gate_entered{false};
std::atomic<void*> g_test_pending_io_pipe{nullptr};
std::atomic<bool> g_test_pending_io_reap_gate_armed{false};
std::atomic<bool> g_test_pending_io_reap_gate_entered{false};
std::atomic<bool> g_test_pending_io_reap_gate_release{true};
std::atomic<bool> g_test_pending_io_suppress_cancel{false};
std::atomic<int> g_test_pending_io_fail_stage{0};
std::atomic<bool> g_test_reaper_startup_fail{false};
std::atomic<bool> g_test_dispatch_gate_armed{false};
std::atomic<bool> g_test_dispatch_gate_entered{false};
std::atomic<bool> g_test_dispatch_gate_release{false};
std::atomic<int> g_test_dispatch_gate_role{0};
std::atomic<bool> g_test_evict_gate_armed{false};
std::atomic<bool> g_test_evict_gate_entered{false};
std::atomic<bool> g_test_evict_gate_release{false};
std::atomic<int> g_test_evict_gate_role{0};
thread_local bool t_evict_gate_was_paused{false};
std::atomic<bool> g_test_evict_done_armed{false};
std::atomic<bool> g_test_evict_done_entered{false};
std::atomic<bool> g_test_evict_done_release{true};
#else
inline void local_test_unused_() {}
#endif

inline void stat_reader_open() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    g_test_active_readers.fetch_add(1, std::memory_order_relaxed);
    g_test_total_readers.fetch_add(1, std::memory_order_relaxed);
#endif
}
inline void stat_reader_close() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    g_test_active_readers.fetch_sub(1, std::memory_order_relaxed);
#endif
}
inline void stat_mapping(bool on, int64_t bytes) {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    if (on) {
        g_test_active_mappings.fetch_add(1, std::memory_order_relaxed);
        g_test_mapping_bytes.fetch_add(bytes, std::memory_order_relaxed);
    } else {
        g_test_active_mappings.fetch_sub(1, std::memory_order_relaxed);
        g_test_mapping_bytes.fetch_sub(bytes, std::memory_order_relaxed);
    }
#else
    (void)on;
    (void)bytes;
#endif
}
inline void stat_opus(int delta) {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    g_test_active_opus.fetch_add(delta, std::memory_order_relaxed);
#else
    (void)delta;
#endif
}
inline void stat_vorbis(int delta) {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    g_test_active_vorbis.fetch_add(delta, std::memory_order_relaxed);
#else
    (void)delta;
#endif
}
inline void stat_index_add(int64_t bytes) {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    local_test_index_add(bytes);
#else
    (void)bytes;
#endif
}
inline void stat_index_sub(int64_t bytes) {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    local_test_index_sub(bytes);
#else
    (void)bytes;
#endif
}

inline int64_t floor_frames48(int64_t src_frames, int rate) {
    if (src_frames < 0 || rate <= 0) return 0;
    const int64_t q = src_frames / rate;
    const int64_t r = src_frames % rate;
    return q * 48000 + (r * 48000) / rate;
}
}  // namespace

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
void local_test_vorbis_opened() { stat_vorbis(1); }
void local_test_vorbis_closed() { stat_vorbis(-1); }
void local_test_vorbis_read() { g_test_vorbis_reads.fetch_add(1, std::memory_order_relaxed); }
void local_test_ogg_page_loaded() { g_test_ogg_pages_loaded.fetch_add(1, std::memory_order_relaxed); }
void local_test_stale_discard() { g_test_stale_discards.fetch_add(1, std::memory_order_relaxed); }
void local_test_index_add(int64_t bytes) {
    if (bytes <= 0) return;
    const int64_t cur = g_test_index_current.fetch_add(bytes, std::memory_order_relaxed) + bytes;
    int64_t peak = g_test_index_peak.load(std::memory_order_relaxed);
    while (cur > peak && !g_test_index_peak.compare_exchange_weak(peak, cur, std::memory_order_relaxed)) {
    }
}
void local_test_index_sub(int64_t bytes) {
    if (bytes <= 0) return;
    g_test_index_current.fetch_sub(bytes, std::memory_order_relaxed);
}
bool local_test_take_track_store_failure() {
    return g_test_fail_track_store.exchange(false, std::memory_order_acq_rel);
}
bool local_test_take_playback_failure() {
    return g_test_fail_playback.exchange(false, std::memory_order_acq_rel);
}
bool local_test_take_read_failure_after_open() {
    return g_test_fail_read_after_open.exchange(false, std::memory_order_acq_rel);
}
namespace local_test {
void reset_stats() {
    g_test_active_readers.store(0, std::memory_order_relaxed);
    g_test_active_mappings.store(0, std::memory_order_relaxed);
    g_test_mapping_bytes.store(0, std::memory_order_relaxed);
    g_test_active_opus.store(0, std::memory_order_relaxed);
    g_test_active_vorbis.store(0, std::memory_order_relaxed);
    g_test_total_readers.store(0, std::memory_order_relaxed);
    g_test_index_current.store(0, std::memory_order_relaxed);
    g_test_index_peak.store(0, std::memory_order_relaxed);
    g_test_miniaudio_fail_mask.store(0, std::memory_order_relaxed);
    g_test_fail_track_store.store(false, std::memory_order_relaxed);
    g_test_fail_playback.store(false, std::memory_order_relaxed);
    g_test_fail_read_after_open.store(false, std::memory_order_relaxed);
    g_test_fail_miniaudio_alloc.store(false, std::memory_order_relaxed);
    g_test_fail_miniaudio_alloc_call.store(0, std::memory_order_relaxed);
    g_test_fail_miniaudio_read_call.store(0, std::memory_order_relaxed);
    g_test_vorbis_reads.store(0, std::memory_order_relaxed);
    g_test_ogg_pages_loaded.store(0, std::memory_order_relaxed);
    g_test_stale_discards.store(0, std::memory_order_relaxed);
    g_test_miniaudio_hidden_failures.store(0, std::memory_order_relaxed);
    g_test_tracks_destroy_started.store(0, std::memory_order_relaxed);
    g_test_tracks_destroyed.store(0, std::memory_order_relaxed);
    g_test_prepare_gate_armed.store(false, std::memory_order_relaxed);
    g_test_prepare_gate_entered.store(false, std::memory_order_relaxed);
    g_test_prepare_gate_release.store(false, std::memory_order_relaxed);
    g_test_read_gate_armed.store(false, std::memory_order_relaxed);
    g_test_read_gate_entered.store(false, std::memory_order_relaxed);
    g_test_read_gate_release.store(false, std::memory_order_relaxed);
    g_test_sticky_read_gate_armed.store(false, std::memory_order_relaxed);
    g_test_sticky_read_gate_entered.store(false, std::memory_order_relaxed);
    g_test_sticky_read_gate_release.store(false, std::memory_order_relaxed);
    g_test_pending_io_gate_armed.store(false, std::memory_order_relaxed);
    g_test_pending_io_gate_entered.store(false, std::memory_order_relaxed);
    g_test_pending_io_pipe.store(nullptr, std::memory_order_relaxed);
    g_test_pending_io_reap_gate_armed.store(false, std::memory_order_relaxed);
    g_test_pending_io_reap_gate_entered.store(false, std::memory_order_relaxed);
    g_test_pending_io_reap_gate_release.store(true, std::memory_order_relaxed);
    g_test_pending_io_suppress_cancel.store(false, std::memory_order_relaxed);
    g_test_pending_io_fail_stage.store(0, std::memory_order_relaxed);
    g_test_reaper_startup_fail.store(false, std::memory_order_relaxed);
    g_test_dispatch_gate_armed.store(false, std::memory_order_relaxed);
    g_test_dispatch_gate_entered.store(false, std::memory_order_relaxed);
    g_test_dispatch_gate_release.store(false, std::memory_order_relaxed);
    g_test_dispatch_gate_role.store(0, std::memory_order_relaxed);
    g_test_evict_gate_armed.store(false, std::memory_order_relaxed);
    g_test_evict_gate_entered.store(false, std::memory_order_relaxed);
    g_test_evict_gate_release.store(false, std::memory_order_relaxed);
    g_test_evict_gate_role.store(0, std::memory_order_relaxed);
    g_test_evict_done_armed.store(false, std::memory_order_relaxed);
    g_test_evict_done_entered.store(false, std::memory_order_relaxed);
    g_test_evict_done_release.store(true, std::memory_order_relaxed);
    set_vorbis_selftest_failure(false);
}
int active_readers() { return g_test_active_readers.load(std::memory_order_relaxed); }
int active_mappings() { return g_test_active_mappings.load(std::memory_order_relaxed); }
int64_t mapping_bytes() { return g_test_mapping_bytes.load(std::memory_order_relaxed); }
int active_opus_decoders() { return g_test_active_opus.load(std::memory_order_relaxed); }
int active_vorbis_decoders() { return g_test_active_vorbis.load(std::memory_order_relaxed); }
int total_readers_opened() { return g_test_total_readers.load(std::memory_order_relaxed); }
int64_t active_index_bytes() { return g_test_index_current.load(std::memory_order_relaxed); }
int64_t peak_index_bytes() { return g_test_index_peak.load(std::memory_order_relaxed); }
void set_miniaudio_backend_failure(int kind, bool on) {
    if (on) g_test_miniaudio_fail_mask.fetch_or(kind, std::memory_order_relaxed);
    else g_test_miniaudio_fail_mask.fetch_and(~kind, std::memory_order_relaxed);
}
void fail_next_track_store_init(bool on) { g_test_fail_track_store.store(on, std::memory_order_release); }
void fail_next_local_playback(bool on) { g_test_fail_playback.store(on, std::memory_order_release); }
void fail_next_read_after_open(bool on) { g_test_fail_read_after_open.store(on, std::memory_order_release); }
void fail_next_miniaudio_alloc(bool on) { g_test_fail_miniaudio_alloc.store(on, std::memory_order_release); }
void fail_miniaudio_alloc_on_call(int call) { g_test_fail_miniaudio_alloc_call.store(call, std::memory_order_release); }
void fail_miniaudio_read_on_call(int call) { g_test_fail_miniaudio_read_call.store(call, std::memory_order_release); }
int64_t vorbis_reads() { return g_test_vorbis_reads.load(std::memory_order_relaxed); }
int64_t ogg_pages_loaded() { return g_test_ogg_pages_loaded.load(std::memory_order_relaxed); }
int64_t stale_discards() { return g_test_stale_discards.load(std::memory_order_relaxed); }
int64_t miniaudio_hidden_failures() { return g_test_miniaudio_hidden_failures.load(std::memory_order_relaxed); }
void count_track_destroy_started() {
    g_test_tracks_destroy_started.fetch_add(1, std::memory_order_relaxed);
}
int64_t tracks_destroy_started() { return g_test_tracks_destroy_started.load(std::memory_order_relaxed); }
void count_track_destroyed() { g_test_tracks_destroyed.fetch_add(1, std::memory_order_relaxed); }
int64_t tracks_destroyed() { return g_test_tracks_destroyed.load(std::memory_order_relaxed); }
void prepare_gate_arm(bool on) {
    g_test_prepare_gate_entered.store(false, std::memory_order_relaxed);
    g_test_prepare_gate_release.store(false, std::memory_order_relaxed);
    g_test_prepare_gate_armed.store(on, std::memory_order_release);
}
bool prepare_gate_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_test_prepare_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
void prepare_gate_release() { g_test_prepare_gate_release.store(true, std::memory_order_release); }
bool prepare_gate_entered() { return g_test_prepare_gate_entered.load(std::memory_order_acquire); }
bool prepare_gate_reach(const std::atomic<bool>& cancel_prepare, const std::atomic<bool>& cancel_shared) {
    if (!g_test_prepare_gate_armed.exchange(false, std::memory_order_acq_rel)) return true;
    g_test_prepare_gate_entered.store(true, std::memory_order_release);
    while (!g_test_prepare_gate_release.load(std::memory_order_acquire) &&
           !cancel_prepare.load(std::memory_order_acquire) && !cancel_shared.load(std::memory_order_acquire)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    g_test_prepare_gate_entered.store(false, std::memory_order_release);
    return !cancel_prepare.load(std::memory_order_acquire) && !cancel_shared.load(std::memory_order_acquire);
}
void read_gate_arm(bool on) {
    g_test_read_gate_entered.store(false, std::memory_order_relaxed);
    g_test_read_gate_release.store(false, std::memory_order_relaxed);
    g_test_read_gate_armed.store(on, std::memory_order_release);
}
bool read_gate_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_test_read_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
void read_gate_release() { g_test_read_gate_release.store(true, std::memory_order_release); }
bool read_gate_entered() { return g_test_read_gate_entered.load(std::memory_order_acquire); }
void sticky_read_gate_arm(bool on) {
    g_test_sticky_read_gate_entered.store(false, std::memory_order_relaxed);
    g_test_sticky_read_gate_release.store(!on, std::memory_order_relaxed);
    g_test_sticky_read_gate_armed.store(on, std::memory_order_release);
}
bool sticky_read_gate_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_test_sticky_read_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
void sticky_read_gate_release() { g_test_sticky_read_gate_release.store(true, std::memory_order_release); }
bool sticky_read_gate_entered() { return g_test_sticky_read_gate_entered.load(std::memory_order_acquire); }
void pending_io_gate_arm(bool on) {
    g_test_pending_io_gate_entered.store(false, std::memory_order_relaxed);
    g_test_pending_io_gate_armed.store(on, std::memory_order_release);
}
bool pending_io_gate_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_test_pending_io_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
bool pending_io_gate_entered() { return g_test_pending_io_gate_entered.load(std::memory_order_acquire); }
void pending_io_pipe_arm(void* os_handle) {
    g_test_pending_io_pipe.store(os_handle, std::memory_order_release);
}
void pending_io_suppress_cancel_arm(bool on) {
    g_test_pending_io_suppress_cancel.store(on, std::memory_order_release);
}
void fail_next_overlapped_io_stage(int stage) {
    g_test_pending_io_fail_stage.store(stage, std::memory_order_release);
}
void fail_next_reaper_startup(bool on) {
    g_test_reaper_startup_fail.store(on, std::memory_order_release);
}
void pending_io_reap_gate_arm(bool on) {
    g_test_pending_io_reap_gate_entered.store(false, std::memory_order_relaxed);
    g_test_pending_io_reap_gate_release.store(!on, std::memory_order_release);
    g_test_pending_io_reap_gate_armed.store(on, std::memory_order_release);
}
bool pending_io_reap_gate_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_test_pending_io_reap_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
void pending_io_reap_gate_release() { g_test_pending_io_reap_gate_release.store(true, std::memory_order_release); }
bool pending_io_reap_gate_entered() {
    return g_test_pending_io_reap_gate_entered.load(std::memory_order_acquire);
}
void decode_dispatch_gate_arm(bool on, int role) {
    g_test_dispatch_gate_entered.store(false, std::memory_order_relaxed);
    g_test_dispatch_gate_release.store(!on, std::memory_order_relaxed);
    g_test_dispatch_gate_role.store(role, std::memory_order_relaxed);
    g_test_dispatch_gate_armed.store(on, std::memory_order_release);
}
bool decode_dispatch_gate_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_test_dispatch_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
void decode_dispatch_gate_release() { g_test_dispatch_gate_release.store(true, std::memory_order_release); }
bool decode_dispatch_gate_entered() { return g_test_dispatch_gate_entered.load(std::memory_order_acquire); }
bool decode_dispatch_gate_reach(const std::atomic<bool>& quit, const std::atomic<bool>& cancel, int role) {
    if (!g_test_dispatch_gate_armed.load(std::memory_order_acquire)) return true;
    const int want_role = g_test_dispatch_gate_role.load(std::memory_order_relaxed);
    if (want_role != 0 && want_role != role) return true;
    if (!g_test_dispatch_gate_armed.exchange(false, std::memory_order_acq_rel)) return true;
    g_test_dispatch_gate_entered.store(true, std::memory_order_release);
    while (!g_test_dispatch_gate_release.load(std::memory_order_acquire) &&
           !cancel.load(std::memory_order_acquire) && !quit.load(std::memory_order_acquire)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    g_test_dispatch_gate_entered.store(false, std::memory_order_release);
    return !cancel.load(std::memory_order_acquire) && !quit.load(std::memory_order_acquire);
}
void decode_evict_gate_arm(bool on, int role) {
    g_test_evict_gate_entered.store(false, std::memory_order_relaxed);
    g_test_evict_gate_release.store(!on, std::memory_order_relaxed);
    g_test_evict_gate_role.store(role, std::memory_order_relaxed);
    g_test_evict_gate_armed.store(on, std::memory_order_release);
}
bool decode_evict_gate_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_test_evict_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
void decode_evict_gate_release() { g_test_evict_gate_release.store(true, std::memory_order_release); }
bool decode_evict_gate_entered() { return g_test_evict_gate_entered.load(std::memory_order_acquire); }
bool decode_evict_gate_reach(const std::atomic<bool>& cancel, int role) {
    t_evict_gate_was_paused = false;
    if (!g_test_evict_gate_armed.load(std::memory_order_acquire)) return true;
    const int want_role = g_test_evict_gate_role.load(std::memory_order_relaxed);
    if (want_role != 0 && want_role != role) return true;
    if (!g_test_evict_gate_armed.exchange(false, std::memory_order_acq_rel)) return true;
    g_test_evict_gate_entered.store(true, std::memory_order_release);
    while (!g_test_evict_gate_release.load(std::memory_order_acquire) &&
           !cancel.load(std::memory_order_acquire)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    g_test_evict_gate_entered.store(false, std::memory_order_release);
    if (cancel.load(std::memory_order_acquire)) return false;
    t_evict_gate_was_paused = true;
    return true;
}
void decode_evict_done_arm(bool on) {
    g_test_evict_done_entered.store(false, std::memory_order_relaxed);
    g_test_evict_done_release.store(!on, std::memory_order_release);
    g_test_evict_done_armed.store(on, std::memory_order_release);
}
bool decode_evict_done_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_test_evict_done_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
void decode_evict_done_release() { g_test_evict_done_release.store(true, std::memory_order_release); }
bool decode_evict_done_entered() {
    return g_test_evict_done_entered.load(std::memory_order_acquire);
}
void decode_evict_gate_done_reach(const std::atomic<bool>& cancel) {
    if (!t_evict_gate_was_paused) return;
    t_evict_gate_was_paused = false;
    if (!g_test_evict_done_armed.exchange(false, std::memory_order_acq_rel)) return;
    g_test_evict_done_entered.store(true, std::memory_order_release);
    while (!g_test_evict_done_release.load(std::memory_order_acquire) &&
           !cancel.load(std::memory_order_acquire)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    g_test_evict_done_entered.store(false, std::memory_order_release);
}
}  // namespace local_test
#endif

#if defined(_WIN32)

struct LocalReader::Impl {
    HANDLE handle = INVALID_HANDLE_VALUE;
    bool owns = false;
    bool counted = false;
    bool close_requested = false;
    int pending_ops = 0;
    int64_t size = 0;
    void* mapping = nullptr;
    int64_t map_bytes = 0;
    const std::atomic<bool>* cancel_prepare = nullptr;
    const std::atomic<bool>* cancel_shared = nullptr;
    const std::atomic<uint64_t>* work_state = nullptr;
    uint64_t work_mask = 0;
    uint64_t work_expected = 0;
    bool test_fail_next_read = false;
    std::mutex io_mu;
    std::vector<uint8_t> cache;
    int64_t cache_off = 0;
    size_t cache_len = 0;
    bool cache_valid = false;
    bool overlapped = false;

    Impl() : cache(64 * 1024) {}

    // Caller holds io_mu. Finish a deferred close once every abandoned overlapped operation has completed
    // and released its kernel-visible OVERLAPPED/buffer/event.
    void maybe_close_locked() {
        if (!close_requested || pending_ops > 0) return;
        if (handle != INVALID_HANDLE_VALUE) {
            if (owns) CloseHandle(handle);
            handle = INVALID_HANDLE_VALUE;
        }
        owns = false;
        overlapped = false;
        cache_valid = false;
        cache_len = 0;
        if (counted) {
            counted = false;
            stat_reader_close();
        }
    }

    ~Impl() {
        if (handle != INVALID_HANDLE_VALUE) {
            if (owns) CloseHandle(handle);
            handle = INVALID_HANDLE_VALUE;
        }
        if (counted) {
            counted = false;
            stat_reader_close();
        }
    }
};

namespace {
struct OverlappedOp {
    HANDLE io_handle = INVALID_HANDLE_VALUE;
    HANDLE event = nullptr;
    OVERLAPPED ov{};
    uint8_t* buffer = nullptr;
    size_t want = 0;
    // Completion ownership is established before ReadFile: keep pins the reader Impl until the reaper
    // finalizes the operation. No allocation/lambda/std::function is needed on the abandonment path.
    std::shared_ptr<LocalReader::Impl> keep;
    OverlappedOp* next = nullptr;  // intrusive lock-free reaper queue link
};

// Process-lifetime reaper for cancelled overlapped reads that returned to their worker before completion.
// Resources (OVERLAPPED, destination buffer, event, pinned reader handle) are retained until the kernel
// operation actually completes; engine destruction never waits for a delayed completion. The object and
// thread are intentionally process-lifetime (never destroyed/joined from a static destructor or DLL teardown).
// The containing module is pinned with GET_MODULE_HANDLE_EX_FLAG_PIN before the thread starts, so the host's
// DLL unload cannot tear the module down while the permanent reaper thread is still executing its code.
const wchar_t kReaperModuleAnchor = 0;

class OverlappedReaper {
public:
    OverlappedReaper() = default;
    OverlappedReaper(const OverlappedReaper&) = delete;
    OverlappedReaper& operator=(const OverlappedReaper&) = delete;

    bool ensure_started() noexcept {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        if (g_test_reaper_startup_fail.exchange(false, std::memory_order_acq_rel)) return false;
#endif
        if (started_.load(std::memory_order_acquire)) return true;
        try {
            std::lock_guard<std::mutex> lk(start_mu_);
            if (started_.load(std::memory_order_acquire)) return true;
            if (!module_pinned_) {
                HMODULE pinned = nullptr;
                if (!GetModuleHandleExW(GET_MODULE_HANDLE_EX_FLAG_FROM_ADDRESS | GET_MODULE_HANDLE_EX_FLAG_PIN,
                                        &kReaperModuleAnchor, &pinned)) {
                    return false;
                }
                module_pinned_ = true;
            }
            thread_ = std::thread(&OverlappedReaper::run, this);
            started_.store(true, std::memory_order_release);
            return true;
        } catch (...) {
            return false;
        }
    }

    // Lock-free and nonthrowing: called only after ensure_started() succeeded and the operation already
    // owns its buffer/event/Impl reference.
    void enqueue(OverlappedOp* op) noexcept {
        op->next = incoming_.load(std::memory_order_relaxed);
        while (!incoming_.compare_exchange_weak(op->next, op, std::memory_order_release,
                                                std::memory_order_relaxed)) {
        }
    }

private:
    void run() noexcept {
        int idle_rounds = 0;
        for (;;) {
            const bool had_incoming = incoming_.load(std::memory_order_acquire) != nullptr;
            OverlappedOp* in = incoming_.exchange(nullptr, std::memory_order_acq_rel);
            while (in != nullptr) {
                OverlappedOp* nx = in->next;
                in->next = active_;
                active_ = in;
                in = nx;
            }
            OverlappedOp* done = nullptr;
            OverlappedOp** pp = &active_;
            while (*pp != nullptr) {
                OverlappedOp* op = *pp;
                const DWORD w = op->event ? WaitForSingleObject(op->event, 0) : WAIT_OBJECT_0;
                if (w == WAIT_OBJECT_0) {
                    *pp = op->next;
                    op->next = done;
                    done = op;
                } else {
                    pp = &op->next;
                }
            }
            const bool completed = done != nullptr;
            while (done != nullptr) {
                OverlappedOp* op = done;
                done = op->next;
                finish(*op);
                delete op;
            }
            if (completed || had_incoming) {
                idle_rounds = 0;
            }
            if (active_ == nullptr && incoming_.load(std::memory_order_acquire) == nullptr) {
                idle_rounds = 0;
                std::this_thread::sleep_for(std::chrono::milliseconds(2));
            } else if (!completed) {
                // Bounded polling backoff when a scan makes no progress (active operations are still
                // pending): prevents a delayed/stuck kernel completion from burning a full CPU core.
                const int wait_ms = 1 << std::min(idle_rounds, 3);
                if (idle_rounds < 4) ++idle_rounds;
                std::this_thread::sleep_for(std::chrono::milliseconds(wait_ms));
            }
        }
    }

    static void finish(OverlappedOp& op) noexcept {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        // Gate before observing/finalizing completion so teardown/resource-retention tests can hold a
        // cancelled operation outstanding while engine destruction returns.
        if (g_test_pending_io_reap_gate_armed.exchange(false, std::memory_order_acq_rel)) {
            g_test_pending_io_reap_gate_entered.store(true, std::memory_order_release);
            while (!g_test_pending_io_reap_gate_release.load(std::memory_order_acquire)) {
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            g_test_pending_io_reap_gate_entered.store(false, std::memory_order_release);
        }
#endif
        DWORD transferred = 0;
        if (op.io_handle != INVALID_HANDLE_VALUE) {
            GetOverlappedResult(op.io_handle, &op.ov, &transferred, FALSE);
        }
        if (op.event) {
            CloseHandle(op.event);
            op.event = nullptr;
        }
        delete[] op.buffer;
        op.buffer = nullptr;
        if (op.keep) {
            LocalReader::Impl* keep = op.keep.get();
            try {
                std::lock_guard<std::mutex> lk(keep->io_mu);
                if (keep->pending_ops > 0) --keep->pending_ops;
                keep->maybe_close_locked();
            } catch (...) {
            }
            op.keep.reset();
        }
    }

    std::atomic<bool> started_{false};
    bool module_pinned_ = false;
    std::mutex start_mu_;
    std::thread thread_;  // intentionally never joined: leaked process-lifetime reaper
    std::atomic<OverlappedOp*> incoming_{nullptr};
    OverlappedOp* active_ = nullptr;  // reaper-thread-only intrusive list
};

OverlappedReaper* overlapped_reaper() {
    // Process-lifetime singleton, deliberately never destroyed/joined from static/DLL teardown. If an
    // injected allocation failure prevents creation, a later call retries instead of caching null.
    static std::atomic<OverlappedReaper*> reaper{nullptr};
    OverlappedReaper* p = reaper.load(std::memory_order_acquire);
    if (p) return p;
    OverlappedReaper* created = new (std::nothrow) OverlappedReaper();
    if (!created) return nullptr;
    OverlappedReaper* expected = nullptr;
    if (!reaper.compare_exchange_strong(expected, created, std::memory_order_acq_rel,
                                        std::memory_order_acquire)) {
        delete created;
        return expected;
    }
    return created;
}
}  // namespace

extern "C" int xc_ma_has_wav(void);
extern "C" int xc_ma_has_flac(void);
extern "C" int xc_ma_has_mp3(void);

namespace {

// ---------------------------------------------------------------------------------------------------------
// Miniaudio backend capability probes (fresh forced-format decode of tiny in-tree streams)
// ---------------------------------------------------------------------------------------------------------
bool miniaudio_kind_compiled(int kind) {
    switch (kind) {
        case kDecoderWav:
            return xc_ma_has_wav() != 0;
        case kDecoderFlac:
            return xc_ma_has_flac() != 0;
        case kDecoderMp3:
            return xc_ma_has_mp3() != 0;
        default:
            return false;
    }
}

bool miniaudio_tiny_decode(int kind) {
    if (!miniaudio_kind_compiled(kind)) return false;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    if (g_test_miniaudio_fail_mask.load(std::memory_order_relaxed) & kind) return false;
#endif
    static const uint8_t kWav[] = {
        0x52,0x49,0x46,0x46,0x44,0x00,0x00,0x00,0x57,0x41,0x56,0x45,0x66,0x6d,0x74,0x20,
        0x10,0x00,0x00,0x00,0x01,0x00,0x01,0x00,0x80,0xbb,0x00,0x00,0x00,0x77,0x01,0x00,
        0x02,0x00,0x10,0x00,0x64,0x61,0x74,0x61,0x20,0x00,0x00,0x00,0x00,0x00,0x00,0x00,
        0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,
        0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,
    };
    static const uint8_t kFlac[] = {
        0x66,0x4c,0x61,0x43,0x80,0x00,0x00,0x22,0x00,0x10,0x00,0x10,0x00,0x00,0x00,0x00,
        0x00,0x00,0x0b,0xb8,0x00,0xf0,0x00,0x00,0x00,0x10,0x00,0x00,0x00,0x00,0x00,0x00,
        0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0xff,0xf8,0x60,0x08,0x00,0x0f,
        0x96,0x02,0x6c,0x20,0x79,0x60,0x86,0xa0,0x93,0xe0,0x6c,0x20,0x79,0x60,0x86,0xa0,
        0x93,0xe0,0x6c,0x20,0x79,0x60,0x86,0xa0,0x93,0xe0,0x6c,0x20,0x79,0x60,0x86,0xa0,
        0x93,0xe0,0x0f,0x31,
    };
    uint8_t mp3[768] = {};
    for (int f = 0; f < 2; ++f) {
        uint8_t* p = mp3 + f * 384;
        p[0] = 0xFF;
        p[1] = 0xFB;  // MPEG-1 Layer III, no CRC
        p[2] = 0x94;  // 128 kbps, 48 kHz
        p[3] = 0xC4;  // mono, original
    }
    const uint8_t* data = nullptr;
    size_t len = 0;
    ma_encoding_format enc = ma_encoding_format_unknown;
    if (kind == kDecoderWav) {
        data = kWav;
        len = sizeof(kWav);
        enc = ma_encoding_format_wav;
    } else if (kind == kDecoderFlac) {
        data = kFlac;
        len = sizeof(kFlac);
        enc = ma_encoding_format_flac;
    } else if (kind == kDecoderMp3) {
        data = mp3;
        len = sizeof(mp3);
        enc = ma_encoding_format_mp3;
    } else {
        return false;
    }
    ma_decoder_config cfg = ma_decoder_config_init(ma_format_s16, 2, 48000);
    cfg.encodingFormat = enc;
    ma_decoder dec{};
    if (ma_decoder_init_memory(data, len, &cfg, &dec) != MA_SUCCESS) return false;
    int16_t buf[64 * 2] = {};
    ma_uint64 got = 0;
    const ma_result r = ma_decoder_read_pcm_frames(&dec, buf, 32, &got);
    ma_decoder_uninit(&dec);
    return (r == MA_SUCCESS || r == MA_AT_END) && got > 0;
}

// ---------------------------------------------------------------------------------------------------------
// LocalReader (Windows helpers)
// ---------------------------------------------------------------------------------------------------------

// ---------------------------------------------------------------------------------------------------------
// Container header parsers (validated structure before any miniaudio init)
// ---------------------------------------------------------------------------------------------------------

struct WavInfo {
    int format_tag = 0;
    int channels = 0;
    int rate = 0;
    int bits = 0;
    int64_t data_offset = 0;
    int64_t data_size = 0;
    int64_t src_frames = 0;
    int64_t frames48 = 0;
};

struct FlacInfo {
    int channels = 0;
    int rate = 0;
    int bits = 0;
    int64_t src_frames = 0;
    int64_t frames48 = 0;
};

struct Mp3Info {
    int version = 0;  // 1 = MPEG-1, 2 = MPEG-2, 25 = MPEG-2.5
    int rate = 0;
    int channels = 0;
    int spf = 0;
    int side_info = 0;
    int64_t first_frame_offset = 0;
    int64_t audio_start = 0;
    int64_t audio_end = 0;
    int64_t view_start = 0;
    int64_t view_len = 0;
    int64_t total_frames = 0;
    int64_t audio_frames = 0;
    bool has_header_frame = false;
    bool xing_has_count = false;
    int64_t xing_frame_count = 0;
    int delay_frames = 0;
    int padding_frames = 0;
    bool self_trim = false;
    int64_t drop_out_frames = 0;
    int64_t trimmed_src_frames = 0;
    int64_t frames48 = 0;
};

inline uint16_t rd16le(const uint8_t* p) { return static_cast<uint16_t>(p[0] | (p[1] << 8)); }
inline uint32_t rd32le(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}
inline uint32_t rd32be(const uint8_t* p) {
    return (static_cast<uint32_t>(p[0]) << 24) | (static_cast<uint32_t>(p[1]) << 16) |
           (static_cast<uint32_t>(p[2]) << 8) | static_cast<uint32_t>(p[3]);
}

LocalStatus parse_wav(LocalReader& r, WavInfo* out) {
    const int64_t size = r.size();
    if (size < 12) return LocalStatus::Invalid;
    uint8_t h[12];
    if (!r.read_at(0, h, 12)) return LocalStatus::Io;
    if (std::memcmp(h, "RIFF", 4) != 0 || std::memcmp(h + 8, "WAVE", 4) != 0) return LocalStatus::Invalid;
    const uint64_t riff_size = rd32le(h + 4);
    if (riff_size == 0xFFFFFFFFull) return LocalStatus::Unsupported;  // RF64
    const int64_t riff_end = 8 + static_cast<int64_t>(riff_size);
    if (riff_end < 12 || riff_end > size) return LocalStatus::Invalid;

    WavInfo info{};
    bool have_fmt = false, have_data = false;
    int chunks = 0;
    int64_t pos = 12;
    while (pos < riff_end) {
        if (++chunks > 4096) return LocalStatus::Invalid;
        if (riff_end - pos < 8) return LocalStatus::Invalid;
        uint8_t ch[8];
        if (!r.read_at(pos, ch, 8)) return LocalStatus::Io;
        const uint32_t csize = rd32le(ch + 4);
        const int64_t body = pos + 8;
        if (static_cast<int64_t>(csize) > riff_end - body) return LocalStatus::Invalid;
        if (std::memcmp(ch, "fmt ", 4) == 0) {
            if (have_fmt) return LocalStatus::Invalid;
            if (csize < 16) return LocalStatus::Invalid;
            uint8_t f[16];
            if (!r.read_at(body, f, 16)) return LocalStatus::Io;
            const int tag = rd16le(f);
            const int channels = rd16le(f + 2);
            const uint32_t rate = rd32le(f + 4);
            const uint32_t byte_rate = rd32le(f + 8);
            const int block_align = rd16le(f + 12);
            const int bits = rd16le(f + 14);
            if (tag != 1 && tag != 3) return LocalStatus::Unsupported;  // PCM / IEEE float only
            if (channels != 1 && channels != 2) return LocalStatus::Unsupported;
            if (rate < 8000 || rate > 192000) return LocalStatus::Unsupported;
            if (tag == 1) {
                if (bits != 8 && bits != 16 && bits != 24 && bits != 32) return LocalStatus::Unsupported;
            } else {
                if (bits != 32) return LocalStatus::Unsupported;
            }
            if (block_align != channels * (bits / 8)) return LocalStatus::Invalid;
            if (byte_rate != static_cast<uint32_t>(rate) * static_cast<uint32_t>(block_align)) {
                return LocalStatus::Invalid;
            }
            info.format_tag = tag;
            info.channels = channels;
            info.rate = static_cast<int>(rate);
            info.bits = bits;
            have_fmt = true;
        } else if (std::memcmp(ch, "data", 4) == 0) {
            if (!have_fmt || have_data) return LocalStatus::Invalid;
            if (csize == 0 || csize == 0xFFFFFFFFu) return LocalStatus::Invalid;
            info.data_offset = body;
            info.data_size = csize;
            have_data = true;
        }
        int64_t next = body + static_cast<int64_t>(csize) + (csize & 1u);
        if (next > riff_end) {
            if (body + static_cast<int64_t>(csize) == riff_end) next = riff_end;
            else return LocalStatus::Invalid;
        }
        pos = next;
    }
    if (!have_fmt || !have_data) return LocalStatus::Invalid;
    if (info.data_size <= 0) return LocalStatus::Invalid;
    const int64_t frame_bytes = static_cast<int64_t>(info.channels) * (info.bits / 8);
    if (frame_bytes <= 0 || info.data_size % frame_bytes != 0) return LocalStatus::Invalid;
    info.src_frames = info.data_size / frame_bytes;
    if (info.src_frames <= 0) return LocalStatus::Invalid;
    info.frames48 = floor_frames48(info.src_frames, info.rate);
    if (info.frames48 <= 0 || info.frames48 > kMaxFrames24h) return LocalStatus::Invalid;
    *out = info;
    return LocalStatus::Ok;
}

LocalStatus parse_flac(LocalReader& r, FlacInfo* out) {
    const int64_t size = r.size();
    if (size < 42) return LocalStatus::Invalid;
    uint8_t magic[4];
    if (!r.read_at(0, magic, 4)) return LocalStatus::Io;
    if (std::memcmp(magic, "fLaC", 4) != 0) return LocalStatus::Invalid;
    FlacInfo info{};
    bool first = true, last = false;
    int blocks = 0;
    int64_t pos = 4;
    while (!last) {
        if (++blocks > 4096) return LocalStatus::Invalid;
        if (size - pos < 4) return LocalStatus::Invalid;
        uint8_t bh[4];
        if (!r.read_at(pos, bh, 4)) return LocalStatus::Io;
        const bool is_last = (bh[0] & 0x80) != 0;
        const int type = bh[0] & 0x7F;
        const uint32_t len = (static_cast<uint32_t>(bh[1]) << 16) | (static_cast<uint32_t>(bh[2]) << 8) | bh[3];
        pos += 4;
        if (static_cast<int64_t>(len) > size - pos) return LocalStatus::Invalid;
        if (type == 127) return LocalStatus::Invalid;
        if (first) {
            if (type != 0 || len != 34) return LocalStatus::Invalid;
            uint8_t si[34];
            if (!r.read_at(pos, si, 34)) return LocalStatus::Io;
            const int min_bs = (si[0] << 8) | si[1];
            const int max_bs = (si[2] << 8) | si[3];
            if (min_bs < 16 || max_bs < min_bs) return LocalStatus::Invalid;
            const uint32_t rate = (static_cast<uint32_t>(si[10]) << 12) | (static_cast<uint32_t>(si[11]) << 4) |
                                  (static_cast<uint32_t>(si[12]) >> 4);
            const int channels = ((si[12] >> 1) & 0x07) + 1;
            const int bps = (((si[12] & 1) << 4) | (si[13] >> 4)) + 1;
            const uint64_t total = (static_cast<uint64_t>(si[13] & 0x0F) << 32) |
                                   (static_cast<uint64_t>(si[14]) << 24) | (static_cast<uint64_t>(si[15]) << 16) |
                                   (static_cast<uint64_t>(si[16]) << 8) | static_cast<uint64_t>(si[17]);
            if (rate < 8000 || rate > 192000) return LocalStatus::Unsupported;
            if (channels != 1 && channels != 2) return LocalStatus::Unsupported;
            if (bps != 16 && bps != 24) return LocalStatus::Unsupported;
            if (total == 0 || total > static_cast<uint64_t>(INT64_MAX)) return LocalStatus::Invalid;
            info.channels = channels;
            info.rate = static_cast<int>(rate);
            info.bits = bps;
            info.src_frames = static_cast<int64_t>(total);
            first = false;
        } else if (type == 0) {
            return LocalStatus::Invalid;  // duplicate STREAMINFO
        }
        pos += len;
        if (is_last) last = true;
    }
    if (!last || pos >= size) return LocalStatus::Invalid;  // no audio frames
    info.frames48 = floor_frames48(info.src_frames, info.rate);
    if (info.frames48 <= 0 || info.frames48 > kMaxFrames24h) return LocalStatus::Invalid;
    *out = info;
    return LocalStatus::Ok;
}

struct Mp3Header {
    int version = 0;
    int rate = 0;
    int channels = 0;
    int spf = 0;
    int frame_bytes = 0;
    int side_info = 0;
    int protection_absent = 1;
};

bool parse_mp3_header(const uint8_t* b, Mp3Header* out) {
    if (b[0] != 0xFF || (b[1] & 0xE0) != 0xE0) return false;
    const int ver_bits = (b[1] >> 3) & 3;
    const int layer = (b[1] >> 1) & 3;
    if (layer != 1) return false;  // Layer III only
    int version = 0;
    if (ver_bits == 3) version = 1;
    else if (ver_bits == 2) version = 2;
    else if (ver_bits == 0) version = 25;
    else return false;
    const int br_idx = (b[2] >> 4) & 0x0F;
    const int sr_idx = (b[2] >> 2) & 3;
    if (br_idx == 0 || br_idx == 15 || sr_idx == 3) return false;
    static const int br1[16] = {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0};
    static const int br2[16] = {0, 8, 16, 24, 32, 40, 48, 56, 64, 80, 96, 112, 128, 144, 160, 0};
    static const int sr1[3] = {44100, 48000, 32000};
    static const int sr2[3] = {22050, 24000, 16000};
    static const int sr25[3] = {11025, 12000, 8000};
    const int bitrate = (version == 1 ? br1[br_idx] : br2[br_idx]) * 1000;
    int rate = 0;
    if (version == 1) rate = sr1[sr_idx];
    else if (version == 2) rate = sr2[sr_idx];
    else rate = sr25[sr_idx];
    const int padding = (b[2] >> 1) & 1;
    const int mode = (b[3] >> 6) & 3;
    const int channels = (mode == 3) ? 1 : 2;
    const int spf = (version == 1) ? 1152 : 576;
    const int frame_bytes = ((version == 1 ? 144 : 72) * bitrate) / rate + padding;
    const int side_info = (version == 1) ? (channels == 1 ? 17 : 32) : (channels == 1 ? 9 : 17);
    if (frame_bytes <= 4 + side_info) return false;
    out->version = version;
    out->rate = rate;
    out->channels = channels;
    out->spf = spf;
    out->frame_bytes = frame_bytes;
    out->side_info = side_info;
    out->protection_absent = b[1] & 1;
    return true;
}

LocalStatus parse_mp3(LocalReader& r, Mp3Info* out) {
    const int64_t size = r.size();
    if (size < 8) return LocalStatus::Invalid;
    // Bounded ID3v2 prefix: synchsafe lengths, optional footer, max 4 MiB total.
    int64_t pos = 0;
    int64_t id3_total = 0;
    int tags = 0;
    while (pos + 10 <= size) {
        uint8_t h[10];
        if (!r.read_at(pos, h, 10)) return LocalStatus::Io;
        if (h[0] != 'I' || h[1] != 'D' || h[2] != '3') break;
        if (++tags > 4) return LocalStatus::Invalid;
        if (h[3] < 2 || h[3] > 4 || h[4] == 0xFF) return LocalStatus::Invalid;
        if ((h[6] & 0x80) || (h[7] & 0x80) || (h[8] & 0x80) || (h[9] & 0x80)) return LocalStatus::Invalid;
        const int64_t tag_size = (static_cast<int64_t>(h[6]) << 21) | (static_cast<int64_t>(h[7]) << 14) |
                                 (static_cast<int64_t>(h[8]) << 7) | static_cast<int64_t>(h[9]);
        const bool footer = (h[5] & 0x10) != 0;
        if (footer && h[3] != 4) return LocalStatus::Invalid;  // footer flag is defined for ID3v2.4 only
        int64_t skip = 10 + tag_size;
        if (skip > size - pos) return LocalStatus::Invalid;
        if (footer) {
            if (skip > size - pos - 10) return LocalStatus::Invalid;
            uint8_t f[10];
            if (!r.read_at(pos + 10 + tag_size, f, 10)) return LocalStatus::Io;
            if (f[0] != '3' || f[1] != 'D' || f[2] != 'I' || f[3] != h[3] || f[4] != h[4] || f[5] != h[5] ||
                f[6] != h[6] || f[7] != h[7] || f[8] != h[8] || f[9] != h[9]) {
                return LocalStatus::Invalid;  // mirrored footer identifier/version/flags/size must match header
            }
            skip += 10;
        }
        id3_total += skip;
        if (id3_total > (4ll << 20)) return LocalStatus::Invalid;
        pos += skip;
    }
    if (pos >= size) return LocalStatus::Invalid;

    Mp3Info info{};
    int64_t frames = 0;
    bool first = true;
    bool trailing_tag = false;
    while (pos < size) {
        if (size - pos == 128) {
            uint8_t t[3];
            if (!r.read_at(pos, t, 3)) return LocalStatus::Io;
            if (t[0] == 'T' && t[1] == 'A' && t[2] == 'G') {
                pos = size;
                trailing_tag = true;
                break;
            }
        }
        if (size - pos < 4) return LocalStatus::Invalid;
        uint8_t b[4];
        if (!r.read_at(pos, b, 4)) return LocalStatus::Io;
        Mp3Header h{};
        if (!parse_mp3_header(b, &h)) return LocalStatus::Invalid;
        if (static_cast<int64_t>(h.frame_bytes) > size - pos) return LocalStatus::Invalid;
        if (first) {
            info.version = h.version;
            info.rate = h.rate;
            info.channels = h.channels;
            info.spf = h.spf;
            info.side_info = h.side_info;
            info.first_frame_offset = pos;
            // Xing/Info header frame detection in the first MPEG frame.
            const int side_off = 4 + (h.protection_absent ? 0 : 2) + h.side_info;
            if (h.frame_bytes >= side_off + 8) {
                const int want = static_cast<int>(std::min(h.frame_bytes, side_off + 220));
                std::vector<uint8_t> fb(static_cast<size_t>(want));
                if (!r.read_at(pos, fb.data(), fb.size())) return LocalStatus::Io;
                const uint8_t* p = fb.data() + side_off;
                const int avail = want - side_off;
                if (std::memcmp(p, "Xing", 4) == 0 || std::memcmp(p, "Info", 4) == 0) {
                    info.has_header_frame = true;
                    const uint32_t flags = rd32be(p + 4);
                    int off = 8;
                    if (flags & 0x01) {
                        if (off + 4 > avail) return LocalStatus::Invalid;
                        info.xing_has_count = true;
                        info.xing_frame_count = rd32be(p + off);
                        off += 4;
                    }
                    if (flags & 0x02) {
                        if (off + 4 > avail) return LocalStatus::Invalid;
                        off += 4;
                    }
                    if (flags & 0x04) {
                        if (off + 100 > avail) return LocalStatus::Invalid;
                        off += 100;
                    }
                    if (flags & 0x08) {
                        if (off + 4 > avail) return LocalStatus::Invalid;
                        off += 4;
                    }
                    // dr_mp3 requires at least one extension byte after the Xing/Info fields before it will
                    // recognize and skip the metadata frame (miniaudio.h:95998-96000). Reject exact-fit frames
                    // where there is no room for that byte: otherwise G counts the frame as metadata while
                    // dr_mp3 keeps it as an extra leading audio frame and trims inconsistently.
                    if (off >= avail) return LocalStatus::Invalid;
                    // dr_mp3 applies LAME delay/padding only when the full 36-byte extension fits inside the
                    // Xing/Info frame (frameBytes >= LAME_start + 36). Reject an incomplete nonzero extension
                    // instead of letting the parser trim while dr_mp3 keeps the metadata frame.
                    if (p[off] != 0) {
                        if (off + 36 > avail) return LocalStatus::Invalid;
                        const int delay = (static_cast<int>(p[off + 21]) << 4 | (p[off + 22] >> 4)) + (528 + 1);
                        int padding = ((static_cast<int>(p[off + 22]) & 0x0F) << 8 | p[off + 23]) - (528 + 1);
                        if (padding < 0) padding = 0;
                        info.delay_frames = delay;
                        info.padding_frames = padding;
                    }
                }
            }
            first = false;
        } else {
            if (h.version != info.version || h.rate != info.rate || h.channels != info.channels) {
                return LocalStatus::Invalid;  // changing parameters
            }
        }
        frames++;
        pos += h.frame_bytes;
    }
    if (!trailing_tag && pos != size) return LocalStatus::Invalid;
    if (frames < 2) return LocalStatus::Invalid;  // reject isolated MPEG sync
    const int64_t audio_frames = frames - (info.has_header_frame ? 1 : 0);
    if (audio_frames <= 0) return LocalStatus::Invalid;
    info.total_frames = frames;
    info.audio_frames = audio_frames;
    if (info.has_header_frame) {
        // Offset of the first audio frame (after the Xing/Info frame).
        uint8_t b[4];
        if (!r.read_at(info.first_frame_offset, b, 4)) return LocalStatus::Io;
        Mp3Header h0{};
        if (!parse_mp3_header(b, &h0)) return LocalStatus::Invalid;
        info.audio_start = info.first_frame_offset + h0.frame_bytes;
    } else {
        info.audio_start = info.first_frame_offset;
    }
    // Audio extent ends at the last frame before any trailing ID3v1 tag.
    const int64_t audio_end = trailing_tag ? size - 128 : size;
    if (audio_end <= info.audio_start) return LocalStatus::Invalid;
    info.audio_end = audio_end;
    const int64_t total_src = audio_frames * info.spf;
    int64_t trimmed = total_src - info.delay_frames - info.padding_frames;
    if (trimmed <= 0) return LocalStatus::Invalid;
    info.trimmed_src_frames = trimmed;
    info.frames48 = floor_frames48(trimmed, info.rate);
    if (info.frames48 <= 0 || info.frames48 > kMaxFrames24h) return LocalStatus::Invalid;
    const bool unreliable = info.has_header_frame && info.xing_has_count && info.xing_frame_count != audio_frames;
    info.self_trim = unreliable;
    if (info.has_header_frame && !unreliable) {
        info.view_start = info.first_frame_offset;  // dr_mp3 sees Xing/LAME and trims delay/padding once
        info.view_len = audio_end - info.view_start;
        info.drop_out_frames = 0;
    } else if (info.has_header_frame && unreliable) {
        info.view_start = info.audio_start;  // skip the unreliable Xing frame
        info.view_len = audio_end - info.view_start;
        info.drop_out_frames = (static_cast<int64_t>(info.delay_frames) * 48000) / info.rate;
    } else {
        info.view_start = info.audio_start;
        info.view_len = audio_end - info.view_start;
        info.drop_out_frames = 0;
    }
    if (info.view_len <= 0) return LocalStatus::Invalid;
    *out = info;
    return LocalStatus::Ok;
}

// ---------------------------------------------------------------------------------------------------------
// Backends
// ---------------------------------------------------------------------------------------------------------

class Backend {
public:
    virtual ~Backend() = default;
    virtual LocalStatus seek(int64_t frame48) = 0;
    virtual LocalStatus read(int16_t* stereo, size_t frames, size_t* produced) = 0;
    virtual void release() {}
};

class MaBackend : public Backend {
public:
    MaBackend(LocalReader& reader, int kind) : reader_(reader), kind_(kind) {}
    ~MaBackend() override { uninit(); }

    LocalStatus open_wav(const WavInfo& w) {
        return open_common(ma_encoding_format_wav, w.channels, w.rate, w.src_frames, w.frames48, 0, reader_.size(),
                           false, 0);
    }
    LocalStatus open_flac(const FlacInfo& f) {
        return open_common(ma_encoding_format_flac, f.channels, f.rate, f.src_frames, f.frames48, 0, reader_.size(),
                           false, 0);
    }
    LocalStatus open_mp3(const Mp3Info& m) {
        // Reliable Xing/LAME: dr_mp3 consumes the metadata frame and applies delay/padding trim itself, so its
        // output timeline is already the trimmed source timeline. Unreliable Xing: the parser skipped the
        // metadata frame so dr_mp3 decodes raw audio frames; G owns the trim (skip delay at the start and
        // limit presentation length to trimmed_src_frames so padding is never exposed).
        const int64_t trim_start = m.self_trim ? m.delay_frames : 0;
        return open_common(ma_encoding_format_mp3, m.channels, m.rate, m.trimmed_src_frames, m.frames48,
                           m.view_start, m.view_len, true, trim_start);
    }

    LocalStatus seek(int64_t frame48) override {
        if (failed_) return last_error_;
        if (!inited_) return LocalStatus::Invalid;
        if (frame48 < 0) return LocalStatus::Error;
        if (reader_.cancelled()) return LocalStatus::Cancelled;
        if (frame48 > declared48_) {
            pos48_ = declared48_;
            return LocalStatus::Eof;
        }
        if (frame48 == declared48_) {
            pos48_ = declared48_;
            src_buf_.clear();
            src_head_ = 0;
            src_count_ = 0;
            src_base_ = declared48_;
            src_eof_ = true;
            return LocalStatus::Ok;
        }
        // Decode at the source rate/channels and convert once on the absolute 48 kHz presentation grid.
        // The source anchor is aligned to the exact filter-support start, so no resampler phase/history
        // state is carried from a previous position; the resampler kernel is evaluated at the exact
        // absolute fractional phase u(f) = f * rate / 48000.
        const int64_t u = (frame48 * static_cast<int64_t>(rate_)) / 48000;
        int64_t start = u - AbsolutePcmResampler::kHalfTaps - 2;
        if (start < 0) start = 0;
        if (start >= src_total_) start = src_total_ > 0 ? src_total_ - 1 : 0;
        const int64_t raw_target = trim_start_ + start;
        if (raw_target < 0 || raw_target > INT64_MAX / 2) return LocalStatus::Error;
        io_failed_ = false;
        cancelled_ = false;
        alloc_failed_ = false;
        const ma_result r = ma_decoder_seek_to_pcm_frame(&dec_, static_cast<ma_uint64>(raw_target));
        // Recorded I/O/cancellation failures take precedence over miniaudio's generic result code.
        if (cancelled_ || reader_.cancelled()) return LocalStatus::Cancelled;
        if (io_failed_) return fail(LocalStatus::Io);
        if (alloc_failed_ || r == MA_OUT_OF_MEMORY) return fail(LocalStatus::Runtime);
        if (r != MA_SUCCESS) return fail(LocalStatus::Error);
        raw_next_ = raw_target;
        src_base_ = start;
        src_buf_.clear();
        src_head_ = 0;
        src_count_ = 0;
        src_eof_ = false;
        pos48_ = frame48;
        return LocalStatus::Ok;
    }

    LocalStatus read(int16_t* stereo, size_t frames, size_t* produced) override {
        if (produced) *produced = 0;
        if (failed_) return last_error_;
        if (!inited_ || !stereo) return LocalStatus::Error;
        if (reader_.cancelled()) return LocalStatus::Cancelled;
        if (pos48_ >= declared48_) return LocalStatus::Eof;
        if (frames == 0) return LocalStatus::Ok;
        size_t want = frames;
        const int64_t remain = declared48_ - pos48_;
        if (static_cast<int64_t>(want) > remain) want = static_cast<size_t>(remain);
        if (want > 4096) want = 4096;  // bounded work per read call
        size_t out = 0;
        while (out < want) {
            if (reader_.cancelled()) return LocalStatus::Cancelled;
            const int64_t f = pos48_ + static_cast<int64_t>(out);
            const int64_t u = (f * static_cast<int64_t>(rate_)) / 48000;
            const int64_t need_min = std::max<int64_t>(0, u - AbsolutePcmResampler::kHalfTaps - 1);
            const int64_t need_max = u + AbsolutePcmResampler::kHalfTaps + 2;
            if (src_base_ < need_min) {
                const int64_t drop = std::min<int64_t>(need_min - src_base_, src_count_);
                if (drop > 0) drop_frames(drop);
            }
            while (!src_eof_ && src_base_ + src_count_ <= need_max && src_count_ < 8192) {
                if (reader_.cancelled()) return LocalStatus::Cancelled;
                if (src_head_ >= 2048) compact_source();
                const size_t chunk = 2048;
                int16_t raw_tmp[chunk * 2];
                ma_uint64 got = 0;
                io_failed_ = false;
                cancelled_ = false;
                alloc_failed_ = false;
                const ma_result res = ma_decoder_read_pcm_frames(&dec_, raw_tmp, static_cast<ma_uint64>(chunk), &got);
                if (got > chunk) got = chunk;
                // I/O failure has precedence even when miniaudio reports MA_AT_END/zero frames (dr_wav ignores
                // the read callback's error result), and cancellation is never a format/EOF condition.
                if (cancelled_ || reader_.cancelled()) return LocalStatus::Cancelled;
                if (io_failed_) return fail(LocalStatus::Io);
                if (alloc_failed_ || res == MA_OUT_OF_MEMORY) return fail(LocalStatus::Runtime);
                if (res != MA_SUCCESS && res != MA_AT_END) return fail(LocalStatus::Error);
                if (got == 0) {
                    src_eof_ = true;
                    break;
                }
                const int64_t next_pres = src_base_ + src_count_;
                const int64_t append = std::min<int64_t>(static_cast<int64_t>(got), src_total_ - next_pres);
                if (append > 0) {
                    append_stereo(raw_tmp, static_cast<size_t>(append));
                    src_count_ += append;
                }
                raw_next_ += static_cast<int64_t>(got);
                if (res == MA_AT_END || got < static_cast<ma_uint64>(chunk) || append < static_cast<int64_t>(got) ||
                    next_pres + append >= src_total_) {
                    src_eof_ = true;
                }
            }
            if (src_base_ + src_count_ <= need_max && src_base_ + src_count_ < src_total_) {
                // Declared presentation length exceeds the decoded source: corruption, never silent tail.
                if (src_eof_) return fail(LocalStatus::Invalid);
                continue;
            }
            int16_t pair[2] = {0, 0};
            const int16_t* src_ptr = src_buf_.empty() ? nullptr : src_buf_.data() + src_head_ * 2;
            if (!resampler_.frame(f, 0.0, src_ptr, src_base_, src_count_, pair)) {
                return fail(LocalStatus::Error);
            }
            stereo[out * 2] = pair[0];
            stereo[out * 2 + 1] = pair[1];
            ++out;
        }
        if (src_head_ >= 4096) compact_source();
        pos48_ += static_cast<int64_t>(out);
        if (produced) *produced = out;
        return out > 0 ? LocalStatus::Ok : LocalStatus::Eof;
    }

    int rate() const { return rate_; }
    int channels() const { return channels_; }
    int64_t length48() const { return declared48_; }

private:
    LocalStatus fail(LocalStatus st) {
        failed_ = true;
        last_error_ = st;
        return st;
    }
    void uninit() {
        if (inited_) {
            ma_decoder_uninit(&dec_);
            inited_ = false;
        }
    }
    void append_stereo(const int16_t* raw, size_t frames) {
        const size_t base = src_buf_.size();
        src_buf_.resize(base + frames * 2);
        int16_t* dst = src_buf_.data() + base;
        if (channels_ == 2) {
            std::memcpy(dst, raw, frames * 2 * sizeof(int16_t));
        } else {
            for (size_t i = 0; i < frames; ++i) {
                dst[i * 2] = raw[i];
                dst[i * 2 + 1] = raw[i];
            }
        }
    }
    void drop_frames(int64_t n) {
        if (n <= 0) return;
        src_head_ += static_cast<size_t>(n);
        src_base_ += n;
        src_count_ -= n;
        if (src_count_ <= 0) {
            src_buf_.clear();
            src_head_ = 0;
            src_count_ = 0;
        }
    }
    void compact_source() {
        if (src_head_ == 0) return;
        if (src_count_ <= 0) {
            src_buf_.clear();
            src_head_ = 0;
            src_count_ = 0;
            return;
        }
        const size_t keep = static_cast<size_t>(src_count_);
        std::memmove(src_buf_.data(), src_buf_.data() + src_head_ * 2, keep * 2 * sizeof(int16_t));
        src_buf_.resize(keep * 2);
        src_head_ = 0;
    }

    LocalStatus open_common(ma_encoding_format enc, int channels, int rate, int64_t src_total,
                            int64_t frames48, int64_t view_start, int64_t view_len, bool seek_points,
                            int64_t trim_start) {
        uninit();
        failed_ = false;
        last_error_ = LocalStatus::Ok;
        channels_ = channels;
        rate_ = rate;
        declared48_ = frames48;
        pos48_ = 0;
        src_total_ = src_total;
        trim_start_ = trim_start;
        raw_next_ = 0;
        src_base_ = 0;
        src_buf_.clear();
        src_head_ = 0;
        src_count_ = 0;
        src_eof_ = false;
        if ((channels != 1 && channels != 2) || rate <= 0 || src_total <= 0 || frames48 <= 0 || trim_start < 0) {
            return LocalStatus::Invalid;
        }
        if (view_len <= 0 || view_start < 0 || view_start > reader_.size() ||
            view_len > reader_.size() - view_start) {
            return LocalStatus::Invalid;
        }
        view_start_ = view_start;
        view_len_ = view_len;
        view_pos_ = 0;
        if (!resampler_.configure(rate)) return LocalStatus::Runtime;
        src_buf_.reserve(16384 * 2);
        ma_decoder_config cfg =
            ma_decoder_config_init(ma_format_s16, static_cast<ma_uint32>(channels), static_cast<ma_uint32>(rate));
        cfg.encodingFormat = enc;
        cfg.seekPointCount = seek_points ? 64 : 0;
        cfg.allocationCallbacks.pUserData = this;
        cfg.allocationCallbacks.onMalloc = &MaBackend::alloc_cb;
        cfg.allocationCallbacks.onRealloc = &MaBackend::realloc_cb;
        cfg.allocationCallbacks.onFree = &MaBackend::free_cb;
        io_failed_ = false;
        cancelled_ = false;
        alloc_failed_ = false;
        const ma_result r = ma_decoder_init(&MaBackend::read_cb, &MaBackend::seek_cb, this, &cfg, &dec_);
        if (r == MA_SUCCESS) {
            inited_ = true;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            if (cancelled_ || reader_.cancelled() || io_failed_ || alloc_failed_) {
                g_test_miniaudio_hidden_failures.fetch_add(1, std::memory_order_relaxed);
            }
#endif
        }
        // Inspect every recorded callback failure after every init result: miniaudio's MP3 backend ignores the
        // seek-table generation result and can return MA_SUCCESS after a seek-table allocation or read failure.
        if (cancelled_ || reader_.cancelled()) {
            uninit();
            return LocalStatus::Cancelled;
        }
        if (io_failed_) {
            uninit();
            return LocalStatus::Io;
        }
        if (alloc_failed_ || r == MA_OUT_OF_MEMORY) {
            uninit();
            return LocalStatus::Runtime;
        }
        if (r != MA_SUCCESS) return LocalStatus::Invalid;
        // Verify the decoder's native input format matches the validated container header.
        ma_format in_fmt = ma_format_unknown;
        ma_uint32 in_ch = 0, in_rate = 0;
        const ma_result fr = ma_data_source_get_data_format(dec_.pBackend, &in_fmt, &in_ch, &in_rate, nullptr, 0);
        if (cancelled_ || reader_.cancelled()) {
            uninit();
            return LocalStatus::Cancelled;
        }
        if (io_failed_) {
            uninit();
            return LocalStatus::Io;
        }
        if (alloc_failed_) {
            uninit();
            return LocalStatus::Runtime;
        }
        if (fr != MA_SUCCESS) {
            uninit();
            return LocalStatus::Invalid;
        }
        if (static_cast<int>(in_ch) != channels || static_cast<int>(in_rate) != rate) {
            uninit();
            return LocalStatus::Invalid;
        }
        return seek(0);
    }

    static bool test_take_alloc_failure(MaBackend* self) {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        bool fail = g_test_fail_miniaudio_alloc.exchange(false, std::memory_order_acq_rel);
        if (!fail) {
            const int call = g_test_fail_miniaudio_alloc_call.load(std::memory_order_acquire);
            if (call > 0) {
                if (call == 1) {
                    g_test_fail_miniaudio_alloc_call.store(0, std::memory_order_release);
                    fail = true;
                } else {
                    g_test_fail_miniaudio_alloc_call.fetch_sub(1, std::memory_order_acq_rel);
                }
            }
        }
        if (fail && self) self->alloc_failed_ = true;
        return fail;
#else
        (void)self;
        return false;
#endif
    }

    static void* alloc_cb(size_t sz, void* user) {
        auto* self = static_cast<MaBackend*>(user);
        if (test_take_alloc_failure(self)) return nullptr;
        void* p = std::malloc(sz);
        if (!p && self) self->alloc_failed_ = true;
        return p;
    }
    static void* realloc_cb(void* p, size_t sz, void* user) {
        auto* self = static_cast<MaBackend*>(user);
        if (test_take_alloc_failure(self)) return nullptr;
        void* q = std::realloc(p, sz);
        if (!q && self) self->alloc_failed_ = true;
        return q;
    }
    static void free_cb(void* p, void*) { std::free(p); }

    static ma_result read_cb(ma_decoder* d, void* out, size_t bytes, size_t* got) {
        auto* self = static_cast<MaBackend*>(d->pUserData);
        if (got) *got = 0;
        if (!self || !out) return MA_ERROR;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        {
            const int call = g_test_fail_miniaudio_read_call.load(std::memory_order_acquire);
            if (call > 0) {
                if (call == 1) {
                    g_test_fail_miniaudio_read_call.store(0, std::memory_order_release);
                    self->io_failed_ = true;
                    return MA_ERROR;
                }
                g_test_fail_miniaudio_read_call.fetch_sub(1, std::memory_order_acq_rel);
            }
        }
#endif
        const int64_t remain = self->view_len_ - self->view_pos_;
        if (remain <= 0) return MA_AT_END;
        size_t want = bytes;
        if (static_cast<int64_t>(want) > remain) want = static_cast<size_t>(remain);
        if (want == 0) return MA_AT_END;
        if (!self->reader_.read_at(self->view_start_ + self->view_pos_, out, want)) {
            if (self->reader_.cancelled()) self->cancelled_ = true;
            else self->io_failed_ = true;
            return MA_ERROR;
        }
        self->view_pos_ += static_cast<int64_t>(want);
        if (got) *got = want;
        return MA_SUCCESS;
    }

    static ma_result seek_cb(ma_decoder* d, ma_int64 off, ma_seek_origin origin) {
        auto* self = static_cast<MaBackend*>(d->pUserData);
        if (!self) return MA_ERROR;
        int64_t target = 0;
        if (origin == ma_seek_origin_start) target = off;
        else if (origin == ma_seek_origin_current) target = self->view_pos_ + off;
        else if (origin == ma_seek_origin_end) target = self->view_len_ + off;
        else return MA_BAD_SEEK;
        if (target < 0 || target > self->view_len_) return MA_BAD_SEEK;
        self->view_pos_ = target;
        return MA_SUCCESS;
    }

    LocalReader& reader_;
    int kind_ = 0;
    int rate_ = 0;
    int channels_ = 0;
    int64_t declared48_ = 0;
    int64_t src_total_ = 0;   // presentation source frames (trimmed domain)
    int64_t trim_start_ = 0;  // raw decoder frames skipped before presentation source 0
    int64_t pos48_ = 0;
    int64_t raw_next_ = 0;
    int64_t view_start_ = 0;
    int64_t view_len_ = 0;
    int64_t view_pos_ = 0;
    AbsolutePcmResampler resampler_;
    std::vector<int16_t> src_buf_;
    size_t src_head_ = 0;
    int64_t src_base_ = 0;
    int64_t src_count_ = 0;
    bool src_eof_ = false;
    bool failed_ = false;
    LocalStatus last_error_ = LocalStatus::Ok;
    bool io_failed_ = false;
    bool cancelled_ = false;
    bool alloc_failed_ = false;
    ma_decoder dec_{};
    bool inited_ = false;
};

// ---- ADTS ----
class AdtsBackend : public Backend {
public:
    AdtsBackend(LocalReader& reader, std::shared_ptr<AdtsIndex> idx, bool external_only)
        : reader_(reader), idx_(std::move(idx)), external_only_(external_only) {}
    ~AdtsBackend() override = default;

    bool bind_external(DecoderContext* ctx) {
        const uint64_t inst = ctx ? ctx->instance_id() : 0;
        if (ctx == external_ctx_ && inst == bound_instance_) return false;  // unchanged
        external_ctx_ = ctx;
        bound_instance_ = inst;
        // A different context (or a replacement object reusing the same address) invalidates all pending
        // PCM/seek/configuration state; the caller must re-seek because its stream cursor is stale too.
        configured_ = false;
        configured_instance_ = 0;
        error_ = LocalStatus::Ok;
        finished_ = false;
        next_au_ = 0;
        pending_clear();
        return true;
    }

    LocalStatus seek(int64_t frame48) override {
        if (!idx_) return LocalStatus::Invalid;
        if (frame48 < 0) return LocalStatus::Error;
        if (reader_.cancelled()) return LocalStatus::Cancelled;
        if (frame48 > idx_->frames48) {
            pos_ = idx_->frames48;
            return LocalStatus::Eof;
        }
        DecoderContext* ctx = context();
        if (!ctx) {
            error_ = LocalStatus::Runtime;
            return error_;
        }
        const uint64_t inst = ctx->instance_id();
        if (ctx->configured() && configured_instance_ == inst) {
            ctx->reset();
        } else {
            AacConfig cfg;
            cfg.sample_rate = idx_->sample_rate;
            cfg.channels = idx_->channels;
            std::memcpy(cfg.asc, idx_->asc, static_cast<size_t>(idx_->asc_len));
            cfg.asc_len = static_cast<uint32_t>(idx_->asc_len);
            std::string err;
            if (!ctx->configure(cfg, 0, static_cast<uint32_t>(idx_->sample_rate), idx_->frames48, &err)) {
                error_ = map_ctx_error(ctx);
                return error_;
            }
            configured_instance_ = inst;
        }
        if (reader_.cancelled()) {
            configured_ = false;
            return LocalStatus::Cancelled;
        }
        configured_ = true;
        error_ = LocalStatus::Ok;
        pending_clear();
        pos_ = frame48;
        finished_ = false;
        if (frame48 >= idx_->frames48) {
            discard_below_ = idx_->frames48;
            next_au_ = idx_->frame_count;
            return LocalStatus::Ok;
        }
        // Source position of the requested 48 kHz frame, minus bounded AAC preroll AUs.
        const int64_t src_target = (frame48 * static_cast<int64_t>(idx_->sample_rate)) / 48000;
        const int64_t preroll_src = 4 * 1024 + 128;
        const int64_t start_src = src_target > preroll_src ? src_target - preroll_src : 0;
        next_au_ = start_src / 1024;
        if (next_au_ < 0) next_au_ = 0;
        if (next_au_ > idx_->frame_count) next_au_ = idx_->frame_count;
        discard_below_ = frame48;
        return LocalStatus::Ok;
    }

    LocalStatus read(int16_t* stereo, size_t frames, size_t* produced) override {
        if (produced) *produced = 0;
        if (!idx_ || !stereo) return LocalStatus::Error;
        if (reader_.cancelled()) return LocalStatus::Cancelled;
        const int64_t length = idx_->frames48;
        if (pos_ >= length) return LocalStatus::Eof;
        if (frames == 0) return LocalStatus::Ok;
        DecoderContext* ctx = context();
        if (!ctx) {
            error_ = LocalStatus::Runtime;
            return error_;
        }
        if (!configured_) {
            LocalStatus s = seek(pos_);
            if (s != LocalStatus::Ok && s != LocalStatus::Eof) return s;
            if (pos_ >= length) return LocalStatus::Eof;
        }
        const size_t want = static_cast<size_t>(std::min<int64_t>(static_cast<int64_t>(frames), length - pos_));
        size_t out_frames = 0;
        int guard = 0;
        while (out_frames < want && guard++ < 256) {
            if (reader_.cancelled()) {
                error_ = LocalStatus::Cancelled;
                return LocalStatus::Cancelled;
            }
            if (!fill(ctx)) {
                if (error_ != LocalStatus::Ok) return error_;
                break;
            }
            const size_t have = pending_frames();
            if (have == 0) {
                if (finished_) break;
                continue;
            }
            const size_t take = std::min(have, want - out_frames);
            std::memcpy(stereo + out_frames * 2, pending_.data() + pending_off_ * 2, take * 2 * sizeof(int16_t));
            pending_off_ += take;
            out_frames += take;
            pos_ += static_cast<int64_t>(take);
            compact_pending();
        }
        if (produced) *produced = out_frames;
        if (error_ != LocalStatus::Ok) return error_;
        if (out_frames > 0) return LocalStatus::Ok;
        if (pos_ >= length) return LocalStatus::Eof;
        return LocalStatus::Error;  // decoded stream ended before the declared interval
    }

    void release() override {
        pending_clear();
        if (owned_ctx_) {
            owned_ctx_.reset();
        }
        configured_ = false;
        configured_instance_ = 0;
    }

    int rate() const { return idx_ ? idx_->sample_rate : 0; }
    int channels() const { return idx_ ? idx_->channels : 0; }
    int64_t length48() const { return idx_ ? idx_->frames48 : 0; }

private:
    DecoderContext* context() {
        if (external_ctx_) return external_ctx_;
        if (external_only_) return nullptr;  // rendering path never creates a private/MF context
        if (!owned_ctx_) owned_ctx_ = std::make_unique<DecoderContext>();
        return owned_ctx_.get();
    }
    LocalStatus map_ctx_error(DecoderContext* ctx) const {
        switch (ctx->error_kind()) {
            case DecoderErrorKind::Runtime:
                return LocalStatus::Runtime;
            case DecoderErrorKind::Unsupported:
                return LocalStatus::Unsupported;
            case DecoderErrorKind::Invalid:
                return LocalStatus::Invalid;
            default:
                return LocalStatus::Invalid;
        }
    }
    void pending_clear() {
        pending_.clear();
        pending_start_ = 0;
        pending_off_ = 0;
    }
    size_t pending_frames() const {
        const size_t total = pending_.size() / 2;
        return total > pending_off_ ? total - pending_off_ : 0;
    }
    void compact_pending() {
        if (pending_off_ == 0) return;
        const size_t total = pending_.size() / 2;
        if (pending_off_ >= total) {
            pending_.clear();
            pending_off_ = 0;
            pending_start_ = pos_;
            return;
        }
        if (pending_off_ >= 4800) {
            const size_t keep = total - pending_off_;
            std::memmove(pending_.data(), pending_.data() + pending_off_ * 2, keep * 2 * sizeof(int16_t));
            pending_.resize(keep * 2);
            pending_start_ += static_cast<int64_t>(pending_off_);
            pending_off_ = 0;
        }
    }
    bool append_chunk(const std::vector<int16_t>& chunk, int64_t start48) {
        if (chunk.empty()) return true;
        const int64_t chunk_frames = static_cast<int64_t>(chunk.size() / 2);
        const int64_t end48 = start48 + chunk_frames;
        const int64_t drop_before = discard_below_;
        if (end48 <= drop_before) return true;
        size_t src_off = 0;
        int64_t s = start48;
        if (s < drop_before) {
            src_off = static_cast<size_t>(drop_before - s);
            s = drop_before;
        }
        const int64_t existing_total =
            static_cast<int64_t>(pending_.size() / 2) - static_cast<int64_t>(pending_off_);
        if (existing_total <= 0) {
            pending_.clear();
            pending_off_ = 0;
            pending_start_ = s;
        } else {
            const int64_t expected = pending_start_ + static_cast<int64_t>(pending_.size() / 2);
            if (s != expected) {
                // A discontinuity after preroll would silently relabel pending PCM under the old cursor;
                // fail the stream as corrupt instead (e.g., context/grid change mid-read).
                pending_clear();
                error_ = LocalStatus::Invalid;
                return false;
            }
        }
        pending_.insert(pending_.end(), chunk.begin() + static_cast<std::ptrdiff_t>(src_off * 2), chunk.end());
        return true;
    }
    bool fill(DecoderContext* ctx) {
        // Decode bounded AUs until at least one block is queued (or finished).
        for (int step = 0; step < 8; ++step) {
            if (reader_.cancelled()) {
                error_ = LocalStatus::Cancelled;
                return false;
            }
            if (pending_frames() >= 960) return true;
            if (finished_) return true;
            if (next_au_ < 0 || next_au_ >= idx_->frame_count) {
                std::vector<int16_t> chunk;
                int64_t start = 0;
                bool got = false;
                if (!ctx->finish(chunk, &start, &got)) {
                    error_ = map_ctx_error(ctx);
                    return false;
                }
                finished_ = true;
                if (got && !append_chunk(chunk, start)) return false;
                return true;
            }
            const AdtsFrame& f = idx_->frames[static_cast<size_t>(next_au_)];
            if (f.payload_size == 0 || f.header_size < 7 || f.payload_size > 8184) {
                error_ = LocalStatus::Invalid;
                return false;
            }
            au_bytes_.resize(f.payload_size);
            if (!reader_.read_at(f.payload_offset, au_bytes_.data(), f.payload_size)) {
                error_ = reader_.cancelled() ? LocalStatus::Cancelled : LocalStatus::Io;
                return false;
            }
            std::vector<int16_t> chunk;
            int64_t start = 0;
            bool got = false;
            const int64_t src_pos = next_au_ * 1024;
            const int64_t dts = src_pos;
            if (!ctx->decode_au(au_bytes_.data(), f.payload_size, dts, 1024,
                                static_cast<uint32_t>(idx_->sample_rate), src_pos, chunk, &start, &got)) {
                error_ = map_ctx_error(ctx);
                return false;
            }
            ++next_au_;
            if (got && !append_chunk(chunk, start)) return false;
        }
        return true;
    }

    LocalReader& reader_;
    std::shared_ptr<AdtsIndex> idx_;
    std::unique_ptr<DecoderContext> owned_ctx_;
    DecoderContext* external_ctx_ = nullptr;
    bool external_only_ = false;
    bool configured_ = false;
    uint64_t bound_instance_ = 0;
    uint64_t configured_instance_ = 0;
    bool ctx_used_ = false;
    int64_t pos_ = 0;
    int64_t next_au_ = 0;
    int64_t discard_below_ = 0;
    bool finished_ = false;
    LocalStatus error_ = LocalStatus::Ok;
    std::vector<uint8_t> au_bytes_;
    std::vector<int16_t> pending_;
    int64_t pending_start_ = 0;
    size_t pending_off_ = 0;
};

// ---- Ogg Opus ----
class OpusBackend : public Backend {
public:
    OpusBackend(LocalReader& reader, OggStream&& stream, const OggOpusInfo& info)
        : reader_(reader), stream_(std::move(stream)), info_(info) {}
    ~OpusBackend() override {
        if (dec_) {
            opus_decoder_destroy(dec_);
            dec_ = nullptr;
            stat_opus(-1);
        }
    }

    LocalStatus open() {
        int err = OPUS_OK;
        dec_ = opus_decoder_create(48000, info_.channels, &err);
        if (!dec_ || err != OPUS_OK) return LocalStatus::Runtime;
        stat_opus(1);
        gain_ = std::pow(10.0, static_cast<double>(info_.output_gain_q8) / (20.0 * 256.0));
        pcm_f32_.assign(5760 * static_cast<size_t>(info_.channels), 0.f);
        pr_ = std::make_unique<OggPacketReader>(reader_, reader_.size());
        length_ = info_.length_frames48;
        // Initial position: presentation frame 0.
        LocalStatus s = position_at(0);
        return s;
    }

    LocalStatus seek(int64_t frame48) override {
        if (!dec_) return LocalStatus::Invalid;
        if (frame48 < 0) return LocalStatus::Error;
        if (reader_.cancelled()) return LocalStatus::Cancelled;
        if (frame48 > length_) {
            pos48_ = length_;
            return LocalStatus::Eof;
        }
        return position_at(frame48);
    }

    LocalStatus read(int16_t* stereo, size_t frames, size_t* produced) override {
        if (produced) *produced = 0;
        if (!dec_ || !stereo) return LocalStatus::Error;
        if (reader_.cancelled()) return LocalStatus::Cancelled;
        if (pos48_ >= length_) return LocalStatus::Eof;
        if (frames == 0) return LocalStatus::Ok;
        const size_t want = static_cast<size_t>(std::min<int64_t>(static_cast<int64_t>(frames), length_ - pos48_));
        size_t out = 0;
        int guard = 0;
        while (out < want && guard++ < 2048) {
            if (reader_.cancelled()) {
                error_ = LocalStatus::Cancelled;
                return LocalStatus::Cancelled;
            }
            const int avail = pcm_frames_ - pcm_pos_;
            if (avail > 0) {
                const size_t take = std::min<size_t>(static_cast<size_t>(avail), want - out);
                const int16_t* src = pcm_s16_.data() + static_cast<size_t>(pcm_pos_) * 2;
                std::memcpy(stereo + out * 2, src, take * 2 * sizeof(int16_t));
                pcm_pos_ += static_cast<int>(take);
                out += take;
                pos48_ += static_cast<int64_t>(take);
                continue;
            }
            if (!decode_next()) {
                if (error_ != LocalStatus::Ok) return error_;
                break;
            }
        }
        if (produced) *produced = out;
        if (out > 0) return LocalStatus::Ok;
        if (pos48_ >= length_) return LocalStatus::Eof;
        if (error_ != LocalStatus::Ok) return error_;
        return LocalStatus::Error;  // ended before the declared interval
    }

    void release() override {
        if (dec_) {
            opus_decoder_destroy(dec_);
            dec_ = nullptr;
            stat_opus(-1);
        }
        pr_.reset();
        ready_ = false;
    }

    int channels() const { return info_.channels; }
    int64_t length48() const { return info_.length_frames48; }

private:
    void clear_pcm() {
        pcm_frames_ = 0;
        pcm_pos_ = 0;
    }

    LocalStatus position_at(int64_t frame48) {
        if (reader_.cancelled()) return LocalStatus::Cancelled;
        pos48_ = frame48;
        error_ = LocalStatus::Ok;
        clear_pcm();
        eof_ = false;
        ready_ = false;
        pending_packet_ = false;
        if (frame48 >= length_) {
            pos48_ = length_;
            eof_ = true;
            return frame48 == length_ ? LocalStatus::Ok : LocalStatus::Eof;
        }
        if (stream_.anchors.empty()) {
            error_ = LocalStatus::Invalid;
            return error_;
        }
        opus_decoder_ctl(dec_, OPUS_RESET_STATE);
        const int64_t raw_target = static_cast<int64_t>(info_.pre_skip) + frame48;
        discard_raw_ = raw_target;
        // RFC 7845 4.6: begin decoding at least 3840 samples (80 ms) before the target. Pick the last
        // sparse anchor at or before that point by binary search; anchor spacing bounds preroll work.
        const int64_t pre_target = raw_target > 3840 ? raw_target - 3840 : 0;
        size_t lo = 0, hi = stream_.anchors.size();
        while (lo < hi) {
            const size_t mid = lo + (hi - lo) / 2;
            if (stream_.anchors[mid].sample <= pre_target) lo = mid + 1;
            else hi = mid;
        }
        const OggSeekAnchor& a = stream_.anchors[lo > 0 ? lo - 1 : 0];
        if (!pr_->reset_anchor(a)) {
            error_ = reader_.cancelled() ? LocalStatus::Cancelled : LocalStatus::Io;
            return error_;
        }
        cur_raw_ = a.sample;
        ready_ = true;
        return LocalStatus::Ok;
    }

    bool decode_next() {
        if (eof_) return false;
        if (reader_.cancelled()) {
            error_ = LocalStatus::Cancelled;
            return false;
        }
        if (cur_raw_ >= info_.normalized_final_granule) {
            eof_ = true;
            return false;
        }
        bool have_packet = pending_packet_;
        pending_packet_ = false;
        for (int tries = 0; tries < 100000; ++tries) {
            if (reader_.cancelled()) {
                error_ = LocalStatus::Cancelled;
                return false;
            }
            if (!have_packet) {
                bool io = false;
                if (!pr_->next(&pkt_, 1u << 20, &io)) {
                    if (reader_.cancelled()) error_ = LocalStatus::Cancelled;
                    else if (io) error_ = LocalStatus::Io;
                    else if (cur_raw_ < info_.normalized_final_granule) error_ = LocalStatus::Invalid;
                    eof_ = true;
                    return false;
                }
                if (pr_->last_index() < 2) continue;
            }
            have_packet = false;
            if (pkt_.empty()) {
                error_ = LocalStatus::Invalid;
                return false;
            }
            const int dur = opus_packet_get_nb_samples(pkt_.data(), static_cast<opus_int32>(pkt_.size()), 48000);
            if (dur <= 0 || dur > 5760) {
                error_ = LocalStatus::Invalid;
                return false;
            }
            const int got = opus_decode_float(dec_, pkt_.data(), static_cast<opus_int32>(pkt_.size()),
                                              pcm_f32_.data(), 5760, 0);
                if (got <= 0 || got != dur) {
                error_ = reader_.cancelled() ? LocalStatus::Cancelled : LocalStatus::Invalid;
                return false;
            }
            if (gain_ != 1.0) {
                const size_t n = static_cast<size_t>(got) * static_cast<size_t>(info_.channels);
                for (size_t i = 0; i < n; ++i) pcm_f32_[i] = static_cast<float>(pcm_f32_[i] * gain_);
            }
            const int64_t pkt_start = cur_raw_;
            const int64_t pkt_end = cur_raw_ + got;
            cur_raw_ = pkt_end;
            // Convert the complete decoded packet to 48 kHz stereo s16 through A's converter.
            pcm_s16_.clear();
            pcm_float_to_s16_stereo(pcm_f32_.data(), info_.channels, static_cast<size_t>(got), pcm_s16_);
            const int64_t valid_end = std::min<int64_t>(pkt_end, info_.normalized_final_granule);
            if (valid_end <= pkt_start) continue;
            int64_t start = pkt_start;
            const int64_t skip_before = discard_raw_;
            if (start < skip_before) start = skip_before;
            if (start >= valid_end) continue;
            pcm_pos_ = static_cast<int>(start - pkt_start);
            pcm_frames_ = static_cast<int>(valid_end - pkt_start);
            if (pcm_frames_ > pcm_pos_) return true;
            pcm_frames_ = 0;
            pcm_pos_ = 0;
        }
        eof_ = true;
        if (cur_raw_ < info_.normalized_final_granule) error_ = LocalStatus::Invalid;
        return false;
    }

    LocalReader& reader_;
    OggStream stream_;
    OggOpusInfo info_;
    OpusDecoder* dec_ = nullptr;
    std::unique_ptr<OggPacketReader> pr_;
    double gain_ = 1.0;
    int64_t length_ = 0;
    int64_t pos48_ = 0;
    int64_t cur_raw_ = 0;
    int64_t discard_raw_ = 0;
    bool ready_ = false;
    bool eof_ = false;
    bool pending_packet_ = false;
    LocalStatus error_ = LocalStatus::Ok;
    std::vector<uint8_t> pkt_;
    std::vector<float> pcm_f32_;
    std::vector<int16_t> pcm_s16_;
    int pcm_frames_ = 0;
    int pcm_pos_ = 0;
};

// ---- Ogg Vorbis ----
class VorbisBackend : public Backend {
public:
    VorbisBackend(LocalReader& reader, const OggVorbisInfo& info) : reader_(reader), info_(info) {}
    ~VorbisBackend() override { close_all(true); }

    LocalStatus open() {
        if (!vorbis_compiled()) return LocalStatus::Unsupported;
        if (reader_.cancelled()) return LocalStatus::Cancelled;
        const uint8_t* data = nullptr;
        size_t len = 0;
        LocalStatus ms = reader_.map_readonly(&data, &len);
        if (ms != LocalStatus::Ok) return ms;
        if (reader_.cancelled()) {
            reader_.unmap();
            return LocalStatus::Cancelled;
        }
        int rate = 0, ch = 0;
        int64_t total = 0;
        VorbisResult vst = VorbisResult::Invalid;
        h_ = vorbis_open_memory(data, len, &rate, &ch, &total, &vst);
        if (!h_ || vst != VorbisResult::Ok) {
            if (h_) {
                vorbis_close(h_);
                h_ = nullptr;
            }
            reader_.unmap();
            return map_vorbis_status(vst);
        }
        if (rate != info_.sample_rate || ch != info_.channels || total <= 0 || total != info_.final_granule) {
            close_all(true);
            return LocalStatus::Invalid;
        }
        rate_ = rate;
        channels_ = ch;
        total_src_ = total;
        length_ = info_.length_frames48;
        if (!resampler_.configure(rate_)) {
            close_all(true);
            return LocalStatus::Runtime;
        }
        src_buf_.reserve(16384 * 2);
        pos48_ = 0;
        // Initial seek to 0 (stb pull API).
        return seek(0);
    }

    LocalStatus seek(int64_t frame48) override {
        if (failed_) return last_error_ != LocalStatus::Ok ? last_error_ : LocalStatus::Error;
        if (!h_) return LocalStatus::Invalid;
        if (reader_.cancelled()) return LocalStatus::Cancelled;
        if (frame48 < 0) return LocalStatus::Error;
        if (frame48 > length_) {
            pos48_ = length_;
            return LocalStatus::Eof;
        }
        if (frame48 == length_) {
            pos48_ = length_;
            return LocalStatus::Ok;
        }
        const int64_t u = (frame48 * static_cast<int64_t>(rate_)) / 48000;
        int64_t start = u - AbsolutePcmResampler::kHalfTaps - 2;
        if (start < 0) start = 0;
        if (start >= total_src_) start = total_src_ > 0 ? total_src_ - 1 : 0;
        const VorbisResult vr = vorbis_seek(h_, start);
        if (reader_.cancelled()) return LocalStatus::Cancelled;
        if (vr != VorbisResult::Ok) {
            const LocalStatus ls = map_vorbis_status(vr);
            error(ls);
            return ls;
        }
        src_base_ = start;
        src_buf_.clear();
        src_head_ = 0;
        src_count_ = 0;
        src_eof_ = false;
        pos48_ = frame48;
        return LocalStatus::Ok;
    }

    LocalStatus read(int16_t* stereo, size_t frames, size_t* produced) override {
        if (produced) *produced = 0;
        if (!h_ || !stereo) return failed_ ? (last_error_ != LocalStatus::Ok ? last_error_ : LocalStatus::Error)
                                           : LocalStatus::Invalid;
        if (failed_) return last_error_ != LocalStatus::Ok ? last_error_ : LocalStatus::Error;
        if (reader_.cancelled()) return LocalStatus::Cancelled;
        if (pos48_ >= length_) return LocalStatus::Eof;
        if (frames == 0) return LocalStatus::Ok;
        // Bounded output chunk keeps the sliding source window/scratch allocation bounded for any caller.
        const size_t want = static_cast<size_t>(
            std::min<int64_t>(static_cast<int64_t>(frames), std::min<int64_t>(length_ - pos48_, 4096)));
        size_t out = 0;
        while (out < want) {
            if (reader_.cancelled()) return LocalStatus::Cancelled;
            const int64_t f = pos48_ + static_cast<int64_t>(out);
            const int64_t u = (f * static_cast<int64_t>(rate_)) / 48000;
            const int64_t need_min = std::max<int64_t>(0, u - AbsolutePcmResampler::kHalfTaps - 1);
            const int64_t need_max = u + AbsolutePcmResampler::kHalfTaps + 2;
            if (src_base_ < need_min) {
                const int64_t drop = std::min<int64_t>(need_min - src_base_, src_count_);
                if (drop > 0) drop_frames(drop);
            }
            // Refill source buffer until it covers need_max or EOF. Compaction is amortized per refill/read
            // call, never a per-output-frame memmove.
            while (!src_eof_ && src_base_ + src_count_ <= need_max && src_count_ < 8192) {
                if (reader_.cancelled()) return LocalStatus::Cancelled;
                if (src_head_ >= 2048) compact_source();
                const size_t chunk = 2048;
                int16_t tmp[2048 * 2];
                VorbisResult rst = VorbisResult::Invalid;
                const int got = vorbis_read_s16(h_, tmp, static_cast<int>(chunk), channels_, &rst);
                if (reader_.cancelled()) return LocalStatus::Cancelled;
                if (got < 0 || rst != VorbisResult::Ok) {
                    const LocalStatus ls = map_vorbis_status(rst);
                    error(ls);
                    return ls;
                }
                if (got == 0) {
                    src_eof_ = true;
                    break;
                }
                append_stereo(tmp, static_cast<size_t>(got));
                src_count_ += static_cast<int64_t>(got);
                if (got < static_cast<int>(chunk)) src_eof_ = true;
                if (src_base_ + src_count_ > total_src_) {
                    error(LocalStatus::Invalid);
                    return LocalStatus::Invalid;
                }
            }
            if (src_base_ + src_count_ <= need_max && src_base_ + src_count_ < total_src_) {
                // Missing source history before the declared total: decoder ended early.
                if (src_eof_) {
                    error(LocalStatus::Invalid);
                    return LocalStatus::Invalid;
                }
                continue;
            }
            int16_t pair[2] = {0, 0};
            const int16_t* src_ptr = src_buf_.data() + src_head_ * 2;
            if (!resampler_.frame(f, 0.0, src_ptr, src_base_, src_count_, pair)) {
                error(LocalStatus::Error);
                return LocalStatus::Error;
            }
            stereo[out * 2] = pair[0];
            stereo[out * 2 + 1] = pair[1];
            ++out;
        }
        if (src_head_ >= 4096) compact_source();
        pos48_ += static_cast<int64_t>(out);
        if (produced) *produced = out;
        return out > 0 ? LocalStatus::Ok : LocalStatus::Eof;
    }

    void release() override { close_all(true); }

    int rate() const { return rate_; }
    int channels() const { return channels_; }
    int64_t length48() const { return length_; }

private:
    static LocalStatus map_vorbis_status(VorbisResult vr) {
        switch (vr) {
            case VorbisResult::Ok:
                return LocalStatus::Ok;
            case VorbisResult::Io:
                return LocalStatus::Io;
            case VorbisResult::Runtime:
                return LocalStatus::Runtime;
            case VorbisResult::Invalid:
            default:
                return LocalStatus::Invalid;
        }
    }
    void append_stereo(const int16_t* tmp, size_t frames) {
        // tmp holds `frames` interleaved at channels_ (1 or 2); append as stereo s16 at the vector end.
        const size_t base = src_buf_.size();
        src_buf_.resize(base + frames * 2);
        int16_t* dst = src_buf_.data() + base;
        if (channels_ == 2) {
            std::memcpy(dst, tmp, frames * 2 * sizeof(int16_t));
        } else {
            for (size_t i = 0; i < frames; ++i) {
                dst[i * 2] = tmp[i];
                dst[i * 2 + 1] = tmp[i];
            }
        }
    }
    void drop_frames(int64_t n) {
        if (n <= 0) return;
        src_head_ += static_cast<size_t>(n);
        src_base_ += n;
        src_count_ -= n;
        if (src_count_ <= 0) {
            src_buf_.clear();
            src_head_ = 0;
            src_count_ = 0;
        }
    }
    void compact_source() {
        if (src_head_ == 0) return;
        if (src_count_ <= 0) {
            src_buf_.clear();
            src_head_ = 0;
            src_count_ = 0;
            return;
        }
        const size_t keep = static_cast<size_t>(src_count_);
        std::memmove(src_buf_.data(), src_buf_.data() + src_head_ * 2, keep * 2 * sizeof(int16_t));
        src_buf_.resize(keep * 2);
        src_head_ = 0;
    }
    void error(LocalStatus st) {
        failed_ = true;
        last_error_ = st;
        close_all(true);
    }
    void close_all(bool unmap) {
        if (h_) {
            vorbis_close(h_);
            h_ = nullptr;
        }
        if (unmap) reader_.unmap();
        src_buf_.clear();
        src_head_ = 0;
        src_count_ = 0;
    }

    LocalReader& reader_;
    OggVorbisInfo info_;
    VorbisHandle* h_ = nullptr;
    AbsolutePcmResampler resampler_;
    int rate_ = 0;
    int channels_ = 0;
    int64_t total_src_ = 0;
    int64_t length_ = 0;
    int64_t pos48_ = 0;
    std::vector<int16_t> src_buf_;
    size_t src_head_ = 0;
    int64_t src_base_ = 0;
    int64_t src_count_ = 0;
    bool src_eof_ = false;
    bool failed_ = false;
    LocalStatus last_error_ = LocalStatus::Ok;
};

}  // namespace

// ---------------------------------------------------------------------------------------------------------
// LocalReader
// ---------------------------------------------------------------------------------------------------------

LocalReader::LocalReader() : impl_(new Impl()) {}
LocalReader::~LocalReader() { close(); }

LocalStatus LocalReader::open_private(const wchar_t* path, int64_t expected_bytes) {
    close();
    {
        std::lock_guard<std::mutex> lk(impl_->io_mu);
        if (impl_->pending_ops > 0) impl_ = std::make_shared<Impl>();
    }
    void* handle = nullptr;
    const int rc = probe_open_private_readonly(path, expected_bytes, &handle);
    if (rc != kProbeOk || !handle) {
        if (rc == kProbeIo) return LocalStatus::Io;
        if (rc == kProbeRuntimeMissing) return LocalStatus::Runtime;
        return LocalStatus::Invalid;
    }
    impl_->handle = static_cast<HANDLE>(handle);
    impl_->owns = true;
    impl_->overlapped = true;  // probe_open_private_readonly opens private readers FILE_FLAG_OVERLAPPED
    impl_->close_requested = false;
    impl_->size = expected_bytes;
    impl_->cache_valid = false;
    LARGE_INTEGER sz{};
    if (!GetFileSizeEx(impl_->handle, &sz) || sz.QuadPart != expected_bytes) {
        CloseHandle(impl_->handle);
        impl_->handle = INVALID_HANDLE_VALUE;
        impl_->owns = false;
        impl_->overlapped = false;
        return LocalStatus::Invalid;
    }
    stat_reader_open();
    impl_->counted = true;
    return LocalStatus::Ok;
}

void LocalReader::adopt_borrowed(void* os_handle, int64_t size) {
    close();
    {
        std::lock_guard<std::mutex> lk(impl_->io_mu);
        if (impl_->pending_ops > 0) impl_ = std::make_shared<Impl>();
    }
    if (!os_handle || os_handle == INVALID_HANDLE_VALUE || size <= 0) return;
    impl_->handle = static_cast<HANDLE>(os_handle);
    impl_->owns = false;
    impl_->overlapped = false;
    impl_->close_requested = false;
    impl_->size = size;
    impl_->cache_valid = false;
    stat_reader_open();
    impl_->counted = true;
}

void LocalReader::set_cancel_flags(const std::atomic<bool>* prepare, const std::atomic<bool>* shared) {
    if (!impl_) return;
    impl_->cancel_prepare = prepare;
    impl_->cancel_shared = shared;
}

void LocalReader::set_work_snapshot(const std::atomic<uint64_t>* state, uint64_t mask, uint64_t expected) {
    if (!impl_) return;
    impl_->work_state = state;
    impl_->work_mask = mask;
    impl_->work_expected = expected;
}

bool LocalReader::cancelled() const {
    if (!impl_) return true;
    if (impl_->cancel_prepare && impl_->cancel_prepare->load(std::memory_order_acquire)) return true;
    if (impl_->cancel_shared && impl_->cancel_shared->load(std::memory_order_acquire)) return true;
    if (impl_->work_state &&
        (impl_->work_state->load(std::memory_order_acquire) & impl_->work_mask) != impl_->work_expected) {
        return true;
    }
    return false;
}

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
void LocalReader::arm_test_fail_next_read() {
    if (impl_) impl_->test_fail_next_read = true;
}
#endif

void LocalReader::close() {
    if (!impl_) return;
    unmap();
    std::lock_guard<std::mutex> lk(impl_->io_mu);
    impl_->close_requested = true;
    impl_->size = 0;
    impl_->cache_valid = false;
    impl_->cache_len = 0;
    // If abandoned overlapped operations still pin this reader, the actual CloseHandle/stat decrement is
    // deferred until the last kernel operation completes in the reaper.
    impl_->maybe_close_locked();
}

bool LocalReader::is_open() const {
    return impl_ && !impl_->close_requested && impl_->handle != INVALID_HANDLE_VALUE && impl_->size > 0;
}
int64_t LocalReader::size() const { return impl_ ? impl_->size : 0; }

bool LocalReader::read_at(int64_t offset, void* dst, size_t len) {
    if (!impl_) return false;
    if (len == 0) return true;
    if (!dst || !is_open()) return false;
    if (offset < 0 || offset > impl_->size || static_cast<int64_t>(len) > impl_->size - offset) return false;
    std::lock_guard<std::mutex> lk(impl_->io_mu);
    if (impl_->close_requested || impl_->handle == INVALID_HANDLE_VALUE) return false;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    if (impl_->test_fail_next_read) {
        impl_->test_fail_next_read = false;
        return false;
    }
    if (g_test_read_gate_armed.exchange(false, std::memory_order_acq_rel)) {
        g_test_read_gate_entered.store(true, std::memory_order_release);
        while (!g_test_read_gate_release.load(std::memory_order_acquire) && !cancelled()) {
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        g_test_read_gate_entered.store(false, std::memory_order_release);
        if (cancelled()) return false;
    }
    if (g_test_sticky_read_gate_armed.exchange(false, std::memory_order_acq_rel)) {
        // Simulates an outstanding OS read that does not observe cancellation until it completes; used to prove
        // next-slot isolation: the current worker must still make progress while this next-slot read is blocked.
        g_test_sticky_read_gate_entered.store(true, std::memory_order_release);
        while (!g_test_sticky_read_gate_release.load(std::memory_order_acquire)) {
            std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        g_test_sticky_read_gate_entered.store(false, std::memory_order_release);
    }
#endif
    if (cancelled()) return false;
    if (impl_->cache_valid && offset >= impl_->cache_off &&
        offset + static_cast<int64_t>(len) <= impl_->cache_off + static_cast<int64_t>(impl_->cache_len)) {
        std::memcpy(dst, impl_->cache.data() + (offset - impl_->cache_off), len);
        return true;
    }
    uint8_t* out = static_cast<uint8_t*>(dst);
    auto read_disk = [&](int64_t file_off, uint8_t* dst_out, size_t want) -> bool {
        if (!impl_->overlapped) {
            LARGE_INTEGER pos{};
            pos.QuadPart = file_off;
            if (!SetFilePointerEx(impl_->handle, pos, nullptr, FILE_BEGIN)) return false;
            DWORD got = 0;
            if (!ReadFile(impl_->handle, dst_out, static_cast<DWORD>(want), &got, nullptr) || got != want) {
                return false;
            }
            return true;
        }
        if (want == 0 || want > 0xFFFFFFFFull) return false;
        int fail_stage = 0;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        fail_stage = g_test_pending_io_fail_stage.exchange(0, std::memory_order_acq_rel);
        if (fail_stage == 4) g_test_reaper_startup_fail.store(true, std::memory_order_release);
#endif
        // Establish the completion reaper and every owned resource (operation, buffer, event, reader pin)
        // before issuing ReadFile. Abandonment then transfers ownership with only atomic operations.
        OverlappedReaper* reaper = overlapped_reaper();
        if (!reaper || !reaper->ensure_started()) return false;
        if (fail_stage == 1) return false;
        OverlappedOp* op = new (std::nothrow) OverlappedOp();
        if (!op) return false;
        if (fail_stage == 2) {
            delete op;
            return false;
        }
        op->want = want;
        op->buffer = new (std::nothrow) uint8_t[want];
        if (!op->buffer) {
            delete op;
            return false;
        }
        if (fail_stage == 3) {
            delete[] op->buffer;
            delete op;
            return false;
        }
        op->event = CreateEventW(nullptr, TRUE, FALSE, nullptr);
        if (!op->event) {
            delete[] op->buffer;
            delete op;
            return false;
        }
        op->ov.hEvent = op->event;
        HANDLE io_handle = impl_->handle;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        void* test_pipe = g_test_pending_io_pipe.exchange(nullptr, std::memory_order_acq_rel);
        if (test_pipe) io_handle = static_cast<HANDLE>(test_pipe);
#endif
        if (io_handle == impl_->handle) {
            op->ov.Offset = static_cast<DWORD>(static_cast<uint64_t>(file_off) & 0xFFFFFFFFull);
            op->ov.OffsetHigh = static_cast<DWORD>((static_cast<uint64_t>(file_off) >> 32) & 0xFFFFFFFFull);
        }
        op->io_handle = io_handle;
        // Pin the reader and account for this kernel operation before ReadFile can expose it to Windows.
        op->keep = impl_;  // shared_ptr copy is noexcept (no allocation)
        impl_->pending_ops++;
        auto release_local = [&]() noexcept {
            if (op->event) {
                CloseHandle(op->event);
                op->event = nullptr;
            }
            delete[] op->buffer;
            op->buffer = nullptr;
            if (impl_->pending_ops > 0) --impl_->pending_ops;
            op->keep.reset();
            delete op;
        };
        DWORD got = 0;
        const BOOL immediate = ReadFile(io_handle, op->buffer, static_cast<DWORD>(want), &got, &op->ov);
        DWORD err = immediate ? ERROR_SUCCESS : GetLastError();
        if (!immediate && err != ERROR_IO_PENDING) {
            release_local();
            return false;
        }
        if (immediate) {
            const bool ok = got == want && !cancelled();
            if (ok) std::memcpy(dst_out, op->buffer, want);
            release_local();
            return ok;
        }
        // Genuinely pending operation. Production wait/cancellation path only (no test-specific cancel path).
        bool gate_entered = false;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        if (g_test_pending_io_gate_armed.exchange(false, std::memory_order_acq_rel)) {
            g_test_pending_io_gate_entered.store(true, std::memory_order_release);
            gate_entered = true;
        }
#endif
        // Abandonment is allocation-free and nonthrowing: ownership (buffer, event, Impl pin, pending_ops)
        // was established before ReadFile and transfers through the lock-free intrusive reaper queue.
        auto abandon = [&]() noexcept -> bool {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            const bool suppress = g_test_pending_io_suppress_cancel.exchange(false, std::memory_order_acq_rel);
            if (!suppress) CancelIoEx(op->io_handle, &op->ov);
#else
            CancelIoEx(op->io_handle, &op->ov);
#endif
            reaper->enqueue(op);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            if (gate_entered) g_test_pending_io_gate_entered.store(false, std::memory_order_release);
#endif
            return false;
        };
        for (;;) {
            const DWORD w = WaitForSingleObject(op->event, 2);
            if (w == WAIT_OBJECT_0) break;
            if (w == WAIT_TIMEOUT) {
                if (cancelled()) return abandon();
                continue;
            }
            return abandon();
        }
        DWORD transferred = 0;
        const BOOL ok = GetOverlappedResult(op->io_handle, &op->ov, &transferred, FALSE);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        if (gate_entered) g_test_pending_io_gate_entered.store(false, std::memory_order_release);
#endif
        const bool result = ok && transferred == want && !cancelled();
        if (result) std::memcpy(dst_out, op->buffer, want);
        release_local();
        return result;
    };
    if (len >= impl_->cache.size() / 2) {
        size_t done = 0;
        while (done < len) {
            if (cancelled()) {
                return false;
            }
            const size_t want = std::min<size_t>(len - done, 1u << 20);
            if (!read_disk(offset + static_cast<int64_t>(done), out + done, want)) return false;
            done += want;
        }
        impl_->cache_valid = false;
        return true;
    }
    const int64_t remaining = impl_->size - offset;
    const size_t want = static_cast<size_t>(std::min<int64_t>(static_cast<int64_t>(impl_->cache.size()), remaining));
    if (!read_disk(offset, impl_->cache.data(), want)) {
        impl_->cache_valid = false;
        return false;
    }
    impl_->cache_off = offset;
    impl_->cache_len = want;
    impl_->cache_valid = true;
    if (want < len) return false;
    std::memcpy(dst, impl_->cache.data(), len);
    return true;
}

LocalStatus LocalReader::map_readonly(const uint8_t** data, size_t* len) {
    if (!impl_ || !is_open() || !data || !len) return LocalStatus::Invalid;
    if (cancelled()) return LocalStatus::Cancelled;
    if (impl_->mapping) {
        *data = static_cast<const uint8_t*>(impl_->mapping);
        *len = static_cast<size_t>(impl_->map_bytes);
        return LocalStatus::Ok;
    }
    if (impl_->size <= 0 || impl_->size > kMaxLocalFileBytes) return LocalStatus::Unsupported;
    HANDLE h = CreateFileMappingW(impl_->handle, nullptr, PAGE_READONLY, 0, 0, nullptr);
    if (!h) return LocalStatus::Io;
    void* view = MapViewOfFile(h, FILE_MAP_READ, 0, 0, 0);
    CloseHandle(h);
    if (!view) return LocalStatus::Io;
    impl_->mapping = view;
    impl_->map_bytes = impl_->size;
    stat_mapping(true, impl_->map_bytes);
    *data = static_cast<const uint8_t*>(view);
    *len = static_cast<size_t>(impl_->size);
    return LocalStatus::Ok;
}

void LocalReader::unmap() {
    if (!impl_ || !impl_->mapping) return;
    UnmapViewOfFile(impl_->mapping);
    impl_->mapping = nullptr;
    stat_mapping(false, impl_->map_bytes);
    impl_->map_bytes = 0;
}

bool LocalReader::mapped() const { return impl_ && impl_->mapping != nullptr; }
int64_t LocalReader::mapping_bytes() const { return impl_ ? impl_->map_bytes : 0; }

// ---------------------------------------------------------------------------------------------------------
// LocalDecoder
// ---------------------------------------------------------------------------------------------------------

struct LocalDecoder::Impl {
    LocalReader* reader = nullptr;
    int kind = 0;
    int rate = 0;
    int channels = 0;
    int64_t length48 = 0;
    int64_t index_bytes = 0;
    std::shared_ptr<AdtsIndex> adts;
    std::unique_ptr<Backend> backend;
    AdtsBackend* adts_backend = nullptr;
};

namespace {
inline void arm_test_read_failure_after_open(LocalReader& reader) {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    if (local_test_take_read_failure_after_open()) reader.arm_test_fail_next_read();
#else
    (void)reader;
#endif
}
}  // namespace

LocalDecoder::LocalDecoder() : impl_(new Impl()) {}
LocalDecoder::~LocalDecoder() { release_backend(); }

void LocalDecoder::release_backend() {
    if (!impl_) return;
    if (impl_->index_bytes > 0) {
        stat_index_sub(impl_->index_bytes);
        impl_->index_bytes = 0;
    }
    if (impl_->backend) {
        impl_->backend->release();
        impl_->backend.reset();
    }
    impl_->adts_backend = nullptr;
}

LocalStatus LocalDecoder::open_adts_with_index(LocalReader& reader, std::shared_ptr<AdtsIndex> index,
                                               bool external_context_only) {
    release_backend();
    if (!index || !reader.is_open()) return LocalStatus::Invalid;
    impl_->reader = &reader;
    impl_->kind = kDecoderAdtsLc;
    impl_->rate = index->sample_rate;
    impl_->channels = index->channels;
    impl_->length48 = index->frames48;
    impl_->adts = index;
    const int64_t idx_bytes =
        static_cast<int64_t>(sizeof(AdtsIndex) + index->frames.capacity() * sizeof(AdtsFrame));
    if (idx_bytes > 0) {
        impl_->index_bytes = idx_bytes;
        stat_index_add(idx_bytes);
    }
    auto b = std::make_unique<AdtsBackend>(reader, index, external_context_only);
    impl_->adts_backend = b.get();
    impl_->backend = std::move(b);
    if (impl_->length48 <= 0 || impl_->length48 > kMaxFrames24h) {
        release_backend();
        return LocalStatus::Invalid;
    }
    arm_test_read_failure_after_open(reader);
    return LocalStatus::Ok;
}

bool LocalDecoder::bind_external_aac_context(DecoderContext* ctx) {
    if (impl_ && impl_->adts_backend) return impl_->adts_backend->bind_external(ctx);
    return false;
}

LocalStatus LocalDecoder::open(LocalReader& reader, int expected_kind) {
    release_backend();
    impl_->reader = &reader;
    impl_->kind = 0;
    impl_->rate = 0;
    impl_->channels = 0;
    impl_->length48 = 0;
    impl_->adts.reset();
    impl_->adts_backend = nullptr;
    if (!reader.is_open()) return LocalStatus::Invalid;
    const int64_t size = reader.size();
    if (size < 4) return LocalStatus::Invalid;
    uint8_t magic[16] = {};
    const size_t mn = static_cast<size_t>(std::min<int64_t>(16, size));
    if (!reader.read_at(0, magic, mn)) return LocalStatus::Io;

    if (std::memcmp(magic, "RIFF", 4) == 0) {
        if (mn < 12 || std::memcmp(magic + 8, "WAVE", 4) != 0) return LocalStatus::Unsupported;
        if (expected_kind != 0 && expected_kind != kDecoderWav) return LocalStatus::Invalid;
        WavInfo w;
        LocalStatus st = parse_wav(reader, &w);
        if (st != LocalStatus::Ok) return st;
        auto b = std::make_unique<MaBackend>(reader, kDecoderWav);
        st = b->open_wav(w);
        if (st != LocalStatus::Ok) return st;
        impl_->kind = kDecoderWav;
        impl_->rate = w.rate;
        impl_->channels = w.channels;
        impl_->length48 = w.frames48;
        impl_->backend = std::move(b);
        arm_test_read_failure_after_open(reader);
        return LocalStatus::Ok;
    }
    if (mn >= 4 && std::memcmp(magic, "RF64", 4) == 0) return LocalStatus::Unsupported;
    if (std::memcmp(magic, "fLaC", 4) == 0) {
        if (expected_kind != 0 && expected_kind != kDecoderFlac) return LocalStatus::Invalid;
        FlacInfo f;
        LocalStatus st = parse_flac(reader, &f);
        if (st != LocalStatus::Ok) return st;
        auto b = std::make_unique<MaBackend>(reader, kDecoderFlac);
        st = b->open_flac(f);
        if (st != LocalStatus::Ok) return st;
        impl_->kind = kDecoderFlac;
        impl_->rate = f.rate;
        impl_->channels = f.channels;
        impl_->length48 = f.frames48;
        impl_->backend = std::move(b);
        arm_test_read_failure_after_open(reader);
        return LocalStatus::Ok;
    }
    if (mn >= 4 && std::memcmp(magic, "ADIF", 4) == 0) return LocalStatus::Unsupported;
    if (mn >= 2 && magic[0] == 0x56 && (magic[1] & 0xE0) == 0xE0) return LocalStatus::Unsupported;  // LOAS/LATM
    if (mn >= 4 && std::memcmp(magic, "OggS", 4) == 0) {
        std::vector<uint8_t> first;
        LocalStatus st = ogg_peek_first_packet(reader, &first);
        if (st != LocalStatus::Ok) return st;
        int kind = 0;
        if (first.size() >= 8 && std::memcmp(first.data(), "OpusHead", 8) == 0) kind = kDecoderOggOpus;
        else if (first.size() >= 7 && first[0] == 1 && std::memcmp(first.data() + 1, "vorbis", 6) == 0) {
            kind = kDecoderOggVorbis;
        } else {
            return LocalStatus::Unsupported;
        }
        if (expected_kind != 0 && expected_kind != kind) return LocalStatus::Invalid;
        OggStream stream;
        st = ogg_parse_stream(reader, kind == kDecoderOggOpus ? 2 : 3, &stream);
        if (st != LocalStatus::Ok) return st;
        auto account_stream = [&] {
            const int64_t idx_bytes = static_cast<int64_t>(stream.index_bytes());
            if (idx_bytes > 0) {
                impl_->index_bytes = idx_bytes;
                stat_index_add(idx_bytes);
            }
        };
        auto drop_stream_account = [&] {
            if (impl_->index_bytes > 0) {
                stat_index_sub(impl_->index_bytes);
                impl_->index_bytes = 0;
            }
        };
        if (kind == kDecoderOggOpus) {
            OggOpusInfo info;
            st = ogg_validate_opus(reader, stream, &info);
            if (st != LocalStatus::Ok) return st;
            account_stream();
            auto b = std::make_unique<OpusBackend>(reader, std::move(stream), info);
            st = b->open();
            if (st != LocalStatus::Ok) {
                release_backend();
                return st;
            }
            impl_->kind = kind;
            impl_->rate = 48000;
            impl_->channels = info.channels;
            impl_->length48 = info.length_frames48;
            impl_->backend = std::move(b);
            arm_test_read_failure_after_open(reader);
            return LocalStatus::Ok;
        }
        OggVorbisInfo info;
        st = ogg_validate_vorbis(stream, &info);
        if (st != LocalStatus::Ok) return st;
        account_stream();
        if (!vorbis_compiled()) {
            drop_stream_account();
            return LocalStatus::Unsupported;
        }
        // Fresh runtime capability check (never cached): a transient backend failure is reported as Runtime
        // by probe/preparation and becomes recoverable on the next probe/mask refresh.
        if (!vorbis_self_test()) {
            drop_stream_account();
            return LocalStatus::Runtime;
        }
        auto b = std::make_unique<VorbisBackend>(reader, info);
        st = b->open();
        if (st != LocalStatus::Ok) {
            drop_stream_account();
            return st;
        }
        drop_stream_account();  // OggStream headers are released when open() returns; the mapped view persists
        impl_->kind = kind;
        impl_->rate = info.sample_rate;
        impl_->channels = info.channels;
        impl_->length48 = info.length_frames48;
        impl_->backend = std::move(b);
        arm_test_read_failure_after_open(reader);
        return LocalStatus::Ok;
    }
    // MP3 (optional ID3v2 prefix) or ADTS.
    if (magic[0] == 0xFF && (magic[1] & 0xE0) == 0xE0) {
        const int layer = (magic[1] >> 1) & 3;
        if (layer == 0) {
            if ((magic[1] & 0xF0) != 0xF0) return LocalStatus::Invalid;
            if (expected_kind != 0 && expected_kind != kDecoderAdtsLc) return LocalStatus::Invalid;
            std::shared_ptr<AdtsIndex> idx;
            LocalStatus st = adts_parse_reader(reader, &idx);
            if (st != LocalStatus::Ok) return st;
            return open_adts_with_index(reader, idx);
        }
        if (layer != 1) return LocalStatus::Unsupported;
        // fall through to MP3
    } else if (!(magic[0] == 'I' && magic[1] == 'D' && magic[2] == '3')) {
        return LocalStatus::Unsupported;
    }
    if (expected_kind != 0 && expected_kind != kDecoderMp3) return LocalStatus::Invalid;
    Mp3Info m;
    LocalStatus st = parse_mp3(reader, &m);
    if (st != LocalStatus::Ok) return st;
    auto b = std::make_unique<MaBackend>(reader, kDecoderMp3);
    st = b->open_mp3(m);
    if (st != LocalStatus::Ok) return st;
    impl_->kind = kDecoderMp3;
    impl_->rate = m.rate;
    impl_->channels = m.channels;
    impl_->length48 = m.frames48;
    impl_->backend = std::move(b);
    arm_test_read_failure_after_open(reader);
    return LocalStatus::Ok;
}

LocalStatus LocalDecoder::seek(int64_t frame48) {
    if (!impl_ || !impl_->backend) return LocalStatus::Invalid;
    return impl_->backend->seek(frame48);
}

LocalStatus LocalDecoder::read(int16_t* stereo, size_t frames, size_t* produced) {
    if (produced) *produced = 0;
    if (!impl_ || !impl_->backend) return LocalStatus::Invalid;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    if (local_test_take_playback_failure()) throw std::bad_alloc();
#endif
    return impl_->backend->read(stereo, frames, produced);
}

int LocalDecoder::kind() const { return impl_ ? impl_->kind : 0; }
int LocalDecoder::rate() const { return impl_ ? impl_->rate : 0; }
int LocalDecoder::channels() const { return impl_ ? impl_->channels : 0; }
int64_t LocalDecoder::length_frames48() const { return impl_ ? impl_->length48 : 0; }
int LocalDecoder::preroll_frames() const { return 0; }
std::shared_ptr<AdtsIndex> LocalDecoder::adts_index() const { return impl_ ? impl_->adts : nullptr; }

int local_sniff_kind(LocalReader& reader) {
    if (!reader.is_open()) return 0;
    const int64_t size = reader.size();
    if (size < 4) return 0;
    uint8_t b[16] = {};
    const size_t n = static_cast<size_t>(std::min<int64_t>(16, size));
    if (!reader.read_at(0, b, n)) return 0;
    if (n >= 12 && std::memcmp(b, "RIFF", 4) == 0 && std::memcmp(b + 8, "WAVE", 4) == 0) return kDecoderWav;
    if (std::memcmp(b, "fLaC", 4) == 0) return kDecoderFlac;
    if (std::memcmp(b, "OggS", 4) == 0) {
        if (size < 27) return 0;
        uint8_t hdr[27];
        if (!reader.read_at(0, hdr, 27)) return 0;
        const int nsegs = hdr[26];
        if (nsegs <= 0) return 0;
        uint8_t lac[255];
        if (!reader.read_at(27, lac, static_cast<size_t>(nsegs))) return 0;
        int body_len = 0;
        for (int i = 0; i < nsegs; ++i) body_len += lac[i];
        if (body_len <= 0 || body_len > (1 << 20)) return 0;
        uint8_t first[64] = {};
        const int want = std::min<int>(body_len, 32);
        if (!reader.read_at(27 + nsegs, first, static_cast<size_t>(want))) return 0;
        if (want >= 8 && std::memcmp(first, "OpusHead", 8) == 0) return kDecoderOggOpus;
        if (want >= 7 && first[0] == 1 && std::memcmp(first + 1, "vorbis", 6) == 0) return kDecoderOggVorbis;
        return 0;
    }
    if (n >= 3 && b[0] == 'I' && b[1] == 'D' && b[2] == '3') return kDecoderMp3;
    if (n >= 2 && b[0] == 0xFF && (b[1] & 0xE0) == 0xE0) {
        const int layer = (b[1] >> 1) & 3;
        if (layer == 0 && (b[1] & 0xF0) == 0xF0) return kDecoderAdtsLc;
        if (layer == 1) return kDecoderMp3;
    }
    return 0;
}

LocalStatus adts_parse_reader(LocalReader& reader, std::shared_ptr<AdtsIndex>* out) {
    auto idx = std::make_shared<AdtsIndex>();
    LocalStatus st = adts_parse_index(reader, idx.get());
    if (st != LocalStatus::Ok) return st;
    *out = std::move(idx);
    return LocalStatus::Ok;
}

bool local_kind_supported(int kind) {
    switch (kind) {
        case kDecoderAdtsLc:
            return true;  // MF-LC availability is verified by the worker/probe and advertised via the mask
        case kDecoderWav:
        case kDecoderFlac:
        case kDecoderMp3:
            return miniaudio_kind_compiled(kind);
        case kDecoderOggOpus:
            return true;  // libopus is linked on Windows; fresh runtime probes decide mask publication
        case kDecoderOggVorbis:
            return vorbis_compiled();  // reviewed header compiled; fresh self-test gates mask and worker
        default:
            return false;
    }
}

bool local_miniaudio_backend_probe(int kind) { return miniaudio_tiny_decode(kind); }

bool local_ogg_opus_probe() {
    int err = OPUS_OK;
    OpusEncoder* enc = opus_encoder_create(48000, 2, OPUS_APPLICATION_AUDIO, &err);
    if (!enc || err != OPUS_OK) {
        if (enc) opus_encoder_destroy(enc);
        return false;
    }
    int16_t pcm_in[960 * 2] = {};
    uint8_t pkt[4000] = {};
    const int n = opus_encode(enc, pcm_in, 960, pkt, static_cast<opus_int32>(sizeof(pkt)));
    opus_encoder_destroy(enc);
    if (n <= 0) return false;
    OpusDecoder* dec = opus_decoder_create(48000, 2, &err);
    if (!dec || err != OPUS_OK) {
        if (dec) opus_decoder_destroy(dec);
        return false;
    }
    int16_t pcm_out[960 * 2] = {};
    const int got = opus_decode(dec, pkt, n, pcm_out, 960, 0);
    opus_decoder_destroy(dec);
    return got == 960;
}

LocalStatus local_validate_decoder(LocalDecoder& dec) {
    const int64_t length = dec.length_frames48();
    if (length <= 0) return LocalStatus::Invalid;
    auto fail = [](LocalStatus s) {
        if (s == LocalStatus::Io || s == LocalStatus::Runtime || s == LocalStatus::Unsupported ||
            s == LocalStatus::Cancelled) {
            return s;
        }
        return LocalStatus::Invalid;
    };
    int16_t buf[960 * 2];
    size_t produced = 0;
    LocalStatus st = dec.seek(0);
    if (st != LocalStatus::Ok) return st == LocalStatus::Eof ? LocalStatus::Invalid : fail(st);
    const size_t first_want = static_cast<size_t>(std::min<int64_t>(960, length));
    st = dec.read(buf, first_want, &produced);
    if (st != LocalStatus::Ok || produced == 0 || produced > first_want) return fail(st);
    if (length > 960) {
        const int64_t last_start = length - 960;
        st = dec.seek(last_start);
        if (st != LocalStatus::Ok) return fail(st);
        const size_t last_want = 960;
        produced = 0;
        st = dec.read(buf, last_want, &produced);
        if (st != LocalStatus::Ok || produced != last_want) return fail(st);
        produced = 12345;
        LocalStatus e = dec.read(buf, 16, &produced);
        if (e != LocalStatus::Eof || produced != 0) return LocalStatus::Invalid;
        if (length > 4 * 960) {
            const int64_t mid = length / 2;
            st = dec.seek(mid);
            if (st != LocalStatus::Ok) return fail(st);
            produced = 0;
            st = dec.read(buf, 960, &produced);
            if (st != LocalStatus::Ok || produced == 0) return fail(st);
        }
    } else {
        // Entire short presentation decoded; the next read must be a clean EOF.
        produced = 12345;
        LocalStatus e = dec.read(buf, 16, &produced);
        if (e != LocalStatus::Eof || produced != 0) return LocalStatus::Invalid;
    }
    return LocalStatus::Ok;
}

#else  // !_WIN32 portable stubs

struct LocalReader::Impl {
    const std::atomic<uint64_t>* work_state = nullptr;
    uint64_t work_mask = 0;
    uint64_t work_expected = 0;
};
struct LocalDecoder::Impl {};

LocalReader::LocalReader() : impl_(new Impl()) {}
LocalReader::~LocalReader() {}
LocalStatus LocalReader::open_private(const wchar_t*, int64_t) { return LocalStatus::Unsupported; }
void LocalReader::adopt_borrowed(void*, int64_t) {}
void LocalReader::set_cancel_flags(const std::atomic<bool>*, const std::atomic<bool>*) {}
void LocalReader::set_work_snapshot(const std::atomic<uint64_t>* state, uint64_t mask, uint64_t expected) {
    if (!impl_) return;
    impl_->work_state = state;
    impl_->work_mask = mask;
    impl_->work_expected = expected;
}
bool LocalReader::cancelled() const {
    if (!impl_ || !impl_->work_state) return true;
    return (impl_->work_state->load(std::memory_order_acquire) & impl_->work_mask) != impl_->work_expected;
}
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
void LocalReader::arm_test_fail_next_read() {}
#endif
void LocalReader::close() {}
bool LocalReader::is_open() const { return false; }
int64_t LocalReader::size() const { return 0; }
bool LocalReader::read_at(int64_t, void*, size_t) { return false; }
LocalStatus LocalReader::map_readonly(const uint8_t**, size_t*) { return LocalStatus::Unsupported; }
void LocalReader::unmap() {}
bool LocalReader::mapped() const { return false; }
int64_t LocalReader::mapping_bytes() const { return 0; }

LocalDecoder::LocalDecoder() : impl_(new Impl()) {}
LocalDecoder::~LocalDecoder() {}
void LocalDecoder::release_backend() {}
LocalStatus LocalDecoder::open(LocalReader&, int) { return LocalStatus::Unsupported; }
LocalStatus LocalDecoder::open_adts_with_index(LocalReader&, std::shared_ptr<AdtsIndex>, bool) {
    return LocalStatus::Unsupported;
}
bool LocalDecoder::bind_external_aac_context(DecoderContext*) { return false; }
LocalStatus LocalDecoder::seek(int64_t) { return LocalStatus::Unsupported; }
LocalStatus LocalDecoder::read(int16_t*, size_t, size_t* produced) {
    if (produced) *produced = 0;
    return LocalStatus::Unsupported;
}
int LocalDecoder::kind() const { return 0; }
int LocalDecoder::rate() const { return 0; }
int LocalDecoder::channels() const { return 0; }
int64_t LocalDecoder::length_frames48() const { return 0; }
int LocalDecoder::preroll_frames() const { return 0; }
std::shared_ptr<AdtsIndex> LocalDecoder::adts_index() const { return nullptr; }
int local_sniff_kind(LocalReader&) { return 0; }
bool local_kind_supported(int) { return false; }
bool local_miniaudio_backend_probe(int) { return false; }
bool local_ogg_opus_probe() { return false; }
LocalStatus adts_parse_reader(LocalReader&, std::shared_ptr<AdtsIndex>*) { return LocalStatus::Unsupported; }

LocalStatus local_validate_decoder(LocalDecoder&) { return LocalStatus::Unsupported; }

// Test hooks/counters are defined once above (outside the _WIN32 guard) so the portable JNI and standalone
// non-Windows test configurations share the exact same definitions without duplicate symbols.

#endif  // _WIN32

}  // namespace xc
