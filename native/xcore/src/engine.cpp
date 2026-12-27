#include "engine.h"

#include <algorithm>
#include <chrono>
#include <cstdlib>
#include <cstring>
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
    const size_t n = src ? std::strlen(src) : 0;
    const size_t c = std::min(n, cap - 1);
    if (c > 0) std::memcpy(dst, src, c);
    dst[c] = '\0';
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
}  // namespace

Engine::Engine(int32_t sample_rate, int32_t period_ms)
    : sh_(std::make_shared<Shared>()), sample_rate_(sample_rate > 0 ? sample_rate : 48000), period_ms_(period_ms) {
    eq_in_ring_ = std::make_unique<EqFrameRing>();
    eq_out_ring_ = std::make_unique<EqFrameRing>();
    static_assert(sizeof(render_tmp_) >= static_cast<size_t>(kChunk) * 2 * sizeof(float), "render scratch too small");
    sh_->set_wake([this] {
        {
            std::lock_guard<std::mutex> lk(dec_mu_);
            dec_wake_ = true;
        }
        dec_cv_.notify_one();
    });
    dec_thread_ = std::thread(&Engine::decoder_main, this);
    eq_thread_ = std::thread(&Engine::eq_main, this);
}

Engine::~Engine() {
    sh_->set_wake(nullptr);
    quit_.store(true, std::memory_order_release);
    {
        std::lock_guard<std::mutex> lk(dec_mu_);
        dec_wake_ = true;
    }
    dec_cv_.notify_one();
    {
        std::lock_guard<std::mutex> lk(eq_wait_mu_);
    }
    eq_cv_.notify_all();
    if (dec_thread_.joinable()) dec_thread_.join();
    if (eq_thread_.joinable()) eq_thread_.join();
    std::lock_guard<std::mutex> lk(mu_);
    stop_locked();
    tap_active_.store(nullptr, std::memory_order_release);
    held_.clear();
    sh_->callback_idle.store(true);
    sh_->retirer.collect(~0ull, true);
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

int Engine::start() {
    std::lock_guard<std::mutex> lk(mu_);
    user_stopped_ = false;
    return start_locked();
}

int Engine::start_locked() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    // Test-only hooks: unit tests set XCORE_TEST_NO_DEVICE so play() keeps commands on the control path and
    // render() is driven deterministically by hand instead of racing a real output-device callback. The watchdog
    // tests additionally install a fake running device that survives stop/start without touching miniaudio.
    if (test_fake_device_) {
        running_.store(true, std::memory_order_release);
        dev_inited_ = true;
        sh_->callback_idle.store(false);
        idle_since_ms_ = 0;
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
        ma_device_id chosen_id{};
        const ma_device_id* chosen = nullptr;
        if (!selected_device_id_.empty()) {
            ma_device_info* playback = nullptr;
            ma_uint32 count = 0;
            if (ma_context_get_devices(&ctx_, &playback, &count, nullptr, nullptr) == MA_SUCCESS) {
                for (ma_uint32 i = 0; i < count; ++i) {
                    if (device_id_for(playback[i].id, ctx_.backend) == selected_device_id_) {
                        chosen_id = playback[i].id;
                        chosen = &chosen_id;
                        break;
                    }
                }
            }
            if (!chosen) {
                XLOG("selected output device not found, falling back to the system default");
            }
        }
        cfg.playback.pDeviceID = chosen;
        ma_result r = ma_device_init(&ctx_, &cfg, &dev_);
        if (r != MA_SUCCESS) {
            XLOG("ma_device_init failed: %d", r);
            return XC_ERR_DEVICE;
        }
        dev_inited_ = true;
        XLOG("device: %s, %u Hz, period %u frames", dev_.playback.name, dev_.playback.internalSampleRate,
             dev_.playback.internalPeriodSizeInFrames);
    }
    sh_->callback_idle.store(false);
    running_.store(true);
    ma_result r = ma_device_start(&dev_);
    if (r != MA_SUCCESS) {
        running_.store(false);
        sh_->callback_idle.store(true);
        XLOG("ma_device_start failed: %d", r);
        // A failed start leaves the device unusable: drop it so the next attempt opens a fresh one.
        ma_device_uninit(&dev_);
        dev_inited_ = false;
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
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    if (test_fake_device_) {
        // Fake device (watchdog tests): toggle the flags without touching miniaudio and keep the published
        // playing state intact so the watchdog can observe all reopen attempts.
        running_.store(false, std::memory_order_release);
        dev_inited_ = false;
        stopping_.store(false, std::memory_order_release);
        sh_->callback_idle.store(true);
        return;
    }
#endif
    if (dev_inited_) {
        ma_device_uninit(&dev_);  // stops the device and waits for the callback to return
        dev_inited_ = false;
    }
    running_.store(false, std::memory_order_release);
    stopping_.store(false, std::memory_order_release);
    cb_.xf_left = 0;
    cb_.xf_track = nullptr;
    sh_->callback_idle.store(true);
    // The callback is gone: commands still queued are applied here.
    Command c;
    uint64_t n = 0;
    while (cmds_.pop(&c)) {
        apply(c);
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
                apply(c);
                publish(1);
                if (cb_.state == XC_PLAYING) {
                    const int r = start_locked();
                    if (r != XC_OK) {
                        cb_.state = XC_PAUSED;
                        cb_.fade = 0.f;
                        publish();
                        push_event(XC_EV_DEVICE_ERROR, r, pub_track_id_.load());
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
        apply(c);
        publish(1);
        return XC_OK;
    }
}

int Engine::set_track(const std::shared_ptr<Track>& t, int64_t start_sample) {
    std::lock_guard<std::mutex> lk(mu_);
    if (t) {
        if (std::find(held_.begin(), held_.end(), t) == held_.end()) held_.push_back(t);
        t->role.store(kRoleCurrent);
        t->playhead.store(std::max<int64_t>(0, start_sample));
    }
    Command c{Command::SetTrack, t.get(), start_sample};
    const int r = send_locked(c);
    sh_->wake();
    return r;
}

int Engine::set_next(const std::shared_ptr<Track>& t) {
    std::lock_guard<std::mutex> lk(mu_);
    if (t) {
        if (std::find(held_.begin(), held_.end(), t) == held_.end()) held_.push_back(t);
        if (t->role.load() != kRoleCurrent) {
            t->role.store(kRoleNext);
            t->playhead.store(0);
        }
    }
    Command c{Command::SetNext, t.get(), 0};
    const int r = send_locked(c);
    sh_->wake();
    return r;
}

int Engine::play(int32_t fade_ms) {
    std::lock_guard<std::mutex> lk(mu_);
    user_stopped_ = false;
    int r = start_locked();
    if (r != XC_OK) r = start_locked();  // one more try on a freshly opened device
    if (r != XC_OK) {
        // Surface the failure as an engine event too, not only as the JNI return code.
        push_event(XC_EV_DEVICE_ERROR, r, pub_track_id_.load());
        return r;
    }
    Command c{Command::Play, nullptr, fade_ms};
    return send_locked(c);
}

int Engine::pause(int32_t fade_ms) {
    std::lock_guard<std::mutex> lk(mu_);
    Command c{Command::Pause, nullptr, fade_ms};
    return send_locked(c);
}

int Engine::seek(int64_t sample) {
    std::lock_guard<std::mutex> lk(mu_);
    // Let the decoder and the loader react before the callback picks the command up.
    for (auto& t : held_) {
        if (t->role.load() == kRoleCurrent) t->playhead.store(std::max<int64_t>(0, sample));
    }
    Command c{Command::Seek, nullptr, sample};
    const int r = send_locked(c);
    sh_->wake();
    return r;
}

void Engine::set_vocal_off(bool on) {
    std::lock_guard<std::mutex> lk(mu_);
    Command c{Command::Vocal, nullptr, on ? 1 : 0};
    send_locked(c);
}

void Engine::apply(const Command& c) {
    auto step = [this](float ms) { return ms <= 0.f ? 1.f : 1.f / (ms * static_cast<float>(sample_rate_) / 1000.f); };
    const int64_t xf_frames = static_cast<int64_t>(kSeekFadeMs) * sample_rate_ / 1000;
    const int64_t start_ahead = kStartAheadMs * sample_rate_ / 1000;
    // An audible position is faded out over 15 ms (never cut) when the playhead jumps elsewhere.
    auto tail_out = [&](Track* from) {
        const bool audible = cb_.state == XC_PLAYING && cb_.fade > 0.f && !cb_.waiting;
        if (audible && from) {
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
            eq_reset_req_.fetch_add(1, std::memory_order_release);
            tail_out(cb_.cur);
            if (cb_.cur && cb_.cur != c.track && cb_.cur != cb_.next) cb_.cur->role.store(kRoleNone);
            if (cb_.next == c.track) cb_.next = nullptr;
            cb_.cur = c.track;
            cb_.cursor = std::max<int64_t>(0, c.value);
            cb_.g = 0.f;
            cb_.g_on = false;
            cb_.inst_dropped = false;
            cb_.host_on = false;
            cb_.host_mix = 0.f;
            cb_.primed = false;
            cb_.starving = false;
            if (!c.track) {
                cb_.state = XC_STOPPED;
                cb_.fade = cb_.fade_target = 0.f;
                cb_.waiting = false;
                break;
            }
            c.track->role.store(kRoleCurrent);
            c.track->playhead.store(cb_.cursor);
            if (cb_.state == XC_STOPPED || cb_.state == XC_ENDED) cb_.state = XC_PAUSED;
            // Start rule: sound begins only with >= 1.5 s decoded ahead, then a 15 ms fade-in.
            cb_.waiting = true;
            cb_.wait_need = start_ahead;
            cb_.resume_fade_ms = kSeekFadeMs;
            cb_.fade = 0.f;
            cb_.fade_target = 0.f;
            break;
        }
        case Command::SetNext:
            if (cb_.next && cb_.next != cb_.cur && cb_.next != c.track) cb_.next->role.store(kRoleNone);
            cb_.next = c.track;
            if (c.track && c.track != cb_.cur) c.track->role.store(kRoleNext);
            break;
        case Command::Play:
            if (!cb_.cur) break;
            cb_.state = XC_PLAYING;
            cb_.fade_target = cb_.waiting ? 0.f : 1.f;
            cb_.fade_step = step(static_cast<float>(c.value));
            if (c.value <= 0 && !cb_.waiting) cb_.fade = 1.f;
            break;
        case Command::Pause:
            if (cb_.state != XC_PLAYING) break;
            cb_.state = XC_PAUSED;
            cb_.starving = false;
            cb_.fade_target = 0.f;
            cb_.fade_step = step(static_cast<float>(c.value));
            if (c.value <= 0) cb_.fade = 0.f;
            break;
        case Command::Seek: {
            if (!cb_.cur) break;
            eq_reset_req_.fetch_add(1, std::memory_order_release);
            const int64_t end = cb_.cur->end_samples.load(std::memory_order_acquire);
            int64_t target = std::max<int64_t>(0, c.value);
            if (end > 0 && target > end) target = end;
            const bool audible = tail_out(cb_.cur);
            cb_.cursor = target;
            cb_.cur->playhead.store(target);
            if (cb_.state == XC_ENDED) cb_.state = XC_PAUSED;
            cb_.primed = false;
            cb_.starving = false;
            cb_.g = 0.f;
            cb_.g_on = false;
            cb_.host_on = false;
            cb_.host_mix = 0.f;
            const int64_t need = std::min(start_ahead, std::max<int64_t>(0, end - target));
            if (audible && cb_.cur->orig.ready_run(target, need) >= need) {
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
            break;
        }
        case Command::Vocal:
            cb_.vocal = c.value != 0;
            cb_.inst_dropped = false;
            break;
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
    if (wanted == selected_device_id_) return XC_OK;
    selected_device_id_ = wanted;
    if (running_.load()) {
        // Reopen with the new selection; the playhead and playback state stay in cb_.
        stop_locked();
        const int r = start_locked();
        if (r != XC_OK) {
            XLOG("set_output_device: reopen failed: %d", r);
            return r;
        }
    }
    return XC_OK;
}

int Engine::set_eq_ir(const float* taps, int32_t count) {
    if (count < 0) return XC_ERR_ARG;
    if (count > 0 && !EqFir::valid_ir(taps, count)) return XC_ERR_ARG;
    if (count == 0 && !eq_enabled_.load(std::memory_order_acquire) && eq_bypass_ready_.load(std::memory_order_acquire)) {
        return XC_OK;
    }
    {
        std::lock_guard<std::mutex> lk(eq_cfg_mu_);
        eq_pending_taps_.clear();
        if (count > 0) eq_pending_taps_.assign(taps, taps + count);
        eq_pending_sr_ = sample_rate_;
        eq_pending_dirty_ = true;
    }
    if (count > 0) {
        // Make the audio callback route through the lock-free rings before the EQ thread starts working.
        eq_bypass_ready_.store(false, std::memory_order_release);
        eq_enabled_.store(true, std::memory_order_release);
    } else {
        // Keep routing until the EQ thread finishes the 50 ms fade to bypass (eq_bypass_ready_ stays false).
        eq_enabled_.store(false, std::memory_order_release);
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
    uint64_t reset_seen = eq_reset_req_.load(std::memory_order_acquire);
    while (!quit_.load(std::memory_order_acquire)) {
        // Fully bypassed: sleep until an IR is installed.
        if (!eq_enabled_.load(std::memory_order_acquire) && eq_bypass_ready_.load(std::memory_order_acquire)) {
            std::unique_lock<std::mutex> lk(eq_wait_mu_);
            eq_cv_.wait_for(lk, std::chrono::milliseconds(5), [this] {
                return quit_.load(std::memory_order_acquire) || eq_enabled_.load(std::memory_order_acquire) ||
                       !eq_bypass_ready_.load(std::memory_order_acquire);
            });
            lk.unlock();
            if (quit_.load(std::memory_order_acquire)) break;
            if (!eq_enabled_.load(std::memory_order_acquire) && eq_bypass_ready_.load(std::memory_order_acquire)) {
                continue;  // timeout / spurious wake: still bypassed
            }
            // Leaving bypass: drop any leftover input and never reuse stale pre-bypass history as FIR tail.
            eq_in_ring_->discard();
            eq_fir_.reset();
        }
        if (quit_.load(std::memory_order_acquire)) break;

        // 1. Apply a pending impulse response (copied out under eq_cfg_mu_; never touched by the callback).
        bool have_cfg = false;
        std::vector<float> taps;
        int32_t cfg_sr = sample_rate_;
        {
            std::lock_guard<std::mutex> lk(eq_cfg_mu_);
            if (eq_pending_dirty_) {
                have_cfg = true;
                taps = eq_pending_taps_;
                cfg_sr = eq_pending_sr_;
                eq_pending_dirty_ = false;
            }
        }
        if (have_cfg) {
            if (taps.empty()) {
                eq_fir_.set_ir(nullptr, 0, cfg_sr);
            } else {
                eq_fir_.set_ir(taps.data(), static_cast<int32_t>(taps.size()), cfg_sr);
            }
        }

        // 2. Track switch / seek: drop stale buffered audio and reset the FIR tails.
        const uint64_t req = eq_reset_req_.load(std::memory_order_acquire);
        if (req != reset_seen) {
            reset_seen = req;
            eq_in_ring_->discard();
            eq_fir_.reset();
        }

        // 3. Process every complete block currently available.
        bool processed = false;
        while (eq_in_ring_->readable() >= static_cast<size_t>(kEqBlock)) {
            if (quit_.load(std::memory_order_acquire)) break;
            eq_in_ring_->pop(in_block, static_cast<size_t>(kEqBlock));
            eq_fir_.process_block(in_block, out_block);
            eq_out_ring_->push(out_block, static_cast<size_t>(kEqBlock));
            processed = true;
            const int64_t avail = static_cast<int64_t>(eq_in_ring_->readable() + eq_out_ring_->readable());
            const int64_t lat = (avail + eq_fir_.group_delay_frames()) * 1000 / sample_rate_;
            eq_latency_ms_.store(static_cast<int32_t>(std::clamp<int64_t>(lat, 0, 2000)), std::memory_order_relaxed);
            if (eq_reset_req_.load(std::memory_order_acquire) != reset_seen) break;
            if (!eq_enabled_.load(std::memory_order_acquire) && !eq_fir_.active()) break;
        }

        // 4. Flat bypass after the crossfade finished: hand control back to the callback's direct path.
        if (!eq_fir_.active()) {
            eq_in_ring_->discard();
            eq_latency_ms_.store(0, std::memory_order_relaxed);
            eq_bypass_ready_.store(true, std::memory_order_release);
            continue;
        }
        if (!processed) {
            // No complete block yet (or waiting for the new IR to be applied): wait briefly for the callback.
            std::unique_lock<std::mutex> lk(eq_wait_mu_);
            eq_cv_.wait_for(lk, std::chrono::milliseconds(1));
        }
    }
}

// Audio callback entry point (P8): when the EQ is fully bypassed render_mixer writes straight to `out`
// (zero extra latency); otherwise audio flows through the lock-free rings and the xcore-eq thread.
void Engine::render(float* out, uint32_t frames) {
    if (!eq_enabled_.load(std::memory_order_acquire) && eq_bypass_ready_.load(std::memory_order_acquire)) {
        eq_routed_ = false;
        render_mixer(out, frames);
        return;
    }
    if (!eq_routed_) {
        eq_routed_ = true;
        // Do not replay frames left over from an earlier routed period.
        eq_out_ring_->discard();
    }
    const uint64_t req = eq_reset_req_.load(std::memory_order_acquire);
    if (req != eq_reset_seen_) {
        eq_reset_seen_ = req;
        eq_out_ring_->discard();
    }
    uint32_t pos = 0;
    while (pos < frames) {
        const uint32_t n = std::min<uint32_t>(kChunk, frames - pos);
        render_mixer(render_tmp_, n);
        eq_in_ring_->push(render_tmp_, n);
        pos += n;
    }
    const size_t got = eq_out_ring_->pop(out, frames);
    if (got < frames) {
        std::memset(out + got * 2, 0, static_cast<size_t>(frames - got) * 2 * sizeof(float));
        if (pub_state_.load(std::memory_order_relaxed) == XC_PLAYING &&
            !pub_buffering_.load(std::memory_order_relaxed)) {
            underruns_.fetch_add(1, std::memory_order_relaxed);
        }
    }
}

void Engine::render_mixer(float* out, uint32_t frames) {
    Command c;
    uint64_t napplied = 0;
    while (cmds_.pop(&c)) {
        apply(c);
        ++napplied;
    }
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
        int64_t r = cb_.xf_track ? cb_.xf_track->orig.ready_run(cb_.xf_from, n) : 0;
        if (r > 0) cb_.xf_track->orig.read(cb_.xf_from, r, x16);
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
            Track* nx = cb_.next;
            if (nx && cb_.state == XC_PLAYING) {
                const int64_t nx_end = nx->end_samples.load(std::memory_order_acquire);
                const int64_t head = std::min(ms(kStartAheadMs), nx_end);
                if (nx->ready.load(std::memory_order_acquire) && nx->orig.ready_run(0, head) >= head) {
                    // Gapless: the next track continues on the very next sample.
                    t->role.store(kRoleNone);
                    cb_.cur = nx;
                    cb_.next = nullptr;
                    cb_.cursor = 0;
                    cb_.g = 0.f;
                    cb_.g_on = false;
                    cb_.inst_dropped = false;
                    cb_.host_on = false;
                    cb_.host_mix = 0.f;
                    cb_.primed = false;
                    nx->role.store(kRoleCurrent);
                    nx->playhead.store(0);
                    set_buffering(false, nx);
                    push_event(XC_EV_TRACK_CHANGED, 0, nx->id);
                    continue;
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
        const int64_t got = t->orig.ready_run(cb_.cursor, want);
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
        t->orig.read(cb_.cursor, got, o16);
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
            if (local_run > 0) t->inst.read(cb_.cursor, std::min(local_run, got), i16);
            if (host_run > 0) t->host_inst.read(cb_.cursor, std::min(host_run, got), h16);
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
    if (cb_.cur) cb_.cur->playhead.store(cb_.cursor, std::memory_order_relaxed);
    publish(napplied);
    sh_->gen.fetch_add(1, std::memory_order_release);
}

void Engine::on_notification(const ma_device_notification* n) {
    if (n->type == ma_device_notification_type_stopped && running_.load(std::memory_order_acquire) &&
        !stopping_.load(std::memory_order_acquire)) {
        // Not requested by us (stream lost); the decoder thread restarts it.
        xc_event e{XC_EV_DEVICE_ERROR, 0, 0};
        std::lock_guard<std::mutex> lk(ev_mu_);
        events_.push_back(e);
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
    // WASAPI: GetStreamLatency plus one internal period, plus the current EQ pipeline + group delay.
    std::unique_lock<std::mutex> lk(mu_, std::try_to_lock);
    if (!lk.owns_lock()) return latency_ms_.load(std::memory_order_relaxed);
    int32_t ms = -1;
    if (dev_inited_ && running_.load() && dev_.pContext && dev_.pContext->backend == ma_backend_wasapi) {
        int64_t base_ms = 0;
        IAudioClient* client = reinterpret_cast<IAudioClient*>(dev_.wasapi.pAudioClientPlayback);
        if (client != nullptr) {
            REFERENCE_TIME hns = 0;
            const HRESULT hr = client->GetStreamLatency(&hns);
            if (SUCCEEDED(hr) && hns > 0) base_ms = static_cast<int64_t>(hns / 10000);
        }
        const int64_t sr = dev_.playback.internalSampleRate ? dev_.playback.internalSampleRate : sample_rate_;
        const int64_t period_ms =
            sr > 0 ? (static_cast<int64_t>(dev_.playback.internalPeriodSizeInFrames) * 1000LL) / sr : 0;
        if (base_ms == 0) {
            base_ms = period_ms * static_cast<int64_t>(std::max<uint32_t>(1u, dev_.playback.internalPeriods));
        }
        const int64_t total = base_ms + static_cast<int64_t>(eq_latency_ms_.load(std::memory_order_relaxed));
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
            cb_.state = XC_PAUSED;
            cb_.fade = 0.f;
            publish();
            push_event(XC_EV_DEVICE_ERROR, r, pub_track_id_.load());
            return;
        }
        wd_last_gen_ = sh_->gen.load(std::memory_order_acquire);
        wd_last_progress_ms_ = now;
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
                XLOG("silent callback watchdog: giving up after %d reopens", wd_reopens_);
                wd_reopens_ = 0;
                wd_next_try_ms_ = 0;
                wd_last_progress_ms_ = now;
                cb_.state = XC_PAUSED;
                cb_.fade = 0.f;
                publish();
                push_event(XC_EV_DEVICE_ERROR, XC_ERR_DEVICE, pub_track_id_.load());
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
        if (it->get() == c || it->get() == n || it->get() == x) {
            ++it;
            continue;
        }
        std::shared_ptr<Track> sp = *it;
        sp->role.store(kRoleNone);
        sh_->retirer.retire([sp] {}, gen);  // the callback may still hold the raw pointer for a moment
        it = held_.erase(it);
    }
}

void Engine::decoder_main() {
#if defined(__ANDROID__) || defined(__linux__)
    pthread_setname_np(pthread_self(), "xcore-decoder");
#endif
    while (!quit_.load()) {
        std::vector<std::shared_ptr<Track>> tracks;
        {
            std::lock_guard<std::mutex> lk(mu_);
            housekeeping_locked();
            tracks = held_;
        }
        std::stable_sort(tracks.begin(), tracks.end(),
                         [](const std::shared_ptr<Track>& a, const std::shared_ptr<Track>& b) {
                             return a->role.load() == kRoleCurrent && b->role.load() != kRoleCurrent;
                         });
        bool worked = false;
        for (auto& t : tracks) {
            const int role = t->role.load();
            if (role == kRoleCurrent) {
                const int64_t p = t->playhead.load(std::memory_order_relaxed);
                worked |= t->decode_some(p, p + kLookahead, 50);
                t->evict(p);
            } else if (role == kRoleNext && !worked) {
                worked |= t->decode_some(0, kNextHead, 25);
                t->evict(0);
            }
        }
        sh_->retirer.collect(sh_->gen.load(std::memory_order_acquire), sh_->callback_idle.load());
        tracks.clear();
        if (!worked) {
            std::unique_lock<std::mutex> lk(dec_mu_);
            dec_cv_.wait_for(lk, std::chrono::milliseconds(kIdleWaitMs), [this] { return dec_wake_ || quit_.load(); });
            dec_wake_ = false;
        }
    }
}

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
void Engine::test_set_fake_device(bool on) {
    std::lock_guard<std::mutex> lk(mu_);
    test_fake_device_ = on;
    test_start_calls_ = 0;
    if (on) {
        running_.store(true, std::memory_order_release);
        dev_inited_ = true;
    } else {
        running_.store(false, std::memory_order_release);
        dev_inited_ = false;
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
#endif

}  // namespace xc
