// Output device (miniaudio), sample-accurate mixer and the decoder worker.
#pragma once

#include <atomic>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "eq_fir.h"
#include "miniaudio.h"
#include "track.h"
#include "xcore.h"

namespace xc {

// Single-producer single-consumer ring (producer/consumer each serialized by their owner).
template <typename T, size_t N>
class SpscRing {
    static_assert((N & (N - 1)) == 0, "N must be a power of two");

public:
    bool push(const T& v) {
        size_t h = head_.load(std::memory_order_relaxed);
        size_t t = tail_.load(std::memory_order_acquire);
        if (h - t >= N) return false;
        buf_[h & (N - 1)] = v;
        head_.store(h + 1, std::memory_order_release);
        return true;
    }
    bool pop(T* v) {
        size_t t = tail_.load(std::memory_order_relaxed);
        size_t h = head_.load(std::memory_order_acquire);
        if (t == h) return false;
        *v = buf_[t & (N - 1)];
        tail_.store(t + 1, std::memory_order_release);
        return true;
    }
    bool peek(T* v) const {
        const size_t t = tail_.load(std::memory_order_relaxed);
        const size_t h = head_.load(std::memory_order_acquire);
        if (t == h) return false;
        *v = buf_[t & (N - 1)];
        return true;
    }

private:
    T buf_[N];
    std::atomic<size_t> head_{0};
    std::atomic<size_t> tail_{0};
};

// Lock-free single-producer single-consumer ring of interleaved stereo float frames. Every frame carries the
// command generation it was rendered in, so obsolete output can be rejected at consumption without touching
// newer frames, and a worker reset can discard exactly the stale prefix of its input.
class EqFrameRing {
public:
    static constexpr size_t kCapacityFrames = 16384;

    // Producer side (audio callback for the input ring, EQ thread for the output ring).
    size_t writable() const {
        const uint32_t h = head_.load(std::memory_order_relaxed);
        const uint32_t t = tail_.load(std::memory_order_acquire);
        return kCapacityFrames - static_cast<size_t>(h - t);
    }
    size_t push(const float* src, size_t frames, uint64_t gen) {
        const uint32_t h = head_.load(std::memory_order_relaxed);
        const uint32_t t = tail_.load(std::memory_order_acquire);
        const size_t space = kCapacityFrames - static_cast<size_t>(h - t);
        if (frames > space) frames = space;
        for (size_t i = 0; i < frames; ++i) {
            const uint32_t slot = (h + static_cast<uint32_t>(i)) & (kCapacityFrames - 1);
            buf_[slot * 2] = src[i * 2];
            buf_[slot * 2 + 1] = src[i * 2 + 1];
            gen_[slot] = gen;
        }
        head_.store(h + static_cast<uint32_t>(frames), std::memory_order_release);
        return frames;
    }
    // All-or-nothing push for fixed-size EQ blocks: returns false and writes nothing when the ring is too full.
    bool push_full(const float* src, size_t frames, uint64_t gen) {
        if (writable() < frames) return false;
        return push(src, frames, gen) == frames;
    }

    // Consumer side (EQ thread for the input ring, audio callback for the output ring).
    size_t readable() const {
        const uint32_t h = head_.load(std::memory_order_acquire);
        const uint32_t t = tail_.load(std::memory_order_relaxed);
        return static_cast<size_t>(h - t);
    }
    // Number of contiguous frames at the consumer front sharing one generation; sets *gen when non-empty.
    size_t front_run(uint64_t* gen) const {
        const uint32_t h = head_.load(std::memory_order_acquire);
        const uint32_t t = tail_.load(std::memory_order_relaxed);
        if (h == t) return 0;
        const uint64_t g = gen_[t & (kCapacityFrames - 1)];
        if (gen != nullptr) *gen = g;
        size_t run = 1;
        while (t + run != h && gen_[(t + run) & (kCapacityFrames - 1)] == g) ++run;
        return run;
    }
    size_t pop(float* dst, size_t frames) {
        const uint32_t t = tail_.load(std::memory_order_relaxed);
        const uint32_t h = head_.load(std::memory_order_acquire);
        const size_t avail = static_cast<size_t>(h - t);
        if (frames > avail) frames = avail;
        for (size_t i = 0; i < frames; ++i) {
            const uint32_t slot = (t + static_cast<uint32_t>(i)) & (kCapacityFrames - 1);
            dst[i * 2] = buf_[slot * 2];
            dst[i * 2 + 1] = buf_[slot * 2 + 1];
        }
        tail_.store(t + static_cast<uint32_t>(frames), std::memory_order_release);
        return frames;
    }
    // Pops only frames tagged with want_gen, dropping any other generation already queued at the consumer front.
    size_t pop_matching(uint64_t want_gen, float* dst, size_t frames) {
        const uint32_t h = head_.load(std::memory_order_acquire);
        uint32_t t = tail_.load(std::memory_order_relaxed);
        const uint32_t old_t = t;
        size_t copied = 0;
        while (t != h && copied < frames) {
            const uint32_t slot = t & (kCapacityFrames - 1);
            if (gen_[slot] == want_gen) {
                dst[copied * 2] = buf_[slot * 2];
                dst[copied * 2 + 1] = buf_[slot * 2 + 1];
                ++copied;
            }
            ++t;
        }
        if (t != old_t) tail_.store(t, std::memory_order_release);
        return copied;
    }
    size_t pop_discard(size_t frames) {
        const uint32_t t = tail_.load(std::memory_order_relaxed);
        const uint32_t h = head_.load(std::memory_order_acquire);
        const size_t avail = static_cast<size_t>(h - t);
        if (frames > avail) frames = avail;
        tail_.store(t + static_cast<uint32_t>(frames), std::memory_order_release);
        return frames;
    }
    // Consumer-side discard of everything currently queued.
    void discard() {
        const uint32_t h = head_.load(std::memory_order_acquire);
        tail_.store(h, std::memory_order_release);
    }
    // Consumer-side discard of everything queued; returns how many dropped frames carried want_gen.
    size_t discard_counting(uint64_t want_gen) {
        const uint32_t h = head_.load(std::memory_order_acquire);
        uint32_t t = tail_.load(std::memory_order_relaxed);
        size_t n = 0;
        while (t != h) {
            if (gen_[t & (kCapacityFrames - 1)] == want_gen) ++n;
            ++t;
        }
        tail_.store(h, std::memory_order_release);
        return n;
    }

private:
    float buf_[kCapacityFrames * 2];
    uint64_t gen_[kCapacityFrames];
    std::atomic<uint32_t> head_{0};
    std::atomic<uint32_t> tail_{0};
};

struct Command {
    enum Kind { SetTrack, SetNext, Play, Pause, Seek, Vocal } kind;
    Track* track = nullptr;
    int64_t value = 0;
    uint64_t seq = 0;  // ordered control-command identity (Engine mu_ serialized, strictly increasing)
    uint64_t expected_token = 0;  // control-published packed token this command must validate before commit
};

// Base WASAPI latency from the device's own measurements (before EQ pipeline + group delay):
//   GetStreamLatency succeeded -> hns/10000 + one internal period
//   otherwise / zero          -> period_ms * max(1, internalPeriods)
// Returned value is clamped to 0..2000 ms.
int32_t wasapi_base_latency_ms(bool have_stream_latency, int64_t stream_latency_hns, uint32_t period_frames,
                               uint32_t sample_rate, uint32_t periods);

// Bumped whenever Engine's layout changes; xc_engine_create cross-checks it with sizeof(Engine) in xcore.cpp so a
// stale object file fails safely instead of corrupting the heap.
#define XCORE_ENGINE_ABI_VERSION 3u
uint64_t engine_abi_signature();

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
// Inject a one-shot failure before creating the Nth Engine worker thread (1-based), to exercise constructor
// rollback of already-started joinable workers.
void engine_test_fail_thread_create(int ordinal);
// Inject bounded-handoff cleanup-node allocation failures and observe how many were consumed.
void engine_test_fail_handoff_node_alloc(int count);
void engine_test_reset_handoff_node_alloc_failures();
int engine_test_handoff_node_alloc_failures();
#endif

class Engine {
public:
    Engine(int32_t sample_rate, int32_t period_ms);
    ~Engine();

    std::shared_ptr<Shared> shared() const { return sh_; }
    int64_t next_track_id() { return ++track_ids_; }

    int start();
    int stop();
    int set_track(const std::shared_ptr<Track>& t, int64_t start_sample);
    int set_next(const std::shared_ptr<Track>& t);
    int play(int32_t fade_ms);
    int pause(int32_t fade_ms);
    int seek(int64_t sample);
    void set_volume(float v) { volume_.store(v < 0 ? 0 : (v > 1 ? 1 : v), std::memory_order_relaxed); }
    void set_vocal_off(bool on);
    void status(xc_engine_status* out);
    // Output latency of the running device in ms (-1 unknown); never blocks the caller.
    int32_t output_latency_ms();
    bool poll_event(xc_event* out);

    // Playback devices (P6.3) and FIR equalizer (P8).
    int32_t list_output_devices(xc_output_device* out, int32_t cap);
    int set_output_device(const char* device_id);
    int set_eq_ir(const float* taps, int32_t count);

    void render(float* out, uint32_t frames);  // audio callback
    // Debug capture (Focus echo hunt): the next `frames` output frames, each with the original at the same cursor and
    // the mix state. Layout per frame: outL, outR, origL, origR, g, host_mix. Read once it is full.
    void tap_start(int64_t frames);
    int64_t tap_read(float* dst, int64_t max_frames);
    void on_notification(const ma_device_notification* n);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    // Test-only hooks for exercising notification suppression without opening a physical device.
    void test_set_running(bool v) { running_.store(v, std::memory_order_release); }
    void test_set_stopping(bool v) { stopping_.store(v, std::memory_order_release); }
    // Test-only hooks for the silent-callback watchdog: a fake running device that survives stop/start
    // and a deterministic clock for housekeeping.
    void test_set_fake_device(bool on);
    void test_set_pub_playing(bool silent);
    void test_run_housekeeping_at(int64_t fake_now_ms);
    int test_start_calls() const { return test_start_calls_; }
    int test_start_attempts() const { return test_start_attempts_.load(std::memory_order_acquire); }
    bool test_is_running() const { return running_.load(std::memory_order_acquire); }
    void test_bump_gen() { sh_->gen.fetch_add(1, std::memory_order_release); }
    // Deterministic blocked-callback gate for the watchdog cap path.
    void test_render_enter();
    void test_render_leave();
    void test_set_render_gate(bool on);
    bool test_wait_render_entered(int timeout_ms);
    void test_release_render_gate();
    int test_fake_stop_waiting() const { return test_fake_stop_waiting_.load(std::memory_order_acquire); }
    // Latency cache injection (base latency normally measured at open on the owner thread).
    void test_set_fake_latency_base_ms(int32_t ms);
    int32_t test_latency_base_ms() const { return latency_base_ms_.load(std::memory_order_acquire); }
    void test_set_eq_latency_ms(int32_t ms) { eq_latency_ms_.store(ms, std::memory_order_release); }
    // EQ worker block gate (mode 1: active convolution between processing and publishing;
    // mode 2: fade-to-bypass completion decision race window).
    void test_eq_block(bool on) { test_eq_block_mode(on ? 1 : 0); }
    void test_eq_block_mode(int mode);
    bool test_eq_wait_blocked(int timeout_ms);
    void test_eq_release_block();
    int32_t test_eq_latency_ms() const { return eq_latency_ms_.load(std::memory_order_acquire); }
    bool test_eq_bypass_ready() const { return eq_bypass_ready_.load(std::memory_order_acquire); }
    bool test_eq_worker_active() const { return eq_fir_active_.load(std::memory_order_acquire); }
    bool test_eq_routed() const { return eq_mode_ == kEqRouted; }
    uint64_t test_eq_blocks_published() const { return eq_blocks_published_.load(std::memory_order_acquire); }
    uint64_t test_eq_config_acks() const { return test_eq_cfg_acks_.load(std::memory_order_acquire); }
    bool test_eq_wait_config_ack(uint64_t min_acks, int timeout_ms);
    uint64_t test_decoder_passes() const { return test_decoder_passes_.load(std::memory_order_acquire); }
    bool test_wait_decoder_passes(uint64_t min_passes, int timeout_ms);
    uint64_t test_current_passes() const { return test_current_passes_.load(std::memory_order_acquire); }
    bool test_wait_current_passes(uint64_t min_passes, int timeout_ms);
    uint64_t test_next_passes() const { return test_next_passes_.load(std::memory_order_acquire); }
    bool test_wait_next_passes(uint64_t min_passes, int timeout_ms);
    uint64_t test_current_snapshot_seq() const {
        return test_current_snap_seq_.load(std::memory_order_acquire);
    }
    uint64_t test_current_snapshot_gen() const { return test_current_snap_gen_.load(std::memory_order_acquire); }
    int64_t test_current_snapshot_from() const { return test_current_snap_from_.load(std::memory_order_acquire); }
    void test_mixer_after_commands_arm(bool on);
    bool test_wait_mixer_after_commands_entered(int timeout_ms);
    void test_mixer_after_commands_release();
    bool test_slot_transition_held() const { return slot_transition_.load(std::memory_order_acquire); }
    // Device-change rollback hooks.
    void test_fake_set_available(const char* id, bool available);
    void test_fake_fail_start(int count);
    bool test_device_fallback();
    std::string test_effective_device_id();
    // Disable the decoder thread's real-clock housekeeping in deterministic fake-clock tests.
    void test_set_auto_housekeeping(bool on) { test_auto_housekeeping_.store(on, std::memory_order_release); }
    bool test_wait_cleanup_idle(int timeout_ms);
    void test_housekeeping_gate_arm(bool on);
    bool test_housekeeping_gate_wait_entered(int timeout_ms);
    void test_housekeeping_gate_release();
    void test_handoff_gate_arm(bool on);
    bool test_handoff_gate_wait_entered(int timeout_ms);
    void test_handoff_gate_release();
    void test_worker_gate_arm(bool on);
    bool test_wait_worker_gate_entered(int timeout_ms);
    void test_worker_gate_release();
    uint64_t test_worker_pass_count() const { return test_worker_passes_.load(std::memory_order_acquire); }
    bool test_wait_worker_passes(uint64_t target, int timeout_ms);
    // Simulate a decoder-thread MTA that becomes unavailable after local preparation succeeded.
    void test_set_worker_mta_failed(bool on) {
        test_worker_mta_failed_.store(on, std::memory_order_release);
    }
#endif

private:
    struct CbState {
        Track* cur = nullptr;
        Track* next = nullptr;
        int64_t cursor = 0;
        int state = XC_STOPPED;
        float fade = 0.f, fade_target = 0.f, fade_step = 1.f;
        float vol = 1.f;
        float g = 0.f;
        bool vocal = false;
        bool buffering = false;
        bool primed = false;  // audio already flowed since the last track switch or seek
        bool waiting = false;     // silent until wait_need frames are decoded ahead
        int64_t wait_need = 0;
        float resume_fade_ms = 15.f;
        bool starving = false;    // fading out because data runs low
        bool g_on = false;        // instrumental selected (hysteresis)
        bool inst_dropped = false;
        bool host_on = false;
        float host_mix = 0.f;
        Track* xf_track = nullptr;  // old position fading out (seek / track switch)
        int64_t xf_from = 0, xf_left = 0, xf_len = 1;
        float xf_gain = 1.f;
        // True from slot promotion until that promoted current slot actually renders audio. A seek applied
        // before then (including one superseding an inherited seek command) must not crossfade from the
        // unplayed head at cursor zero.
        bool promoted_unplayed = false;
    };

    bool ensure_context_locked();
    int start_locked();
    void stop_locked();
    void compute_latency_base_locked();
    void watchdog_reset_locked();
    void terminal_pause_locked(int err);  // device must already be stopped (exclusive cb_/event ownership)
    int send_locked(const Command& c);
    bool apply(const Command& c, bool callback_context);  // callback (lock-free bounded) or stopped control path
    struct CleanupNode {
        std::shared_ptr<Track> track;
        CleanupNode* next = nullptr;
    };
    void cleanup_main();
    void enqueue_cleanup_node(CleanupNode* node) noexcept;
    bool defer_track_release(std::shared_ptr<Track>&& sp) noexcept;
    void lock_slot_transition_locked();
    void unlock_slot_transition_locked();
    bool acquire_slot_transition_callback();
    void release_slot_transition_callback();
    void apply_blocking(const Command& c);
    uint64_t next_cmd_seq_locked() { return ++cmd_seq_; }
    void publish(uint64_t applied_delta = 0);  // same threads as apply()
    void push_event(int type, int64_t arg, int64_t track_id);
    void decoder_main();
    void decoder_main_worker(bool next_worker);
    void handoff_decoder_tracks(std::vector<std::shared_ptr<Track>>& tracks) noexcept;
    void eq_main();
    void render_mixer(float* out, uint32_t frames);
    void render_pipeline(float* out, uint32_t frames);
    void housekeeping_locked();
    void housekeeping_locked_at(int64_t now);
    void test_mixer_after_commands_reach();

    std::shared_ptr<Shared> sh_;
    const int32_t sample_rate_;
    const int32_t period_ms_;
    std::atomic<int64_t> track_ids_{0};
    uint64_t cmd_seq_ = 0;             // protected by mu_

    std::mutex mu_;                    // control-side state
    ma_context ctx_{};
    bool ctx_inited_ = false;
    std::string selected_device_id_;   // requested selection ("" = system default)
    std::string effective_device_id_;  // actually opened explicit device ("" = system default)
    bool device_fallback_ = false;     // requested non-empty device was missing and the system default was opened
    std::string opened_default_id_;    // system default device id observed when the current device was opened
#if defined(_WIN32)
    int64_t reroute_check_ms_ = 0;     // throttled default-output-change check (protected by mu_)
#endif
    ma_device dev_{};
    bool dev_inited_ = false;
    std::atomic<bool> running_{false};
    std::atomic<bool> stopping_{false};  // deliberate stop_locked: suppress "stopped" device notifications
    bool user_stopped_ = false;
    std::vector<std::shared_ptr<Track>> held_;
    std::atomic<bool> slot_transition_{false};  // serializes slot role mutations; callback only try/spin-bounded
    int64_t idle_since_ms_ = 0;

    // Silent-callback watchdog (R2): remembers the last callback progress generation and reopens a frozen
    // output device with bounded backoff (protected by mu_).
    uint64_t wd_last_gen_ = 0;
    int64_t wd_last_progress_ms_ = 0;
    int wd_reopens_ = 0;
    int64_t wd_next_try_ms_ = 0;
    std::atomic<bool> reroute_requested_{false};

    SpscRing<Command, 64> cmds_;
    std::atomic<uint64_t> cmd_pushed_{0};
    std::atomic<uint64_t> cmd_applied_{0};
    CbState cb_;
    // Debug capture: immutable captures published by tap_start on the control side and read lock-free by the
    // audio callback through tap_active_. Captures are retained until Engine destruction, so the callback
    // never dereferences a freed/reallocated buffer and never takes a lock.
    struct TapCapture {
        const int64_t cap;
        std::atomic<int64_t> len{0};
        std::vector<float> samples;
        explicit TapCapture(int64_t frames)
            : cap(frames), samples(static_cast<size_t>(frames) * 6, 0.f) {}
    };
    std::mutex tap_mu_;                // control-side capture API only; never taken by the audio callback
    std::atomic<TapCapture*> tap_active_{nullptr};
    std::vector<std::unique_ptr<TapCapture>> tap_captures_;
    std::atomic<float> volume_{1.f};

    SpscRing<xc_event, 128> cb_events_;
    std::mutex ev_mu_;
    std::deque<xc_event> events_;

    // published by the callback
    std::atomic<int> pub_state_{XC_STOPPED};
    std::atomic<int> pub_buffering_{0};
    std::atomic<int64_t> pub_cursor_{0};
    std::atomic<int64_t> pub_track_id_{0};
    std::atomic<Track*> pub_cur_{nullptr};
    std::atomic<Track*> pub_next_{nullptr};
    std::atomic<Track*> pub_xf_{nullptr};
    std::atomic<uint64_t> pub_seq_{0};
    std::atomic<int64_t> frames_played_{0};
    std::atomic<int32_t> latency_ms_{-1};
    // Device base latency (WASAPI GetStreamLatency + period) measured only at open/restart under mu_ on the
    // owning thread, then published atomically for lock-free polling. -1 = unknown / stopped.
    std::atomic<int32_t> latency_base_ms_{-1};
    std::atomic<int64_t> underruns_{0};
    std::atomic<int64_t> soft_pauses_{0};
    std::atomic<int> pub_gmix_{0};
    std::atomic<bool> pub_silent_{true};
    std::atomic<uint64_t> events_dropped_{0};

    // Lock-free EQ pipeline (P8): the audio callback never takes a lock, allocates, runs an FFT or makes a
    // system call; the dedicated xcore-eq thread applies the pending FIR and runs the overlap-add blocks.
    std::unique_ptr<EqFrameRing> eq_in_ring_;
    std::unique_ptr<EqFrameRing> eq_out_ring_;
    std::atomic<bool> eq_want_active_{false};  // requested state from set_eq_ir
    std::atomic<bool> eq_bypass_ready_{true};  // worker finished the fade out and is processing dry history only
    std::atomic<uint64_t> eq_reset_req_{0};    // command generation (bumped on seek / track switch)
    std::atomic<int32_t> eq_latency_ms_{0};
    std::mutex eq_cfg_mu_;
    std::vector<float> eq_pending_taps_;
    int32_t eq_pending_sr_ = 48000;
    bool eq_pending_dirty_ = false;
    std::mutex eq_wait_mu_;
    std::condition_variable eq_cv_;
    std::thread eq_thread_;
    EqFir eq_fir_;
    // Worker -> callback disable-ramp completion, tagged with the generation and cumulative output frame count.
    std::atomic<bool> eq_ramp_done_{false};
    std::atomic<uint64_t> eq_ramp_end_gen_{0};
    std::atomic<uint64_t> eq_ramp_end_count_{0};
    // Audio callback only: live EQ handoff state machine.
    enum EqMode { kEqDirect, kEqHandoffIn, kEqRouted, kEqHandoffOut };
    EqMode eq_mode_ = kEqDirect;
    int eq_handoff_pos_ = 0;
    uint64_t eq_cb_gen_ = 0;
    uint64_t eq_cons_count_ = 0;
    float render_tmp_[2 * 512];      // audio callback scratch, kChunk stereo frames (live/mixer)
    float render_tmp_wet_[2 * 512];  // audio callback scratch, kChunk stereo frames (EQ output)
    // Callback-side carry for input-ring backpressure (never block or drop silently under jitter).
    static constexpr size_t kEqCarryFrames = 8192;
    float eq_carry_[kEqCarryFrames * 2];
    size_t eq_carry_len_ = 0;
    uint64_t eq_carry_gen_ = 0;
    std::atomic<uint64_t> eq_input_overflows_{0};
    std::atomic<bool> eq_fir_active_{false};  // worker-published EqFir::active() for tests

    std::thread dec_thread_;
    std::thread next_dec_thread_;
    std::thread cleanup_thread_;
    std::mutex cleanup_mu_;
    std::condition_variable cleanup_cv_;
    CleanupNode* cleanup_head_ = nullptr;
    CleanupNode* cleanup_tail_ = nullptr;
    bool cleanup_busy_ = false;
    bool cleanup_stop_ = false;
    // Preallocated reusable emergency storage for decoder snapshot references when cleanup-node allocation
    // fails. Protected by cleanup_mu_; the cleanup worker drains and returns slots to the decoder handoff,
    // and any remaining references are cleared on the control thread during Engine destruction.
    static constexpr size_t kHandoffParkedSlots = 16;
    std::shared_ptr<Track> handoff_parked_[kHandoffParkedSlots];
    std::mutex dec_mu_;
    std::condition_variable dec_cv_;
    std::atomic<uint64_t> dec_wake_seq_{0};
    std::atomic<bool> quit_{false};
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    bool test_fake_device_ = false;
    int test_start_calls_ = 0;
    std::vector<std::string> test_fake_devices_;
    int test_fail_starts_ = 0;
    std::atomic<int> test_start_attempts_{0};
    int32_t test_fake_latency_base_ms_ = -1;
    std::atomic<bool> test_auto_housekeeping_{true};
    std::atomic<bool> test_worker_mta_failed_{false};
    std::mutex test_worker_gate_mu_;
    std::condition_variable test_worker_gate_cv_;
    bool test_worker_gate_armed_ = false;
    bool test_worker_gate_entered_ = false;
    bool test_worker_gate_open_ = true;
    std::atomic<uint64_t> test_worker_passes_{0};
    // Blocked callback gate (emulates a stalled audio callback that resumes during stop).
    std::atomic<int> test_render_inflight_{0};
    std::mutex test_gate_mu_;
    std::condition_variable test_gate_cv_;
    bool test_gate_armed_ = false;
    bool test_gate_entered_ = false;
    bool test_gate_open_ = true;
    std::atomic<int> test_fake_stop_waiting_{0};
    // EQ worker block gate.
    std::atomic<int> test_eq_block_mode_{0};
    std::mutex test_eq_block_mu_;
    std::condition_variable test_eq_block_cv_;
    bool test_eq_blocked_ = false;
    // Count of EQ blocks fully processed and published to the output ring (deterministic test pacing).
    std::atomic<uint64_t> eq_blocks_published_{0};
    std::atomic<uint64_t> test_eq_cfg_acks_{0};
    std::atomic<uint64_t> test_decoder_passes_{0};
    std::atomic<uint64_t> test_current_passes_{0};
    std::atomic<uint64_t> test_next_passes_{0};
    std::atomic<uint64_t> test_current_snap_seq_{0};
    std::atomic<uint64_t> test_current_snap_gen_{0};
    std::atomic<int64_t> test_current_snap_from_{0};
    // Controlled barrier inside the mixer after queued commands are drained (running-device seek regression).
    std::mutex test_mixer_gate_mu_;
    std::condition_variable test_mixer_gate_cv_;
    bool test_mixer_gate_armed_ = false;
    bool test_mixer_gate_entered_ = false;
    bool test_mixer_gate_open_ = true;
#endif
};

}  // namespace xc
