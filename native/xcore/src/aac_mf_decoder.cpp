#include "aac_mf_decoder.h"

#include <algorithm>
#include <atomic>
#include <climits>
#include <cmath>
#include <cstring>
#include <mutex>
#include <string>
#include <thread>
#include <vector>

#include "pcm_convert.h"

#if defined(_WIN32)
#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>
#include <mfapi.h>
#include <mfidl.h>
#include <mftransform.h>
#include <mfobjects.h>
#include <mferror.h>
#include <wmcodecdsp.h>

namespace xc {
namespace {

std::atomic<int> g_fail_factory{0};
std::atomic<int> g_test_com_fail{0};
std::atomic<int> g_com_active{0};
std::atomic<int> g_rate_delta{0};
std::atomic<int> g_transforms_active{0};
std::atomic<int> g_context_creations{0};
std::atomic<int> g_samples_active{0};
std::atomic<int> g_buffers_active{0};
std::atomic<int> g_module_loaded{0};
std::atomic<int> g_input_info_calls{0};
std::atomic<int> g_last_input_alignment{0};
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
std::atomic<int> g_test_fail_after_media_type{0};
std::atomic<int64_t> g_test_process_output_fail{0};
std::atomic<int64_t> g_test_process_input_fail{0};
std::atomic<int> g_test_force_stream_change{0};
std::atomic<int64_t> g_test_enum_output_fail{0};
std::atomic<int64_t> g_test_input_type_fail{0};
std::atomic<int64_t> g_test_output_type_fail{0};
std::atomic<int64_t> g_test_negotiated_attr_fail{0};
std::atomic<int> g_test_stream_change_branches{0};
#endif
thread_local int t_mta_depth = 0;

template <typename T>
struct ComPtr {
    T* p = nullptr;
    ComPtr() = default;
    explicit ComPtr(T* x) : p(x) {}
    ~ComPtr() { reset(); }
    ComPtr(const ComPtr&) = delete;
    ComPtr& operator=(const ComPtr&) = delete;
    void reset(T* x = nullptr) {
        if (p) p->Release();
        p = x;
    }
    T* get() const { return p; }
    T* operator->() const { return p; }
    explicit operator bool() const { return p != nullptr; }
    T** put() {
        reset();
        return &p;
    }
};

struct SampleRef {
    IMFSample* p = nullptr;
    bool counted = false;
    SampleRef() = default;
    ~SampleRef() { reset(); }
    void reset() {
        if (p) {
            p->Release();
            if (counted) g_samples_active.fetch_sub(1, std::memory_order_acq_rel);
        }
        p = nullptr;
        counted = false;
    }
    bool create(struct MfApi& api);
    IMFSample* get() const { return p; }
    IMFSample* operator->() const { return p; }
    explicit operator bool() const { return p != nullptr; }
};

struct BufferRef {
    IMFMediaBuffer* p = nullptr;
    bool counted = false;
    BufferRef() = default;
    ~BufferRef() { reset(); }
    void reset() {
        if (p) {
            p->Release();
            if (counted) g_buffers_active.fetch_sub(1, std::memory_order_acq_rel);
        }
        p = nullptr;
        counted = false;
    }
    bool create(struct MfApi& api, DWORD cap, DWORD alignment);
    IMFMediaBuffer* get() const { return p; }
    IMFMediaBuffer* operator->() const { return p; }
    explicit operator bool() const { return p != nullptr; }
};

struct BufferLock {
    IMFMediaBuffer* b = nullptr;
    BYTE* data = nullptr;
    DWORD max_len = 0;
    DWORD cur_len = 0;
    bool locked = false;
    bool acquire(IMFMediaBuffer* buf) {
        b = buf;
        if (!b) return false;
        if (FAILED(b->Lock(&data, &max_len, &cur_len))) {
            b = nullptr;
            return false;
        }
        locked = true;
        return true;
    }
    ~BufferLock() {
        if (locked && b) b->Unlock();
    }
};

std::vector<uint8_t> make_lc_asc(int rate, int channels) {
    static const int rates[13] = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
                                  16000, 12000, 11025, 8000, 7350};
    int sfi = -1;
    for (int i = 0; i < 13; ++i) {
        if (rates[i] == rate) { sfi = i; break; }
    }
    if (sfi < 0 || (channels != 1 && channels != 2)) return {};
    uint32_t bits = 0;
    int nb = 0;
    auto put = [&](uint32_t v, int n) {
        for (int i = n - 1; i >= 0; --i) {
            bits = (bits << 1) | ((v >> i) & 1u);
            ++nb;
        }
    };
    put(2, 5);
    put(static_cast<uint32_t>(sfi), 4);
    put(static_cast<uint32_t>(channels), 4);
    put(0, 1); put(0, 1); put(0, 1);
    while (bits && nb % 8 != 0) { bits <<= 1; ++nb; }
    std::vector<uint8_t> out(static_cast<size_t>(nb / 8), 0);
    for (int i = 0; i < nb; ++i) {
        const uint32_t bit = (bits >> (nb - 1 - i)) & 1u;
        out[static_cast<size_t>(i / 8)] |= static_cast<uint8_t>(bit << (7 - (i % 8)));
    }
    return out;
}

// Valid silent AAC-LC CPE element (two zero-spectrum ICS, max_sfb=0) built in-tree.
std::vector<uint8_t> silent_lc_stereo_au() {
    uint8_t cur = 0;
    int n = 0;
    std::vector<uint8_t> bytes;
    auto put = [&](uint32_t v, int bits) {
        for (int i = bits - 1; i >= 0; --i) {
            cur = static_cast<uint8_t>((cur << 1) | ((v >> i) & 1u));
            if (++n == 8) { bytes.push_back(cur); cur = 0; n = 0; }
        }
    };
    put(1, 3);
    put(0, 4);
    put(0, 1);
    for (int ch = 0; ch < 2; ++ch) {
        put(100, 8);
        put(0, 1); put(0, 2); put(0, 1);
        put(0, 6); put(0, 1);
        put(0, 1); put(0, 1); put(0, 1);
    }
    put(7, 3);
    if (n > 0) bytes.push_back(static_cast<uint8_t>(cur << (8 - n)));
    return bytes;
}

using FnStartup = HRESULT(WINAPI*)(ULONG, DWORD);
using FnShutdown = HRESULT(WINAPI*)();
using FnCreateMediaType = HRESULT(WINAPI*)(IMFMediaType**);
using FnCreateSample = HRESULT(WINAPI*)(IMFSample**);
using FnCreateMemoryBuffer = HRESULT(WINAPI*)(DWORD, IMFMediaBuffer**);
using FnCreateAlignedMemoryBuffer = HRESULT(WINAPI*)(DWORD, DWORD, IMFMediaBuffer**);

struct MfApi {
    HMODULE mod = nullptr;
    FnStartup startup = nullptr;
    FnShutdown shutdown = nullptr;
    FnCreateMediaType create_media_type = nullptr;
    FnCreateSample create_sample = nullptr;
    FnCreateMemoryBuffer create_buffer = nullptr;
    FnCreateAlignedMemoryBuffer create_aligned_buffer = nullptr;
    bool ok = false;
};

MfApi g_api;
std::mutex g_mf_mu;
int g_mf_refs = 0;
bool g_mf_started = false;

void clear_api_locked() {
    g_api = MfApi{};
    g_module_loaded.store(0, std::memory_order_release);
}

bool load_api_locked() {
    if (g_api.ok && g_api.mod) return true;
    if (g_api.mod) {
        FreeLibrary(g_api.mod);
        clear_api_locked();
    }
    HMODULE m = LoadLibraryExW(L"mfplat.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
    if (!m) return false;
    auto get = [&](const char* name) -> FARPROC { return GetProcAddress(m, name); };
    g_api.mod = m;
    g_api.startup = reinterpret_cast<FnStartup>(reinterpret_cast<void*>(get("MFStartup")));
    g_api.shutdown = reinterpret_cast<FnShutdown>(reinterpret_cast<void*>(get("MFShutdown")));
    g_api.create_media_type =
        reinterpret_cast<FnCreateMediaType>(reinterpret_cast<void*>(get("MFCreateMediaType")));
    g_api.create_sample = reinterpret_cast<FnCreateSample>(reinterpret_cast<void*>(get("MFCreateSample")));
    g_api.create_buffer =
        reinterpret_cast<FnCreateMemoryBuffer>(reinterpret_cast<void*>(get("MFCreateMemoryBuffer")));
    g_api.create_aligned_buffer = reinterpret_cast<FnCreateAlignedMemoryBuffer>(
        reinterpret_cast<void*>(get("MFCreateAlignedMemoryBuffer")));
    g_api.ok = g_api.startup && g_api.shutdown && g_api.create_media_type && g_api.create_sample &&
               g_api.create_buffer;
    if (!g_api.ok) {
        // Never pin a module handle on symbol failure; a later retry can load cleanly.
        FreeLibrary(m);
        clear_api_locked();
        return false;
    }
    g_module_loaded.store(1, std::memory_order_release);
    return true;
}

void unload_api_locked() {
    if (g_api.mod) FreeLibrary(g_api.mod);
    clear_api_locked();
}

bool acquire_mf() {
    std::lock_guard<std::mutex> lk(g_mf_mu);
    if (g_mf_refs == 0) {
        if (!load_api_locked()) return false;
        HRESULT hr = g_api.startup(MF_VERSION, MFSTARTUP_LITE);
        if (FAILED(hr)) {
            unload_api_locked();
            return false;
        }
        g_mf_started = true;
    }
    ++g_mf_refs;
    return true;
}

void release_mf() {
    std::lock_guard<std::mutex> lk(g_mf_mu);
    if (g_mf_refs <= 0) return;
    if (--g_mf_refs == 0) {
        if (g_mf_started && g_api.ok && g_api.shutdown) g_api.shutdown();
        g_mf_started = false;
        unload_api_locked();
    }
}

bool SampleRef::create(MfApi& api) {
    reset();
    if (FAILED(api.create_sample(&p)) || !p) {
        p = nullptr;
        return false;
    }
    counted = true;
    g_samples_active.fetch_add(1, std::memory_order_acq_rel);
    return true;
}

bool normalize_mf_alignment_flags(uint32_t cb_alignment, uint32_t* flags) {
    if (!flags) return false;
    if (cb_alignment == 0) {
        *flags = 0;  // no alignment requirement
        return true;
    }
    if (cb_alignment > (1u << 20)) return false;
    if ((cb_alignment & (cb_alignment - 1)) == 0) {
        // Power-of-two byte count (cbAlignment documented as bytes in MFT stream info).
        // 1 is treated as MF_2_BYTE_ALIGNMENT mask per the MF alignment-flag convention.
        *flags = cb_alignment == 1 ? 1u : cb_alignment - 1u;
        return true;
    }
    if ((cb_alignment & (cb_alignment + 1)) == 0) {
        *flags = cb_alignment;  // already a (2^k - 1) MF_*_ALIGNMENT flag mask
        return true;
    }
    return false;
}

bool BufferRef::create(MfApi& api, DWORD cap, DWORD alignment) {
    reset();
    uint32_t flags = 0;
    if (!normalize_mf_alignment_flags(alignment, &flags)) return false;
    HRESULT hr = E_FAIL;
    if (flags != 0) {
        if (!api.create_aligned_buffer) return false;
        hr = api.create_aligned_buffer(cap, flags, &p);
    } else {
        hr = api.create_buffer(cap, &p);
    }
    if (FAILED(hr) || !p) {
        p = nullptr;
        return false;
    }
    counted = true;
    g_buffers_active.fetch_add(1, std::memory_order_acq_rel);
    return true;
}

// R16: preserve the HRESULT category so runtime/allocation/platform failures are not misclassified as
// bad media. Both playback and cached-probe endpoint paths use the resulting DecoderErrorKind mapping.
DecoderErrorKind kind_for_hresult(HRESULT hr) {
    if (hr == E_OUTOFMEMORY || hr == HRESULT_FROM_WIN32(ERROR_NOT_ENOUGH_MEMORY) || hr == E_FAIL ||
        hr == E_UNEXPECTED || hr == E_NOINTERFACE || hr == E_NOTIMPL || hr == REGDB_E_CLASSNOTREG ||
        hr == CO_E_NOTINITIALIZED || hr == MF_E_SHUTDOWN || hr == MF_E_PLATFORM_NOT_INITIALIZED ||
        hr == MF_E_INVALIDREQUEST) {
        return DecoderErrorKind::Runtime;
    }
    if (hr == MF_E_INVALIDMEDIATYPE || hr == MF_E_INVALIDTYPE || hr == MF_E_TRANSFORM_TYPE_NOT_SET ||
        hr == MF_E_NO_MORE_TYPES || hr == MF_E_TOPO_CODEC_NOT_FOUND || hr == MF_E_INVALID_FORMAT) {
        return DecoderErrorKind::Unsupported;
    }
    return DecoderErrorKind::Invalid;
}

bool grid_src_to_ticks(int64_t src_frames, uint32_t timescale, int rate, int64_t* out) {
    if (!out || timescale == 0 || rate <= 0 || src_frames < 0) return false;
    const int64_t q = src_frames / rate;
    const int64_t r = src_frames % rate;
    if (q > INT64_MAX / static_cast<int64_t>(timescale)) return false;
    const int64_t qv = q * static_cast<int64_t>(timescale);
    const int64_t rv = r * static_cast<int64_t>(timescale);
    int64_t add = rv / rate;
    if ((rv % rate) * 2 >= rate) ++add;
    if (qv > INT64_MAX - add) return false;
    *out = qv + add;
    return true;
}

bool ticks_to_100ns(int64_t ticks, uint32_t timescale, LONGLONG* out) {
    if (!out || timescale == 0 || ticks < 0) return false;
    const int64_t q = ticks / timescale;
    const int64_t r = ticks % timescale;
    if (q > INT64_MAX / 10000000LL) return false;
    const int64_t qh = q * 10000000LL;
    const int64_t rh_num = r * 10000000LL;
    const int64_t add = (rh_num + static_cast<int64_t>(timescale) / 2) / static_cast<int64_t>(timescale);
    if (qh > INT64_MAX - add) return false;
    *out = static_cast<LONGLONG>(qh + add);
    return true;
}

// Low-level MFT session. The owning thread must hold an active MtaThreadScope; the module handle is tied to
// the synchronized process lease and unloaded when the last lease is released.
struct MfState {
    IMFTransform* mft = nullptr;
    bool lease = false;
    bool streaming = false;
    bool out_float = false;
    int out_rate = 0;
    int out_channels = 0;
    AacConfig cfg;
    bool have_cfg = false;
    std::string err;
    DecoderErrorKind err_kind = DecoderErrorKind::None;

    ~MfState() { cleanup(); }

    void set_err(DecoderErrorKind k, const char* msg) {
        err_kind = k;
        err = msg ? msg : "MF failure";
    }

    void release_transform() {
        if (mft) {
            mft->Release();
            mft = nullptr;
            g_transforms_active.fetch_sub(1, std::memory_order_acq_rel);
        }
        streaming = false;
        out_float = false;
        out_rate = 0;
        out_channels = 0;
    }

    void cleanup() {
        release_transform();
        if (lease) {
            release_mf();
            lease = false;
        }
    }

    void reset_stream() {
        if (mft) {
            if (streaming) {
                mft->ProcessMessage(MFT_MESSAGE_COMMAND_FLUSH, 0);
                mft->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
                mft->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
            }
            release_transform();
        }
    }

    void fail_stream() {
        reset_stream();
        if (lease) {
            release_mf();
            lease = false;
        }
    }

    bool configure(const AacConfig& c, std::string* e, DecoderErrorKind* kind) {
        if (c.sample_rate < 8000 || c.sample_rate > 48000 || (c.channels != 1 && c.channels != 2) ||
            c.asc_len < 2 || c.asc_len > 256) {
            if (e) *e = "invalid AAC config";
            if (kind) *kind = DecoderErrorKind::Invalid;
            return false;
        }
        reset_stream();
        cfg = c;
        have_cfg = true;
        err.clear();
        err_kind = DecoderErrorKind::None;
        if (kind) *kind = DecoderErrorKind::None;
        return true;
    }

    bool build_input_type(ComPtr<IMFMediaType>& out_mt) {
        if (!g_api.ok) return false;
        IMFMediaType* mt = nullptr;
        if (FAILED(g_api.create_media_type(&mt)) || !mt) return false;
        out_mt.reset(mt);
        if (FAILED(mt->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio))) return false;
        if (FAILED(mt->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_AAC))) return false;
        if (FAILED(mt->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, static_cast<UINT32>(cfg.sample_rate)))) return false;
        if (FAILED(mt->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, static_cast<UINT32>(cfg.channels)))) return false;
        if (FAILED(mt->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 16))) return false;
        if (FAILED(mt->SetUINT32(MF_MT_AAC_PAYLOAD_TYPE, 0))) return false;
        if (FAILED(mt->SetUINT32(MF_MT_AAC_AUDIO_PROFILE_LEVEL_INDICATION, 0x29))) return false;
        uint8_t ud[12 + 256] = {0};
        ud[2] = 0x29;  // LC profile level indication
        std::memcpy(ud + 12, cfg.asc, cfg.asc_len);
        if (FAILED(mt->SetBlob(MF_MT_USER_DATA, ud, static_cast<UINT32>(12 + cfg.asc_len)))) return false;
        return true;
    }

    bool select_output_type() {
        const UINT32 want_rate = static_cast<UINT32>(cfg.sample_rate);
        bool enum_failed = false;
        auto pick = [&](bool want_pcm16) -> IMFMediaType* {
            for (DWORD i = 0;; ++i) {
                IMFMediaType* mt = nullptr;
                HRESULT ghr = S_OK;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
                const int64_t injected = g_test_enum_output_fail.exchange(0, std::memory_order_acq_rel);
                ghr = injected != 0 ? static_cast<HRESULT>(injected)
                                    : mft->GetOutputAvailableType(0, i, &mt);
#else
                ghr = mft->GetOutputAvailableType(0, i, &mt);
#endif
                if (ghr == MF_E_NO_MORE_TYPES) {
                    if (mt) mt->Release();
                    break;
                }
                if (FAILED(ghr) || !mt) {
                    set_err(kind_for_hresult(FAILED(ghr) ? ghr : E_FAIL), "GetOutputAvailableType failed");
                    enum_failed = true;
                    return nullptr;
                }
                GUID sub{};
                UINT32 bits = 0, rate = 0, ch = 0;
                HRESULT g1 = mt->GetGUID(MF_MT_SUBTYPE, &sub);
                if (FAILED(g1)) {
                    mt->Release();
                    set_err(kind_for_hresult(g1), "GetOutputAvailableType subtype attribute failed");
                    enum_failed = true;
                    return nullptr;
                }
                HRESULT g2 = mt->GetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, &bits);
                if (FAILED(g2)) {
                    mt->Release();
                    set_err(kind_for_hresult(g2), "GetOutputAvailableType bits attribute failed");
                    enum_failed = true;
                    return nullptr;
                }
                HRESULT g3 = mt->GetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, &rate);
                if (FAILED(g3)) {
                    mt->Release();
                    set_err(kind_for_hresult(g3), "GetOutputAvailableType rate attribute failed");
                    enum_failed = true;
                    return nullptr;
                }
                HRESULT g4 = mt->GetUINT32(MF_MT_AUDIO_NUM_CHANNELS, &ch);
                if (FAILED(g4)) {
                    mt->Release();
                    set_err(kind_for_hresult(g4), "GetOutputAvailableType channels attribute failed");
                    enum_failed = true;
                    return nullptr;
                }
                const bool match = want_pcm16 ? (IsEqualGUID(sub, MFAudioFormat_PCM) && bits == 16)
                                              : (IsEqualGUID(sub, MFAudioFormat_Float) && bits == 32);
                if (match && rate == want_rate && ch == static_cast<UINT32>(cfg.channels)) return mt;
                mt->Release();
            }
            return nullptr;
        };
        IMFMediaType* chosen = pick(true);
        if (!chosen && !enum_failed) chosen = pick(false);
        if (enum_failed) return false;
        if (!chosen) {
            set_err(DecoderErrorKind::Unsupported, "no matching PCM output type");
            return false;
        }
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        const int64_t injected_set = g_test_output_type_fail.exchange(0, std::memory_order_acq_rel);
        const HRESULT set_hr = injected_set != 0 ? static_cast<HRESULT>(injected_set)
                                                 : mft->SetOutputType(0, chosen, 0);
#else
        const HRESULT set_hr = mft->SetOutputType(0, chosen, 0);
#endif
        chosen->Release();
        if (FAILED(set_hr)) {
            set_err(kind_for_hresult(set_hr), "SetOutputType failed");
            return false;
        }
        ComPtr<IMFMediaType> cur;
        const HRESULT cur_hr = mft->GetOutputCurrentType(0, cur.put());
        if (FAILED(cur_hr) || !cur) {
            set_err(kind_for_hresult(FAILED(cur_hr) ? cur_hr : E_FAIL), "GetOutputCurrentType failed");
            return false;
        }
        GUID sub{};
        UINT32 bits = 0, rate = 0, ch = 0;
        HRESULT a1 = S_OK, a2 = S_OK, a3 = S_OK, a4 = S_OK;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        const int64_t injected_attr = g_test_negotiated_attr_fail.exchange(0, std::memory_order_acq_rel);
        if (injected_attr != 0) {
            a1 = static_cast<HRESULT>(injected_attr);
        } else
#endif
        {
            a1 = cur->GetGUID(MF_MT_SUBTYPE, &sub);
        }
        if (FAILED(a1)) {
            set_err(kind_for_hresult(a1), "GetOutputCurrentType subtype attribute failed");
            return false;
        }
        a2 = cur->GetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, &bits);
        if (FAILED(a2)) {
            set_err(kind_for_hresult(a2), "GetOutputCurrentType bits attribute failed");
            return false;
        }
        a3 = cur->GetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, &rate);
        if (FAILED(a3)) {
            set_err(kind_for_hresult(a3), "GetOutputCurrentType rate attribute failed");
            return false;
        }
        a4 = cur->GetUINT32(MF_MT_AUDIO_NUM_CHANNELS, &ch);
        if (FAILED(a4)) {
            set_err(kind_for_hresult(a4), "GetOutputCurrentType channels attribute failed");
            return false;
        }
        bool is_float = false;
        if (IsEqualGUID(sub, MFAudioFormat_PCM) && bits == 16) is_float = false;
        else if (IsEqualGUID(sub, MFAudioFormat_Float) && bits == 32) is_float = true;
        else {
            set_err(DecoderErrorKind::Unsupported, "unsupported negotiated PCM subtype");
            return false;
        }
        if (rate != want_rate || ch != static_cast<UINT32>(cfg.channels) ||
            g_rate_delta.load(std::memory_order_acquire) != 0) {
            // Test hook g_rate_delta simulates a mid-stream negotiated rate change (M2 branch coverage).
            set_err(DecoderErrorKind::Unsupported, "negotiated rate/channel change invalidates timeline");
            return false;
        }
        out_float = is_float;
        out_rate = static_cast<int>(rate);
        out_channels = static_cast<int>(ch);
        return true;
    }

    bool ensure_stream() {
        if (mft) return true;
        if (!have_cfg) {
            set_err(DecoderErrorKind::Invalid, "not configured");
            return false;
        }
        if (!mta_thread_active()) {
            set_err(DecoderErrorKind::Runtime, "COM MTA not initialized");
            return false;
        }
        if (!lease) {
            if (!acquire_mf()) {
                set_err(DecoderErrorKind::Runtime, "MFStartup unavailable");
                return false;
            }
            lease = true;
        }
        if (g_fail_factory.load(std::memory_order_acquire)) {
            set_err(DecoderErrorKind::Runtime, "MF factory failure");
            fail_stream();
            return false;
        }
        IMFTransform* t = nullptr;
        HRESULT hr = CoCreateInstance(CLSID_CMSAACDecMFT, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&t));
        if (FAILED(hr) || !t) {
            set_err(DecoderErrorKind::Runtime, "CoCreateInstance AAC decoder failed");
            fail_stream();
            return false;
        }
        mft = t;
        g_transforms_active.fetch_add(1, std::memory_order_acq_rel);
        // R15: every local COM object lives inside this scope and unwinds BEFORE fail_stream releases
        // the transform and the process MF lease/ module handle.
        bool setup_ok = false;
        {
            ComPtr<IMFMediaType> in_mt;
            if (!build_input_type(in_mt)) {
                set_err(DecoderErrorKind::Runtime, "MFCreateMediaType AAC input failed");
                setup_ok = false;
            } else {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
                if (g_test_fail_after_media_type.exchange(0, std::memory_order_acq_rel) != 0) {
                    set_err(DecoderErrorKind::Runtime, "injected media type setup failure");
                    setup_ok = false;
                } else
#endif
                {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
                    const int64_t injected_in = g_test_input_type_fail.exchange(0, std::memory_order_acq_rel);
                    hr = injected_in != 0 ? static_cast<HRESULT>(injected_in)
                                          : mft->SetInputType(0, in_mt.get(), 0);
#else
                    hr = mft->SetInputType(0, in_mt.get(), 0);
#endif
                    if (FAILED(hr)) {
                        set_err(kind_for_hresult(hr), "SetInputType AAC failed");
                        setup_ok = false;
                    } else if (!select_output_type()) {
                        setup_ok = false;
                    } else {
                        hr = mft->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
                        if (SUCCEEDED(hr)) hr = mft->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
                        if (FAILED(hr)) {
                            set_err(kind_for_hresult(hr), "MF streaming messages failed");
                            setup_ok = false;
                        } else {
                            setup_ok = true;
                        }
                    }
                }
            }
        }  // all local COM media types released here, before the lease can drop
        if (!setup_ok) {
            fail_stream();
            return false;
        }
        streaming = true;
        err_kind = DecoderErrorKind::None;
        return true;
    }

    bool append_sample(IMFSample* sample, std::vector<int16_t>& dst) {
        if (!sample) return true;
        ComPtr<IMFMediaBuffer> buf;
        if (FAILED(sample->ConvertToContiguousBuffer(buf.put())) || !buf) {
            set_err(DecoderErrorKind::Runtime, "ConvertToContiguousBuffer failed");
            return false;
        }
        BufferLock lock;
        if (!lock.acquire(buf.get())) {
            set_err(DecoderErrorKind::Runtime, "buffer lock failed");
            return false;
        }
        if (lock.cur_len > 0) {
            if (out_channels != 1 && out_channels != 2) {
                set_err(DecoderErrorKind::Unsupported, "unsupported output channels");
                return false;
            }
            const size_t bytes_per_sample = out_float ? sizeof(float) : sizeof(int16_t);
            const size_t frame_bytes = bytes_per_sample * static_cast<size_t>(out_channels);
            if (lock.cur_len % frame_bytes != 0) {
                set_err(DecoderErrorKind::Invalid, "partial PCM frame");
                return false;
            }
            const size_t frames = lock.cur_len / frame_bytes;
            // BufferLock unlocks on any exception; ComPtr releases the buffer.
            if (out_float) {
                pcm_float_to_s16_stereo(reinterpret_cast<const float*>(lock.data), out_channels, frames, dst);
            } else {
                pcm_s16_to_stereo(reinterpret_cast<const int16_t*>(lock.data), out_channels, frames, dst);
            }
        }
        return true;
    }

    bool pull_output(std::vector<int16_t>& dst) {
        if (!mft || !g_api.ok) {
            set_err(DecoderErrorKind::Runtime, "MF transform missing");
            return false;
        }
        int stream_changes = 0;
        for (int guard = 0; guard < 100000; ++guard) {
            MFT_OUTPUT_STREAM_INFO si{};
            if (FAILED(mft->GetOutputStreamInfo(0, &si))) {
                set_err(DecoderErrorKind::Runtime, "GetOutputStreamInfo failed");
                return false;
            }
            MFT_OUTPUT_DATA_BUFFER ob{};
            ob.dwStreamID = 0;
            SampleRef provided;
            if (!(si.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES)) {
                if (!provided.create(g_api)) {
                    set_err(DecoderErrorKind::Runtime, "MFCreateSample failed");
                    return false;
                }
                BufferRef mb;
                const DWORD cap = si.cbSize ? si.cbSize : 65536;
                if (!mb.create(g_api, cap, si.cbAlignment)) {
                    set_err(DecoderErrorKind::Runtime, "MFCreateMemoryBuffer failed");
                    return false;
                }
                const HRESULT ahr = provided->AddBuffer(mb.get());
                mb.reset();
                if (FAILED(ahr)) {
                    set_err(DecoderErrorKind::Runtime, "AddBuffer failed");
                    return false;
                }
                ob.pSample = provided.get();
            }
            DWORD status = 0;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            // M6: inject a real MF_E_TRANSFORM_STREAM_CHANGE through the ProcessOutput status path so the
            // renegotiation/cleanup loop is exercised instead of a direct select_output_type() call.
            const bool force_stream_change =
                g_test_force_stream_change.exchange(0, std::memory_order_acq_rel) != 0;
            HRESULT hr = MF_E_TRANSFORM_STREAM_CHANGE;
            if (!force_stream_change) {
                const int64_t injected_out = g_test_process_output_fail.exchange(0, std::memory_order_acq_rel);
                hr = injected_out != 0 ? static_cast<HRESULT>(injected_out)
                                       : mft->ProcessOutput(0, 1, &ob, &status);
            }
#else
            HRESULT hr = mft->ProcessOutput(0, 1, &ob, &status);
#endif
            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) {
                if (ob.pSample && ob.pSample != provided.get()) ob.pSample->Release();
                if (ob.pEvents) ob.pEvents->Release();
                provided.reset();
                return true;
            }
            if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
                g_test_stream_change_branches.fetch_add(1, std::memory_order_acq_rel);
#endif
                if (ob.pSample && ob.pSample != provided.get()) ob.pSample->Release();
                if (ob.pEvents) ob.pEvents->Release();
                provided.reset();
                if (++stream_changes > 8) {
                    set_err(DecoderErrorKind::Unsupported, "unbounded stream changes");
                    return false;
                }
                if (!select_output_type()) return false;
                continue;
            }
            if (FAILED(hr)) {
                if (ob.pSample && ob.pSample != provided.get()) ob.pSample->Release();
                if (ob.pEvents) ob.pEvents->Release();
                provided.reset();
                set_err(kind_for_hresult(hr), "ProcessOutput failed");
                return false;
            }
            bool ok = true;
            try {
                ok = append_sample(ob.pSample, dst);
            } catch (...) {
                if (ob.pSample && ob.pSample != provided.get()) ob.pSample->Release();
                if (ob.pEvents) ob.pEvents->Release();
                provided.reset();
                throw;
            }
            if (ob.pSample && ob.pSample != provided.get()) ob.pSample->Release();
            if (ob.pEvents) ob.pEvents->Release();
            provided.reset();
            if (!ok) return false;
        }
        set_err(DecoderErrorKind::Runtime, "ProcessOutput loop bound");
        return false;
    }

    bool send_au(const uint8_t* data, uint32_t len, int64_t dts_ticks, int64_t duration_ticks, uint32_t timescale,
                 std::vector<int16_t>& out) {
        if (!ensure_stream()) return false;
        if (!data || len == 0) {
            set_err(DecoderErrorKind::Invalid, "empty AU");
            return false;
        }
        if (!g_api.ok) {
            set_err(DecoderErrorKind::Runtime, "MF API missing");
            return false;
        }
        LONGLONG ts = 0, dur = 0;
        if (!ticks_to_100ns(dts_ticks, timescale, &ts)) {
            set_err(DecoderErrorKind::Invalid, "timestamp overflow");
            return false;
        }
        const bool have_dur = ticks_to_100ns(duration_ticks, timescale, &dur);
        MFT_INPUT_STREAM_INFO isi{};
        if (FAILED(mft->GetInputStreamInfo(0, &isi))) {
            set_err(DecoderErrorKind::Runtime, "GetInputStreamInfo failed");
            return false;
        }
        g_input_info_calls.fetch_add(1, std::memory_order_acq_rel);
        g_last_input_alignment.store(static_cast<int>(isi.cbAlignment), std::memory_order_release);
        for (int attempt = 0; attempt < 8; ++attempt) {
            SampleRef sample;
            if (!sample.create(g_api)) {
                set_err(DecoderErrorKind::Runtime, "MFCreateSample failed");
                return false;
            }
            BufferRef mb;
            const DWORD cap = std::max<DWORD>(len, isi.cbSize);
            if (cap == 0 || cap > (4u << 20) || !mb.create(g_api, cap, isi.cbAlignment)) {
                set_err(DecoderErrorKind::Runtime, "MFCreateMemoryBuffer/aligned failed");
                return false;
            }
            {
                BufferLock lock;
                if (!lock.acquire(mb.get()) || lock.max_len < len) {
                    set_err(DecoderErrorKind::Runtime, "buffer lock failed");
                    return false;
                }
                std::memcpy(lock.data, data, len);
            }
            if (FAILED(mb->SetCurrentLength(len))) {
                set_err(DecoderErrorKind::Runtime, "SetCurrentLength failed");
                return false;
            }
            const HRESULT ahr = sample->AddBuffer(mb.get());
            mb.reset();
            if (FAILED(ahr)) {
                set_err(DecoderErrorKind::Runtime, "AddBuffer failed");
                return false;
            }
            if (FAILED(sample->SetSampleTime(ts))) {
                set_err(DecoderErrorKind::Runtime, "SetSampleTime failed");
                return false;
            }
            if (have_dur && FAILED(sample->SetSampleDuration(dur))) {
                set_err(DecoderErrorKind::Runtime, "SetSampleDuration failed");
                return false;
            }
            if (FAILED(sample->SetUINT32(MFSampleExtension_CleanPoint, 1))) {
                set_err(DecoderErrorKind::Runtime, "SetUINT32 clean point failed");
                return false;
            }
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            const int64_t injected_in = g_test_process_input_fail.exchange(0, std::memory_order_acq_rel);
            HRESULT hr = injected_in != 0 ? static_cast<HRESULT>(injected_in)
                                          : mft->ProcessInput(0, sample.get(), 0);
#else
            HRESULT hr = mft->ProcessInput(0, sample.get(), 0);
#endif
            sample.reset();
            if (hr == MF_E_NOTACCEPTING) {
                if (!pull_output(out)) return false;
                continue;
            }
            if (FAILED(hr)) {
                set_err(kind_for_hresult(hr), "ProcessInput failed");
                return false;
            }
            return pull_output(out);
        }
        set_err(DecoderErrorKind::Invalid, "ProcessInput NOTACCEPTING bounded");
        return false;
    }

    bool finish_stream(std::vector<int16_t>& out) {
        if (!mft) return true;
        // Protocol order: EOS -> DRAIN -> pull until NEED_MORE_INPUT -> END_STREAMING.
        HRESULT hr = mft->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
        if (FAILED(hr)) {
            set_err(DecoderErrorKind::Runtime, "END_OF_STREAM failed");
            release_transform();
            return false;
        }
        hr = mft->ProcessMessage(MFT_MESSAGE_COMMAND_DRAIN, 0);
        if (FAILED(hr)) {
            set_err(DecoderErrorKind::Runtime, "DRAIN failed");
            release_transform();
            return false;
        }
        if (!pull_output(out)) {
            release_transform();
            return false;
        }
        mft->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
        release_transform();
        return true;
    }
};

}  // namespace

MtaThreadScope::MtaThreadScope() {
    if (t_mta_depth > 0) {
        ++t_mta_depth;
        ok_ = true;
        owner_ = false;
        return;
    }
    if (g_test_com_fail.load(std::memory_order_acquire)) {
        ok_ = false;
        owner_ = false;
        return;
    }
    const HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
    if (SUCCEEDED(hr)) {  // S_OK or S_FALSE only
        t_mta_depth = 1;
        g_com_active.fetch_add(1, std::memory_order_acq_rel);
        ok_ = true;
        owner_ = true;
    } else {
        ok_ = false;
        owner_ = false;
    }
}

MtaThreadScope::~MtaThreadScope() {
    if (!ok_) return;
    if (owner_) {
        t_mta_depth = 0;
        g_com_active.fetch_sub(1, std::memory_order_acq_rel);
        CoUninitialize();
    } else {
        if (t_mta_depth > 0) --t_mta_depth;
    }
}

bool mta_thread_active() { return t_mta_depth > 0; }

bool aac_probe_lc(int rate) {
    if (rate != 48000 && rate != 44100) return false;
    std::vector<uint8_t> asc = make_lc_asc(rate, 2);
    if (asc.size() < 2) return false;
    std::atomic<bool> ok{false};
    try {
        std::thread th([&] {
            try {
                MtaThreadScope scope;
                if (!scope.ok()) return;
                MfState mf;
                std::string e;
                DecoderErrorKind kind = DecoderErrorKind::None;
                AacConfig cfg;
                cfg.sample_rate = rate;
                cfg.channels = 2;
                std::memcpy(cfg.asc, asc.data(), asc.size());
                cfg.asc_len = static_cast<uint32_t>(asc.size());
                if (!mf.configure(cfg, &e, &kind)) return;
                const std::vector<uint8_t> au = silent_lc_stereo_au();
                if (au.empty()) return;
                int64_t total_frames = 0;
                std::vector<int16_t> chunk;
                int64_t dts = 0;
                for (int i = 0; i < 6; ++i) {
                    chunk.clear();
                    if (!mf.send_au(au.data(), static_cast<uint32_t>(au.size()), dts, 1024,
                                    static_cast<uint32_t>(rate), chunk)) {
                        return;
                    }
                    total_frames += static_cast<int64_t>(chunk.size() / 2);
                    dts += 1024;
                }
                chunk.clear();
                if (!mf.finish_stream(chunk)) return;
                total_frames += static_cast<int64_t>(chunk.size() / 2);
                ok.store(total_frames >= 1024, std::memory_order_release);
            } catch (...) {
                ok.store(false, std::memory_order_release);
            }
        });
        th.join();
    } catch (...) {
        return false;
    }
    return ok.load(std::memory_order_acquire);
}

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
void aac_test_set_factory_failure(bool on) {
    g_fail_factory.store(on ? 1 : 0, std::memory_order_release);
}
void aac_test_set_com_failure(bool on) { g_test_com_fail.store(on ? 1 : 0, std::memory_order_release); }
int aac_test_lease_count() {
    std::lock_guard<std::mutex> lk(g_mf_mu);
    return g_mf_refs;
}
int aac_test_com_count() { return g_com_active.load(std::memory_order_acquire); }
int aac_test_mf_module_loaded() { return g_module_loaded.load(std::memory_order_acquire); }
int aac_test_active_transforms() { return g_transforms_active.load(std::memory_order_acquire); }
int aac_test_active_samples() { return g_samples_active.load(std::memory_order_acquire); }
int aac_test_active_buffers() { return g_buffers_active.load(std::memory_order_acquire); }
int aac_test_context_creations() { return g_context_creations.load(std::memory_order_relaxed); }
void aac_test_set_negotiated_rate_delta(int delta) { g_rate_delta.store(delta, std::memory_order_release); }
bool aac_test_normalize_alignment(uint32_t cb_alignment, uint32_t* out_flags) {
    return normalize_mf_alignment_flags(cb_alignment, out_flags);
}
int aac_test_input_info_calls() { return g_input_info_calls.load(std::memory_order_acquire); }
int aac_test_last_input_alignment() { return g_last_input_alignment.load(std::memory_order_acquire); }
void aac_test_set_fail_after_media_type(bool on) {
    g_test_fail_after_media_type.store(on ? 1 : 0, std::memory_order_release);
}
void aac_test_set_process_output_failure(int64_t hr) {
    g_test_process_output_fail.store(hr, std::memory_order_release);
}
void aac_test_set_process_input_failure(int64_t hr) {
    g_test_process_input_fail.store(hr, std::memory_order_release);
}
void aac_test_force_stream_change_once() {
    g_test_force_stream_change.store(1, std::memory_order_release);
}
void aac_test_set_enum_output_failure(int64_t hr) {
    g_test_enum_output_fail.store(hr, std::memory_order_release);
}
void aac_test_set_input_type_failure(int64_t hr) {
    g_test_input_type_fail.store(hr, std::memory_order_release);
}
void aac_test_set_output_type_failure(int64_t hr) {
    g_test_output_type_fail.store(hr, std::memory_order_release);
}
void aac_test_set_negotiated_attr_failure(int64_t hr) {
    g_test_negotiated_attr_fail.store(hr, std::memory_order_release);
}
int aac_test_stream_change_branch_count() {
    return g_test_stream_change_branches.load(std::memory_order_acquire);
}
void aac_test_reset_hooks() {
    g_test_fail_after_media_type.store(0, std::memory_order_release);
    g_test_process_output_fail.store(0, std::memory_order_release);
    g_test_process_input_fail.store(0, std::memory_order_release);
    g_test_force_stream_change.store(0, std::memory_order_release);
    g_test_enum_output_fail.store(0, std::memory_order_release);
    g_test_input_type_fail.store(0, std::memory_order_release);
    g_test_output_type_fail.store(0, std::memory_order_release);
    g_test_negotiated_attr_fail.store(0, std::memory_order_release);
    g_test_stream_change_branches.store(0, std::memory_order_release);
    g_rate_delta.store(0, std::memory_order_release);
}
#endif

struct DecoderContext::Impl {
    AacConfig cfg;
    bool configured = false;
    uint32_t timescale = 0;
    double origin_src = 0.0;
    bool explicit_origin = false;
    int64_t trim_origin_ticks = 0;
    int64_t presentation_frames = 0;
    MfState mf;
    AbsolutePcmResampler resampler;
    std::vector<int16_t> src;  // stereo s16 at input rate, src[0] at src_base
    int64_t src_base = 0;
    int64_t stream_next_src = -1;
    int64_t stream_first_src = -1;
    int64_t last_input_src = -1;
    int64_t last_input_dts = -1;
    bool have_next_out = false;
    int64_t next_out48 = 0;
    bool finished = false;
    std::string error;
    DecoderErrorKind error_kind = DecoderErrorKind::None;
    uint64_t instance_id = 0;
    static std::atomic<uint64_t> next_instance;

    void append_source(const std::vector<int16_t>& pcm) {
        if (pcm.empty()) return;
        const int64_t frames = static_cast<int64_t>(pcm.size() / 2);
        if (src.empty()) src_base = stream_next_src;
        src.insert(src.end(), pcm.begin(), pcm.end());
        stream_next_src += frames;
    }

    bool pump(bool eos, std::vector<int16_t>& out, int64_t* out_start, bool* got) {
        *out_start = 0;
        *got = false;
        if (!configured || src.empty()) return true;
        const int64_t frames = static_cast<int64_t>(src.size() / 2);
        const int64_t end_abs = src_base + frames;
        const int rate = cfg.sample_rate;
        if (!have_next_out) {
            const double pos = (static_cast<double>(src_base) - origin_src) * 48000.0 / static_cast<double>(rate);
            int64_t f0 = static_cast<int64_t>(std::floor(pos));
            if (f0 < 0) f0 = 0;
            next_out48 = f0;
            have_next_out = true;
        }
        int64_t max_out = presentation_frames;
        if (eos) {
            // Tail availability floors the source conversion while the index's nearest-rounded presentation
            // length can be one 48 kHz frame larger (documented one-frame boundary). Zero-extend the kernel
            // support for at most that single boundary frame; larger shortfalls stay visible as holes/errors.
            const int64_t avail = pcm_available_frames48(end_abs, origin_src, rate);
            if (presentation_frames <= 0) {
                max_out = avail;
            } else if (avail >= presentation_frames || presentation_frames - avail <= 1) {
                max_out = presentation_frames;
            } else {
                max_out = avail;
            }
        } else if (max_out <= 0) {
            max_out = INT64_MAX;
        }
        const bool direct48 = (rate == 48000) && (std::fabs(origin_src - std::floor(origin_src)) < 1e-9);
        const int64_t direct_origin = static_cast<int64_t>(std::llround(origin_src));
        while (next_out48 < max_out) {
            const int64_t f = next_out48;
            if (!eos) {
                if (direct48) {
                    const int64_t s = f + direct_origin;
                    if (s >= end_abs) break;
                } else {
                    const double u = origin_src + static_cast<double>(f) * static_cast<double>(rate) / 48000.0;
                    if (u + static_cast<double>(AbsolutePcmResampler::kHalfTaps) + 1.0 >=
                        static_cast<double>(end_abs)) {
                        break;
                    }
                }
            }
            int16_t pair[2];
            if (!resampler.frame(f, origin_src, src.data(), src_base, frames, pair)) {
                error = "resampler failure";
                error_kind = DecoderErrorKind::Runtime;
                return false;
            }
            if (!*got) {
                *out_start = f;
                *got = true;
            }
            out.push_back(pair[0]);
            out.push_back(pair[1]);
            ++next_out48;
        }
        // Bound queued source history to the filter support required by future output frames.
        if (frames > 16384) {
            const double u_next =
                origin_src + static_cast<double>(next_out48) * static_cast<double>(rate) / 48000.0;
            const int64_t need_min = static_cast<int64_t>(std::floor(u_next)) - AbsolutePcmResampler::kHalfTaps - 2;
            if (need_min > src_base) {
                int64_t drop = need_min - src_base;
                if (drop > frames - 4096) drop = std::max<int64_t>(0, frames - 4096);
                if (drop > 0) {
                    src.erase(src.begin(), src.begin() + static_cast<size_t>(drop) * 2);
                    src_base += drop;
                }
            }
        }
        return true;
    }
};

std::atomic<uint64_t> DecoderContext::Impl::next_instance{0};

DecoderContext::DecoderContext() : impl_(new Impl()) {
    impl_->instance_id = ++Impl::next_instance;
    g_context_creations.fetch_add(1, std::memory_order_relaxed);
}
DecoderContext::~DecoderContext() = default;

bool DecoderContext::configure(const AacConfig& cfg, int64_t trim_origin_ticks, uint32_t ts,
                               int64_t presentation_frames48, std::string* err, double origin_src_override) {
    if (cfg.sample_rate < 8000 || cfg.sample_rate > 48000 || (cfg.channels != 1 && cfg.channels != 2) ||
        cfg.asc_len < 2 || cfg.asc_len > 256 || ts == 0 || trim_origin_ticks < 0 ||
        trim_origin_ticks > 86400LL * static_cast<int64_t>(ts) || presentation_frames48 < 0 ||
        presentation_frames48 > 86400LL * 48000) {
        if (err) *err = "invalid AAC decoder configuration";
        impl_->error_kind = DecoderErrorKind::Invalid;
        return false;
    }
    std::string e;
    DecoderErrorKind kind = DecoderErrorKind::None;
    if (!impl_->mf.configure(cfg, &e, &kind)) {
        if (err) *err = e;
        impl_->error_kind = kind;
        return false;
    }
    if (!impl_->resampler.configure(cfg.sample_rate)) {
        if (err) *err = "resampler configuration failed";
        impl_->error_kind = DecoderErrorKind::Runtime;
        return false;
    }
    impl_->cfg = cfg;
    impl_->timescale = ts;
    impl_->trim_origin_ticks = trim_origin_ticks;
    impl_->explicit_origin = origin_src_override >= 0.0;
    impl_->origin_src = impl_->explicit_origin
                            ? origin_src_override
                            : static_cast<double>(trim_origin_ticks) * static_cast<double>(cfg.sample_rate) /
                                  static_cast<double>(ts);
    impl_->presentation_frames = presentation_frames48;
    impl_->src.clear();
    impl_->src_base = 0;
    impl_->stream_next_src = -1;
    impl_->stream_first_src = -1;
    impl_->last_input_src = -1;
    impl_->last_input_dts = -1;
    impl_->have_next_out = false;
    impl_->next_out48 = 0;
    impl_->finished = false;
    impl_->error.clear();
    impl_->error_kind = DecoderErrorKind::None;
    impl_->configured = true;
    return true;
}

bool DecoderContext::configured() const { return impl_->configured; }
const AacConfig& DecoderContext::config() const { return impl_->cfg; }
const std::string& DecoderContext::error() const { return impl_->error; }
DecoderErrorKind DecoderContext::error_kind() const { return impl_->error_kind; }
bool DecoderContext::finished() const { return impl_->finished; }
uint64_t DecoderContext::instance_id() const { return impl_->instance_id; }

void DecoderContext::reset() {
    if (!impl_->configured) return;
    impl_->mf.reset_stream();
    impl_->src.clear();
    impl_->src_base = 0;
    impl_->stream_next_src = -1;
    impl_->stream_first_src = -1;
    impl_->last_input_src = -1;
    impl_->last_input_dts = -1;
    impl_->have_next_out = false;
    impl_->next_out48 = 0;
    impl_->finished = false;
    impl_->error.clear();
    impl_->error_kind = DecoderErrorKind::None;
}

void DecoderContext::set_origin_source_frames(int64_t source_frames) {
    if (!impl_->configured || source_frames < 0) return;
    if (impl_->stream_next_src >= 0) return;  // only before decoding starts or after reset()
    if (source_frames > 86400LL * static_cast<int64_t>(impl_->cfg.sample_rate)) return;
    impl_->origin_src = static_cast<double>(source_frames);
    impl_->explicit_origin = true;
    impl_->have_next_out = false;
    impl_->next_out48 = 0;
}

bool DecoderContext::decode_au(const uint8_t* data, uint32_t len, int64_t dts_ticks, int64_t duration_ticks,
                               uint32_t ts, int64_t source_frame_pos, std::vector<int16_t>& out,
                               int64_t* out_start48, bool* got) {
    if (out_start48) *out_start48 = 0;
    if (got) *got = false;
    if (!impl_->configured || !data || len == 0 || !out_start48 || !got || ts == 0) return false;
    if (impl_->finished) {
        impl_->error = "decode after finish";
        impl_->error_kind = DecoderErrorKind::Invalid;
        return false;
    }
    int64_t tick_src = -1;
    if (!aac_ticks_to_src_frames(dts_ticks, ts, impl_->cfg.sample_rate, &tick_src)) {
        impl_->error = "source frame overflow";
        impl_->error_kind = DecoderErrorKind::Invalid;
        return false;
    }
    int64_t au_src = source_frame_pos >= 0 ? source_frame_pos : tick_src;
    if (au_src < 0 || au_src > 86400LL * impl_->cfg.sample_rate || tick_src < 0 ||
        dts_ticks < 0 || dts_ticks > 86400LL * static_cast<int64_t>(ts) || duration_ticks <= 0 ||
        duration_ticks > 86400LL * static_cast<int64_t>(ts) ||
        dts_ticks > 86400LL * static_cast<int64_t>(ts) - duration_ticks) {
        impl_->error = "source frame out of range";
        impl_->error_kind = DecoderErrorKind::Invalid;
        return false;
    }
    // R9/R10: a known source position is an integral AU index on the stable LC grid; cumulative DTS and
    // duration must agree with that grid within the documented one-tick rounding allowance. Fallback
    // timestamp-derived positions are also checked against the AU end grid so an advertised duration
    // cannot cut the payload short or skip samples.
    {
        int64_t g_start = 0, g_end = 0;
        if (!grid_src_to_ticks(au_src, ts, impl_->cfg.sample_rate, &g_start) ||
            !grid_src_to_ticks(au_src + 1024, ts, impl_->cfg.sample_rate, &g_end)) {
            impl_->error = "source grid overflow";
            impl_->error_kind = DecoderErrorKind::Invalid;
            return false;
        }
        if (source_frame_pos >= 0 && (source_frame_pos % 1024) != 0) {
            impl_->error = "source position off AAC grid";
            impl_->error_kind = DecoderErrorKind::Invalid;
            return false;
        }
        const int64_t dstart = dts_ticks > g_start ? dts_ticks - g_start : g_start - dts_ticks;
        const int64_t dend = (dts_ticks + duration_ticks) > g_end ? (dts_ticks + duration_ticks) - g_end
                                                                   : g_end - (dts_ticks + duration_ticks);
        if (dts_ticks + duration_ticks < dts_ticks || dstart > 1 || dend > 1) {
            impl_->error = "source grid/timestamp mismatch";
            impl_->error_kind = DecoderErrorKind::Invalid;
            return false;
        }
    }
    if (impl_->last_input_src >= 0) {
        // Anchor the stream grid to cumulative decoded frame counts (H13). Exact AU ordinals must be
        // consecutive; when only (possibly coarse/rounded) timestamps are available, require them to be
        // increasing and consistent with the grid within one tick conversion quantum, then continue on the
        // anchored source grid rather than re-rounding each timestamp.
        const int64_t expected = impl_->last_input_src + 1024;
        if (source_frame_pos >= 0) {
            if (au_src != expected) {
                impl_->error = "source grid/timestamp discontinuity";
                impl_->error_kind = DecoderErrorKind::Invalid;
                return false;
            }
        } else {
            const int64_t quantum = static_cast<int64_t>(impl_->cfg.sample_rate) / static_cast<int64_t>(ts) + 2;
            const int64_t diff = tick_src > expected ? tick_src - expected : expected - tick_src;
            if (dts_ticks <= impl_->last_input_dts || diff > quantum) {
                impl_->error = "source grid/timestamp discontinuity";
                impl_->error_kind = DecoderErrorKind::Invalid;
                return false;
            }
            au_src = expected;
        }
    } else if (source_frame_pos < 0) {
        au_src = tick_src;
    }
    // H5: the physical-origin proof is owned exclusively by the demuxer (set_origin_source_frames()); a
    // decoder-reset pass must never re-infer/override the edit origin from whichever AU was submitted first
    // after a cold seek. Reset preserves only the explicit/demuxer-proven origin.
    if (impl_->stream_next_src < 0) {
        impl_->stream_next_src = au_src;
        impl_->stream_first_src = au_src;
    }
    impl_->last_input_src = au_src;
    impl_->last_input_dts = dts_ticks;
    std::vector<int16_t> decoded;
    if (!impl_->mf.send_au(data, len, dts_ticks, duration_ticks, ts, decoded)) {
        impl_->error = impl_->mf.err.empty() ? "MF decode failed" : impl_->mf.err;
        impl_->error_kind = impl_->mf.err_kind == DecoderErrorKind::None ? DecoderErrorKind::Runtime
                                                                         : impl_->mf.err_kind;
        return false;
    }
    impl_->append_source(decoded);
    if (!impl_->pump(false, out, out_start48, got)) return false;
    return true;
}

bool DecoderContext::finish(std::vector<int16_t>& out, int64_t* out_start48, bool* got) {
    if (out_start48) *out_start48 = 0;
    if (got) *got = false;
    if (!impl_->configured || !out_start48 || !got) return false;
    if (impl_->finished) return true;
    std::vector<int16_t> decoded;
    if (!impl_->mf.finish_stream(decoded)) {
        impl_->error = impl_->mf.err.empty() ? "MF drain failed" : impl_->mf.err;
        impl_->error_kind = impl_->mf.err_kind == DecoderErrorKind::None ? DecoderErrorKind::Runtime
                                                                         : impl_->mf.err_kind;
        return false;
    }
    impl_->append_source(decoded);
    if (impl_->stream_first_src >= 0 && impl_->last_input_src >= 0) {
        const int64_t expected_total = (impl_->last_input_src - impl_->stream_first_src) + 1024;
        const int64_t actual_total = impl_->stream_next_src - impl_->stream_first_src;
        if (actual_total != expected_total) {
            impl_->error = "decoded frame count/timestamp inconsistency";
            impl_->error_kind = DecoderErrorKind::Invalid;
            return false;
        }
    }
    if (!impl_->pump(true, out, out_start48, got)) return false;
    impl_->finished = true;
    return true;
}

}  // namespace xc

#else  // !_WIN32

namespace xc {

MtaThreadScope::MtaThreadScope() { ok_ = true; owner_ = false; }
MtaThreadScope::~MtaThreadScope() = default;
bool mta_thread_active() { return false; }
bool aac_probe_lc(int) { return false; }

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
void aac_test_set_factory_failure(bool) {}
void aac_test_set_com_failure(bool) {}
int aac_test_lease_count() { return 0; }
int aac_test_com_count() { return 0; }
int aac_test_mf_module_loaded() { return 0; }
int aac_test_active_transforms() { return 0; }
int aac_test_active_samples() { return 0; }
int aac_test_active_buffers() { return 0; }
int aac_test_context_creations() { return 0; }
void aac_test_set_negotiated_rate_delta(int) {}
bool aac_test_normalize_alignment(uint32_t, uint32_t* out_flags) {
    if (out_flags) *out_flags = 0;
    return false;
}
int aac_test_input_info_calls() { return 0; }
int aac_test_last_input_alignment() { return 0; }
void aac_test_set_fail_after_media_type(bool) {}
void aac_test_set_process_output_failure(int64_t) {}
void aac_test_set_process_input_failure(int64_t) {}
void aac_test_force_stream_change_once() {}
void aac_test_set_enum_output_failure(int64_t) {}
void aac_test_set_input_type_failure(int64_t) {}
void aac_test_set_output_type_failure(int64_t) {}
void aac_test_set_negotiated_attr_failure(int64_t) {}
int aac_test_stream_change_branch_count() { return 0; }
void aac_test_reset_hooks() {}
#endif

struct DecoderContext::Impl {
    AacConfig cfg;
    bool configured = false;
    std::string error = "MF AAC decoder unavailable";
    uint64_t instance_id = 0;
};

DecoderContext::DecoderContext() : impl_(new Impl()) {}
DecoderContext::~DecoderContext() = default;
bool DecoderContext::configure(const AacConfig&, int64_t, uint32_t, int64_t, std::string* err, double) {
    if (err) *err = "MF AAC decoder unavailable";
    return false;
}
bool DecoderContext::configured() const { return false; }
const AacConfig& DecoderContext::config() const { return impl_->cfg; }
const std::string& DecoderContext::error() const { return impl_->error; }
DecoderErrorKind DecoderContext::error_kind() const { return DecoderErrorKind::Runtime; }
bool DecoderContext::finished() const { return false; }
uint64_t DecoderContext::instance_id() const { return impl_->instance_id; }
void DecoderContext::reset() {}
void DecoderContext::set_origin_source_frames(int64_t) {}
bool DecoderContext::decode_au(const uint8_t*, uint32_t, int64_t, int64_t, uint32_t, int64_t, std::vector<int16_t>&,
                               int64_t* os, bool* got) {
    if (os) *os = 0;
    if (got) *got = false;
    return false;
}
bool DecoderContext::finish(std::vector<int16_t>&, int64_t* os, bool* got) {
    if (os) *os = 0;
    if (got) *got = false;
    return false;
}

}  // namespace xc

#endif
