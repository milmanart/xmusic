// win_smtc_jni.cpp - Windows System Media Transport Controls (SMTC) JNI bridge for xMusic desktop.
//
// Exposes a small JNI surface to win.milmanart.xmusic.desktop.WindowsSmtcBridge.
// Each native session is addressed by a monotonically allocated nonzero ID in a registry; the device state is
// held by shared_ptr and the WinRT work runs on a detached worker thread with its own STA apartment and hidden
// top-level window. Callbacks hold only a weak reference to a shared CallbackContext; admission is counted so a
// late callback can never outlive the JNI global reference it uses.
//
// Exported JNI (Kotlin object win.milmanart.xmusic.desktop.SmtcNative; instance methods -> jobject):
//   nativeCreate(J)                                   -> jlong handle (0 on failure/timeout)
//   nativeUpdate(handle, title, artist, album, art, playing, posMs, durMs, canNext, canPrev, canSeek) -> jboolean
//   nativeClear(handle)                               -> void
//   nativeDestroy(handle)                             -> jboolean (false when teardown timed out in flight)
//   nativeInvokeButtonForTest(handle, code, value)    -> void  (queues on the worker FIFO; never calls Java directly)
//   nativeAppliedForTest(handle)                      -> jlong[5]
//   nativeLiveForTest()                               -> jlong[5]
//   nativeFaultForTest(stage)                         -> void (test-enabled JVMs only)
//   nativeReleaseForTest()                            -> void (test-enabled JVMs only)
//
// Button codes delivered to Java `void onButton(int code, long value)`:
//   0 play, 1 pause, 2 stop, 3 next, 4 previous, 5 seek (value = requested position in ms), 6 fast-forward, 7 rewind.

#include <jni.h>

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <roapi.h>
#include <unknwn.h>

#include <winrt/base.h>
#include <winrt/Windows.Foundation.h>
#include <winrt/Windows.Media.h>
#include <winrt/Windows.Storage.Streams.h>

#include <atomic>
#include <chrono>
#include <condition_variable>
#include <cstdint>
#include <deque>
#include <memory>
#include <mutex>
#include <string>
#include <thread>
#include <unordered_map>
#include <utility>

namespace {

using winrt::Windows::Foundation::TimeSpan;
using winrt::Windows::Foundation::TypedEventHandler;
using winrt::Windows::Media::MediaPlaybackStatus;
using winrt::Windows::Media::MediaPlaybackType;
using winrt::Windows::Media::PlaybackPositionChangeRequestedEventArgs;
using winrt::Windows::Media::SystemMediaTransportControls;
using winrt::Windows::Media::SystemMediaTransportControlsButton;
using winrt::Windows::Media::SystemMediaTransportControlsButtonPressedEventArgs;
using winrt::Windows::Media::SystemMediaTransportControlsTimelineProperties;
using winrt::Windows::Storage::Streams::RandomAccessStreamReference;

// Interop interface from windows.media.idl (not projected into the pre-generated C++/WinRT headers):
// IID ddb0472d-c911-4a1f-86d9-dc3d71a95f5a, IUnknown + IInspectable + GetForWindow.
struct __declspec(uuid("ddb0472d-c911-4a1f-86d9-dc3d71a95f5a")) ISystemMediaTransportControlsInterop : IInspectable {
    virtual HRESULT STDMETHODCALLTYPE GetForWindow(HWND appWindow, REFIID riid, void** mediaTransportControl) = 0;
};

// ---------------------------------------------------------------------------------------------------------
// Small RAII helpers.
// ---------------------------------------------------------------------------------------------------------

template <typename F>
struct ScopeGuard {
    F fn;
    bool active = true;
    explicit ScopeGuard(F f) : fn(std::move(f)) {}
    ScopeGuard(const ScopeGuard&) = delete;
    ScopeGuard& operator=(const ScopeGuard&) = delete;
    ~ScopeGuard() {
        if (!active) return;
        try {
            fn();
        } catch (...) {
        }
    }
    void dismiss() { active = false; }
};

template <typename F>
ScopeGuard<F> make_scope_guard(F f) {
    return ScopeGuard<F>(std::move(f));
}

struct LocalRef {
    JNIEnv* env = nullptr;
    jobject ref = nullptr;
    LocalRef(JNIEnv* e, jobject r) : env(e), ref(r) {}
    LocalRef(const LocalRef&) = delete;
    LocalRef& operator=(const LocalRef&) = delete;
    ~LocalRef() {
        if (ref != nullptr && env != nullptr) env->DeleteLocalRef(ref);
    }
    jobject get() const { return ref; }
};

struct Handle {
    HANDLE value = nullptr;
    Handle() = default;
    Handle(const Handle&) = delete;
    Handle& operator=(const Handle&) = delete;
    ~Handle() { reset(); }
    void reset(HANDLE h = nullptr) {
        if (value != nullptr) CloseHandle(value);
        value = h;
    }
    HANDLE get() const { return value; }
    bool valid() const { return value != nullptr; }
};

struct Pending {
    bool valid = false;
    bool clear = false;
    std::wstring title;
    std::wstring artist;
    std::wstring album;
    std::wstring artwork;
    bool playing = false;
    long long positionMs = 0;
    long long durationMs = 0;
    bool canNext = true;
    bool canPrev = true;
    bool canSeek = true;
};

struct ButtonEvent {
    int code = 0;
    long long value = 0;
};

// Owns the callback identity and admission state shared between the JNI creator, the worker and the WinRT
// delegate threads. No JNIEnv is ever stored here.
struct CallbackContext {
    JavaVM* jvm = nullptr;
    jmethodID onButton = nullptr;
    std::mutex mu;
    std::condition_variable cv;
    jobject callback = nullptr; // global ref, owned here once transferred
    bool closing = false;
    int inFlight = 0;
    bool attachDone = false;
    bool attachOk = false;
    bool transferDone = false;
    std::atomic<long long> completedCallbacks{0};
};

// Set only on the thread currently inside a Java button callback; lets nativeDestroy avoid self-waiting even
// when a WinRT delegate runs the callback on a system thread that is not the worker thread.
thread_local CallbackContext* t_activeCallbackCtx = nullptr;

struct SmtcState {
    std::shared_ptr<CallbackContext> ctx;
    Handle wakeEvent;
    Handle readyEvent;
    Handle doneEvent;
    std::atomic<bool> stop{false};
    std::atomic<bool> ok{false};
    std::atomic<unsigned long> workerThreadId{0};
    std::chrono::steady_clock::time_point deadline{};
    int faultStage = 0;
    std::wstring windowClassName;

    std::mutex mu;
    Pending pending;
    std::deque<ButtonEvent> buttonQueue;
    std::wstring appliedArtwork;
    bool artworkCacheValid = false;
    long long applySuccessCount = 0;
    long long clearCount = 0;
    int enabled01 = 0;
    int hasThumbnail01 = 0;
};

// ---------------------------------------------------------------------------------------------------------
// Process-wide registry and live-resource counters.
// ---------------------------------------------------------------------------------------------------------

std::mutex g_registryMu;
std::unordered_map<jlong, std::shared_ptr<SmtcState>> g_registry;
std::atomic<jlong> g_nextId{1};
std::atomic<long long> g_workerSerial{1};

std::atomic<long long> g_liveWorkers{0};
std::atomic<long long> g_callbackRefs{0};
std::atomic<long long> g_inFlight{0};
std::atomic<long long> g_liveWindows{0};
std::atomic<long long> g_liveSubscriptions{0};

// One-shot fault injection for native lifetime tests (armed only by a test-enabled JVM).
std::atomic<int> g_faultStage{0};
std::mutex g_faultMu;
std::condition_variable g_faultCv;
long long g_faultReleaseGen = 0;

void wait_fault_release() {
    std::unique_lock<std::mutex> lk(g_faultMu);
    const long long gen = g_faultReleaseGen;
    g_faultCv.wait(lk, [gen] { return g_faultReleaseGen > gen; });
}

bool test_hooks_allowed(JNIEnv* env) {
    if (env == nullptr) return false;
    jclass systemClass = env->FindClass("java/lang/System");
    if (systemClass == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    LocalRef systemRef(env, systemClass);
    bool allowed = false;
    try {
        jmethodID getProperty = env->GetStaticMethodID(systemClass, "getProperty", "(Ljava/lang/String;)Ljava/lang/String;");
        if (getProperty == nullptr) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return false;
        }
        jstring key = env->NewStringUTF("xmusic.smtc.tests");
        if (key == nullptr) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return false;
        }
        LocalRef keyRef(env, key);
        jstring value = static_cast<jstring>(env->CallStaticObjectMethod(systemClass, getProperty, key));
        if (env->ExceptionCheck()) {
            env->ExceptionClear();
            value = nullptr;
        }
        if (value == nullptr) return false;
        LocalRef valueRef(env, value);
        const char* utf = env->GetStringUTFChars(value, nullptr);
        if (utf == nullptr) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            return false;
        }
        allowed = std::string(utf) == "true";
        env->ReleaseStringUTFChars(value, utf);
    } catch (...) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        allowed = false;
    }
    return allowed;
}

struct CreatedGlobalRef {
    JNIEnv* env = nullptr;
    jobject ref = nullptr;
    bool counted = false;
    ~CreatedGlobalRef() {
        if (ref != nullptr) {
            try {
                if (env != nullptr) env->DeleteGlobalRef(ref);
                if (counted && g_callbackRefs.load() > 0) g_callbackRefs.fetch_sub(1);
            } catch (...) {
            }
        }
    }
    jobject release() {
        jobject r = ref;
        ref = nullptr;
        counted = false;
        return r;
    }
};

std::shared_ptr<SmtcState> lookup_state(jlong handle) {
    if (handle == 0) return nullptr;
    std::lock_guard<std::mutex> lk(g_registryMu);
    auto it = g_registry.find(handle);
    if (it == g_registry.end()) return nullptr;
    return it->second;
}

void request_stop(const std::shared_ptr<CallbackContext>& ctx, const std::shared_ptr<SmtcState>& state) {
    try {
        {
            std::lock_guard<std::mutex> lk(ctx->mu);
            ctx->closing = true;
        }
        ctx->cv.notify_all();
    } catch (...) {
    }
    state->stop.store(true);
    if (state->wakeEvent.valid()) SetEvent(state->wakeEvent.get());
}

// ---------------------------------------------------------------------------------------------------------
// Java callback invocation with counted admission.
// ---------------------------------------------------------------------------------------------------------

void invoke_java_button(const std::weak_ptr<CallbackContext>& weakCtx, int code, long long value) {
    auto ctx = weakCtx.lock();
    if (!ctx) return;

    struct Lease {
        CallbackContext* ctx;
        bool active = true;
        explicit Lease(CallbackContext* c) : ctx(c) {}
        ~Lease() { release(); }
        void release() {
            if (!active) return;
            active = false;
            bool zero = false;
            {
                std::lock_guard<std::mutex> lk(ctx->mu);
                if (ctx->inFlight > 0) ctx->inFlight -= 1;
                zero = (ctx->inFlight == 0);
            }
            if (g_inFlight.load() > 0) g_inFlight.fetch_sub(1);
            if (zero) ctx->cv.notify_all();
        }
    };

    jobject callback = nullptr;
    jmethodID onButton = nullptr;
    bool admitted = false;
    {
        std::lock_guard<std::mutex> lk(ctx->mu);
        if (!ctx->closing) {
            // Count admission before reading any callback field; closing was rejected above.
            ctx->inFlight += 1;
            g_inFlight.fetch_add(1);
            callback = ctx->callback;
            onButton = ctx->onButton;
            admitted = true;
        }
    }
    if (!admitted) return;
    Lease lease(ctx.get());
    if (callback == nullptr || onButton == nullptr) {
        lease.release();
        return;
    }

    JNIEnv* env = nullptr;
    bool detach = false;
    try {
        jint status = ctx->jvm != nullptr
            ? ctx->jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6)
            : JNI_ERR;
        if (status == JNI_EDETACHED) {
            if (ctx->jvm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&env), nullptr) == JNI_OK && env != nullptr) {
                detach = true;
            } else {
                env = nullptr;
            }
        } else if (status != JNI_OK) {
            env = nullptr;
        }
        if (env != nullptr && callback != nullptr && onButton != nullptr) {
            CallbackContext* previousCallbackCtx = t_activeCallbackCtx;
            t_activeCallbackCtx = ctx.get();
            struct CallbackCtxRestore {
                CallbackContext* previous;
                ~CallbackCtxRestore() { t_activeCallbackCtx = previous; }
            } restoreCallbackCtx{previousCallbackCtx};
            env->CallVoidMethod(callback, onButton, static_cast<jint>(code), static_cast<jlong>(value));
            if (env->ExceptionCheck()) env->ExceptionClear();
            ctx->completedCallbacks.fetch_add(1);
        }
        if (detach && ctx->jvm != nullptr) {
            ctx->jvm->DetachCurrentThread();
            detach = false;
        }
    } catch (...) {
        if (detach && ctx->jvm != nullptr) {
            try {
                ctx->jvm->DetachCurrentThread();
            } catch (...) {
            }
        }
    }
    lease.release();
}

// ---------------------------------------------------------------------------------------------------------
// STA worker state application and native worker loop.
// ---------------------------------------------------------------------------------------------------------

void apply_state(SmtcState& state, SystemMediaTransportControls const& smtc, Pending const& p) {
    const bool empty = p.clear || (p.title.empty() && p.artist.empty());
    if (empty) {
        bool ok = false;
        int hasThumb = 0;
        try {
            auto updater = smtc.DisplayUpdater();
            updater.ClearAll();
            updater.Thumbnail(nullptr);
            updater.Update();
            try {
                hasThumb = updater.Thumbnail() != nullptr ? 1 : 0;
            } catch (...) {
                hasThumb = 0;
            }
            {
                std::lock_guard<std::mutex> lk(state.mu);
                state.artworkCacheValid = false;
                state.appliedArtwork.clear();
            }
            smtc.PlaybackStatus(MediaPlaybackStatus::Closed);
            smtc.IsEnabled(false);
            ok = true;
        } catch (...) {
            ok = false;
        }
        if (ok) {
            std::lock_guard<std::mutex> lk(state.mu);
            state.enabled01 = 0;
            state.hasThumbnail01 = hasThumb;
            state.clearCount += 1;
        }
        return;
    }

    bool ok = false;
    int hasThumb = 0;
    bool cacheValid = false;
    std::wstring applied;
    {
        std::lock_guard<std::mutex> lk(state.mu);
        cacheValid = state.artworkCacheValid;
        applied = state.appliedArtwork;
    }
    try {
        smtc.IsEnabled(true);
        smtc.IsPlayEnabled(true);
        smtc.IsPauseEnabled(true);
        smtc.IsNextEnabled(p.canNext);
        smtc.IsPreviousEnabled(p.canPrev);
        smtc.PlaybackStatus(p.playing ? MediaPlaybackStatus::Playing : MediaPlaybackStatus::Paused);

        auto updater = smtc.DisplayUpdater();
        updater.Type(MediaPlaybackType::Music);
        auto music = updater.MusicProperties();
        music.Title(p.title);
        music.Artist(p.artist);
        if (!p.album.empty()) {
            try {
                music.AlbumTitle(p.album);
            } catch (...) {
                // IMusicDisplayProperties2 is unavailable on very old Windows builds; the album is not shown.
            }
        }
        std::wstring effectiveArtwork = p.artwork;
        if (!cacheValid || p.artwork != applied) {
            try {
                if (!p.artwork.empty()) {
                    updater.Thumbnail(RandomAccessStreamReference::CreateFromUri(winrt::Windows::Foundation::Uri(p.artwork)));
                } else {
                    updater.Thumbnail(nullptr);
                }
            } catch (...) {
                effectiveArtwork.clear();
                try {
                    updater.Thumbnail(nullptr);
                } catch (...) {
                }
            }
        } else if (p.artwork.empty()) {
            effectiveArtwork.clear();
        }
        updater.Update();

        SystemMediaTransportControlsTimelineProperties tl;
        const long long duration = p.durationMs > 0 ? p.durationMs : 0;
        long long position = p.positionMs > 0 ? p.positionMs : 0;
        if (duration > 0 && position > duration) position = duration;
        tl.StartTime(TimeSpan{0});
        tl.MinSeekTime(TimeSpan{0});
        tl.Position(TimeSpan{position * 10000LL});
        tl.MaxSeekTime(TimeSpan{duration * 10000LL});
        tl.EndTime(TimeSpan{duration * 10000LL});
        smtc.UpdateTimelineProperties(tl);

        try {
            hasThumb = updater.Thumbnail() != nullptr ? 1 : 0;
        } catch (...) {
            hasThumb = 0;
        }
        {
            std::lock_guard<std::mutex> lk(state.mu);
            state.appliedArtwork = effectiveArtwork;
            state.artworkCacheValid = true;
        }
        ok = true;
    } catch (...) {
        ok = false;
    }
    if (ok) {
        std::lock_guard<std::mutex> lk(state.mu);
        state.enabled01 = 1;
        state.hasThumbnail01 = hasThumb;
        state.applySuccessCount += 1;
    }
}

void drain_work(const std::shared_ptr<SmtcState>& state, SystemMediaTransportControls const& smtc) {
    std::weak_ptr<CallbackContext> weakCtx = state->ctx;
    for (;;) {
        std::deque<ButtonEvent> buttons;
        Pending p;
        bool hasPending = false;
        {
            std::lock_guard<std::mutex> lk(state->mu);
            if (!state->buttonQueue.empty()) buttons.swap(state->buttonQueue);
            if (state->pending.valid) {
                p = std::move(state->pending);
                state->pending.valid = false;
                hasPending = true;
            }
        }
        if (buttons.empty() && !hasPending) break;
        for (const auto& b : buttons) {
            invoke_java_button(weakCtx, b.code, b.value);
        }
        if (hasPending) {
            apply_state(*state, smtc, p);
        }
    }
}

void worker_main(std::shared_ptr<SmtcState> state) {
    auto ctx = state->ctx;
    JNIEnv* env = nullptr;
    bool attached = false;
    bool readySignaled = false;
    bool apartmentInit = false;
    bool classRegistered = false;
    HWND hwnd = nullptr;
    HINSTANCE hinstance = GetModuleHandleW(nullptr);
    bool smtcValid = false;
    SystemMediaTransportControls smtc{nullptr};
    bool buttonSubscribed = false;
    winrt::event_token buttonToken{};
    bool seekSubscribed = false;
    winrt::event_token seekToken{};
    bool teardownStallPending = (state->faultStage == 4);
    bool doneSignaled = false;
    bool liveCounted = true;
    state->workerThreadId.store(static_cast<unsigned long>(GetCurrentThreadId()));

    auto signalReady = [&](bool success) {
        if (readySignaled) return;
        readySignaled = true;
        state->ok.store(success);
        if (state->readyEvent.valid()) SetEvent(state->readyEvent.get());
    };

    auto teardown = [&]() {
        if (!readySignaled) {
            readySignaled = true;
            state->ok.store(false);
            if (state->readyEvent.valid()) SetEvent(state->readyEvent.get());
        }
        // 1. Close callback admission.
        try {
            std::lock_guard<std::mutex> lk(ctx->mu);
            ctx->closing = true;
        } catch (...) {
        }
        ctx->cv.notify_all();
        // Fault stage 4: stall teardown until the test releases it.
        if (teardownStallPending) {
            teardownStallPending = false;
            try {
                wait_fault_release();
            } catch (...) {
            }
        }
        // 2. Revoke seek and button independently.
        if (seekSubscribed) {
            seekSubscribed = false;
            if (smtcValid) {
                try {
                    smtc.PlaybackPositionChangeRequested(seekToken);
                } catch (...) {
                }
            }
            if (g_liveSubscriptions.load() > 0) g_liveSubscriptions.fetch_sub(1);
        }
        if (buttonSubscribed) {
            buttonSubscribed = false;
            if (smtcValid) {
                try {
                    smtc.ButtonPressed(buttonToken);
                } catch (...) {
                }
            }
            if (g_liveSubscriptions.load() > 0) g_liveSubscriptions.fetch_sub(1);
        }
        // 3. Disable SMTC.
        if (smtcValid) {
            try {
                smtc.IsEnabled(false);
                smtc.PlaybackStatus(MediaPlaybackStatus::Closed);
            } catch (...) {
            }
        }
        // 4. Wait for counted callback leases to drain.
        try {
            std::unique_lock<std::mutex> lk(ctx->mu);
            ctx->cv.wait(lk, [&] { return ctx->inFlight == 0; });
        } catch (...) {
        }
        // 5. Delete the global ref exactly once with a valid env.
        jobject ref = nullptr;
        try {
            std::lock_guard<std::mutex> lk(ctx->mu);
            ref = ctx->callback;
            ctx->callback = nullptr;
        } catch (...) {
        }
        if (ref != nullptr) {
            JNIEnv* delEnv = env;
            bool detachDel = false;
            if (delEnv == nullptr && ctx->jvm != nullptr) {
                try {
                    jint st = ctx->jvm->GetEnv(reinterpret_cast<void**>(&delEnv), JNI_VERSION_1_6);
                    if (st == JNI_EDETACHED) {
                        if (ctx->jvm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&delEnv), nullptr) == JNI_OK && delEnv != nullptr) {
                            detachDel = true;
                        } else {
                            delEnv = nullptr;
                        }
                    } else if (st != JNI_OK) {
                        delEnv = nullptr;
                    }
                } catch (...) {
                    delEnv = nullptr;
                }
            }
            if (delEnv != nullptr) {
                try {
                    delEnv->DeleteGlobalRef(ref);
                    if (g_callbackRefs.load() > 0) g_callbackRefs.fetch_sub(1);
                } catch (...) {
                }
            }
            if (detachDel && ctx->jvm != nullptr) {
                try {
                    ctx->jvm->DetachCurrentThread();
                } catch (...) {
                }
            }
        }
        // 6. Release WinRT objects on the STA thread.
        try {
            smtc = nullptr;
        } catch (...) {
        }
        smtcValid = false;
        // 7. Destroy the hidden window (drain queued messages first).
        if (hwnd != nullptr) {
            try {
                MSG msg{};
                while (PeekMessageW(&msg, hwnd, 0, 0, PM_REMOVE)) {
                    TranslateMessage(&msg);
                    DispatchMessageW(&msg);
                }
            } catch (...) {
            }
            try {
                DestroyWindow(hwnd);
            } catch (...) {
            }
            hwnd = nullptr;
            if (g_liveWindows.load() > 0) g_liveWindows.fetch_sub(1);
        }
        // 8. Unregister the unique window class.
        if (classRegistered) {
            classRegistered = false;
            try {
                UnregisterClassW(state->windowClassName.c_str(), hinstance);
            } catch (...) {
            }
        }
        // 9. Uninitialize the apartment.
        if (apartmentInit) {
            apartmentInit = false;
            try {
                winrt::uninit_apartment();
            } catch (...) {
            }
        }
        // 10. Detach the worker thread from the JVM.
        if (attached) {
            attached = false;
            if (ctx->jvm != nullptr) {
                try {
                    ctx->jvm->DetachCurrentThread();
                } catch (...) {
                }
            }
        }
        // 11. Release worker count and signal done.
        if (liveCounted) {
            liveCounted = false;
            if (g_liveWorkers.load() > 0) g_liveWorkers.fetch_sub(1);
        }
        if (!doneSignaled) {
            doneSignaled = true;
            if (state->doneEvent.valid()) SetEvent(state->doneEvent.get());
        }
    };

    auto cleanupGuard = make_scope_guard([&]() {
        try {
            teardown();
        } catch (...) {
            if (!readySignaled) {
                readySignaled = true;
                state->ok.store(false);
                if (state->readyEvent.valid()) SetEvent(state->readyEvent.get());
            }
            if (liveCounted) {
                liveCounted = false;
                if (g_liveWorkers.load() > 0) g_liveWorkers.fetch_sub(1);
            }
            if (!doneSignaled) {
                doneSignaled = true;
                if (state->doneEvent.valid()) SetEvent(state->doneEvent.get());
            }
        }
    });

    bool initOk = false;
    try {
        // Attach as a daemon before any WinRT work; signal the handshake so the creator knows whether it may
        // create and transfer the global reference.
        JNIEnv* attachEnv = nullptr;
        bool attachSuccess = false;
        if (ctx->jvm != nullptr) {
            jint getEnv = ctx->jvm->GetEnv(reinterpret_cast<void**>(&attachEnv), JNI_VERSION_1_6);
            if (getEnv == JNI_OK && attachEnv != nullptr) {
                env = attachEnv;
                attachSuccess = true;
                attached = false;
            } else if (getEnv == JNI_EDETACHED) {
                if (ctx->jvm->AttachCurrentThreadAsDaemon(reinterpret_cast<void**>(&attachEnv), nullptr) == JNI_OK && attachEnv != nullptr) {
                    env = attachEnv;
                    attached = true;
                    attachSuccess = true;
                }
            }
        }
        {
            std::lock_guard<std::mutex> lk(ctx->mu);
            ctx->attachDone = true;
            ctx->attachOk = attachSuccess;
            if (!attachSuccess) ctx->closing = true;
        }
        ctx->cv.notify_all();
        if (!attachSuccess) {
            state->stop.store(true);
            return;
        }

        // Wait until the creator has created and transferred the global ref, or stop/abandon occurs.
        bool gotTransfer = false;
        {
            std::unique_lock<std::mutex> lk(ctx->mu);
            ctx->cv.wait_until(lk, state->deadline, [&] {
                return ctx->transferDone || ctx->closing || state->stop.load();
            });
            gotTransfer = ctx->transferDone && ctx->callback != nullptr && !ctx->closing && !state->stop.load();
            if (!gotTransfer) ctx->closing = true;
        }
        ctx->cv.notify_all();
        if (!gotTransfer) {
            state->stop.store(true);
            return;
        }

        // Fault stage 3: stall init until the test releases it.
        if (state->faultStage == 3) {
            wait_fault_release();
        }
        {
            std::lock_guard<std::mutex> lk(ctx->mu);
            if (ctx->closing || state->stop.load()) return;
        }

        // Apartment.
        winrt::init_apartment(winrt::apartment_type::single_threaded);
        apartmentInit = true;

        // Unique window class registration.
        {
            WNDCLASSW wc{};
            wc.lpfnWndProc = DefWindowProcW;
            wc.hInstance = hinstance;
            wc.lpszClassName = state->windowClassName.c_str();
            ATOM atom = RegisterClassW(&wc);
            if (atom == 0) throw winrt::hresult_error(E_FAIL);
            classRegistered = true;
        }

        // Hidden top-level window (never shown).
        if (state->faultStage != 1) {
            hwnd = CreateWindowExW(0, state->windowClassName.c_str(), L"xMusic SMTC", 0, 0, 0, 0, 0, nullptr, nullptr, hinstance, nullptr);
        }
        if (hwnd == nullptr) throw winrt::hresult_error(E_FAIL);
        g_liveWindows.fetch_add(1);

        auto interop = winrt::get_activation_factory<ISystemMediaTransportControlsInterop>(
            winrt::hstring(L"Windows.Media.SystemMediaTransportControls"));
        void* raw = nullptr;
        winrt::check_hresult(interop->GetForWindow(
            hwnd, winrt::guid_of<winrt::Windows::Media::ISystemMediaTransportControls>(), &raw));
        smtc = SystemMediaTransportControls{raw, winrt::take_ownership_from_abi};
        smtcValid = true;

        std::weak_ptr<CallbackContext> weakCtx = ctx;
        buttonToken = smtc.ButtonPressed(
            [weakCtx](SystemMediaTransportControls const&, SystemMediaTransportControlsButtonPressedEventArgs const& args) {
                int code = -1;
                switch (args.Button()) {
                    case SystemMediaTransportControlsButton::Play: code = 0; break;
                    case SystemMediaTransportControlsButton::Pause: code = 1; break;
                    case SystemMediaTransportControlsButton::Stop: code = 2; break;
                    case SystemMediaTransportControlsButton::Next: code = 3; break;
                    case SystemMediaTransportControlsButton::Previous: code = 4; break;
                    case SystemMediaTransportControlsButton::FastForward: code = 6; break;
                    case SystemMediaTransportControlsButton::Rewind: code = 7; break;
                    default: break;
                }
                if (code >= 0) invoke_java_button(weakCtx, code, 0);
            });
        buttonSubscribed = true;
        g_liveSubscriptions.fetch_add(1);

        if (state->faultStage == 2) {
            // Injected failure between the two subscriptions.
            throw winrt::hresult_error(E_FAIL);
        }

        seekToken = smtc.PlaybackPositionChangeRequested(
            [weakCtx](SystemMediaTransportControls const&, PlaybackPositionChangeRequestedEventArgs const& args) {
                const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(args.RequestedPlaybackPosition());
                invoke_java_button(weakCtx, 5, static_cast<long long>(ms.count()));
            });
        seekSubscribed = true;
        g_liveSubscriptions.fetch_add(1);

        {
            std::lock_guard<std::mutex> lk(ctx->mu);
            if (ctx->closing || state->stop.load()) return;
        }
        initOk = true;
    } catch (...) {
        initOk = false;
    }

    if (!initOk) {
        state->stop.store(true);
        return; // cleanup guard signals ready(false) during teardown
    }

    signalReady(true);

    try {
        MSG msg{};
        while (!state->stop.load()) {
            HANDLE handles[1] = {state->wakeEvent.get()};
            DWORD rc = MsgWaitForMultipleObjects(1, handles, FALSE, 250, QS_ALLINPUT);
            if (rc == WAIT_OBJECT_0) {
                if (state->stop.load()) break;
                drain_work(state, smtc);
            } else if (rc == WAIT_OBJECT_0 + 1) {
                while (PeekMessageW(&msg, nullptr, 0, 0, PM_REMOVE)) {
                    TranslateMessage(&msg);
                    DispatchMessageW(&msg);
                }
            } else if (rc == WAIT_FAILED) {
                Sleep(20);
            }
        }
    } catch (...) {
    }
}

std::wstring from_jstring(JNIEnv* env, jstring value) {
    if (env == nullptr || value == nullptr) return std::wstring();
    const jsize len = env->GetStringLength(value);
    const jchar* chars = env->GetStringChars(value, nullptr);
    if (chars == nullptr) return std::wstring();
    struct CharsGuard {
        JNIEnv* env;
        jstring s;
        const jchar* chars;
        ~CharsGuard() { env->ReleaseStringChars(s, chars); }
    } guard{env, value, chars};
    std::wstring out;
    try {
        out.assign(reinterpret_cast<const wchar_t*>(chars), static_cast<size_t>(len));
    } catch (...) {
        out.clear();
    }
    return out;
}

bool resolve_on_button(JNIEnv* env, jobject callback, jmethodID* out) {
    if (env == nullptr || callback == nullptr || out == nullptr) return false;
    jclass cls = env->GetObjectClass(callback);
    if (cls == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return false;
    }
    LocalRef clsRef(env, cls);
    jmethodID mid = env->GetMethodID(cls, "onButton", "(IJ)V");
    bool malformed = env->ExceptionCheck() != 0;
    if (malformed) env->ExceptionClear();
    if (mid == nullptr || malformed) return false;
    *out = mid;
    return true;
}

jlongArray make_long_array(JNIEnv* env, const jlong* values, jsize count) {
    if (env == nullptr || values == nullptr || count <= 0) return nullptr;
    jlongArray arr = env->NewLongArray(count);
    if (arr == nullptr) {
        if (env->ExceptionCheck()) env->ExceptionClear();
        return nullptr;
    }
    env->SetLongArrayRegion(arr, 0, count, values);
    if (env->ExceptionCheck()) {
        env->ExceptionClear();
        env->DeleteLocalRef(arr);
        return nullptr;
    }
    return arr;
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_win_milmanart_xmusic_desktop_SmtcNative_nativeCreate(JNIEnv* env, jobject, jobject callback) {
    std::shared_ptr<CallbackContext> ctx;
    std::shared_ptr<SmtcState> state;
    bool spawned = false;
    try {
        if (env == nullptr || callback == nullptr) return 0;
        const int faultStage = g_faultStage.exchange(0);
        JavaVM* jvm = nullptr;
        if (env->GetJavaVM(&jvm) != JNI_OK || jvm == nullptr) return 0;
        jmethodID onButton = nullptr;
        if (!resolve_on_button(env, callback, &onButton)) return 0;

        ctx = std::make_shared<CallbackContext>();
        ctx->jvm = jvm;
        ctx->onButton = onButton;

        state = std::make_shared<SmtcState>();
        state->ctx = ctx;
        state->faultStage = faultStage;
        state->deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(5000);
        state->wakeEvent.reset(CreateEventW(nullptr, FALSE, FALSE, nullptr));
        state->readyEvent.reset(CreateEventW(nullptr, TRUE, FALSE, nullptr));
        state->doneEvent.reset(CreateEventW(nullptr, TRUE, FALSE, nullptr));
        if (!state->wakeEvent.valid() || !state->readyEvent.valid() || !state->doneEvent.valid()) return 0;
        const long long serial = g_workerSerial.fetch_add(1);
        state->windowClassName = L"xMusicSmtcHiddenWindow_" + std::to_wstring(serial);

        g_liveWorkers.fetch_add(1);
        try {
            std::thread worker([state]() { worker_main(state); });
            worker.detach();
            spawned = true;
        } catch (...) {
            g_liveWorkers.fetch_sub(1);
            return 0;
        }

        // Attach handshake happens before the global ref is created.
        bool attachOk = false;
        {
            std::unique_lock<std::mutex> lk(ctx->mu);
            ctx->cv.wait_until(lk, state->deadline, [&] { return ctx->attachDone; });
            attachOk = ctx->attachDone && ctx->attachOk;
        }
        if (!attachOk) {
            request_stop(ctx, state);
            return 0;
        }

        CreatedGlobalRef createdRef;
        createdRef.env = env;
        createdRef.ref = env->NewGlobalRef(callback);
        if (createdRef.ref == nullptr) {
            if (env->ExceptionCheck()) env->ExceptionClear();
            request_stop(ctx, state);
            return 0;
        }
        g_callbackRefs.fetch_add(1);
        createdRef.counted = true;

        bool transferred = false;
        {
            std::lock_guard<std::mutex> lk(ctx->mu);
            if (!ctx->closing && !state->stop.load()) {
                ctx->callback = createdRef.ref;
                ctx->transferDone = true;
                transferred = true;
            }
        }
        if (!transferred) {
            request_stop(ctx, state);
            return 0; // createdRef guard deletes the global ref
        }
        createdRef.release(); // the worker now owns final global-ref deletion
        ctx->cv.notify_all();

        const auto now = std::chrono::steady_clock::now();
        long long remainingMs = std::chrono::duration_cast<std::chrono::milliseconds>(state->deadline - now).count();
        if (remainingMs < 0) remainingMs = 0;
        const DWORD waited = WaitForSingleObject(state->readyEvent.get(), static_cast<DWORD>(remainingMs));
        if (waited != WAIT_OBJECT_0 || !state->ok.load() || state->stop.load()) {
            request_stop(ctx, state);
            return 0;
        }
        bool closing = false;
        {
            std::lock_guard<std::mutex> lk(ctx->mu);
            closing = ctx->closing;
        }
        if (closing) {
            request_stop(ctx, state);
            return 0;
        }

        jlong id = 0;
        do {
            id = g_nextId.fetch_add(1);
        } while (id == 0);
        {
            std::lock_guard<std::mutex> lk(g_registryMu);
            g_registry.emplace(id, state);
        }
        return id;
    } catch (...) {
        if (spawned && ctx && state) request_stop(ctx, state);
        return 0;
    }
}

JNIEXPORT jboolean JNICALL Java_win_milmanart_xmusic_desktop_SmtcNative_nativeUpdate(
    JNIEnv* env,
    jobject,
    jlong handle,
    jstring title,
    jstring artist,
    jstring album,
    jstring artwork,
    jboolean playing,
    jlong positionMs,
    jlong durationMs,
    jboolean canNext,
    jboolean canPrev,
    jboolean canSeek) {
    try {
        auto state = lookup_state(handle);
        if (!state || state->stop.load()) return JNI_FALSE;
        Pending p;
        p.valid = true;
        p.clear = false;
        p.title = from_jstring(env, title);
        p.artist = from_jstring(env, artist);
        p.album = from_jstring(env, album);
        p.artwork = from_jstring(env, artwork);
        if (env != nullptr && env->ExceptionCheck()) {
            env->ExceptionClear();
            return JNI_FALSE;
        }
        p.playing = playing == JNI_TRUE;
        p.positionMs = static_cast<long long>(positionMs);
        p.durationMs = static_cast<long long>(durationMs);
        p.canNext = canNext == JNI_TRUE;
        p.canPrev = canPrev == JNI_TRUE;
        p.canSeek = canSeek == JNI_TRUE;
        {
            std::lock_guard<std::mutex> lk(state->mu);
            if (state->stop.load()) return JNI_FALSE;
            state->pending = std::move(p); // coalescing: only the latest normal update is kept
        }
        if (state->wakeEvent.valid()) SetEvent(state->wakeEvent.get());
        return JNI_TRUE;
    } catch (...) {
        return JNI_FALSE;
    }
}

JNIEXPORT void JNICALL Java_win_milmanart_xmusic_desktop_SmtcNative_nativeClear(JNIEnv*, jobject, jlong handle) {
    try {
        auto state = lookup_state(handle);
        if (!state || state->stop.load()) return;
        {
            std::lock_guard<std::mutex> lk(state->mu);
            if (state->stop.load()) return;
            Pending p;
            p.valid = true;
            p.clear = true;
            state->pending = std::move(p);
        }
        if (state->wakeEvent.valid()) SetEvent(state->wakeEvent.get());
    } catch (...) {
    }
}

JNIEXPORT jboolean JNICALL Java_win_milmanart_xmusic_desktop_SmtcNative_nativeDestroy(JNIEnv*, jobject, jlong handle) {
    try {
        if (handle == 0) return JNI_TRUE;
        std::shared_ptr<SmtcState> state;
        {
            std::lock_guard<std::mutex> lk(g_registryMu);
            auto it = g_registry.find(handle);
            if (it == g_registry.end()) return JNI_TRUE;
            state = it->second;
            g_registry.erase(it);
        }
        request_stop(state->ctx, state);
        const unsigned long workerTid = state->workerThreadId.load();
        if ((workerTid != 0 && workerTid == static_cast<unsigned long>(GetCurrentThreadId())) ||
            t_activeCallbackCtx == state->ctx.get()) {
            // Callback calling close on its own callback thread: never wait for ourselves.
            return JNI_FALSE;
        }
        if (!state->doneEvent.valid()) return JNI_FALSE;
        const DWORD waited = WaitForSingleObject(state->doneEvent.get(), 2000);
        return waited == WAIT_OBJECT_0 ? JNI_TRUE : JNI_FALSE;
    } catch (...) {
        return JNI_FALSE;
    }
}

JNIEXPORT void JNICALL Java_win_milmanart_xmusic_desktop_SmtcNative_nativeInvokeButtonForTest(
    JNIEnv*,
    jobject,
    jlong handle,
    jint code,
    jlong value) {
    try {
        auto state = lookup_state(handle);
        if (!state || state->stop.load()) return;
        {
            std::lock_guard<std::mutex> lk(state->mu);
            if (state->stop.load()) return;
            state->buttonQueue.push_back(ButtonEvent{static_cast<int>(code), static_cast<long long>(value)});
        }
        if (state->wakeEvent.valid()) SetEvent(state->wakeEvent.get());
    } catch (...) {
    }
}

JNIEXPORT jlongArray JNICALL Java_win_milmanart_xmusic_desktop_SmtcNative_nativeAppliedForTest(JNIEnv* env, jobject, jlong handle) {
    try {
        if (env == nullptr) return nullptr;
        jlong values[5] = {0, 0, 0, 0, 0};
        auto state = lookup_state(handle);
        if (state) {
            {
                std::lock_guard<std::mutex> lk(state->mu);
                values[0] = static_cast<jlong>(state->applySuccessCount);
                values[1] = static_cast<jlong>(state->clearCount);
                values[2] = static_cast<jlong>(state->enabled01);
                values[3] = static_cast<jlong>(state->hasThumbnail01);
            }
            if (state->ctx) {
                values[4] = static_cast<jlong>(state->ctx->completedCallbacks.load());
            }
        }
        return make_long_array(env, values, 5);
    } catch (...) {
        return nullptr;
    }
}

JNIEXPORT jlongArray JNICALL Java_win_milmanart_xmusic_desktop_SmtcNative_nativeLiveForTest(JNIEnv* env, jobject) {
    try {
        if (env == nullptr) return nullptr;
        jlong values[5] = {
            static_cast<jlong>(g_liveWorkers.load()),
            static_cast<jlong>(g_callbackRefs.load()),
            static_cast<jlong>(g_inFlight.load()),
            static_cast<jlong>(g_liveWindows.load()),
            static_cast<jlong>(g_liveSubscriptions.load()),
        };
        return make_long_array(env, values, 5);
    } catch (...) {
        return nullptr;
    }
}

JNIEXPORT void JNICALL Java_win_milmanart_xmusic_desktop_SmtcNative_nativeFaultForTest(JNIEnv* env, jobject, jint stage) {
    try {
        if (!test_hooks_allowed(env)) return;
        if (stage < 0 || stage > 4) return;
        g_faultStage.store(static_cast<int>(stage));
    } catch (...) {
        if (env != nullptr && env->ExceptionCheck()) env->ExceptionClear();
    }
}

JNIEXPORT void JNICALL Java_win_milmanart_xmusic_desktop_SmtcNative_nativeReleaseForTest(JNIEnv* env, jobject) {
    try {
        if (!test_hooks_allowed(env)) return;
        {
            std::lock_guard<std::mutex> lk(g_faultMu);
            ++g_faultReleaseGen;
        }
        g_faultCv.notify_all();
    } catch (...) {
        if (env != nullptr && env->ExceptionCheck()) env->ExceptionClear();
    }
}

} // extern "C"
