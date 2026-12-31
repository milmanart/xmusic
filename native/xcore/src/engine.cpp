#include "engine.h"
#include "aac_mf_decoder.h"
#include "local_decoder.h"

#include <algorithm>
#include <chrono>
#include <cstdlib>
#include <cstring>
#include <map>
#include <new>
#include <stdexcept>
#if defined(_WIN32)
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <audioclient.h>
#endif
#if defined(__ANDROID__) || defined(__linux__)
#include <pthread.h>
#endif

#ifdef __ANDROID__
#include <android/log.h>
#include <dlfcn.h>
#include <time.h>
#define XLOG(...) __android_log_print(ANDROID_LOG_INFO, "xcore", __VA_ARGS__)
#else
#include <cstdio>
#define XLOG(...)                            \
    do {                                     \
        std::fprintf(stderr, "xcore: ");     \
        std::fprintf(stderr, __VA_ARGS__);   \
        std::fputc('\n', stderr);            \
    } while (0)
#endif

namespace xc {

namespace {
constexpr int64_t kLookahead = 60 * 48000;   // decode the original this far ahead of the playhead (§4.5)
constexpr int64_t kNextHead = 10 * 48000;    // gapless: first seconds of the next track
constexpr int kChunk = 512;                  // mixer works in sub-blocks of this many frames
constexpr int kEqBlock = EqFir::kBlock;      // FIR overlap-add block size (2048 stereo frames)
constexpr int64_t kIdleStopMs = 10000;       // close the output stream after this much silence
// The decode window reaches 60 s ahead, so an idle decoder can sleep long; feed/seek/track changes wake it at once.
constexpr int kIdleWaitMs = 250;
constexpr float kSeekFadeMs = 15.f;          // seek / track switch crossfade (§4.3)
constexpr float kStarveFadeMs = 30.f;        // smooth pause when data runs low
constexpr int64_t kStartAheadMs = 1500;      // start only with this much decoded ahead
constexpr int64_t kLowAheadMs = 500;         // below this while playing: smooth pause
constexpr int64_t kResumeAheadMs = 3000;     // ... and resume at this much
constexpr int64_t kInstOnMs = 1000;          // instrumental on when this much is ready (§4.4)
constexpr int64_t kInstOffMs = 300;          // back to the original below this
constexpr int64_t kInstBackMs = 2000;        // return to the instrumental only at this much
// Back to the PC's instrumental after it ran dry only at this much: the PC and the phone's NPU are two different
// separations, and flipping between them every few seconds is audible (owner's "two tracks", 08.12.2026).
constexpr int64_t kHostBackMs = 6000;
constexpr float kVocalRampMs = 1000.f;  // the vocal fades in and out over a second
constexpr int64_t kSilentWatchdogMs = 3000;  // frozen output callback while playing -> reopen device (R2)
constexpr int kMaxWatchdogReopens = 3;       // bounded reopen attempts before pausing with DEVICE_ERROR

int64_t now_ms() {
    return std::chrono::duration_cast<std::chrono::milliseconds>(std::chrono::steady_clock::now().time_since_epoch())
        .count();
}

// B2: the decoder thread polls the default output device (with auto-rerouting disabled) and owns serialized
// reopen under mu_. The single checked MtaThreadScope joins the process MTA (via linked ole32) so both the
// WASAPI device poller and AAC MFT sessions share one balanced apartment (H2).

bool test_no_device_enabled() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    static const bool enabled = [] {
        const char* v = std::getenv("XCORE_TEST_NO_DEVICE");
        return v != nullptr && *v != '\0' && std::strcmp(v, "0") != 0;
    }();
    return enabled;
#else
    return false;
#endif
}

void copy_cstr(char* dst, size_t cap, const char* src) {
    if (cap == 0) return;
    const size_t len = src ? std::strlen(src) : 0;
    size_t n = std::min(len, cap - 1);
    if (n < len) {
        // Do not split a multi-byte UTF-8 code point at the buffer edge: drop the partial trailing code point.
        size_t cut = n;
        while (cut > 0 && (static_cast<unsigned char>(src[cut]) & 0xC0) == 0x80) --cut;
        n = cut;
    }
    if (n > 0) std::memcpy(dst, src, n);
    dst[n] = '\0';
}

// Stable textual id for an enumerated miniaudio device id (P6.3).
std::string encode_device_id(ma_backend backend, const ma_device_id& id) {
    switch (backend) {
#ifdef _WIN32
        case ma_backend_wasapi: {
            char buf[512] = {0};
            const int n = WideCharToMultiByte(CP_UTF8, 0, id.wasapi, -1, buf, static_cast<int>(sizeof(buf)), nullptr,
                                              nullptr);
            if (n > 0) return std::string(buf, static_cast<size_t>(n - 1));
            return std::string();
        }
#endif
        case ma_backend_coreaudio: {
            char buf[257] = {0};
            std::memcpy(buf, id.coreaudio, 256);
            return std::string(buf);
        }
        default: {
            static const char kHex[] = "0123456789abcdef";
            const unsigned char* bytes = reinterpret_cast<const unsigned char*>(&id);
            std::string s;
            s.reserve(sizeof(ma_device_id) * 2);
            for (size_t i = 0; i < sizeof(ma_device_id); ++i) {
                s.push_back(kHex[bytes[i] >> 4]);
                s.push_back(kHex[bytes[i] & 0x0F]);
            }
            return s;
        }
    }
}

std::string device_id_for(const ma_device_id& id, ma_backend backend) {
    std::string s = encode_device_id(backend, id);
    if (s.size() > XC_DEVICE_ID_MAX - 1) s.resize(XC_DEVICE_ID_MAX - 1);
    return s;
}

void data_cb(ma_device* d, void* out, const void*, ma_uint32 n) {
    static_cast<Engine*>(d->pUserData)->render(static_cast<float*>(out), n);
}

void notif_cb(const ma_device_notification* n) {
    static_cast<Engine*>(n->pDevice->pUserData)->on_notification(n);
}
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
std::atomic<int> g_test_fail_worker_thread{0};
std::atomic<bool> g_test_hk_gate_armed{false};
std::atomic<bool> g_test_hk_gate_entered{false};
std::atomic<bool> g_test_hk_gate_release{true};
std::atomic<bool> g_test_handoff_gate_armed{false};
std::atomic<bool> g_test_handoff_gate_entered{false};
std::atomic<bool> g_test_handoff_gate_release{true};
std::atomic<int> g_test_fail_handoff_node_alloc{0};
std::atomic<int> g_test_handoff_node_alloc_failures{0};
bool test_take_handoff_alloc_failure() {
    int n = g_test_fail_handoff_node_alloc.load(std::memory_order_acquire);
    while (n > 0) {
        if (g_test_fail_handoff_node_alloc.compare_exchange_weak(n, n - 1, std::memory_order_acq_rel,
                                                                 std::memory_order_acquire)) {
            g_test_handoff_node_alloc_failures.fetch_add(1, std::memory_order_acq_rel);
            return true;
        }
    }
    return false;
}
#endif
}  // namespace

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
void engine_test_fail_thread_create(int ordinal) {
    g_test_fail_worker_thread.store(ordinal, std::memory_order_release);
}
void engine_test_fail_handoff_node_alloc(int count) {
    if (count < 0) count = 0;
    g_test_fail_handoff_node_alloc.store(count, std::memory_order_release);
}
void engine_test_reset_handoff_node_alloc_failures() {
    g_test_handoff_node_alloc_failures.store(0, std::memory_order_release);
}
int engine_test_handoff_node_alloc_failures() {
    return g_test_handoff_node_alloc_failures.load(std::memory_order_acquire);
}
#endif

uint64_t engine_abi_signature() {
    return (static_cast<uint64_t>(XCORE_ENGINE_ABI_VERSION) << 56) ^
           (static_cast<uint64_t>(sizeof(Engine)) & 0x00FFFFFFFFFFFFFFull);
}

int32_t wasapi_base_latency_ms(bool have_stream_latency, int64_t stream_latency_hns, uint32_t period_frames,
                               uint32_t sample_rate, uint32_t periods) {
    if (sample_rate == 0) sample_rate = 48000;
    const int64_t period_ms = static_cast<int64_t>(period_frames) * 1000LL / static_cast<int64_t>(sample_rate);
    int64_t base = 0;
    if (have_stream_latency && stream_latency_hns > 0) {
        // W1-A §3.2: GetStreamLatency reports the device's reported stream latency; the caller's buffer adds one
        // internal period on top of it.
        base = stream_latency_hns / 10000LL + period_ms;
    }
    if (base == 0) {
        base = period_ms * static_cast<int64_t>(std::max<uint32_t>(1u, periods));
    }
    return static_cast<int32_t>(std::clamp<int64_t>(base, 0, 2000));
}

Engine::Engine(int32_t sample_rate, int32_t period_ms)
    : sh_(std::make_shared<Shared>()), sample_rate_(sample_rate > 0 ? sample_rate : 48000), period_ms_(period_ms) {
    eq_in_ring_ = std::make_unique<EqFrameRing>();
    eq_out_ring_ = std::make_unique<EqFrameRing>();
    static_assert(sizeof(render_tmp_) >= static_cast<size_t>(kChunk) * 2 * sizeof(float), "render scratch too small");
    sh_->set_wake([this] {
        {
            std::lock_guard<std::mutex> lk(dec_mu_);
            dec_wake_seq_.fetch_add(1, std::memory_order_release);
        }
        dec_cv_.notify_all();
    });
    int thread_ordinal = 0;
    auto spawn = [&](std::thread& th, std::function<void()> fn) {
        ++thread_ordinal;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        if (g_test_fail_worker_thread.load(std::memory_order_acquire) == thread_ordinal) {
            g_test_fail_worker_thread.store(0, std::memory_order_release);
            throw std::runtime_error("injected worker thread creation failure");
        }
#endif
        th = std::thread(std::move(fn));
    };
    try {
        spawn(dec_thread_, [this] { decoder_main(); });
        spawn(next_dec_thread_, [this] { decoder_main_worker(true); });
        spawn(eq_thread_, [this] { eq_main(); });
        spawn(cleanup_thread_, [this] { cleanup_main(); });
    } catch (...) {
        // Roll back already-started joinable workers before rethrowing through xc_engine_create().
        sh_->cancel.store(true, std::memory_order_release);
        quit_.store(true, std::memory_order_release);
        {
            std::lock_guard<std::mutex> lk(dec_mu_);
            dec_wake_seq_.fetch_add(1, std::memory_order_release);
        }
        dec_cv_.notify_all();
        {
            std::lock_guard<std::mutex> lk(eq_wait_mu_);
        }
        eq_cv_.notify_all();
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        {
            std::lock_guard<std::mutex> gl(test_eq_block_mu_);
            test_eq_block_mode_.store(0, std::memory_order_release);
        }
        test_eq_block_cv_.notify_all();
        {
            std::lock_guard<std::mutex> gl(test_gate_mu_);
            test_gate_armed_ = false;
            test_gate_open_ = true;
        }
        test_gate_cv_.notify_all();
        {
            std::lock_guard<std::mutex> gl(test_mixer_gate_mu_);
            test_mixer_gate_armed_ = false;
            test_mixer_gate_open_ = true;
        }
        test_mixer_gate_cv_.notify_all();
#endif
        if (dec_thread_.joinable()) dec_thread_.join();
        if (next_dec_thread_.joinable()) next_dec_thread_.join();
        if (eq_thread_.joinable()) eq_thread_.join();
        {
            std::lock_guard<std::mutex> lk(cleanup_mu_);
            cleanup_stop_ = true;
        }
        cleanup_cv_.notify_all();
        if (cleanup_thread_.joinable()) cleanup_thread_.join();
        sh_->set_wake(nullptr);
        throw;
    }
}

void Engine::cleanup_main() {
    for (;;) {
        CleanupNode* list = nullptr;
        std::shared_ptr<Track> parked[kHandoffParkedSlots];
        bool any_parked = false;
        {
            std::unique_lock<std::mutex> lk(cleanup_mu_);
            cleanup_cv_.wait(lk, [this] {
                if (cleanup_stop_ || cleanup_head_ != nullptr) return true;
                for (const auto& p : handoff_parked_) {
                    if (p) return true;
                }
                return false;
            });
            list = cleanup_head_;
            cleanup_head_ = cleanup_tail_ = nullptr;
            // Reclaim any emergency handoff slots so the preallocated storage is reusable for more than
            // kHandoffParkedSlots failures over the engine lifetime. Moving shared_ptr values is allocation-free;
            // the references are dropped below on the cleanup worker, never on a decoder worker.
            for (size_t i = 0; i < kHandoffParkedSlots; ++i) {
                if (handoff_parked_[i]) {
                    parked[i] = std::move(handoff_parked_[i]);
                    any_parked = true;
                }
            }
            if (!list && !any_parked && cleanup_stop_) {
                cleanup_cv_.notify_all();
                break;
            }
            cleanup_busy_ = true;
        }
        while (list != nullptr) {
            CleanupNode* next = list->next;
            std::shared_ptr<Track> track = std::move(list->track);
            delete list;
            track.reset();  // potentially blocking Track/join work stays on the cleanup worker
            list = next;
        }
        for (auto& track : parked) track.reset();
        {
            std::lock_guard<std::mutex> lk(cleanup_mu_);
            cleanup_busy_ = false;
        }
        cleanup_cv_.notify_all();
    }
}

void Engine::enqueue_cleanup_node(CleanupNode* node) noexcept {
    if (!node) return;
    {
        std::lock_guard<std::mutex> lk(cleanup_mu_);
        node->next = nullptr;
        if (cleanup_tail_) cleanup_tail_->next = node;
        else cleanup_head_ = node;
        cleanup_tail_ = node;
    }
    cleanup_cv_.notify_one();
}

bool Engine::defer_track_release(std::shared_ptr<Track>&& sp) noexcept {
    if (!sp) return true;
    CleanupNode* node = new (std::nothrow) CleanupNode();
    if (!node) return false;
    node->track = std::move(sp);
    enqueue_cleanup_node(node);
    return true;
}

void Engine::lock_slot_transition_locked() {
    for (int spin = 0;; ++spin) {
        bool expected = false;
        if (slot_transition_.compare_exchange_weak(expected, true, std::memory_order_acq_rel,
                                                   std::memory_order_acquire)) {
            return;
        }
        if (spin < 64) std::this_thread::yield();
        else std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
}

void Engine::unlock_slot_transition_locked() {
    slot_transition_.store(false, std::memory_order_release);
}

bool Engine::acquire_slot_transition_callback() {
    // The audio callback must never block on a control-side lock: bounded spin, then defer the slot
    // transition to a later callback/command.
    for (int spin = 0; spin < 64; ++spin) {
        bool expected = false;
        if (slot_transition_.compare_exchange_weak(expected, true, std::memory_order_acq_rel,
                                                   std::memory_order_acquire)) {
            return true;
        }
        std::this_thread::yield();
    }
    return false;
}

void Engine::release_slot_transition_callback() {
    slot_transition_.store(false, std::memory_order_release);
}

Engine::~Engine() {
    sh_->cancel.store(true, std::memory_order_release);  // abort local seeks/reads at the next bounded read
    sh_->set_wake(nullptr);
    quit_.store(true, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lk(dec_mu_);
        dec_wake_seq_.fetch_add(1, std::memory_order_release);
    }
    dec_cv_.notify_all();
    {
        std::lock_guard<std::mutex> lk(eq_wait_mu_);
    }
    eq_cv_.notify_all();
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    {
        std::lock_guard<std::mutex> gl(test_eq_block_mu_);
        test_eq_block_mode_.store(0, std::memory_order_release);
    }
    test_eq_block_cv_.notify_all();
    {
        std::lock_guard<std::mutex> gl(test_gate_mu_);
        test_gate_armed_ = false;
        test_gate_open_ = true;
    }
    test_gate_cv_.notify_all();
    {
        std::lock_guard<std::mutex> gl(test_mixer_gate_mu_);
        test_mixer_gate_armed_ = false;
        test_mixer_gate_open_ = true;
    }
    test_mixer_gate_cv_.notify_all();
    g_test_handoff_gate_armed.store(false, std::memory_order_release);
    g_test_handoff_gate_entered.store(false, std::memory_order_release);
    g_test_handoff_gate_release.store(true, std::memory_order_release);
#endif
    if (dec_thread_.joinable()) dec_thread_.join();
    if (next_dec_thread_.joinable()) next_dec_thread_.join();
    if (eq_thread_.joinable()) eq_thread_.join();
    std::vector<std::shared_ptr<Track>> drop_held;
    {
        std::lock_guard<std::mutex> lk(mu_);
        stop_locked();
        tap_active_.store(nullptr, std::memory_order_release);
        drop_held.swap(held_);
        sh_->retirer.set_callback_idle(true);
        sh_->callback_idle.store(true, std::memory_order_release);
        // Retirer lambdas route any retired Track reference to the cleanup queue (never dropping the final
        // reference on a decoder worker); allocation-free final drain must run all pending callbacks even
        // if an allocating collector failed, so no grace node/track can be stranded before cleanup stops.
        sh_->retirer.drain_all();
    }
    {
        std::lock_guard<std::mutex> lk(cleanup_mu_);
        cleanup_stop_ = true;
    }
    cleanup_cv_.notify_all();
    if (cleanup_thread_.joinable()) cleanup_thread_.join();
    // Destroy any remaining parked handoff fallbacks and tracks (which join their cancellable preparation
    // workers) on the control thread, outside the control mutex; the cleanup worker already drained them.
    {
        std::lock_guard<std::mutex> lk(cleanup_mu_);
        for (auto& parked : handoff_parked_) parked.reset();
    }
    drop_held.clear();
    if (ctx_inited_) {
        ma_context_uninit(&ctx_);
        ctx_inited_ = false;
    }
}

bool Engine::ensure_context_locked() {
    if (ctx_inited_) return true;
    const ma_result r = ma_context_init(nullptr, 0, nullptr, &ctx_);
    if (r != MA_SUCCESS) {
        XLOG("ma_context_init failed: %d", r);
        return false;
    }
    ctx_inited_ = true;
    return true;
}

void Engine::compute_latency_base_locked() {
#if defined(_WIN32)
    int32_t base = -1;
    if (dev_inited_ && dev_.pContext && dev_.pContext->backend == ma_backend_wasapi &&
        dev_.wasapi.pAudioClientPlayback) {
        IAudioClient* client = reinterpret_cast<IAudioClient*>(dev_.wasapi.pAudioClientPlayback);
        REFERENCE_TIME hns = 0;
        const HRESULT hr = client->GetStreamLatency(&hns);
        const bool have = SUCCEEDED(hr) && hns > 0;
        const uint32_t sr = dev_.playback.internalSampleRate ? dev_.playback.internalSampleRate
                                                             : static_cast<uint32_t>(sample_rate_);
        base = wasapi_base_latency_ms(have, static_cast<int64_t>(hns), dev_.playback.internalPeriodSizeInFrames, sr,
                                      dev_.playback.internalPeriods);
    }
    latency_base_ms_.store(base, std::memory_order_release);
#else
    latency_base_ms_.store(-1, std::memory_order_release);
#endif
}

void Engine::watchdog_reset_locked() {
    wd_last_gen_ = sh_->gen.load(std::memory_order_acquire);
    wd_last_progress_ms_ = 0;
    wd_reopens_ = 0;
    wd_next_try_ms_ = 0;
}

void Engine::terminal_pause_locked(int err) {
    // The output device is already stopped (exclusive cb_/event ownership): publish the terminal pause and exactly
    // one DEVICE_ERROR event.
    cb_.state = XC_PAUSED;
    cb_.fade = 0.f;
    cb_.fade_target = 0.f;
    cb_.starving = false;
    watchdog_reset_locked();
    publish();
    push_event(XC_EV_DEVICE_ERROR, err, pub_track_id_.load());
}

int Engine::start() {
    std::lock_guard<std::mutex> lk(mu_);
    user_stopped_ = false;
    watchdog_reset_locked();
    return start_locked();
}

int Engine::start_locked() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    // Test-only hooks: unit tests set XCORE_TEST_NO_DEVICE so play() keeps commands on the control path and
    // render() is driven deterministically by hand instead of racing a real output-device callback. The watchdog
    // tests additionally install a fake running device that survives stop/start without touching miniaudio.
    if (test_fake_device_) {
        if (running_.load() && dev_inited_) return XC_OK;
        test_start_attempts_.fetch_add(1, std::memory_order_acq_rel);
        if (test_fail_starts_ > 0) {
            --test_fail_starts_;
            running_.store(false, std::memory_order_release);
            latency_base_ms_.store(-1, std::memory_order_release);
            return XC_ERR_DEVICE;
        }
        if (!selected_device_id_.empty()) {
            const bool found = std::find(test_fake_devices_.begin(), test_fake_devices_.end(), selected_device_id_) !=
                               test_fake_devices_.end();
            effective_device_id_ = found ? selected_device_id_ : std::string();
            device_fallback_ = !found;
            if (!found) XLOG("selected output device not found, falling back to the system default");
        } else {
            effective_device_id_.clear();
            device_fallback_ = false;
        }
        running_.store(true, std::memory_order_release);
        dev_inited_ = true;
        sh_->retirer.set_callback_idle(false);
        sh_->callback_idle.store(false, std::memory_order_release);
        idle_since_ms_ = 0;
        latency_base_ms_.store(test_fake_latency_base_ms_, std::memory_order_release);
        ++test_start_calls_;
        return XC_OK;
    }
    if (test_no_device_enabled()) return XC_OK;
#endif
    // A stream the system took away (alarm, call) leaves running_ set while nothing renders: the command ring then
    // never drains and the app stays silent for good, so such a device has to be reopened.
    if (running_.load() && dev_inited_ && !ma_device_is_started(&dev_)) stop_locked();
    if (running_.load()) return XC_OK;
    if (!dev_inited_) {
        if (!ensure_context_locked()) return XC_ERR_DEVICE;
        ma_device_config cfg = ma_device_config_init(ma_device_type_playback);
        cfg.playback.format = ma_format_f32;
        cfg.playback.channels = 2;
        cfg.sampleRate = static_cast<ma_uint32>(sample_rate_);
        cfg.dataCallback = data_cb;
        cfg.notificationCallback = notif_cb;
        cfg.pUserData = this;
        if (period_ms_ > 0) cfg.periodSizeInMilliseconds = static_cast<ma_uint32>(period_ms_);
        cfg.performanceProfile = ma_performance_profile_conservative;
        cfg.aaudio.usage = ma_aaudio_usage_media;
        cfg.aaudio.contentType = ma_aaudio_content_type_music;
        // B2: backend auto-rerouting rewrites dev_.wasapi/period fields from miniaudio's notification thread outside
        // mu_. Own the lifecycle instead: disable it, reopen only through the serialized stop/start path under mu_,
        // and measure/cache device latency at open on this owning thread.
        cfg.wasapi.noAutoStreamRouting = MA_TRUE;
        ma_device_id chosen_id{};
        const ma_device_id* chosen = nullptr;
        bool explicit_found = false;
        std::string default_id;
        ma_device_info* playback = nullptr;
        ma_uint32 count = 0;
        if (ma_context_get_devices(&ctx_, &playback, &count, nullptr, nullptr) == MA_SUCCESS) {
            for (ma_uint32 i = 0; i < count; ++i) {
                if (playback[i].isDefault) default_id = device_id_for(playback[i].id, ctx_.backend);
                if (!selected_device_id_.empty() &&
                    device_id_for(playback[i].id, ctx_.backend) == selected_device_id_) {
                    chosen_id = playback[i].id;
                    chosen = &chosen_id;
                    explicit_found = true;
                }
            }
        }
        if (!selected_device_id_.empty() && !chosen) {
            XLOG("selected output device not found, falling back to the system default");
        }
        cfg.playback.pDeviceID = chosen;
        ma_result r = ma_device_init(&ctx_, &cfg, &dev_);
        if (r != MA_SUCCESS) {
            XLOG("ma_device_init failed: %d", r);
            latency_base_ms_.store(-1, std::memory_order_release);
            return XC_ERR_DEVICE;
        }
        dev_inited_ = true;
        effective_device_id_ = explicit_found ? selected_device_id_ : std::string();
        device_fallback_ = !selected_device_id_.empty() && !explicit_found;
        opened_default_id_ = default_id;
        XLOG("device: %s, %u Hz, period %u frames", dev_.playback.name, dev_.playback.internalSampleRate,
             dev_.playback.internalPeriodSizeInFrames);
        compute_latency_base_locked();
    }
    sh_->retirer.set_callback_idle(false);
    sh_->callback_idle.store(false, std::memory_order_release);
    running_.store(true);
    ma_result r = ma_device_start(&dev_);
    if (r != MA_SUCCESS) {
        running_.store(false);
        sh_->retirer.set_callback_idle(true);
        sh_->callback_idle.store(true, std::memory_order_release);
        latency_base_ms_.store(-1, std::memory_order_release);
        XLOG("ma_device_start failed: %d", r);
        // A failed start leaves the device unusable: drop it so the next attempt opens a fresh one.
        ma_device_uninit(&dev_);
        dev_inited_ = false;
        effective_device_id_.clear();
        device_fallback_ = false;
        return XC_ERR_DEVICE;
    }
    idle_since_ms_ = 0;
    return XC_OK;
}

int Engine::stop() {
    std::lock_guard<std::mutex> lk(mu_);
    user_stopped_ = true;
    stop_locked();
    return XC_OK;
}

void Engine::stop_locked() {
    // miniaudio may deliver the stopped notification during ma_device_uninit(); remember that this stop was
    // deliberate so on_notification does not report a hardware failure for a normal pause/idle shutdown.
    stopping_.store(true, std::memory_order_release);
    latency_base_ms_.store(-1, std::memory_order_release);
    latency_ms_.store(-1, std::memory_order_release);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    if (test_fake_device_) {
        // Fake device: emulate ma_device_uninit() waiting for an in-flight callback to return before the control
        // thread takes exclusive ownership of cb_ and the event rings.
        if (test_render_inflight_.load(std::memory_order_acquire) > 0) {
            test_fake_stop_waiting_.fetch_add(1, std::memory_order_acq_rel);
            while (test_render_inflight_.load(std::memory_order_acquire) > 0) {
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
            test_fake_stop_waiting_.fetch_sub(1, std::memory_order_acq_rel);
        }
        running_.store(false, std::memory_order_release);
        dev_inited_ = false;
        stopping_.store(false, std::memory_order_release);
        sh_->retirer.set_callback_idle(true);
        sh_->callback_idle.store(true, std::memory_order_release);
        effective_device_id_.clear();
        device_fallback_ = false;
        return;
    }
#endif
    if (dev_inited_) {
        ma_device_uninit(&dev_);  // stops the device and waits for the callback to return
        dev_inited_ = false;
    }
    running_.store(false, std::memory_order_release);
    stopping_.store(false, std::memory_order_release);
    effective_device_id_.clear();
    device_fallback_ = false;
    cb_.xf_left = 0;
    cb_.xf_track = nullptr;
    sh_->retirer.set_callback_idle(true);
    sh_->callback_idle.store(true, std::memory_order_release);
    // The callback is gone: commands still queued are applied here.
    Command c;
    uint64_t n = 0;
    while (cmds_.pop(&c)) {
        apply_blocking(c);
        ++n;
    }
    cb_.fade = cb_.state == XC_PLAYING ? cb_.fade : 0.f;
    publish(n);
}

int Engine::send_locked(const Command& c) {
    cmd_pushed_.fetch_add(1);
    if (running_.load()) {
        const int64_t deadline = now_ms() + 250;
        for (int spin = 0; !cmds_.push(c); ++spin) {
            if (!ma_device_is_started(&dev_) || now_ms() >= deadline) {
                XLOG("send_locked: command ring stalled, stopping output device");
                stop_locked();
                apply_blocking(c);
                publish(1);
                if (cb_.state == XC_PLAYING) {
                    const int r = start_locked();
                    if (r != XC_OK) {
                        // Device is stopped here: exclusive ownership of cb_ and the event queue.
                        terminal_pause_locked(r);
                        return r;
                    }
                }
                return XC_OK;
            }
            if (spin < 32) std::this_thread::yield();
            else std::this_thread::sleep_for(std::chrono::milliseconds(1));
        }
        return XC_OK;
    } else {
        apply_blocking(c);
        publish(1);
        return XC_OK;
    }
}

int Engine::set_track(const std::shared_ptr<Track>& t, int64_t start_sample) {
    std::lock_guard<std::mutex> lk(mu_);
    if (t && !t->belongs_to(sh_)) return XC_ERR_ARG;  // reject foreign-engine tracks (M4)
    const uint64_t seq = next_cmd_seq_locked();
    uint64_t expected = 0;
    {
        lock_slot_transition_locked();
        struct SlotUnlock {
            Engine* e;
            ~SlotUnlock() { e->unlock_slot_transition_locked(); }
        } slot_unlock{this};
        for (auto& h : held_) {
            if (h.get() != t.get() && h->op_role() == kRoleCurrent) h->ctrl_clear_role(kRoleCurrent, seq);
        }
        if (t) {
            if (std::find(held_.begin(), held_.end(), t) == held_.end()) held_.push_back(t);
            expected = t->ctrl_set_role_position_and_bump(kRoleCurrent, std::max<int64_t>(0, start_sample), seq);
        }
    }
    Command c{Command::SetTrack, t.get(), start_sample, seq, expected};
    const int r = send_locked(c);
    sh_->wake();
    return r;
}

int Engine::set_next(const std::shared_ptr<Track>& t) {
    std::lock_guard<std::mutex> lk(mu_);
    if (t && !t->belongs_to(sh_)) return XC_ERR_ARG;  // reject foreign-engine tracks (M4)
    const uint64_t seq = next_cmd_seq_locked();
    uint64_t expected = 0;
    {
        lock_slot_transition_locked();
        struct SlotUnlock {
            Engine* e;
            ~SlotUnlock() { e->unlock_slot_transition_locked(); }
        } slot_unlock{this};
        for (auto& h : held_) {
            if (h.get() != t.get() && h->op_role() == kRoleNext) h->ctrl_clear_role(kRoleNext, seq);
        }
        if (t) {
            if (std::find(held_.begin(), held_.end(), t) == held_.end()) held_.push_back(t);
            if (t->op_role() != kRoleCurrent) {
                expected = t->ctrl_set_role_position_and_bump(kRoleNext, 0, seq);
            } else {
                // Current/next alias: cancellation-only snapshot invalidation; a pending seek and its
                // ownership stay intact, and the assignment identity of the current slot is unchanged.
                t->ctrl_bump_op_generation();
            }
        }
    }
    Command c{Command::SetNext, t.get(), 0, seq, expected};
    const int r = send_locked(c);
    sh_->wake();
    return r;
}

int Engine::play(int32_t fade_ms) {
    std::lock_guard<std::mutex> lk(mu_);
    user_stopped_ = false;
    // Explicit user retry: a watchdog terminal pause leaves the device closed; play() reopens a fresh device and
    // restores the full reopen budget.
    watchdog_reset_locked();
    int r = start_locked();
    if (r != XC_OK) r = start_locked();  // one more try on a freshly opened device
    if (r != XC_OK) {
        // Surface the failure as an engine event too, not only as the JNI return code.
        push_event(XC_EV_DEVICE_ERROR, r, pub_track_id_.load());
        return r;
    }
    Command c{Command::Play, nullptr, fade_ms, next_cmd_seq_locked()};
    return send_locked(c);
}

int Engine::pause(int32_t fade_ms) {
    std::lock_guard<std::mutex> lk(mu_);
    watchdog_reset_locked();
    Command c{Command::Pause, nullptr, fade_ms, next_cmd_seq_locked()};
    return send_locked(c);
}

int Engine::seek(int64_t sample) {
    std::lock_guard<std::mutex> lk(mu_);
    // The current-slot seek has one owner: serialize role discovery and seek-token publication with
    // slot transitions (set_track/set_next and callback promotion) so a promotion cannot move
    // kRoleCurrent between visiting held_ entries and lose the queued seek.
    const uint64_t seq = next_cmd_seq_locked();
    uint64_t expected = 0;
    bool routed = false;
    {
        lock_slot_transition_locked();
        struct SlotUnlock {
            Engine* e;
            ~SlotUnlock() { e->unlock_slot_transition_locked(); }
        } slot_unlock{this};
        for (int attempt = 0; attempt < 64 && !routed; ++attempt) {
            bool saw_current = false;
            for (auto& t : held_) {
                const int r = t->op_role();
                if (r == kRoleCurrent) {
                    saw_current = true;
                    if (!routed) {
                        bool published = false;
                        const uint64_t token =
                            t->ctrl_request_seek_current(std::max<int64_t>(0, sample), seq, &published);
                        if (published) {
                            expected = token;
                            routed = true;
                        }
                    }
                } else if (r == kRoleNext) {
                    // Current seek invalidates in-flight next-slot work without superseding its assignment.
                    t->ctrl_bump_op_generation();
                }
            }
            if (!routed) {
                if (saw_current) {
                    std::this_thread::yield();
                    continue;
                }
                break;
            }
        }
    }
    Command c{Command::Seek, nullptr, sample, seq, expected};
    const int r = send_locked(c);
    sh_->wake();
    return r;
}

void Engine::set_vocal_off(bool on) {
    std::lock_guard<std::mutex> lk(mu_);
    Command c{Command::Vocal, nullptr, on ? 1 : 0, next_cmd_seq_locked()};
    send_locked(c);
}

bool Engine::apply(const Command& c, bool callback_context) {
    auto step = [this](float ms) { return ms <= 0.f ? 1.f : 1.f / (ms * static_cast<float>(sample_rate_) / 1000.f); };
    const int64_t xf_frames = static_cast<int64_t>(kSeekFadeMs) * sample_rate_ / 1000;
    const int64_t start_ahead = kStartAheadMs * sample_rate_ / 1000;
    // An audible position is faded out over 15 ms (never cut) when the playhead jumps elsewhere. A
    // promoted slot that has not rendered audio yet has no audible position at cursor zero: suppress its
    // outgoing tail for every tail decision (seek/clear/replacement), independent of command sequence.
    auto tail_out = [&](Track* from) {
        const bool audible = cb_.state == XC_PLAYING && cb_.fade > 0.f && !cb_.waiting;
        if (audible && from && !cb_.promoted_unplayed) {
            cb_.xf_track = from;
            cb_.xf_from = cb_.cursor;
            cb_.xf_len = xf_frames;
            cb_.xf_left = static_cast<int64_t>(xf_frames * cb_.fade);
            cb_.xf_gain = cb_.fade;
            if (cb_.xf_left <= 0) cb_.xf_track = nullptr;
        } else {
            cb_.xf_left = 0;
            cb_.xf_track = nullptr;
        }
        return audible;
    };
    switch (c.kind) {
        case Command::SetTrack: {
            // The control side already cleared the old slot's role under this command's identity; the
            // callback only validates/commits the target assignment. A bounded-CAS Retry leaves CbState
            // untouched so the command stays at the ring front and is retried by the next callback.
            int64_t assigned = std::max<int64_t>(0, c.value);
            if (c.track) {
                const TrackOpResult r =
                    c.track->cb_assign_current(c.seq, c.expected_token, assigned, &assigned);
                if (r == TrackOpResult::Retry) return false;
                if (r == TrackOpResult::Skipped && c.track->op_role() != kRoleCurrent) {
                    // A newer control assignment/clear superseded this track before its command ran. Preserve
                    // ordered structural slot transitions: never leave a stale cb_.cur whose token no longer
                    // owns kRoleCurrent (otherwise a later SetNext alias check would discard a real next slot).
                    if (cb_.next == c.track) cb_.next = nullptr;
                    if (cb_.cur && cb_.cur->op_role() != kRoleCurrent) cb_.cur = nullptr;
                    return true;
                }
                // If Skipped while the track still owns kRoleCurrent, a newer seek superseded only the
                // assigned position; cb_assign_current returned the packed token's authoritative position
                // and we still establish the current slot/role for the final assignment.
            }
            eq_reset_req_.fetch_add(1, std::memory_order_release);
            tail_out(cb_.cur);
            if (cb_.next == c.track) cb_.next = nullptr;
            cb_.cur = c.track;
            cb_.g = 0.f;
            cb_.g_on = false;
            cb_.inst_dropped = false;
            cb_.host_on = false;
            cb_.host_mix = 0.f;
            cb_.primed = false;
            cb_.starving = false;
            cb_.promoted_unplayed = false;
            if (!c.track) {
                cb_.cursor = std::max<int64_t>(0, c.value);
                cb_.state = XC_STOPPED;
                cb_.fade = cb_.fade_target = 0.f;
                cb_.waiting = false;
                return true;
            }
            cb_.cursor = assigned;
            if (cb_.state == XC_STOPPED || cb_.state == XC_ENDED) cb_.state = XC_PAUSED;
            // Start rule: sound begins only with >= 1.5 s decoded ahead, then a 15 ms fade-in.
            cb_.waiting = true;
            cb_.wait_need = start_ahead;
            cb_.resume_fade_ms = kSeekFadeMs;
            cb_.fade = 0.f;
            cb_.fade_target = 0.f;
            return true;
        }
        case Command::SetNext: {
            // Old next-slot roles were cleared at control publication time with this command's identity.
            if (!c.track) {
                cb_.next = nullptr;
                return true;
            }
            if (cb_.cur && c.track == cb_.cur && cb_.cur->op_role() == kRoleCurrent) {
                // Explicit current/next aliasing: never let the current track also occupy the next slot
                // (gapless promotion would promote and then detach the same object). Only a track that still
                // structurally owns kRoleCurrent is an alias; stale cb_.cur pointers must not discard a
                // legitimate queued next assignment.
                cb_.next = nullptr;
                return true;
            }
            const TrackOpResult r =
                c.track->cb_set_role_position(kRoleNext, 0, c.seq, c.expected_token);
            if (r == TrackOpResult::Retry) return false;
            if (c.track->op_role() == kRoleNext) {
                cb_.next = c.track;
            } else {
                if (cb_.next && cb_.next->op_role() != kRoleNext) cb_.next = nullptr;
            }
            return true;
        }
        case Command::Play:
            if (!cb_.cur) return true;
            cb_.state = XC_PLAYING;
            cb_.fade_target = cb_.waiting ? 0.f : 1.f;
            cb_.fade_step = step(static_cast<float>(c.value));
            if (c.value <= 0 && !cb_.waiting) cb_.fade = 1.f;
            return true;
        case Command::Pause:
            if (cb_.state != XC_PLAYING) return true;
            cb_.state = XC_PAUSED;
            cb_.starving = false;
            cb_.fade_target = 0.f;
            cb_.fade_step = step(static_cast<float>(c.value));
            if (c.value <= 0) cb_.fade = 0.f;
            return true;
        case Command::Seek: {
            if (!cb_.cur) return true;
            int64_t target = 0;
            const TrackOpResult sr = cb_.cur->cb_apply_seek(c.seq, c.expected_token,
                                                            std::max<int64_t>(0, c.value), &target);
            if (sr == TrackOpResult::Retry) return false;
            if (sr == TrackOpResult::Skipped) return true;  // a newer control request owns the token
            eq_reset_req_.fetch_add(1, std::memory_order_release);
            const int64_t end = cb_.cur->end_samples.load(std::memory_order_acquire);
            const bool audible = tail_out(cb_.cur);
            cb_.cursor = target;
            if (cb_.state == XC_ENDED) cb_.state = XC_PAUSED;
            cb_.primed = false;
            cb_.starving = false;
            cb_.g = 0.f;
            cb_.g_on = false;
            cb_.host_on = false;
            cb_.host_mix = 0.f;
            const int64_t need = std::min(start_ahead, std::max<int64_t>(0, end - target));
            const bool ready_ahead =
                callback_context ? (cb_.cur->orig.ready_run(target, need) >= need)
                                 : (cb_.cur->orig.ready_run_locked(target, need) >= need);
            if (audible && ready_ahead) {
                // Into decoded audio: instant, a 15 ms crossfade from the old position.
                cb_.waiting = false;
            } else {
                // Into missing audio: fade the old position out, wait for 1.5 s ahead, fade in.
                cb_.waiting = true;
                cb_.wait_need = start_ahead;
                cb_.resume_fade_ms = kSeekFadeMs;
                cb_.fade = 0.f;
                cb_.fade_target = 0.f;
            }
            return true;
        }
        case Command::Vocal:
            cb_.vocal = c.value != 0;
            cb_.inst_dropped = false;
            return true;
    }
    return true;
}

void Engine::apply_blocking(const Command& c) {
    while (!apply(c, false)) {
        std::this_thread::yield();
    }
}

void Engine::publish(uint64_t applied_delta) {
    pub_seq_.fetch_add(1, std::memory_order_acq_rel);  // odd: update in progress
    pub_state_.store(cb_.state, std::memory_order_relaxed);
    pub_buffering_.store(cb_.buffering ? 1 : 0, std::memory_order_relaxed);
    pub_cursor_.store(cb_.cursor, std::memory_order_relaxed);
    pub_track_id_.store(cb_.cur ? cb_.cur->id : 0, std::memory_order_relaxed);
    pub_cur_.store(cb_.cur, std::memory_order_release);
    pub_next_.store(cb_.next, std::memory_order_release);
    pub_xf_.store(cb_.xf_left > 0 ? cb_.xf_track : nullptr, std::memory_order_release);
    pub_gmix_.store(static_cast<int>(cb_.g * 1000.f + 0.5f), std::memory_order_relaxed);
    pub_silent_.store(!(cb_.cur && (cb_.state == XC_PLAYING || cb_.fade > 0.f || cb_.xf_left > 0)),
                      std::memory_order_relaxed);
    if (applied_delta > 0) cmd_applied_.fetch_add(applied_delta, std::memory_order_release);
    pub_seq_.fetch_add(1, std::memory_order_release);  // even: snapshot consistent
}

void Engine::push_event(int type, int64_t arg, int64_t track_id) {
    xc_event e;
    e.type = type;
    e.arg = arg;
    e.track_id = track_id;
    if (!cb_events_.push(e)) {  // dropped if the app stopped polling (status still has the truth)
        events_dropped_.fetch_add(1, std::memory_order_relaxed);
    }
}

void Engine::tap_start(int64_t frames) {
    std::lock_guard<std::mutex> tl(tap_mu_);
    // Detach the old capture first. It stays alive in tap_captures_ (released only when the engine is
    // destroyed after the device is stopped), while the callback may still finish writing to it.
    tap_active_.store(nullptr, std::memory_order_release);
    if (frames <= 0 || frames > (1LL << 26)) return;
    auto capture = std::make_unique<TapCapture>(frames);
    TapCapture* raw = capture.get();
    tap_captures_.push_back(std::move(capture));
    tap_active_.store(raw, std::memory_order_release);
}

int64_t Engine::tap_read(float* dst, int64_t max_frames) {
    std::lock_guard<std::mutex> tl(tap_mu_);
    TapCapture* capture = tap_active_.load(std::memory_order_acquire);
    if (capture == nullptr) return 0;
    const int64_t n = capture->len.load(std::memory_order_acquire);
    if (n < capture->cap) return -n;  // still filling: minus the frames so far
    const int64_t m = std::min(n, max_frames);
    std::copy(capture->samples.begin(), capture->samples.begin() + m * 6, dst);
    return m;
}

int32_t Engine::list_output_devices(xc_output_device* out, int32_t cap) {
    std::lock_guard<std::mutex> lk(mu_);
    if (!ensure_context_locked()) return 0;
    ma_device_info* playback = nullptr;
    ma_uint32 count = 0;
    if (ma_context_get_devices(&ctx_, &playback, &count, nullptr, nullptr) != MA_SUCCESS) return 0;
    if (out != nullptr && cap > 0) {
        const ma_uint32 n = std::min<ma_uint32>(count, static_cast<ma_uint32>(cap));
        for (ma_uint32 i = 0; i < n; ++i) {
            xc_output_device& d = out[i];
            std::memset(&d, 0, sizeof(d));
            const std::string id = encode_device_id(ctx_.backend, playback[i].id);
            copy_cstr(d.id, sizeof(d.id), id.c_str());
            copy_cstr(d.name, sizeof(d.name), playback[i].name);
            d.is_default = playback[i].isDefault ? 1 : 0;
        }
    }
    return static_cast<int32_t>(count);
}

int Engine::set_output_device(const char* device_id) {
    const std::string wanted = device_id != nullptr ? std::string(device_id) : std::string();
    std::lock_guard<std::mutex> lk(mu_);
    // Selecting the same id is a no-op only when it is the verified effective selection. If it is merely an
    // unverified fallback to the system default, retry so a reconnected device is picked up.
    if (wanted == selected_device_id_ && !(running_.load() && device_fallback_)) return XC_OK;
    if (!running_.load()) {
        selected_device_id_ = wanted;
        effective_device_id_.clear();
        device_fallback_ = false;
        return XC_OK;
    }
    const std::string prev_selected = selected_device_id_;
    selected_device_id_ = wanted;
    stop_locked();
    const int r = start_locked();
    if (r != XC_OK) {
        XLOG("set_output_device: reopen failed: %d; rolling back", r);
        selected_device_id_ = prev_selected;
        const int rr = start_locked();
        if (rr != XC_OK) {
            XLOG("set_output_device: rollback to previous device failed: %d", rr);
            selected_device_id_ = prev_selected;
            effective_device_id_.clear();
            device_fallback_ = false;
            terminal_pause_locked(rr != XC_OK ? rr : r);
            return rr != XC_OK ? rr : r;
        }
        watchdog_reset_locked();
        return r;  // previous working device restored; report the failed change
    }
    watchdog_reset_locked();
    return XC_OK;
}

int Engine::set_eq_ir(const float* taps, int32_t count) {
    if (count < 0) return XC_ERR_ARG;
    if (count > 0 && !EqFir::valid_ir(taps, count)) return XC_ERR_ARG;
    if (count == 0 && !eq_want_active_.load(std::memory_order_acquire) &&
        eq_bypass_ready_.load(std::memory_order_acquire)) {
        return XC_OK;
    }
    // H4: the pending request, requested-active flag and bypass_ready transitions share eq_cfg_mu_ with the EQ
    // worker, so a fade-to-bypass completion cannot overwrite a concurrent enable.
    {
        std::lock_guard<std::mutex> lk(eq_cfg_mu_);
        eq_pending_taps_.clear();
        if (count > 0) eq_pending_taps_.assign(taps, taps + count);
        eq_pending_sr_ = sample_rate_;
        eq_pending_dirty_ = true;
        if (count > 0) {
            eq_ramp_done_.store(false, std::memory_order_release);
            eq_want_active_.store(true, std::memory_order_release);
            eq_bypass_ready_.store(false, std::memory_order_release);
        } else {
            // Keep eq_bypass_ready_ false until the worker actually finishes the 50 ms fade to bypass.
            eq_want_active_.store(false, std::memory_order_release);
        }
    }
    {
        std::lock_guard<std::mutex> lk(eq_wait_mu_);
    }
    eq_cv_.notify_all();
    return XC_OK;
}

void Engine::eq_main() {
#if defined(__ANDROID__) || defined(__linux__)
    pthread_setname_np(pthread_self(), "xcore-eq");
#endif
    float in_block[kEqBlock * 2];
    float out_block[kEqBlock * 2];
    uint64_t proc_gen = eq_reset_req_.load(std::memory_order_acquire);
    bool pushing = false;
    uint64_t pushed_frames = 0;  // cumulative output frames pushed for proc_gen

    auto test_gate = [&](int mode) {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        if (test_eq_block_mode_.load(std::memory_order_acquire) == mode) {
            std::unique_lock<std::mutex> lk(test_eq_block_mu_);
            test_eq_blocked_ = true;
            test_eq_block_cv_.notify_all();
            test_eq_block_cv_.wait(lk, [this, mode] {
                return quit_.load(std::memory_order_acquire) ||
                       test_eq_block_mode_.load(std::memory_order_acquire) != mode;
            });
            test_eq_blocked_ = false;
            test_eq_block_cv_.notify_all();
        }
#else
        (void)mode;
#endif
    };

    while (!quit_.load(std::memory_order_acquire)) {
        bool did_work = false;

        // 1. Copy a pending impulse response out under eq_cfg_mu_ (never touched by the callback).
        bool have_cfg = false;
        std::vector<float> taps;
        int32_t cfg_sr = sample_rate_;
        {
            std::lock_guard<std::mutex> lk(eq_cfg_mu_);
            if (eq_pending_dirty_) {
                try {
                    taps = eq_pending_taps_;
                    cfg_sr = eq_pending_sr_;
                    have_cfg = true;
                } catch (...) {
                    // An allocation failure copying a pending IR must never terminate the worker thread;
                    // drop this request and keep the current pipeline state.
                    have_cfg = false;
                }
                eq_pending_dirty_ = false;
            }
        }

        // 2. Command generation (seek / track switch): reset FIR history at this exact boundary.
        const uint64_t gen_now = eq_reset_req_.load(std::memory_order_acquire);
        if (gen_now != proc_gen) {
            proc_gen = gen_now;
            eq_fir_.reset();
            pushed_frames = 0;
            eq_ramp_done_.store(false, std::memory_order_release);
            eq_fir_active_.store(eq_fir_.active(), std::memory_order_release);
        }
        if (have_cfg) {
            if (taps.empty()) {
                eq_fir_.set_ir(nullptr, 0, cfg_sr);
            } else {
                eq_fir_.set_ir(taps.data(), static_cast<int32_t>(taps.size()), cfg_sr);
            }
            eq_fir_active_.store(eq_fir_.active(), std::memory_order_release);
            did_work = true;
        }

        const bool want = eq_want_active_.load(std::memory_order_acquire);
        if (want) {
            if (!pushing) {
                pushing = true;
                std::lock_guard<std::mutex> lk(eq_cfg_mu_);
                eq_bypass_ready_.store(false, std::memory_order_release);
            }
        }
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        if (have_cfg) {
            // Worker acknowledgement at the configuration boundary: tests wait for this before submitting
            // their first EQ block so bypass processing cannot consume it before the enabled config is active.
            {
                std::lock_guard<std::mutex> lk(test_eq_block_mu_);
                test_eq_cfg_acks_.fetch_add(1, std::memory_order_release);
            }
            test_eq_block_cv_.notify_all();
        }
#endif

        // Disable requested while already inactive (e.g. enable + disable before any block): complete cleanly.
        if (!want && pushing && !eq_fir_.active()) {
            bool still_disabled = false;
            {
                std::lock_guard<std::mutex> lk(eq_cfg_mu_);
                still_disabled = !eq_pending_dirty_ && !eq_want_active_.load(std::memory_order_acquire);
                if (still_disabled) eq_bypass_ready_.store(true, std::memory_order_release);
            }
            if (still_disabled) {
                eq_ramp_end_gen_.store(proc_gen, std::memory_order_release);
                eq_ramp_end_count_.store(pushed_frames, std::memory_order_release);
                eq_ramp_done_.store(true, std::memory_order_release);
                pushing = false;
                eq_latency_ms_.store(0, std::memory_order_release);
            }
        }

        // 3. Process complete blocks of the current generation; dry blocks also prime EqFir history while bypassed.
        while (!quit_.load(std::memory_order_acquire)) {
            uint64_t fg = 0;
            const size_t run = eq_in_ring_->front_run(&fg);
            if (run == 0) break;
            if (fg != proc_gen) {
                if (fg < proc_gen) {
                    // Stale pre-boundary input: discard exactly this prefix (already-tagged newer frames stay).
                    eq_in_ring_->pop_discard(run);
                    did_work = true;
                    continue;
                }
                // Newer generation arrived: adopt it and reset history at that boundary.
                proc_gen = fg;
                eq_fir_.reset();
                pushed_frames = 0;
                eq_ramp_done_.store(false, std::memory_order_release);
                eq_fir_active_.store(eq_fir_.active(), std::memory_order_release);
                did_work = true;
                continue;
            }
            if (run < static_cast<size_t>(kEqBlock)) break;
            // M1: backpressure — never overrun the output ring or drop processed blocks.
            if (pushing && eq_out_ring_->writable() < static_cast<size_t>(kEqBlock)) break;

            eq_in_ring_->pop(in_block, static_cast<size_t>(kEqBlock));
            eq_fir_.process_block(in_block, out_block);
            did_work = true;
            eq_fir_active_.store(eq_fir_.active(), std::memory_order_release);

            if (!pushing) continue;  // bypass priming: history updated, no output produced

            const bool want_now = eq_want_active_.load(std::memory_order_acquire);
            bool fade_done = (!want_now && !eq_fir_.active());
            if (fade_done) test_gate(2);  // H4 race window: between fade decision and bypass publication
            bool ramp_published = false;
            if (fade_done) {
                std::lock_guard<std::mutex> lk(eq_cfg_mu_);
                if (eq_pending_dirty_ || eq_want_active_.load(std::memory_order_acquire)) {
                    fade_done = false;  // a new enable arrived: stay in the active pipeline and apply it next loop
                } else {
                    eq_ramp_end_gen_.store(proc_gen, std::memory_order_release);
                    eq_ramp_end_count_.store(pushed_frames + static_cast<uint64_t>(kEqBlock),
                                             std::memory_order_release);
                    eq_ramp_done_.store(true, std::memory_order_release);
                    ramp_published = true;
                }
            }
            test_gate(1);  // H1 race window: processed block waiting to be published across a seek
            while (!eq_out_ring_->push_full(out_block, static_cast<size_t>(kEqBlock), proc_gen)) {
                if (quit_.load(std::memory_order_acquire)) break;
                std::this_thread::sleep_for(std::chrono::milliseconds(1));
            }
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            eq_blocks_published_.fetch_add(1, std::memory_order_release);
#endif
            pushed_frames += static_cast<uint64_t>(kEqBlock);
            const int64_t lat = (static_cast<int64_t>(eq_in_ring_->readable() + eq_out_ring_->readable()) +
                                 eq_fir_.group_delay_frames()) * 1000 / sample_rate_;
            eq_latency_ms_.store(static_cast<int32_t>(std::clamp<int64_t>(lat, 0, 2000)),
                                 std::memory_order_relaxed);
            if (ramp_published) {
                bool still_disabled = false;
                {
                    std::lock_guard<std::mutex> lk(eq_cfg_mu_);
                    still_disabled = !eq_pending_dirty_ && !eq_want_active_.load(std::memory_order_acquire);
                    eq_bypass_ready_.store(still_disabled, std::memory_order_release);
                }
                if (still_disabled) {
                    pushing = false;
                    eq_latency_ms_.store(0, std::memory_order_release);
                }
            }
            if (!want_now && !eq_fir_.active() && !ramp_published) {
                // An enable was pending: keep pushing; the next loop applies it.
            }
        }

        if (quit_.load(std::memory_order_acquire)) break;
        if (!did_work) {
            // No complete block yet (or waiting for the callback/backpressure): wait briefly and retry.
            std::unique_lock<std::mutex> lk(eq_wait_mu_);
            eq_cv_.wait_for(lk, std::chrono::milliseconds(1));
        }
    }
}

// Audio callback entry point (P8): while fully bypassed render_mixer writes straight to `out` (zero extra
// latency) and its dry output also primes the EQ input history; toggles hand off with a short crossfade.
void Engine::render(float* out, uint32_t frames) {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    struct GateGuard {
        Engine* e;
        explicit GateGuard(Engine* x) : e(x) { e->test_render_enter(); }
        ~GateGuard() { e->test_render_leave(); }
    } guard(this);
#endif
    render_pipeline(out, frames);
}

void Engine::render_pipeline(float* out, uint32_t frames) {
    auto flush_carry = [&]() {
        if (eq_carry_len_ == 0) return;
        const size_t n = eq_in_ring_->push(eq_carry_, eq_carry_len_, eq_carry_gen_);
        if (n > 0) {
            if (n < eq_carry_len_) {
                std::memmove(eq_carry_, eq_carry_ + n * 2, (eq_carry_len_ - n) * 2 * sizeof(float));
            }
            eq_carry_len_ -= n;
        }
    };
    auto input_space = [&]() -> size_t {
        flush_carry();
        return eq_in_ring_->writable() + (kEqCarryFrames - eq_carry_len_);
    };
    auto push_input = [&](const float* src, size_t count, uint64_t gen) -> size_t {
        if (gen != eq_carry_gen_ && eq_carry_len_ > 0) eq_carry_len_ = 0;  // obsolete pre-boundary carry
        eq_carry_gen_ = gen;
        flush_carry();
        size_t accepted = 0;
        if (eq_carry_len_ == 0) {
            const size_t n = eq_in_ring_->push(src, count, gen);
            accepted += n;
            src += n * 2;
            count -= n;
        }
        if (count > 0) {
            const size_t room = kEqCarryFrames - eq_carry_len_;
            const size_t take = std::min(count, room);
            if (take > 0) {
                std::memcpy(eq_carry_ + eq_carry_len_ * 2, src, take * 2 * sizeof(float));
                eq_carry_len_ += take;
                accepted += take;
            }
        }
        return accepted;
    };
    auto direct_pass = [&](float* dst, uint32_t count) {
        uint64_t g0 = eq_reset_req_.load(std::memory_order_acquire);
        if (g0 != eq_cb_gen_) {
            eq_out_ring_->discard();
            eq_cb_gen_ = g0;
            eq_cons_count_ = 0;
            eq_handoff_pos_ = 0;
            if (eq_carry_gen_ != g0) eq_carry_len_ = 0;
        } else {
            eq_cons_count_ += eq_out_ring_->discard_counting(g0);
        }
        render_mixer(dst, count);
        const uint64_t gen = eq_reset_req_.load(std::memory_order_acquire);
        if (gen != eq_cb_gen_) {
            eq_out_ring_->discard();
            eq_cb_gen_ = gen;
            eq_cons_count_ = 0;
            if (eq_carry_gen_ != gen) eq_carry_len_ = 0;
        }
        const size_t accepted = push_input(dst, count, gen);
        if (accepted < count) {
            // Worker stalled long enough to fill the whole input history while bypassed: restart the priming
            // generation cleanly (direct output is unaffected) instead of feeding a silent history gap.
            eq_input_overflows_.fetch_add(count - accepted, std::memory_order_relaxed);
            eq_reset_req_.fetch_add(1, std::memory_order_acq_rel);
            eq_carry_len_ = 0;
            eq_cb_gen_ = eq_reset_req_.load(std::memory_order_acquire);
            eq_cons_count_ = 0;
            eq_out_ring_->discard();
        }
    };

    bool want = eq_want_active_.load(std::memory_order_acquire);
    if (eq_mode_ == kEqHandoffIn && !want) {
        if (eq_handoff_pos_ == 0) eq_mode_ = kEqDirect;
        else eq_mode_ = kEqRouted;
    }
    if (eq_mode_ == kEqDirect && !want) {
        direct_pass(out, frames);
        return;
    }
    if (eq_mode_ == kEqDirect) {
        // Offered active: keep direct output flowing while the pipeline primes; crossfade once wet frames arrive.
        eq_cons_count_ += eq_out_ring_->discard_counting(eq_cb_gen_);
        eq_handoff_pos_ = 0;
        eq_mode_ = kEqHandoffIn;
    }
    if (eq_mode_ == kEqHandoffOut && want) eq_mode_ = kEqRouted;
    if (eq_mode_ == kEqRouted && !want) eq_mode_ = kEqHandoffOut;

    const int handoff_len = std::max(1, sample_rate_ / 100);  // 10 ms latency-aware handoff ramp
    bool underrun_call = false;
    uint32_t pos = 0;
    while (pos < frames) {
        const uint64_t gen0 = eq_reset_req_.load(std::memory_order_acquire);
        if (gen0 != eq_cb_gen_) {
            eq_cb_gen_ = gen0;
            eq_cons_count_ = 0;
            eq_handoff_pos_ = 0;
            if (eq_carry_gen_ != gen0) eq_carry_len_ = 0;
        }
        const uint32_t want_n = std::min<uint32_t>(kChunk, frames - pos);
        const size_t space = input_space();
        if (space == 0) {
            // Backpressure: cannot advance the mixer without dropping input; play available wet or count underrun.
            const size_t got = eq_out_ring_->pop_matching(eq_cb_gen_, render_tmp_wet_, want_n);
            eq_cons_count_ += got;
            float* o = out + static_cast<size_t>(pos) * 2;
            for (uint32_t i = 0; i < want_n; ++i) {
                if (i < got) {
                    o[2 * i] = render_tmp_wet_[2 * i];
                    o[2 * i + 1] = render_tmp_wet_[2 * i + 1];
                } else {
                    o[2 * i] = 0.f;
                    o[2 * i + 1] = 0.f;
                }
            }
            if (got < want_n) underrun_call = true;
            pos += want_n;
            continue;
        }
        const uint32_t n = static_cast<uint32_t>(std::min<size_t>(want_n, space));
        render_mixer(render_tmp_, n);
        const uint64_t gen = eq_reset_req_.load(std::memory_order_acquire);
        if (gen != eq_cb_gen_) {
            eq_cb_gen_ = gen;
            eq_cons_count_ = 0;
            eq_handoff_pos_ = 0;
        }
        const size_t accepted = push_input(render_tmp_, n, gen);
        if (accepted < n) {
            eq_input_overflows_.fetch_add(n - accepted, std::memory_order_relaxed);
            underrun_call = true;
        }
        // Enabling handoff waits for a small output prefill so block/consumer granularity (480 vs 2048) cannot
        // underrun mid-callback once we switch away from the direct path.
        const bool handoff_prefill_wait =
            (eq_mode_ == kEqHandoffIn && eq_handoff_pos_ == 0 &&
             eq_out_ring_->readable() < static_cast<size_t>(2 * kEqBlock));
        const size_t got = handoff_prefill_wait ? 0 : eq_out_ring_->pop_matching(gen, render_tmp_wet_, n);
        const uint64_t cons_before = eq_cons_count_;
        eq_cons_count_ += got;
        bool drain_end_known = false;
        uint64_t end_count = 0;
        if (eq_mode_ == kEqHandoffOut && eq_ramp_done_.load(std::memory_order_acquire) &&
            eq_ramp_end_gen_.load(std::memory_order_acquire) == gen) {
            drain_end_known = true;
            end_count = eq_ramp_end_count_.load(std::memory_order_acquire);
        }
        const bool drain_out = (eq_mode_ == kEqHandoffOut && drain_end_known);
        float* o = out + static_cast<size_t>(pos) * 2;
        for (uint32_t i = 0; i < n; ++i) {
            const float lv = render_tmp_[2 * i];
            const float lr = render_tmp_[2 * i + 1];
            if (drain_out) {
                const uint64_t idx = cons_before + i;
                if (idx >= end_count) {
                    // Drain endpoint reached inside this chunk: the rest is already the live direct signal.
                    o[2 * i] = lv;
                    o[2 * i + 1] = lr;
                    continue;
                }
                if (i < got) {
                    const float wl = render_tmp_wet_[2 * i];
                    const float wr = render_tmp_wet_[2 * i + 1];
                    const uint64_t rem = end_count - idx;
                    float w = 1.f;
                    if (rem <= 1) w = 0.f;
                    else if (rem - 1 < static_cast<uint64_t>(handoff_len)) {
                        w = static_cast<float>(rem - 1) / static_cast<float>(handoff_len);
                    }
                    o[2 * i] = wl * w + lv * (1.f - w);
                    o[2 * i + 1] = wr * w + lr * (1.f - w);
                } else {
                    o[2 * i] = 0.f;
                    o[2 * i + 1] = 0.f;
                    underrun_call = true;
                }
            } else if (i < got) {
                const float wl = render_tmp_wet_[2 * i];
                const float wr = render_tmp_wet_[2 * i + 1];
                if (eq_mode_ == kEqHandoffIn) {
                    const float w = std::min(1.f, static_cast<float>(eq_handoff_pos_) /
                                                       static_cast<float>(handoff_len));
                    o[2 * i] = lv + (wl - lv) * w;
                    o[2 * i + 1] = lr + (wr - lr) * w;
                    if (eq_handoff_pos_ < handoff_len) ++eq_handoff_pos_;
                } else {
                    o[2 * i] = wl;
                    o[2 * i + 1] = wr;
                }
            } else if (eq_mode_ == kEqHandoffIn) {
                o[2 * i] = lv;
                o[2 * i + 1] = lr;
            } else {
                o[2 * i] = 0.f;
                o[2 * i + 1] = 0.f;
                underrun_call = true;
            }
        }
        if (eq_mode_ == kEqHandoffIn && eq_handoff_pos_ >= handoff_len) eq_mode_ = kEqRouted;
        pos += n;
        if (eq_mode_ == kEqHandoffOut && drain_end_known && eq_cons_count_ >= end_count) {
            // The whole disable ramp (including its last fade block and all unread output) has been consumed.
            eq_mode_ = kEqDirect;
            if (pos < frames) {
                direct_pass(out + static_cast<size_t>(pos) * 2, frames - pos);
                pos = frames;
            }
            break;
        }
    }
    if (underrun_call && pub_state_.load(std::memory_order_relaxed) == XC_PLAYING &&
        !pub_buffering_.load(std::memory_order_relaxed)) {
        underruns_.fetch_add(1, std::memory_order_relaxed);
    }
}

void Engine::render_mixer(float* out, uint32_t frames) {
    // Capture the current track generation before draining commands: if control issues a seek/assignment or
    // a command changes role/position during this callback, the final progress publication is skipped rather
    // than overwriting a newer requested position.
    Track* const progress_track = cb_.cur;
    const uint64_t progress_gen = progress_track ? progress_track->op_generation() : 0;
    Command c;
    uint64_t napplied = 0;
    while (cmds_.peek(&c)) {
        if (!apply(c, true)) break;  // bounded-CAS contention: retry the same command next callback
        Command consumed;
        cmds_.pop(&consumed);
        ++napplied;
    }
    // Bind gapless promotion to the outgoing current assignment established before rendering. A control
    // assignment/role change during the mixer invalidates this identity and aborts promotion cleanly.
    Track* const outgoing_track = cb_.cur;
    const uint64_t outgoing_assign_epoch = outgoing_track ? outgoing_track->assignment_epoch() : 0;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    test_mixer_after_commands_reach();
#endif
    // One acquire load per callback; the capture stays alive for the engine lifetime, so no lock or wait.
    TapCapture* tap = tap_active_.load(std::memory_order_acquire);

    const int64_t SR = sample_rate_;
    auto ms = [SR](int64_t m) { return m * SR / 1000; };
    auto step = [SR](float m) { return m <= 0.f ? 1.f : 1.f / (m * static_cast<float>(SR) / 1000.f); };
    const float vol_target = volume_.load(std::memory_order_relaxed);
    const float vol_step = step(20.f);
    const float g_step = step(kVocalRampMs);
    int16_t o16[kChunk * 2];
    int16_t i16[kChunk * 2];
    int16_t h16[kChunk * 2];
    int16_t x16[kChunk * 2];
    bool underrun = false;
    uint32_t pos = 0;

    auto set_buffering = [&](bool b, Track* t) {
        if (cb_.buffering == b) return;
        cb_.buffering = b;
        push_event(XC_EV_BUFFERING, b ? 1 : 0, t ? t->id : 0);
    };
    auto vol_tick = [&] {
        if (cb_.vol < vol_target) cb_.vol = std::min(vol_target, cb_.vol + vol_step);
        else if (cb_.vol > vol_target) cb_.vol = std::max(vol_target, cb_.vol - vol_step);
    };
    // Reads n frames of the fading-out old position into x16 (zeros where nothing is decoded).
    auto read_tail = [&](int64_t n) {
        // Bind readiness to the concrete page instance copied in the same lock-free operation.
        int64_t r = cb_.xf_track ? cb_.xf_track->orig.read_ready(cb_.xf_from, n, x16) : 0;
        if (r < 0) r = 0;
        if (r < n) std::memset(x16 + r * 2, 0, static_cast<size_t>(n - r) * 2 * sizeof(int16_t));
    };
    auto tail_gain = [&](int64_t i) {  // weight of the old position at frame i of the current chunk
        return cb_.xf_gain * static_cast<float>(cb_.xf_left - i) / static_cast<float>(cb_.xf_len);
    };

    while (pos < frames) {
        Track* t = cb_.cur;
        float* o = out + static_cast<size_t>(pos) * 2;
        const bool audible = t && (cb_.state == XC_PLAYING || cb_.fade > 0.f);
        if (!audible && cb_.xf_left <= 0) break;

        if (!t || cb_.waiting || !t->ready.load(std::memory_order_acquire)) {
            // Finish fading out the old position first (a seek or a track switch never clicks).
            if (cb_.xf_left > 0) {
                const int64_t n = std::min<int64_t>({static_cast<int64_t>(frames - pos), kChunk, cb_.xf_left});
                read_tail(n);
                for (int64_t i = 0; i < n; ++i) {
                    vol_tick();
                    const float k = tail_gain(i) * cb_.vol * (1.f / 32768.f);
                    o[2 * i] = x16[2 * i] * k;
                    o[2 * i + 1] = x16[2 * i + 1] * k;
                }
                cb_.xf_from += n;
                cb_.xf_left -= n;
                if (cb_.xf_left <= 0) cb_.xf_track = nullptr;
                pos += static_cast<uint32_t>(n);
                continue;
            }
            if (!t || cb_.state != XC_PLAYING) {
                cb_.fade = 0.f;
                break;
            }
            if (!t->ready.load(std::memory_order_acquire)) {
                set_buffering(true, t);
                break;
            }
            const int64_t end = t->end_samples.load(std::memory_order_acquire);
            const int64_t need = std::min(cb_.wait_need, std::max<int64_t>(0, end - cb_.cursor));
            if (need > 0 && t->orig.ready_run(cb_.cursor, need) < need) {
                set_buffering(true, t);
                break;
            }
            cb_.waiting = false;
            set_buffering(false, t);
            cb_.fade = 0.f;
            cb_.fade_target = 1.f;
            cb_.fade_step = step(cb_.resume_fade_ms);
        }

        const int64_t end = t->end_samples.load(std::memory_order_acquire);
        if (cb_.cursor >= end) {
            const bool outgoing_valid = (t == outgoing_track && t->op_role() == kRoleCurrent &&
                                         t->assignment_epoch() == outgoing_assign_epoch);
            if (!outgoing_valid) {
                // A newer assignment or role transition arrived during this callback. Do not detach/promote
                // and do not emit TRACK_ENDED; the queued assignment command owns the next transition.
                break;
            }
            Track* nx = cb_.next;
            if (nx == t) {
                // Defensive current/next aliasing: a track can never promote into itself.
                cb_.next = nullptr;
                nx = nullptr;
            }
            if (nx && cb_.state == XC_PLAYING) {
                // Acquire readiness first, then read the positive declared end: Track publishes metadata/end
                // before ready with release ordering, so an unready track must never compute a zero head and
                // be promoted without any decodable PCM.
                int64_t nx_end = 0;
                bool promotable = false;
                if (nx->op_role() == kRoleNext && nx->ready.load(std::memory_order_acquire)) {
                    nx_end = nx->end_samples.load(std::memory_order_acquire);
                    if (nx_end > 0) {
                        const int64_t head = std::min(ms(kStartAheadMs), nx_end);
                        promotable = head > 0 && nx->orig.ready_run(0, head) >= head;
                    }
                }
                if (promotable) {
                    bool promoted = false;
                    bool inherited_seek = false;
                    if (acquire_slot_transition_callback()) {
                        struct SlotRelease {
                            Engine* e;
                            ~SlotRelease() { e->release_slot_transition_callback(); }
                        } slot_release{this};
                        // Re-validate both sides under the slot-transition claim. No other controller can
                        // change slot roles until the role handoff completes.
                        if (cb_.cur == t && cb_.next == nx && t->op_role() == kRoleCurrent &&
                            t->assignment_epoch() == outgoing_assign_epoch && nx->op_role() == kRoleNext) {
                            const int64_t old_token_pos = t->op_position();
                            int64_t pending_pos = 0;
                            uint64_t pending_seek = 0;
                            const TrackOpResult dr = t->cb_detach_promoted(outgoing_assign_epoch, &pending_pos,
                                                                           &pending_seek);
                            if (dr == TrackOpResult::Applied) {
                                const uint64_t detached_epoch = t->assignment_epoch();
                                const bool has_seek = pending_seek != 0;
                                int64_t promoted_cursor = 0;
                                TrackOpResult pr = nx->cb_promote_current(has_seek, pending_pos, pending_seek,
                                                                          &promoted_cursor);
                                for (int rtry = 0; rtry < 4 && pr == TrackOpResult::Retry; ++rtry) {
                                    pr = nx->cb_promote_current(has_seek, pending_pos, pending_seek,
                                                                &promoted_cursor);
                                }
                                if (pr == TrackOpResult::Applied) {
                                    cb_.cur = nx;
                                    cb_.next = nullptr;
                                    cb_.cursor = promoted_cursor;
                                    cb_.g = 0.f;
                                    cb_.g_on = false;
                                    cb_.inst_dropped = false;
                                    cb_.host_on = false;
                                    cb_.host_mix = 0.f;
                                    cb_.primed = false;
                                    cb_.promoted_unplayed = true;
                                    set_buffering(false, nx);
                                    push_event(XC_EV_TRACK_CHANGED, 0, nx->id);
                                    promoted = true;
                                    inherited_seek = has_seek;
                                } else {
                                    // Failed promote after detach: restore the outgoing current assignment so a
                                    // failed promotion never leaves a partially committed role transition.
                                    TrackOpResult rr = t->cb_restore_promoted(detached_epoch, old_token_pos,
                                                                              has_seek, pending_seek);
                                    for (int rtry = 0; rtry < 4 && rr == TrackOpResult::Retry; ++rtry) {
                                        rr = t->cb_restore_promoted(detached_epoch, old_token_pos, has_seek,
                                                                    pending_seek);
                                    }
                                    (void)rr;
                                }
                            }
                        }
                    }
                    if (promoted) {
                        // With an inherited pending seek, the queued Seek command is the single consumption
                        // point: stop before rendering the promoted slot so the target interval is rendered
                        // exactly once by the next callback after that command applies it.
                        if (inherited_seek) break;
                        continue;
                    }
                    break;
                }
                set_buffering(true, nx);
                break;
            }
            if (cb_.state == XC_PLAYING) {
                cb_.state = XC_ENDED;
                set_buffering(false, t);
                push_event(XC_EV_TRACK_ENDED, 0, t->id);
            }
            cb_.fade = 0.f;
            break;
        }
        const int64_t remaining = end - cb_.cursor;

        // Low water: less than 0.5 s decoded ahead → a smooth 30 ms pause instead of a crackle.
        if (cb_.state == XC_PLAYING && cb_.fade_target > 0.f && !cb_.starving) {
            const int64_t low = std::min(ms(kLowAheadMs), remaining);
            if (t->orig.ready_run(cb_.cursor, low) < low) {
                cb_.starving = true;
                cb_.fade_target = 0.f;
                cb_.fade_step = step(kStarveFadeMs);
                soft_pauses_.fetch_add(1, std::memory_order_relaxed);
                set_buffering(true, t);
            }
        }

        int64_t want = std::min<int64_t>({static_cast<int64_t>(frames - pos), kChunk, remaining});
        if (cb_.xf_left > 0) want = std::min(want, cb_.xf_left);
        const int64_t got = t->orig.read_ready(cb_.cursor, want, o16);
        if (got <= 0) {
            // Ran dry (should not happen thanks to the low-water pause): wait for 3 s ahead.
            if (cb_.state == XC_PLAYING) {
                underrun = cb_.primed;
                cb_.waiting = true;
                cb_.wait_need = ms(kResumeAheadMs);
                cb_.resume_fade_ms = kStarveFadeMs;
                cb_.starving = false;
                set_buffering(true, t);
            }
            cb_.fade = 0.f;
            cb_.xf_left = 0;
            cb_.xf_track = nullptr;
            break;
        }
        const bool xf = cb_.xf_left > 0;
        if (xf) read_tail(got);

        // Instrumental with hysteresis (§4.4): on at >= 1 s ready, off below 0.3 s, back on only at >= 2 s.
        int64_t inst_run = 0, local_run = 0, host_run = 0;
        if (cb_.vocal || cb_.g > 0.f) {
            local_run = t->inst.ready_run(cb_.cursor, ms(kInstBackMs));
            host_run = t->host_inst.ready_run(cb_.cursor, ms(kHostBackMs));
            // Without the phone's own instrumental the PC's is taken at the usual 2 s; next to it only at 6 s.
            const int64_t host_back = local_run >= std::min(ms(kInstOffMs), remaining) ? ms(kHostBackMs) : ms(kInstBackMs);
            const int64_t host_threshold = cb_.host_on ? ms(kInstOffMs) : host_back;
            cb_.host_on = cb_.vocal && host_run >= std::min(host_threshold, remaining);
            if (!cb_.host_on && cb_.host_mix == 0.f) host_run = 0;
            inst_run = std::max(local_run, host_run);
            if (!cb_.vocal) {
                cb_.g_on = false;
            } else if (cb_.g_on) {
                if (inst_run < std::min(ms(kInstOffMs), remaining)) {
                    cb_.g_on = false;
                    cb_.inst_dropped = true;
                }
            } else {
                const int64_t thr = cb_.inst_dropped ? ms(kInstBackMs) : ms(kInstOnMs);
                if (inst_run >= std::min(thr, remaining)) cb_.g_on = true;
            }
            // Bind instrumental readiness/copy to the concrete page instances: if an eviction races this
            // chunk, mix only the frames actually copied from validated pages (never a replacement page).
            const int64_t local_observe = local_run;
            const int64_t host_observe = host_run;
            local_run = 0;
            host_run = 0;
            if (local_observe > 0) {
                const int64_t w = std::min(local_observe, got);
                local_run = t->inst.read_ready(cb_.cursor, w, i16);
            }
            if (host_observe > 0) {
                const int64_t w = std::min(host_observe, got);
                host_run = t->host_inst.read_ready(cb_.cursor, w, h16);
            }
            inst_run = std::max(local_run, host_run);
        } else {
            cb_.host_on = false;
            cb_.host_mix = 0.f;
        }
        t->host_inst_selected.store(cb_.host_on, std::memory_order_relaxed);
        const float g_target = cb_.g_on ? 1.f : 0.f;

        for (int64_t i = 0; i < got; ++i) {
            if (cb_.g < g_target) cb_.g = std::min(1.f, cb_.g + g_step);
            else if (cb_.g > g_target) cb_.g = std::max(0.f, cb_.g - g_step);
            const float g = i < inst_run ? cb_.g : 0.f;
            if (cb_.fade < cb_.fade_target) cb_.fade = std::min(cb_.fade_target, cb_.fade + cb_.fade_step);
            else if (cb_.fade > cb_.fade_target) cb_.fade = std::max(cb_.fade_target, cb_.fade - cb_.fade_step);
            vol_tick();
            float l = o16[2 * i];
            float r = o16[2 * i + 1];
            if (cb_.host_on) cb_.host_mix = std::min(1.f, cb_.host_mix + g_step);
            else cb_.host_mix = std::max(0.f, cb_.host_mix - g_step);
            if (g > 0.f) {
                const bool local_ready = i < local_run;
                const bool host_ready = i < host_run;
                float il = local_ready ? i16[2 * i] : h16[2 * i];
                float ir = local_ready ? i16[2 * i + 1] : h16[2 * i + 1];
                if (local_ready && host_ready) {
                    il += cb_.host_mix * (h16[2 * i] - il);
                    ir += cb_.host_mix * (h16[2 * i + 1] - ir);
                }
                l += g * (il - l);
                r += g * (ir - r);
            }
            float a = cb_.fade;
            if (xf) {
                // Crossfade: the new position rises while the old one falls.
                const float old_w = tail_gain(i);
                const float new_w = 1.f - static_cast<float>(cb_.xf_left - i) / static_cast<float>(cb_.xf_len);
                l = l * new_w * a + x16[2 * i] * old_w;
                r = r * new_w * a + x16[2 * i + 1] * old_w;
                a = 1.f;
            }
            const float k = a * cb_.vol * (1.f / 32768.f);
            o[2 * i] = l * k;
            o[2 * i + 1] = r * k;
            if (tap != nullptr) {
                const int64_t n = tap->len.load(std::memory_order_relaxed);
                if (n < tap->cap) {
                    float* p = tap->samples.data() + n * 6;
                    p[0] = o[2 * i]; p[1] = o[2 * i + 1];
                    p[2] = o16[2 * i] * (1.f / 32768.f); p[3] = o16[2 * i + 1] * (1.f / 32768.f);
                    p[4] = g; p[5] = cb_.host_mix;
                    tap->len.store(n + 1, std::memory_order_release);
                }
            }
        }
        if (xf) {
            cb_.xf_from += got;
            cb_.xf_left -= got;
            if (cb_.xf_left <= 0) cb_.xf_track = nullptr;
        }
        cb_.cursor += got;
        pos += static_cast<uint32_t>(got);
        if (got > 0) cb_.promoted_unplayed = false;
        if (cb_.fade > 0.f) cb_.primed = true;
        if (cb_.starving && cb_.fade <= 0.f) {
            // The smooth pause has faded out: resume once 3 s are decoded ahead.
            cb_.starving = false;
            cb_.waiting = true;
            cb_.wait_need = ms(kResumeAheadMs);
            cb_.resume_fade_ms = kStarveFadeMs;
            break;
        }
        if (cb_.state != XC_PLAYING && cb_.fade <= 0.f) break;
    }
    if (pos < frames) std::memset(out + static_cast<size_t>(pos) * 2, 0, static_cast<size_t>(frames - pos) * 2 * sizeof(float));
    if (underrun) underruns_.fetch_add(1, std::memory_order_relaxed);
    if (pos > 0) frames_played_.fetch_add(pos, std::memory_order_relaxed);
    if (cb_.cur && cb_.cur == progress_track) {
        cb_.cur->update_render_progress(progress_gen, cb_.cursor);
    }
    publish(napplied);
    sh_->gen.fetch_add(1, std::memory_order_release);
}

void Engine::on_notification(const ma_device_notification* n) {
    if (n->type == ma_device_notification_type_rerouted) {
        // B2: invalidate the cached latency immediately; never touch dev_ from the notification thread. A
        // serialized reopen under mu_ (housekeeping) will restart the device and re-measure base latency.
        latency_base_ms_.store(-1, std::memory_order_release);
        latency_ms_.store(-1, std::memory_order_release);
        reroute_requested_.store(true, std::memory_order_release);
        return;
    }
    if (n->type == ma_device_notification_type_stopped) {
        latency_base_ms_.store(-1, std::memory_order_release);
        latency_ms_.store(-1, std::memory_order_release);
        if (running_.load(std::memory_order_acquire) && !stopping_.load(std::memory_order_acquire)) {
            // Not requested by us (stream lost); the decoder thread restarts it.
            xc_event e{XC_EV_DEVICE_ERROR, 0, 0};
            std::lock_guard<std::mutex> lk(ev_mu_);
            events_.push_back(e);
        }
    }
}

void Engine::status(xc_engine_status* out) {
    std::memset(out, 0, sizeof(*out));
    out->state = pub_state_.load(std::memory_order_relaxed);
    out->buffering = pub_buffering_.load(std::memory_order_relaxed);
    out->cursor = pub_cursor_.load(std::memory_order_relaxed);
    out->frames_played = frames_played_.load(std::memory_order_relaxed);
    out->underruns = underruns_.load(std::memory_order_relaxed);
    out->sample_rate = sample_rate_;
    out->vocal_mix = pub_gmix_.load(std::memory_order_relaxed);
    out->track_id = pub_track_id_.load(std::memory_order_relaxed);
    out->soft_pauses = soft_pauses_.load(std::memory_order_relaxed);
    out->output_latency_ms = output_latency_ms();
}

#if defined(__ANDROID__)
namespace {
// AAudio is loaded by miniaudio at run time; these two calls are resolved the same way (API 26+).
using GetTimestampFn = int32_t (*)(void*, int32_t, int64_t*, int64_t*);
using GetFramesWrittenFn = int64_t (*)(void*);
struct AAudioTime {
    GetTimestampFn get_timestamp = nullptr;
    GetFramesWrittenFn frames_written = nullptr;
    AAudioTime() {
        void* lib = dlopen("libaaudio.so", RTLD_NOW);
        if (!lib) return;
        get_timestamp = reinterpret_cast<GetTimestampFn>(dlsym(lib, "AAudioStream_getTimestamp"));
        frames_written = reinterpret_cast<GetFramesWrittenFn>(dlsym(lib, "AAudioStream_getFramesWritten"));
    }
};
}  // namespace
#endif

int32_t Engine::output_latency_ms() {
#if defined(__ANDROID__)
    // The stream may be re-created or closed by a control call: read it only while holding the control lock, and
    // fall back to the last value instead of waiting for it.
    std::unique_lock<std::mutex> lk(mu_, std::try_to_lock);
    if (!lk.owns_lock()) return latency_ms_.load(std::memory_order_relaxed);
    int32_t ms = -1;
    if (dev_inited_ && running_.load() && dev_.pContext && dev_.pContext->backend == ma_backend_aaudio &&
        dev_.aaudio.pStreamPlayback) {
        static const AAudioTime api;
        void* stream = reinterpret_cast<void*>(dev_.aaudio.pStreamPlayback);
        int64_t pos = 0, at_ns = 0;
        const int64_t sr = dev_.playback.internalSampleRate ? dev_.playback.internalSampleRate : sample_rate_;
        if (api.get_timestamp && api.frames_written && sr > 0 &&
            api.get_timestamp(stream, CLOCK_MONOTONIC, &pos, &at_ns) == 0) {
            timespec now{};
            clock_gettime(CLOCK_MONOTONIC, &now);
            const int64_t now_ns = static_cast<int64_t>(now.tv_sec) * 1000000000LL + now.tv_nsec;
            const int64_t heard_now = pos + (now_ns - at_ns) * sr / 1000000000LL;
            const int64_t lat = api.frames_written(stream) - heard_now;
            if (lat >= 0) ms = static_cast<int32_t>(std::min<int64_t>(lat * 1000 / sr, 2000));
        }
    }
    if (ms >= 0) {
        const int64_t total = static_cast<int64_t>(ms) + eq_latency_ms_.load(std::memory_order_relaxed);
        ms = static_cast<int32_t>(std::clamp<int64_t>(total, 0, 2000));
    }
    latency_ms_.store(ms, std::memory_order_relaxed);
    return ms;
#elif defined(_WIN32)
    // B2: never touch dev_ or call the borrowed WASAPI client from the polling thread. The device base latency
    // was measured on the owning thread at open/reopen and published atomically; add the live EQ delay here.
    const int32_t base = latency_base_ms_.load(std::memory_order_acquire);
    int32_t ms = -1;
    if (base >= 0) {
        const int64_t total = static_cast<int64_t>(base) + eq_latency_ms_.load(std::memory_order_relaxed);
        ms = static_cast<int32_t>(std::clamp<int64_t>(total, 0, 2000));
    }
    latency_ms_.store(ms, std::memory_order_relaxed);
    return ms;
#else
    return -1;
#endif
}

bool Engine::poll_event(xc_event* out) {
    std::lock_guard<std::mutex> lk(ev_mu_);
    xc_event e;
    while (cb_events_.pop(&e)) events_.push_back(e);
    if (events_.empty()) return false;
    *out = events_.front();
    events_.pop_front();
    return true;
}

void Engine::housekeeping_locked() { housekeeping_locked_at(now_ms()); }

void Engine::housekeeping_locked_at(int64_t now) {
    uint64_t seq1 = pub_seq_.load(std::memory_order_acquire);
    if (seq1 & 1u) return;
    Track* c = pub_cur_.load(std::memory_order_acquire);
    Track* n = pub_next_.load(std::memory_order_acquire);
    Track* x = pub_xf_.load(std::memory_order_acquire);
    const uint64_t applied = cmd_applied_.load(std::memory_order_acquire);
    const uint64_t pushed = cmd_pushed_.load(std::memory_order_acquire);
    const uint64_t seq2 = pub_seq_.load(std::memory_order_acquire);
    if (seq1 != seq2) return;
    const bool settled = !running_.load() || applied == pushed;
    bool fake_device = false;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    fake_device = test_fake_device_;
#endif
    // B2: a reroute notification only flags a serialized reopen under mu_; latency is re-measured at open.
    if (reroute_requested_.exchange(false, std::memory_order_acq_rel)) {
        latency_base_ms_.store(-1, std::memory_order_release);
        latency_ms_.store(-1, std::memory_order_release);
        if (running_.load() && dev_inited_) {
            XLOG("output reroute requested: reopening output device");
            stop_locked();
            const int r = start_locked();
            if (r != XC_OK) {
                XLOG("reroute reopen failed: %d", r);
                terminal_pause_locked(r);
                return;
            }
            watchdog_reset_locked();
        }
        return;
    }
#if defined(_WIN32)
    // B2: auto-rerouting is disabled so miniaudio never mutates dev_ outside mu_; poll the system default
    // playback device at most once a second and reopen through the serialized stop/start path when following it.
    if (!fake_device && ctx_inited_ && running_.load() && dev_inited_ &&
        (selected_device_id_.empty() || device_fallback_) && now >= reroute_check_ms_ + 1000) {
        reroute_check_ms_ = now;
        ma_device_info* playback = nullptr;
        ma_uint32 count = 0;
        if (ma_context_get_devices(&ctx_, &playback, &count, nullptr, nullptr) == MA_SUCCESS) {
            std::string def;
            for (ma_uint32 i = 0; i < count; ++i) {
                if (playback[i].isDefault) {
                    def = device_id_for(playback[i].id, ctx_.backend);
                    break;
                }
            }
            if (!def.empty() && !opened_default_id_.empty() && def != opened_default_id_) {
                XLOG("default output device changed: reopening");
                latency_base_ms_.store(-1, std::memory_order_release);
                latency_ms_.store(-1, std::memory_order_release);
                stop_locked();
                const int r = start_locked();
                if (r != XC_OK) {
                    XLOG("default output reopen failed: %d", r);
                    terminal_pause_locked(r);
                    return;
                }
                watchdog_reset_locked();
                return;
            }
        }
    }
#endif
    // Close the output stream after a while of silence (an open AAudio stream keeps the audio path awake).
    if (running_.load() && settled && pub_silent_.load()) {
        if (idle_since_ms_ == 0) idle_since_ms_ = now;
        else if (now - idle_since_ms_ > kIdleStopMs) {
            XLOG("idle: closing output stream");
            stop_locked();
        }
    } else {
        idle_since_ms_ = 0;
    }
    // Restart a stream that died under us while playing.
    if (running_.load() && dev_inited_ && !fake_device && !ma_device_is_started(&dev_) && !pub_silent_.load()) {
        XLOG("output stream lost: reopening");
        stop_locked();
        const int r = start_locked();
        if (r != XC_OK) {
            terminal_pause_locked(r);
            return;
        }
        wd_last_gen_ = sh_->gen.load(std::memory_order_acquire);
        wd_last_progress_ms_ = now;
        wd_reopens_ = 0;
        wd_next_try_ms_ = 0;
    }
    // Silent-callback watchdog (R2): the device is running and playing, but render() stopped advancing sh_->gen
    // for >= 3 s (frozen WASAPI callback after sleep / BT / USB glitch). Reopen with exponential backoff and
    // give up with XC_EV_DEVICE_ERROR + XC_PAUSED after kMaxWatchdogReopens attempts.
    {
        const bool playing = pub_state_.load(std::memory_order_relaxed) == XC_PLAYING &&
                             !pub_silent_.load(std::memory_order_relaxed);
        const bool no_dev_env = test_no_device_enabled();
        const bool watch = playing && (fake_device || (!no_dev_env && running_.load() && dev_inited_) ||
                                       (!no_dev_env && wd_reopens_ > 0));
        const uint64_t gen = sh_->gen.load(std::memory_order_acquire);
        if (!watch) {
            wd_last_gen_ = gen;
            wd_last_progress_ms_ = 0;
            wd_reopens_ = 0;
            wd_next_try_ms_ = 0;
        } else if (gen != wd_last_gen_ || wd_last_progress_ms_ == 0) {
            // Progress: the callback is alive again.
            wd_last_gen_ = gen;
            wd_last_progress_ms_ = now;
            wd_reopens_ = 0;
            wd_next_try_ms_ = 0;
        } else if (now - wd_last_progress_ms_ >= kSilentWatchdogMs && now >= wd_next_try_ms_) {
            if (wd_reopens_ >= kMaxWatchdogReopens) {
                // B1: quiesce the device with the normal stop protocol (waits for the callback to leave data_cb and
                // drains queued commands) before touching cb_ or the event queue from this thread.
                const uint64_t gen_before_stop = gen;
                stop_locked();
                const uint64_t gen_after_stop = sh_->gen.load(std::memory_order_acquire);
                const bool progressed = gen_after_stop != gen_before_stop;
                const bool want_play = pub_state_.load(std::memory_order_relaxed) == XC_PLAYING;
                wd_reopens_ = 0;
                wd_next_try_ms_ = 0;
                if (progressed) {
                    // The callback actually resumed during quiesce: do not pause, reopen and keep playing.
                    wd_last_gen_ = gen_after_stop;
                    wd_last_progress_ms_ = now;
                    if (want_play) {
                        const int r = start_locked();
                        if (r != XC_OK) {
                            XLOG("silent callback watchdog: reopen after progress failed: %d", r);
                            terminal_pause_locked(r);
                        }
                    }
                    return;
                }
                if (!want_play) {
                    // Playback intent changed while stopping (e.g. a queued pause/seek was applied): no error.
                    wd_last_gen_ = gen_after_stop;
                    wd_last_progress_ms_ = 0;
                    return;
                }
                XLOG("silent callback watchdog: giving up after %d reopens", kMaxWatchdogReopens);
                wd_last_gen_ = gen_after_stop;
                wd_last_progress_ms_ = now;
                terminal_pause_locked(XC_ERR_DEVICE);
                return;
            }
            XLOG("silent callback watchdog: reopening output device (%d/%d)", wd_reopens_ + 1, kMaxWatchdogReopens);
            stop_locked();
            const int r = start_locked();
            ++wd_reopens_;
            wd_next_try_ms_ = now + (1000LL << (wd_reopens_ - 1));
            if (r != XC_OK) {
                XLOG("silent callback watchdog: reopen failed: %d", r);
            }
        }
    }
    if (!settled) return;
    // Re-read after settled (stop_locked above may have cleared xf/roles and updated pub_seq_).
    seq1 = pub_seq_.load(std::memory_order_acquire);
    if (seq1 & 1u) return;
    c = pub_cur_.load(std::memory_order_acquire);
    n = pub_next_.load(std::memory_order_acquire);
    x = pub_xf_.load(std::memory_order_acquire);
    if (cmd_applied_.load(std::memory_order_acquire) != cmd_pushed_.load(std::memory_order_acquire)) return;
    if (pub_seq_.load(std::memory_order_acquire) != seq1) return;
    const uint64_t gen = sh_->gen.load(std::memory_order_acquire);
    for (auto it = held_.begin(); it != held_.end();) {
        if (it->get() == c || it->get() == n || it->get() == x || (*it)->op_role() != kRoleNone) {
            // Never retire a slot that has just been assigned a role but whose published callback pointer
            // is not visible yet; control clears superseded roles under the new command identity.
            ++it;
            continue;
        }
        // Allocate both handoff nodes before mutating/erasing anything. If allocation or Retirer publication
        // fails, leave the track in held_ and retry on a later housekeeping pass: the exception-safe handoff
        // must never drop the final reference on the decoder worker.
        CleanupNode* grace_node = new (std::nothrow) CleanupNode();
        CleanupNode* release_node = new (std::nothrow) CleanupNode();
        if (!grace_node || !release_node) {
            delete grace_node;
            delete release_node;
            ++it;
            continue;
        }
        std::shared_ptr<Track> keep = *it;
        grace_node->track = keep;
        try {
            sh_->retirer.retire([this, grace_node]() noexcept { enqueue_cleanup_node(grace_node); }, gen);
        } catch (...) {
            grace_node->track.reset();
            delete grace_node;
            delete release_node;
            ++it;
            continue;
        }
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        {
            if (g_test_hk_gate_armed.exchange(false, std::memory_order_acq_rel)) {
                g_test_hk_gate_entered.store(true, std::memory_order_release);
                while (!g_test_hk_gate_release.load(std::memory_order_acquire)) {
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                g_test_hk_gate_entered.store(false, std::memory_order_release);
            }
        }
#endif
        keep->set_role_and_bump(kRoleNone);
        // Guaranteed strong reference `keep` spans held_.erase(); only after removal is the preallocated
        // release node handed to cleanup (no allocation and no final destructor on this worker).
        it = held_.erase(it);
        release_node->track = std::move(keep);
        enqueue_cleanup_node(release_node);
    }
}

void Engine::handoff_decoder_tracks(std::vector<std::shared_ptr<Track>>& tracks) noexcept {
    if (tracks.empty()) return;
    // Any local reference to a track already retired from held_ is handed to the cleanup worker so a
    // decoder worker can never drop the final reference and join its prep thread here. Allocate the
    // cleanup node outside mu_ with a bounded retry budget; if allocation persistently fails, park the
    // reference in preallocated Engine storage so worker joins/shutdown never spin indefinitely and the
    // control thread destroys it later. Once enqueued this worker retains no final reference while
    // cleanup may destroy the track.
    constexpr int kMaxHandoffAllocAttempts = 64;
    std::unique_lock<std::mutex> lk(mu_);
    for (auto& t : tracks) {
        if (!t) continue;
        bool handled = false;
        for (int attempt = 0; attempt < kMaxHandoffAllocAttempts; ++attempt) {
            if (std::find(held_.begin(), held_.end(), t) != held_.end()) {
                handled = true;
                break;
            }
            lk.unlock();
            CleanupNode* node = nullptr;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            if (!test_take_handoff_alloc_failure())
#endif
                node = new (std::nothrow) CleanupNode();
            if (!node) {
                std::this_thread::yield();
                lk.lock();
                continue;
            }
            lk.lock();
            if (!t) {
                delete node;
                handled = true;
                break;
            }
            if (std::find(held_.begin(), held_.end(), t) != held_.end()) {
                delete node;
                handled = true;
                break;
            }
            node->track = std::move(t);
            lk.unlock();
            enqueue_cleanup_node(node);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            if (g_test_handoff_gate_armed.exchange(false, std::memory_order_acq_rel)) {
                g_test_handoff_gate_entered.store(true, std::memory_order_release);
                while (!g_test_handoff_gate_release.load(std::memory_order_acquire) &&
                       !quit_.load(std::memory_order_acquire)) {
                    std::this_thread::sleep_for(std::chrono::milliseconds(1));
                }
                g_test_handoff_gate_entered.store(false, std::memory_order_release);
            }
#endif
            lk.lock();
            handled = true;
            break;
        }
        if (!handled && t) {
            // Reusable preallocated emergency storage drained by the cleanup worker. No allocation can fail
            // here; if all slots are momentarily occupied by an in-progress cleanup drain, release mu_ and
            // wait for a recycled slot so more than kHandoffParkedSlots failures are still handed off safely.
            for (;;) {
                bool parked_now = false;
                {
                    std::unique_lock<std::mutex> clk(cleanup_mu_);
                    for (auto& parked : handoff_parked_) {
                        if (!parked) {
                            parked = std::move(t);
                            parked_now = true;
                            handled = true;
                            break;
                        }
                    }
                    if (parked_now) {
                        clk.unlock();
                        cleanup_cv_.notify_one();
                        break;
                    }
                    if (cleanup_stop_) break;  // cleanup stays alive through decoder joins
                }
                lk.unlock();
                {
                    std::unique_lock<std::mutex> clk(cleanup_mu_);
                    cleanup_cv_.wait(clk, [this] {
                        if (cleanup_stop_) return true;
                        for (const auto& parked : handoff_parked_) {
                            if (!parked) return true;
                        }
                        return false;
                    });
                }
                lk.lock();
            }
        }
    }
    tracks.clear();  // remaining refs are either owned by held_ or parked in cleanup-drained fallback slots
}

void Engine::decoder_main() { decoder_main_worker(false); }

void Engine::decoder_main_worker(bool next_worker) {
#if defined(__ANDROID__) || defined(__linux__)
    pthread_setname_np(pthread_self(), next_worker ? "xcore-dec-next" : "xcore-decoder");
#endif
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    struct DecoderThreadMarker {
        DecoderThreadMarker() { track_test_set_decoder_thread(true); }
        ~DecoderThreadMarker() { track_test_set_decoder_thread(false); }
    } decoder_thread_marker;
#endif
    // One checked outer MTA scope per decoder thread (H2). A failed initialization latches worker-wide:
    // AAC tracks get a late typed error, WebM decoding remains usable.
    MtaThreadScope com;
    bool worker_failed = !com.ok();
    // Per-track AAC MFT sessions live only on the worker thread that owns them and are destroyed before the
    // thread's MTA scope is torn down (declared after com, so destroyed first).
    std::map<int64_t, std::unique_ptr<DecoderContext>> aac_ctxs;
    const int want_role = next_worker ? kRoleNext : kRoleCurrent;
    while (!quit_.load()) {
        // Declared outside try so any exception after the snapshot transfers its references to cleanup
        // instead of destroying a final track reference on this decoder worker.
        std::vector<std::shared_ptr<Track>> tracks;
        try {
            const uint64_t wake_seen = dec_wake_seq_.load(std::memory_order_acquire);
            {
                std::lock_guard<std::mutex> lk(mu_);
                if (!next_worker) {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
                    if (test_auto_housekeeping_.load(std::memory_order_acquire)) housekeeping_locked();
#else
                    housekeeping_locked();
#endif
                }
                for (const auto& t : held_) {
                    // Role-filter using the same coherent token snapshots use; current and next slots are
                    // decoded by independent workers so slow next-slot I/O cannot stall current playback.
                    if (t->op_role() == want_role) tracks.push_back(t);
                }
            }
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            if (test_worker_mta_failed_.load(std::memory_order_acquire)) worker_failed = true;
#endif
            if (worker_failed) {
                aac_ctxs.clear();
            } else {
                // Prune decoder sessions for tracks that left this worker's role snapshot.
                for (auto it = aac_ctxs.begin(); it != aac_ctxs.end();) {
                    bool present = false;
                    for (const auto& t : tracks) {
                        if (t->id == it->first) {
                            present = true;
                            break;
                        }
                    }
                    if (!present) it = aac_ctxs.erase(it);
                    else ++it;
                }
            }
            bool worked = false;
            for (auto& t : tracks) {
                // R14/M6: capture the complete first routing observation (readiness + kind/context need)
                // before any deterministic test pause. Once ready is observed, kind and header state are
                // immutable (published before ready with release ordering); unready tracks defer this pass.
                const bool observed_ready = t->ready.load(std::memory_order_acquire);
                // AAC context is needed by MP4/AAC tracks and by local cached ADTS-LC tracks (raw MF path).
                const bool observed_aac = t->needs_aac_context();
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
                {
                    std::unique_lock<std::mutex> gl(test_worker_gate_mu_);
                    if (test_worker_gate_armed_) {
                        test_worker_gate_entered_ = true;
                        test_worker_gate_cv_.notify_all();
                        test_worker_gate_cv_.wait(gl, [this] { return test_worker_gate_open_ || quit_.load(); });
                    }
                }
#endif
                if (!observed_ready) continue;
                DecodeSnapshot snap = t->op_snapshot();
                if (snap.role != want_role) continue;
                const bool aac = observed_aac;
                DecoderContext* ctx = nullptr;
                if (aac && !worker_failed && !t->has_error()) {
                    try {
                        auto& slot = aac_ctxs[t->id];
                        if (!slot) slot.reset(new DecoderContext());
                        ctx = slot.get();
                    } catch (...) {
                        worker_failed = true;
                        aac_ctxs.clear();
                        ctx = nullptr;
                    }
                }
                try {
                    constexpr int64_t kMaxTimelineFrames = 24ll * 3600 * 48000;
                    if (want_role == kRoleCurrent) {
                        // The position is versioned coherently with the generation in the same snapshot; never
                        // reload a separately racing playhead for the decode window.
                        int64_t p = snap.playhead;
                        if (p < 0) p = 0;
                        if (p > kMaxTimelineFrames) p = kMaxTimelineFrames;
                        snap.from = p;
                        snap.to = p <= kMaxTimelineFrames - kLookahead ? p + kLookahead : kMaxTimelineFrames;
                    } else {
                        snap.from = 0;
                        snap.to = kNextHead;
                    }
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
                    if (!next_worker) {
                        test_current_snap_gen_.store(snap.gen, std::memory_order_relaxed);
                        test_current_snap_from_.store(snap.from, std::memory_order_relaxed);
                        test_current_snap_seq_.fetch_add(1, std::memory_order_release);
                    }
                    if (!local_test::decode_dispatch_gate_reach(quit_, sh_->cancel, snap.role)) continue;
#endif
                    worked |= t->decode_some_snapshot(snap, next_worker ? 25 : 50, ctx);
                    // Evict around the *same* coherent snapshot cursor; a seek/assignment that superseded it
                    // makes the validation-gated eviction a no-op instead of evicting the new window.
                    if (want_role == kRoleCurrent) {
                        t->evict_if_snapshot(snap.from, snap);
                    } else {
                        t->evict_if_snapshot(0, snap);
                    }
                    // L-A: release the MFT/MF lease as soon as a track enters a terminal error state.
                    if (aac && t->has_error()) aac_ctxs.erase(t->id);
                } catch (const std::bad_alloc&) {
                    if (t->is_local()) {
                        // Fail only the offending local track; other tracks (local/WebM/MP4) stay playable.
                        t->mark_worker_error(XC_ERR_STATE, "track worker allocation failure");
                    } else {
                        worker_failed = true;
                        aac_ctxs.clear();
                    }
                } catch (...) {
                    if (t->is_local()) {
                        t->mark_worker_error(XC_ERR_FORMAT, "track worker exception");
                    } else {
                        // H3: no exception may escape the worker loop; fail this worker's AAC capability and
                        // keep WebM tracks usable.
                        worker_failed = true;
                        aac_ctxs.clear();
                    }
                }
            }
            sh_->retirer.collect(&sh_->gen);
            handoff_decoder_tracks(tracks);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            {
                std::lock_guard<std::mutex> pass_lk(test_worker_gate_mu_);
                test_decoder_passes_.fetch_add(1, std::memory_order_release);
                if (!next_worker) test_current_passes_.fetch_add(1, std::memory_order_release);
                else test_next_passes_.fetch_add(1, std::memory_order_release);
                test_worker_passes_.fetch_add(1, std::memory_order_acq_rel);
                test_worker_gate_cv_.notify_all();
            }
#endif
            if (!worked && !quit_.load(std::memory_order_acquire)) {
                std::unique_lock<std::mutex> lk(dec_mu_);
                dec_cv_.wait_for(lk, std::chrono::milliseconds(kIdleWaitMs), [this, wake_seen] {
                    return quit_.load(std::memory_order_acquire) ||
                           dec_wake_seq_.load(std::memory_order_acquire) != wake_seen;
                });
            }
        } catch (...) {
            // Allocation/other failure inside the worker loop: transfer any snapshot references to cleanup
            // before unwinding, latch failure, release AAC sessions, sleep briefly and continue serving
            // WebM without terminating the process.
            handoff_decoder_tracks(tracks);
            worker_failed = true;
            try {
                aac_ctxs.clear();
            } catch (...) {
            }
            std::this_thread::sleep_for(std::chrono::milliseconds(10));
        }
    }
    // Destroy all AAC sessions (MFT + MF lease) before the MTA scope leaves COM.
    aac_ctxs.clear();
}

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
void Engine::test_worker_gate_arm(bool on) {
    std::lock_guard<std::mutex> lk(test_worker_gate_mu_);
    test_worker_gate_armed_ = on;
    test_worker_gate_entered_ = false;
    test_worker_gate_open_ = !on;
    test_worker_gate_cv_.notify_all();
}
bool Engine::test_wait_worker_gate_entered(int timeout_ms) {
    std::unique_lock<std::mutex> lk(test_worker_gate_mu_);
    return test_worker_gate_cv_.wait_for(lk, std::chrono::milliseconds(timeout_ms),
                                         [this] { return test_worker_gate_entered_ || quit_.load(); });
}
void Engine::test_worker_gate_release() {
    std::lock_guard<std::mutex> lk(test_worker_gate_mu_);
    test_worker_gate_open_ = true;
    test_worker_gate_entered_ = false;
    test_worker_gate_cv_.notify_all();
}
bool Engine::test_wait_worker_passes(uint64_t target, int timeout_ms) {
    std::unique_lock<std::mutex> lk(test_worker_gate_mu_);
    return test_worker_gate_cv_.wait_for(lk, std::chrono::milliseconds(timeout_ms), [this, target] {
        return test_worker_passes_.load(std::memory_order_acquire) >= target || quit_.load();
    });
}

bool Engine::test_wait_cleanup_idle(int timeout_ms) {
    std::unique_lock<std::mutex> lk(cleanup_mu_);
    return cleanup_cv_.wait_for(lk, std::chrono::milliseconds(timeout_ms), [this] {
        if (cleanup_head_ != nullptr || cleanup_busy_) return false;
        for (const auto& parked : handoff_parked_) {
            if (parked) return false;
        }
        return true;
    });
}

void Engine::test_housekeeping_gate_arm(bool on) {
    g_test_hk_gate_entered.store(false, std::memory_order_relaxed);
    g_test_hk_gate_release.store(!on, std::memory_order_release);
    g_test_hk_gate_armed.store(on, std::memory_order_release);
}

bool Engine::test_housekeeping_gate_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_test_hk_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}

void Engine::test_housekeeping_gate_release() {
    g_test_hk_gate_release.store(true, std::memory_order_release);
}

void Engine::test_handoff_gate_arm(bool on) {
    g_test_handoff_gate_entered.store(false, std::memory_order_relaxed);
    g_test_handoff_gate_release.store(!on, std::memory_order_release);
    g_test_handoff_gate_armed.store(on, std::memory_order_release);
}

bool Engine::test_handoff_gate_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_test_handoff_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}

void Engine::test_handoff_gate_release() {
    g_test_handoff_gate_release.store(true, std::memory_order_release);
}

void Engine::test_set_fake_device(bool on) {
    std::lock_guard<std::mutex> lk(mu_);
    test_fake_device_ = on;
    test_start_calls_ = 0;
    test_start_attempts_.store(0, std::memory_order_release);
    if (on) {
        running_.store(true, std::memory_order_release);
        dev_inited_ = true;
        sh_->retirer.set_callback_idle(false);
        sh_->callback_idle.store(false, std::memory_order_release);
        latency_base_ms_.store(test_fake_latency_base_ms_, std::memory_order_release);
    } else {
        running_.store(false, std::memory_order_release);
        dev_inited_ = false;
        sh_->retirer.set_callback_idle(true);
        sh_->callback_idle.store(true, std::memory_order_release);
        latency_base_ms_.store(-1, std::memory_order_release);
    }
}

void Engine::test_set_pub_playing(bool silent) {
    pub_state_.store(XC_PLAYING, std::memory_order_relaxed);
    pub_silent_.store(silent, std::memory_order_relaxed);
}

void Engine::test_run_housekeeping_at(int64_t fake_now_ms) {
    std::lock_guard<std::mutex> lk(mu_);
    housekeeping_locked_at(fake_now_ms);
}

void Engine::test_set_fake_latency_base_ms(int32_t ms) {
    std::lock_guard<std::mutex> lk(mu_);
    test_fake_latency_base_ms_ = ms;
    if (test_fake_device_ && running_.load()) latency_base_ms_.store(ms, std::memory_order_release);
}

void Engine::test_set_render_gate(bool on) {
    std::lock_guard<std::mutex> lk(test_gate_mu_);
    test_gate_armed_ = on;
    test_gate_entered_ = false;
    test_gate_open_ = !on;
    test_gate_cv_.notify_all();
}

bool Engine::test_wait_render_entered(int timeout_ms) {
    std::unique_lock<std::mutex> lk(test_gate_mu_);
    return test_gate_cv_.wait_for(lk, std::chrono::milliseconds(timeout_ms),
                                  [this] { return test_gate_entered_ || quit_.load(); });
}

void Engine::test_release_render_gate() {
    std::lock_guard<std::mutex> lk(test_gate_mu_);
    test_gate_open_ = true;
    test_gate_entered_ = false;
    test_gate_cv_.notify_all();
}

void Engine::test_render_enter() {
    test_render_inflight_.fetch_add(1, std::memory_order_acq_rel);
    std::unique_lock<std::mutex> lk(test_gate_mu_);
    if (test_gate_armed_) {
        test_gate_entered_ = true;
        test_gate_cv_.notify_all();
        test_gate_cv_.wait(lk, [this] {
            return !test_gate_armed_ || test_gate_open_ || quit_.load(std::memory_order_acquire);
        });
    }
}

void Engine::test_render_leave() { test_render_inflight_.fetch_sub(1, std::memory_order_acq_rel); }

void Engine::test_eq_block_mode(int mode) {
    std::lock_guard<std::mutex> lk(test_eq_block_mu_);
    test_eq_block_mode_.store(mode, std::memory_order_release);
    test_eq_block_cv_.notify_all();
}

bool Engine::test_eq_wait_blocked(int timeout_ms) {
    std::unique_lock<std::mutex> lk(test_eq_block_mu_);
    const bool ok = test_eq_block_cv_.wait_for(lk, std::chrono::milliseconds(timeout_ms),
                                               [this] { return test_eq_blocked_ || quit_.load(); });
    return ok && test_eq_blocked_;
}

void Engine::test_eq_release_block() {
    std::lock_guard<std::mutex> lk(test_eq_block_mu_);
    test_eq_block_mode_.store(0, std::memory_order_release);
    test_eq_block_cv_.notify_all();
}
bool Engine::test_eq_wait_config_ack(uint64_t min_acks, int timeout_ms) {
    std::unique_lock<std::mutex> lk(test_eq_block_mu_);
    return test_eq_block_cv_.wait_for(lk, std::chrono::milliseconds(timeout_ms), [this, min_acks] {
        return test_eq_cfg_acks_.load(std::memory_order_acquire) >= min_acks ||
               quit_.load(std::memory_order_acquire);
    });
}
bool Engine::test_wait_decoder_passes(uint64_t min_passes, int timeout_ms) {
    std::unique_lock<std::mutex> lk(test_worker_gate_mu_);
    test_worker_gate_cv_.wait_for(lk, std::chrono::milliseconds(timeout_ms), [this, min_passes] {
        return test_decoder_passes_.load(std::memory_order_acquire) >= min_passes ||
               quit_.load(std::memory_order_acquire);
    });
    return test_decoder_passes_.load(std::memory_order_acquire) >= min_passes;
}
bool Engine::test_wait_current_passes(uint64_t min_passes, int timeout_ms) {
    std::unique_lock<std::mutex> lk(test_worker_gate_mu_);
    test_worker_gate_cv_.wait_for(lk, std::chrono::milliseconds(timeout_ms), [this, min_passes] {
        return test_current_passes_.load(std::memory_order_acquire) >= min_passes ||
               quit_.load(std::memory_order_acquire);
    });
    return test_current_passes_.load(std::memory_order_acquire) >= min_passes;
}
bool Engine::test_wait_next_passes(uint64_t min_passes, int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (test_next_passes_.load(std::memory_order_acquire) < min_passes) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
void Engine::test_mixer_after_commands_arm(bool on) {
    std::lock_guard<std::mutex> lk(test_mixer_gate_mu_);
    test_mixer_gate_armed_ = on;
    test_mixer_gate_entered_ = false;
    test_mixer_gate_open_ = !on;
    test_mixer_gate_cv_.notify_all();
}
bool Engine::test_wait_mixer_after_commands_entered(int timeout_ms) {
    std::unique_lock<std::mutex> lk(test_mixer_gate_mu_);
    return test_mixer_gate_cv_.wait_for(lk, std::chrono::milliseconds(timeout_ms),
                                        [this] { return test_mixer_gate_entered_ || quit_.load(); });
}
void Engine::test_mixer_after_commands_release() {
    std::lock_guard<std::mutex> lk(test_mixer_gate_mu_);
    test_mixer_gate_open_ = true;
    test_mixer_gate_entered_ = false;
    test_mixer_gate_cv_.notify_all();
}
void Engine::test_mixer_after_commands_reach() {
    std::unique_lock<std::mutex> lk(test_mixer_gate_mu_);
    if (!test_mixer_gate_armed_) return;
    test_mixer_gate_entered_ = true;
    test_mixer_gate_cv_.notify_all();
    test_mixer_gate_cv_.wait(lk, [this] {
        return test_mixer_gate_open_ || quit_.load(std::memory_order_acquire);
    });
    test_mixer_gate_entered_ = false;
    test_mixer_gate_armed_ = false;
}

void Engine::test_fake_set_available(const char* id, bool available) {
    std::lock_guard<std::mutex> lk(mu_);
    const std::string s = id != nullptr ? std::string(id) : std::string();
    auto it = std::find(test_fake_devices_.begin(), test_fake_devices_.end(), s);
    if (available && it == test_fake_devices_.end()) test_fake_devices_.push_back(s);
    if (!available && it != test_fake_devices_.end()) test_fake_devices_.erase(it);
}

void Engine::test_fake_fail_start(int count) {
    std::lock_guard<std::mutex> lk(mu_);
    test_fail_starts_ = count;
}

bool Engine::test_device_fallback() {
    std::lock_guard<std::mutex> lk(mu_);
    return device_fallback_;
}

std::string Engine::test_effective_device_id() {
    std::lock_guard<std::mutex> lk(mu_);
    return effective_device_id_;
}
#endif

}  // namespace xc
