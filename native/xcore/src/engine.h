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

private:
    T buf_[N];
    std::atomic<size_t> head_{0};
    std::atomic<size_t> tail_{0};
};

// Lock-free single-producer single-consumer ring of interleaved stereo float frames.
class EqFrameRing {
public:
    static constexpr size_t kCapacityFrames = 16384;

    // Producer side (audio callback for the input ring, EQ thread for the output ring).
    size_t writable() const {
        const uint32_t h = head_.load(std::memory_order_relaxed);
        const uint32_t t = tail_.load(std::memory_order_acquire);
        return kCapacityFrames - static_cast<size_t>(h - t);
    }
    size_t push(const float* src, size_t frames) {
        const uint32_t h = head_.load(std::memory_order_relaxed);
        const uint32_t t = tail_.load(std::memory_order_acquire);
        const size_t space = kCapacityFrames - static_cast<size_t>(h - t);
        if (frames > space) frames = space;
        for (size_t i = 0; i < frames; ++i) {
            const uint32_t slot = (h + static_cast<uint32_t>(i)) & (kCapacityFrames - 1);
            buf_[slot * 2] = src[i * 2];
            buf_[slot * 2 + 1] = src[i * 2 + 1];
        }
        head_.store(h + static_cast<uint32_t>(frames), std::memory_order_release);
        return frames;
    }

    // Consumer side (EQ thread for the input ring, audio callback for the output ring).
    size_t readable() const {
        const uint32_t h = head_.load(std::memory_order_acquire);
        const uint32_t t = tail_.load(std::memory_order_relaxed);
        return static_cast<size_t>(h - t);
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
    // Consumer-side discard of everything currently queued.
    void discard() {
        const uint32_t h = head_.load(std::memory_order_acquire);
        tail_.store(h, std::memory_order_release);
    }

private:
    float buf_[kCapacityFrames * 2];
    std::atomic<uint32_t> head_{0};
    std::atomic<uint32_t> tail_{0};
};

struct Command {
    enum Kind { SetTrack, SetNext, Play, Pause, Seek, Vocal } kind;
    Track* track = nullptr;
    int64_t value = 0;
};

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
    void test_bump_gen() { sh_->gen.fetch_add(1, std::memory_order_release); }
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
    };

    bool ensure_context_locked();
    int start_locked();
    void stop_locked();
    int send_locked(const Command& c);
    void apply(const Command& c);      // callback thread, or control thread while the device is stopped
    void publish(uint64_t applied_delta = 0);  // same threads as apply()
    void push_event(int type, int64_t arg, int64_t track_id);
    void decoder_main();
    void eq_main();
    void render_mixer(float* out, uint32_t frames);
    void housekeeping_locked();
    void housekeeping_locked_at(int64_t now);

    std::shared_ptr<Shared> sh_;
    const int32_t sample_rate_;
    const int32_t period_ms_;
    std::atomic<int64_t> track_ids_{0};

    std::mutex mu_;                    // control-side state
    ma_context ctx_{};
    bool ctx_inited_ = false;
    std::string selected_device_id_;
    ma_device dev_{};
    bool dev_inited_ = false;
    std::atomic<bool> running_{false};
    std::atomic<bool> stopping_{false};  // deliberate stop_locked: suppress "stopped" device notifications
    bool user_stopped_ = false;
    std::vector<std::shared_ptr<Track>> held_;
    int64_t idle_since_ms_ = 0;

    // Silent-callback watchdog (R2): remembers the last callback progress generation and reopens a frozen
    // output device with bounded backoff (protected by mu_).
    uint64_t wd_last_gen_ = 0;
    int64_t wd_last_progress_ms_ = 0;
    int wd_reopens_ = 0;
    int64_t wd_next_try_ms_ = 0;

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
    std::atomic<int64_t> underruns_{0};
    std::atomic<int64_t> soft_pauses_{0};
    std::atomic<int> pub_gmix_{0};
    std::atomic<bool> pub_silent_{true};
    std::atomic<uint64_t> events_dropped_{0};

    // Lock-free EQ pipeline (P8): the audio callback never takes a lock, allocates, runs an FFT or makes a
    // system call; the dedicated xcore-eq thread applies the pending FIR and runs the overlap-add blocks.
    std::unique_ptr<EqFrameRing> eq_in_ring_;
    std::unique_ptr<EqFrameRing> eq_out_ring_;
    std::atomic<bool> eq_enabled_{false};
    std::atomic<bool> eq_bypass_ready_{true};
    std::atomic<uint64_t> eq_reset_req_{0};
    std::atomic<int32_t> eq_latency_ms_{0};
    std::mutex eq_cfg_mu_;
    std::vector<float> eq_pending_taps_;
    int32_t eq_pending_sr_ = 48000;
    bool eq_pending_dirty_ = false;
    std::mutex eq_wait_mu_;
    std::condition_variable eq_cv_;
    std::thread eq_thread_;
    EqFir eq_fir_;
    uint64_t eq_reset_seen_ = 0;  // audio callback only
    bool eq_routed_ = false;      // audio callback only
    float render_tmp_[2 * 512];   // audio callback scratch, kChunk stereo frames

    std::thread dec_thread_;
    std::mutex dec_mu_;
    std::condition_variable dec_cv_;
    bool dec_wake_ = false;
    std::atomic<bool> quit_{false};
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    bool test_fake_device_ = false;
    int test_start_calls_ = 0;
#endif
};

}  // namespace xc
