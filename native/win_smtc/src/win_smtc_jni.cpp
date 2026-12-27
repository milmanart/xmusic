// win_smtc_jni.cpp - Windows System Media Transport Controls (SMTC) JNI bridge for xMusic desktop.
//
// Exposes a small JNI surface to win.milmanart.xmusic.desktop.WindowsSmtcBridge.
// One dedicated STA thread owns the WinRT SMTC object obtained with ISystemMediaTransportControlsInterop::GetForWindow
// for a hidden top-level window of that thread; a classic message pump delivers the button events (the same approach
// the old Python desktop used in smtc.py, now through C++/WinRT). All state updates are queued to that thread so the
// WinRT objects are only ever touched on the apartment that created them.
//
// Exported JNI (Kotlin object win.milmanart.xmusic.desktop.SmtcNative; instance methods -> jobject):
//   nativeCreate(J)                                   -> jlong handle (0 on failure)
//   nativeUpdate(handle, title, artist, album, art, playing, posMs, durMs, canNext, canPrev, canSeek) -> jboolean
//   nativeClear(handle)                               -> void
//   nativeDestroy(handle)                             -> void
//   nativeInvokeButtonForTest(handle, code, value)    -> void  (test hook: exercises the Java callback path)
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
#include <cstdint>
#include <mutex>
#include <string>
#include <thread>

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

struct SmtcState {
    JavaVM* jvm = nullptr;
    jobject callback = nullptr;      // global ref
    jmethodID onButton = nullptr;    // (IJ)V

    std::thread worker;
    HANDLE wakeEvent = nullptr;      // auto-reset event: new pending update or stop
    HANDLE readyEvent = nullptr;     // manual-reset event: init finished
    std::atomic<bool> stop{false};
    std::atomic<bool> ok{false};
    std::atomic<bool> enabled{false};

    std::mutex mu;
    Pending pending;
    std::wstring appliedArtwork;
};

void invoke_java_button(SmtcState* state, int code, long long value) {
    if (state == nullptr || state->jvm == nullptr || state->callback == nullptr || state->onButton == nullptr) return;
    JNIEnv* env = nullptr;
    const jint attached = state->jvm->GetEnv(reinterpret_cast<void**>(&env), JNI_VERSION_1_6);
    bool detach = false;
    if (attached == JNI_EDETACHED) {
        if (state->jvm->AttachCurrentThread(reinterpret_cast<void**>(&env), nullptr) != JNI_OK) return;
        detach = true;
    }
    if (env != nullptr) {
        env->CallVoidMethod(state->callback, state->onButton, static_cast<jint>(code), static_cast<jlong>(value));
        if (env->ExceptionCheck()) env->ExceptionClear();
    }
    if (detach) state->jvm->DetachCurrentThread();
}

void apply_state(SmtcState* state, SystemMediaTransportControls const& smtc, Pending const& p) {
    const bool empty = p.clear || (p.title.empty() && p.artist.empty());
    if (empty) {
        smtc.IsEnabled(false);
        smtc.PlaybackStatus(MediaPlaybackStatus::Closed);
        state->enabled.store(false);
        state->appliedArtwork.clear();
        return;
    }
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
            // IMusicDisplayProperties2 is unavailable on very old Windows builds; the album is simply not shown.
        }
    }
    if (p.artwork != state->appliedArtwork) {
        try {
            if (!p.artwork.empty()) {
                updater.Thumbnail(RandomAccessStreamReference::CreateFromUri(winrt::Windows::Foundation::Uri(p.artwork)));
            } else {
                updater.Thumbnail(nullptr);
            }
        } catch (...) {
            try {
                updater.Thumbnail(nullptr);
            } catch (...) {
            }
        }
        state->appliedArtwork = p.artwork;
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
    state->enabled.store(true);
}

void worker_main(SmtcState* state) {
    bool apartment_initialized = false;
    bool class_registered = false;
    HWND hwnd = nullptr;
    const wchar_t* kClassName = L"xMusicSmtcHiddenWindow";
    HINSTANCE hinstance = GetModuleHandleW(nullptr);
    JNIEnv* env = nullptr;
    bool jvm_attached = false;
    try {
        if (state->jvm->AttachCurrentThread(reinterpret_cast<void**>(&env), nullptr) == JNI_OK) {
            jvm_attached = true;
        }
        winrt::init_apartment(winrt::apartment_type::single_threaded);
        apartment_initialized = true;

        WNDCLASSW wc{};
        wc.lpfnWndProc = DefWindowProcW;
        wc.hInstance = hinstance;
        wc.lpszClassName = kClassName;
        // Registration can fail with ERROR_CLASS_ALREADY_EXISTS when another instance in this process already
        // registered the class; the existing class is equally usable, so CreateWindowEx is the real check.
        if (RegisterClassW(&wc) != 0) {
            class_registered = true;
        }
        hwnd = CreateWindowExW(0, kClassName, L"xMusic SMTC", 0, 0, 0, 0, 0, nullptr, nullptr, hinstance, nullptr);
        if (hwnd == nullptr) {
            SetEvent(state->readyEvent);
            return;
        }

        auto interop = winrt::get_activation_factory<ISystemMediaTransportControlsInterop>(
            winrt::hstring(L"Windows.Media.SystemMediaTransportControls"));
        void* raw = nullptr;
        winrt::check_hresult(interop->GetForWindow(
            hwnd, winrt::guid_of<winrt::Windows::Media::ISystemMediaTransportControls>(), &raw));
        SystemMediaTransportControls smtc{raw, winrt::take_ownership_from_abi};

        auto button_token = smtc.ButtonPressed(
            [state](SystemMediaTransportControls const&, SystemMediaTransportControlsButtonPressedEventArgs const& args) {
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
                if (code >= 0) invoke_java_button(state, code, 0);
            });
        auto seek_token = smtc.PlaybackPositionChangeRequested(
            [state](SystemMediaTransportControls const&, PlaybackPositionChangeRequestedEventArgs const& args) {
                const auto ms = std::chrono::duration_cast<std::chrono::milliseconds>(args.RequestedPlaybackPosition());
                invoke_java_button(state, 5, static_cast<long long>(ms.count()));
            });

        state->ok.store(true);
        SetEvent(state->readyEvent);

        MSG msg{};
        while (!state->stop.load()) {
            const DWORD rc = MsgWaitForMultipleObjects(1, &state->wakeEvent, FALSE, 250, QS_ALLINPUT);
            if (rc == WAIT_OBJECT_0) {
                for (;;) {
                    Pending p;
                    {
                        std::lock_guard<std::mutex> lock(state->mu);
                        if (!state->pending.valid) break;
                        p = state->pending;
                        state->pending.valid = false;
                    }
                    try {
                        apply_state(state, smtc, p);
                    } catch (...) {
                        // One bad WinRT call must never kill the loop; the next update retries.
                    }
                }
            } else if (rc == WAIT_OBJECT_0 + 1) {
                while (PeekMessageW(&msg, nullptr, 0, 0, PM_REMOVE)) {
                    TranslateMessage(&msg);
                    DispatchMessageW(&msg);
                }
            } else if (rc == WAIT_FAILED) {
                Sleep(50);
            }
        }

        try {
            smtc.ButtonPressed(button_token);
            smtc.PlaybackPositionChangeRequested(seek_token);
            smtc.IsEnabled(false);
            smtc.PlaybackStatus(MediaPlaybackStatus::Closed);
        } catch (...) {
        }
    } catch (...) {
        state->ok.store(false);
        SetEvent(state->readyEvent);
    }
    if (hwnd != nullptr) {
        // Drain any queued messages for this thread's window before it is destroyed.
        MSG msg{};
        while (PeekMessageW(&msg, hwnd, 0, 0, PM_REMOVE)) {
            TranslateMessage(&msg);
            DispatchMessageW(&msg);
        }
        DestroyWindow(hwnd);
    }
    if (class_registered) {
        UnregisterClassW(kClassName, hinstance);
    }
    if (apartment_initialized) {
        try {
            winrt::uninit_apartment();
        } catch (...) {
        }
    }
    if (jvm_attached && state->jvm != nullptr) {
        state->jvm->DetachCurrentThread();
    }
}

std::wstring from_jstring(JNIEnv* env, jstring value) {
    if (value == nullptr) return std::wstring();
    const jsize len = env->GetStringLength(value);
    const jchar* chars = env->GetStringChars(value, nullptr);
    if (chars == nullptr) return std::wstring();
    std::wstring out;
    try {
        out.assign(reinterpret_cast<const wchar_t*>(chars), static_cast<size_t>(len));
    } catch (...) {
        out.clear();
    }
    env->ReleaseStringChars(value, chars);
    return out;
}

SmtcState* from_handle(jlong handle) {
    return reinterpret_cast<SmtcState*>(static_cast<intptr_t>(handle));
}

} // namespace

extern "C" {

JNIEXPORT jlong JNICALL Java_win_milmanart_xmusic_desktop_SmtcNative_nativeCreate(JNIEnv* env, jobject, jobject callback) {
    if (callback == nullptr) return 0;
    SmtcState* state = new (std::nothrow) SmtcState();
    if (state == nullptr) return 0;
    if (env->GetJavaVM(&state->jvm) != JNI_OK) {
        delete state;
        return 0;
    }
    state->callback = env->NewGlobalRef(callback);
    if (state->callback == nullptr) {
        delete state;
        return 0;
    }
    jclass cls = env->GetObjectClass(callback);
    state->onButton = cls != nullptr ? env->GetMethodID(cls, "onButton", "(IJ)V") : nullptr;
    if (cls != nullptr) env->DeleteLocalRef(cls);
    if (state->onButton == nullptr) {
        env->DeleteGlobalRef(state->callback);
        delete state;
        return 0;
    }
    state->wakeEvent = CreateEventW(nullptr, FALSE, FALSE, nullptr);
    state->readyEvent = CreateEventW(nullptr, TRUE, FALSE, nullptr);
    if (state->wakeEvent == nullptr || state->readyEvent == nullptr) {
        if (state->wakeEvent) CloseHandle(state->wakeEvent);
        if (state->readyEvent) CloseHandle(state->readyEvent);
        env->DeleteGlobalRef(state->callback);
        delete state;
        return 0;
    }
    try {
        state->worker = std::thread(worker_main, state);
    } catch (...) {
        CloseHandle(state->wakeEvent);
        CloseHandle(state->readyEvent);
        env->DeleteGlobalRef(state->callback);
        delete state;
        return 0;
    }
    const DWORD waited = WaitForSingleObject(state->readyEvent, 5000);
    if (waited != WAIT_OBJECT_0 || !state->ok.load()) {
        state->stop.store(true);
        SetEvent(state->wakeEvent);
        if (state->worker.joinable()) state->worker.join();
        CloseHandle(state->wakeEvent);
        CloseHandle(state->readyEvent);
        env->DeleteGlobalRef(state->callback);
        delete state;
        return 0;
    }
    return static_cast<jlong>(reinterpret_cast<intptr_t>(state));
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
    SmtcState* state = from_handle(handle);
    if (state == nullptr || state->stop.load()) return JNI_FALSE;
    Pending p;
    p.valid = true;
    p.clear = false;
    p.title = from_jstring(env, title);
    p.artist = from_jstring(env, artist);
    p.album = from_jstring(env, album);
    p.artwork = from_jstring(env, artwork);
    p.playing = playing == JNI_TRUE;
    p.positionMs = static_cast<long long>(positionMs);
    p.durationMs = static_cast<long long>(durationMs);
    p.canNext = canNext == JNI_TRUE;
    p.canPrev = canPrev == JNI_TRUE;
    p.canSeek = canSeek == JNI_TRUE;
    {
        std::lock_guard<std::mutex> lock(state->mu);
        state->pending = std::move(p);
    }
    SetEvent(state->wakeEvent);
    return JNI_TRUE;
}

JNIEXPORT void JNICALL Java_win_milmanart_xmusic_desktop_SmtcNative_nativeClear(JNIEnv*, jobject, jlong handle) {
    SmtcState* state = from_handle(handle);
    if (state == nullptr || state->stop.load()) return;
    {
        std::lock_guard<std::mutex> lock(state->mu);
        Pending p;
        p.valid = true;
        p.clear = true;
        state->pending = std::move(p);
    }
    SetEvent(state->wakeEvent);
}

JNIEXPORT void JNICALL Java_win_milmanart_xmusic_desktop_SmtcNative_nativeDestroy(JNIEnv* env, jobject, jlong handle) {
    SmtcState* state = from_handle(handle);
    if (state == nullptr) return;
    state->stop.store(true);
    SetEvent(state->wakeEvent);
    if (state->worker.joinable()) state->worker.join();
    if (state->wakeEvent) CloseHandle(state->wakeEvent);
    if (state->readyEvent) CloseHandle(state->readyEvent);
    if (state->callback != nullptr && env != nullptr) env->DeleteGlobalRef(state->callback);
    delete state;
}

JNIEXPORT void JNICALL Java_win_milmanart_xmusic_desktop_SmtcNative_nativeInvokeButtonForTest(
    JNIEnv*, jobject, jlong handle, jint code, jlong value) {
    SmtcState* state = from_handle(handle);
    if (state == nullptr) return;
    invoke_java_button(state, static_cast<int>(code), static_cast<long long>(value));
}

} // extern "C"
