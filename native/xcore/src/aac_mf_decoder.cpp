#include "aac_mf_decoder.h"

#include <algorithm>
#include <atomic>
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
std::atomic<int> g_com_active{0};

struct ComScope {
    bool ok = false;
    ComScope() {
        HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        if (SUCCEEDED(hr)) {
            ok = true;
            g_com_active.fetch_add(1, std::memory_order_acq_rel);
        }
    }
    ~ComScope() {
        if (ok) {
            g_com_active.fetch_sub(1, std::memory_order_acq_rel);
            CoUninitialize();
        }
    }
    ComScope(const ComScope&) = delete;
    ComScope& operator=(const ComScope&) = delete;
};

using FnStartup = HRESULT(WINAPI*)(ULONG, DWORD);
using FnShutdown = HRESULT(WINAPI*)();
using FnCreateMediaType = HRESULT(WINAPI*)(IMFMediaType**);
using FnCreateSample = HRESULT(WINAPI*)(IMFSample**);
using FnCreateMemoryBuffer = HRESULT(WINAPI*)(DWORD, IMFMediaBuffer**);

struct MfApi {
    HMODULE mod = nullptr;
    FnStartup startup = nullptr;
    FnShutdown shutdown = nullptr;
    FnCreateMediaType create_media_type = nullptr;
    FnCreateSample create_sample = nullptr;
    FnCreateMemoryBuffer create_buffer = nullptr;
    bool ok = false;
};

MfApi& mf_api() {
    static MfApi api;
    static std::once_flag once;
    std::call_once(once, [] {
        // No static mfplat/mf/mfreadwrite import: resolve runtime entry points from system32 only.
        HMODULE m = LoadLibraryExW(L"mfplat.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
        if (!m) return;
        api.mod = m;
        api.startup = reinterpret_cast<FnStartup>(reinterpret_cast<void*>(GetProcAddress(m, "MFStartup")));
        api.shutdown = reinterpret_cast<FnShutdown>(reinterpret_cast<void*>(GetProcAddress(m, "MFShutdown")));
        api.create_media_type = reinterpret_cast<FnCreateMediaType>(
            reinterpret_cast<void*>(GetProcAddress(m, "MFCreateMediaType")));
        api.create_sample =
            reinterpret_cast<FnCreateSample>(reinterpret_cast<void*>(GetProcAddress(m, "MFCreateSample")));
        api.create_buffer = reinterpret_cast<FnCreateMemoryBuffer>(
            reinterpret_cast<void*>(GetProcAddress(m, "MFCreateMemoryBuffer")));
        api.ok = api.startup && api.shutdown && api.create_media_type && api.create_sample && api.create_buffer;
    });
    return api;
}

std::mutex g_mf_mu;
int g_mf_refs = 0;
bool g_mf_started = false;

bool acquire_mf() {
    MfApi& api = mf_api();
    if (!api.ok) return false;
    std::lock_guard<std::mutex> lk(g_mf_mu);
    if (g_mf_refs == 0) {
        HRESULT hr = api.startup(MF_VERSION, MFSTARTUP_LITE);
        if (FAILED(hr)) return false;
        g_mf_started = true;
    }
    ++g_mf_refs;
    return true;
}

void release_mf() {
    std::lock_guard<std::mutex> lk(g_mf_mu);
    if (g_mf_refs <= 0) return;
    if (--g_mf_refs == 0 && g_mf_started) {
        MfApi& api = mf_api();
        if (api.ok && api.shutdown) api.shutdown();
        g_mf_started = false;
    }
}

bool ticks_to_100ns(int64_t ticks, uint32_t timescale, LONGLONG* out) {
    if (!out || timescale == 0 || ticks < 0) return false;
    const int64_t q = ticks / timescale;
    const int64_t r = ticks % timescale;
    if (q > INT64_MAX / 10000000LL) return false;
    const int64_t qh = q * 10000000LL;
    const int64_t rh_num = r * 10000000LL;  // r < 2^32, *1e7 < 4.3e16 fits int64
    const int64_t add = (rh_num + static_cast<int64_t>(timescale) / 2) / static_cast<int64_t>(timescale);
    if (qh > INT64_MAX - add) return false;
    *out = static_cast<LONGLONG>(qh + add);
    return true;
}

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
    put(2, 5);                                      // AAC-LC
    put(static_cast<uint32_t>(sfi), 4);
    put(static_cast<uint32_t>(channels), 4);
    put(0, 1); put(0, 1); put(0, 1);               // GASpecificConfig: frameLength 1024, no core, no ext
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
    put(1, 3);    // ID_CPE
    put(0, 4);    // element_instance_tag
    put(0, 1);    // common_window
    for (int ch = 0; ch < 2; ++ch) {
        put(100, 8);  // global_gain
        put(0, 1);    // ics_reserved_bit
        put(0, 2);    // window_sequence ONLY_LONG
        put(0, 1);    // window_shape
        put(0, 6);    // max_sfb = 0 (all zero spectral data)
        put(0, 1);    // predictor_data_present
        put(0, 1);    // pulse_data_present
        put(0, 1);    // tns_data_present
        put(0, 1);    // gain_control_data_present
    }
    put(7, 3);    // ID_END
    if (n > 0) bytes.push_back(static_cast<uint8_t>(cur << (8 - n)));
    return bytes;
}

// Low-level MFT session. Owned by DecoderContext (or a probe thread).
struct MfState {
    ComScope com;  // declared first: destroyed last, after MFT release and MFShutdown lease release
    IMFTransform* mft = nullptr;
    bool lease = false;
    bool streaming = false;
    bool out_float = false;
    int out_rate = 0;
    int out_channels = 0;
    AacConfig cfg;
    bool have_cfg = false;
    std::string err;

    ~MfState() { cleanup(); }

    void cleanup() {
        if (mft) {
            mft->Release();
            mft = nullptr;
        }
        streaming = false;
        out_float = false;
        out_rate = 0;
        out_channels = 0;
        if (lease) {
            release_mf();
            lease = false;
        }
    }

    void reset_stream() {
        if (mft) {
            mft->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
            mft->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
            mft->Release();
            mft = nullptr;
        }
        streaming = false;
        out_float = false;
        out_rate = 0;
        out_channels = 0;
    }

    bool configure(const AacConfig& c, std::string* e) {
        if (c.sample_rate < 8000 || c.sample_rate > 48000 || (c.channels != 1 && c.channels != 2) ||
            c.asc_len < 2 || c.asc_len > 256) {
            if (e) *e = "invalid AAC config";
            return false;
        }
        reset_stream();
        cfg = c;
        have_cfg = true;
        return true;
    }

    bool build_input_type(IMFMediaType** out_mt) {
        MfApi& api = mf_api();
        IMFMediaType* mt = nullptr;
        HRESULT hr = api.create_media_type(&mt);
        if (FAILED(hr) || !mt) return false;
        auto fail = [&]() {
            mt->Release();
            return false;
        };
        if (FAILED(mt->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio))) return fail();
        if (FAILED(mt->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_AAC))) return fail();
        if (FAILED(mt->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, static_cast<UINT32>(cfg.sample_rate)))) return fail();
        if (FAILED(mt->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, static_cast<UINT32>(cfg.channels)))) return fail();
        if (FAILED(mt->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 16))) return fail();
        if (FAILED(mt->SetUINT32(MF_MT_AAC_PAYLOAD_TYPE, 0))) return fail();  // raw payload
        if (FAILED(mt->SetUINT32(MF_MT_AAC_AUDIO_PROFILE_LEVEL_INDICATION, 0x29))) return fail();
        // HEAACWAVEINFO bytes following WAVEFORMATEX, followed by the full ASC.
        uint8_t ud[12 + 256] = {0};
        ud[0] = 0; ud[1] = 0;          // wPayloadType = 0 (raw)
        ud[2] = 0x29; ud[3] = 0;       // wAudioProfileLevelIndication = LC
        ud[4] = 0; ud[5] = 0;          // wStructType
        ud[6] = 0; ud[7] = 0;          // wReserved1
        ud[8] = ud[9] = ud[10] = ud[11] = 0;  // dwReserved2
        std::memcpy(ud + 12, cfg.asc, cfg.asc_len);
        if (FAILED(mt->SetBlob(MF_MT_USER_DATA, ud, static_cast<UINT32>(12 + cfg.asc_len)))) return fail();
        *out_mt = mt;
        return true;
    }

    bool select_output_type() {
        auto pick = [&](bool want_pcm16) -> IMFMediaType* {
            for (DWORD i = 0;; ++i) {
                IMFMediaType* mt = nullptr;
                HRESULT hr = mft->GetOutputAvailableType(0, i, &mt);
                if (FAILED(hr) || !mt) break;
                GUID sub{};
                UINT32 bits = 0, rate = 0, ch = 0;
                mt->GetGUID(MF_MT_SUBTYPE, &sub);
                mt->GetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, &bits);
                mt->GetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, &rate);
                mt->GetUINT32(MF_MT_AUDIO_NUM_CHANNELS, &ch);
                const bool match = want_pcm16 ? (IsEqualGUID(sub, MFAudioFormat_PCM) && bits == 16)
                                              : (IsEqualGUID(sub, MFAudioFormat_Float) && bits == 32);
                if (match && rate == static_cast<UINT32>(cfg.sample_rate) &&
                    ch == static_cast<UINT32>(cfg.channels)) {
                    return mt;
                }
                mt->Release();
            }
            return nullptr;
        };
        IMFMediaType* chosen = pick(true);
        if (!chosen) chosen = pick(false);
        if (!chosen) return false;
        HRESULT hr = mft->SetOutputType(0, chosen, 0);
        chosen->Release();
        if (FAILED(hr)) return false;
        IMFMediaType* cur = nullptr;
        if (FAILED(mft->GetOutputCurrentType(0, &cur)) || !cur) return false;
        GUID sub{};
        UINT32 bits = 0, rate = 0, ch = 0;
        cur->GetGUID(MF_MT_SUBTYPE, &sub);
        cur->GetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, &bits);
        cur->GetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, &rate);
        cur->GetUINT32(MF_MT_AUDIO_NUM_CHANNELS, &ch);
        cur->Release();
        if (IsEqualGUID(sub, MFAudioFormat_PCM) && bits == 16) {
            out_float = false;
        } else if (IsEqualGUID(sub, MFAudioFormat_Float) && bits == 32) {
            out_float = true;
        } else {
            return false;
        }
        if (rate != static_cast<UINT32>(cfg.sample_rate) || ch != static_cast<UINT32>(cfg.channels)) {
            // A stream change that invalidates the established timeline fails this representation.
            return false;
        }
        out_rate = static_cast<int>(rate);
        out_channels = static_cast<int>(ch);
        return true;
    }

    void fail_stream() {
        reset_stream();
        if (lease) {
            release_mf();
            lease = false;
        }
    }

    bool ensure_stream() {
        if (mft) return true;
        if (!have_cfg) { err = "not configured"; return false; }
        if (!lease) {
            if (!acquire_mf()) { err = "MFStartup unavailable"; return false; }
            lease = true;
        }
        if (!com.ok) { err = "COM unavailable"; fail_stream(); return false; }
        if (g_fail_factory.load(std::memory_order_acquire)) { err = "MF factory failure"; fail_stream(); return false; }
        IMFTransform* t = nullptr;
        HRESULT hr = CoCreateInstance(CLSID_CMSAACDecMFT, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&t));
        if (FAILED(hr) || !t) {
            err = "CoCreateInstance AAC decoder failed";
            fail_stream();
            return false;
        }
        mft = t;
        IMFMediaType* in_mt = nullptr;
        if (!build_input_type(&in_mt)) {
            err = "MFCreateMediaType AAC input failed";
            fail_stream();
            return false;
        }
        hr = mft->SetInputType(0, in_mt, 0);
        in_mt->Release();
        if (FAILED(hr)) {
            err = "SetInputType AAC failed";
            fail_stream();
            return false;
        }
        if (!select_output_type()) {
            err = "no PCM output type";
            fail_stream();
            return false;
        }
        hr = mft->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
        if (SUCCEEDED(hr)) hr = mft->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
        if (FAILED(hr)) {
            err = "MF streaming messages failed";
            fail_stream();
            return false;
        }
        streaming = true;
        return true;
    }

    bool append_sample(IMFSample* sample, std::vector<int16_t>& dst) {
        if (!sample) return true;
        IMFMediaBuffer* buf = nullptr;
        if (FAILED(sample->ConvertToContiguousBuffer(&buf)) || !buf) return false;
        BYTE* data = nullptr;
        DWORD max_len = 0, cur_len = 0;
        if (FAILED(buf->Lock(&data, &max_len, &cur_len))) {
            buf->Release();
            return false;
        }
        bool ok = true;
        if (cur_len > 0) {
            if (out_channels != 1 && out_channels != 2) {
                ok = false;
            } else if (out_float) {
                const size_t frames = cur_len / (static_cast<size_t>(out_channels) * sizeof(float));
                pcm_float_to_s16_stereo(reinterpret_cast<const float*>(data), out_channels, frames, dst);
            } else {
                const size_t frames = cur_len / (static_cast<size_t>(out_channels) * sizeof(int16_t));
                pcm_s16_to_stereo(reinterpret_cast<const int16_t*>(data), out_channels, frames, dst);
            }
        }
        buf->Unlock();
        buf->Release();
        return ok;
    }

    bool pull_output(std::vector<int16_t>& dst) {
        MfApi& api = mf_api();
        for (int guard = 0; guard < 100000; ++guard) {
            MFT_OUTPUT_STREAM_INFO si{};
            if (FAILED(mft->GetOutputStreamInfo(0, &si))) {
                err = "GetOutputStreamInfo failed";
                return false;
            }
            MFT_OUTPUT_DATA_BUFFER ob{};
            ob.dwStreamID = 0;
            IMFSample* provided = nullptr;
            if (!(si.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES)) {
                if (FAILED(api.create_sample(&provided)) || !provided) {
                    err = "MFCreateSample failed";
                    return false;
                }
                IMFMediaBuffer* mb = nullptr;
                DWORD cap = si.cbSize ? si.cbSize : 65536;
                if (FAILED(api.create_buffer(cap, &mb)) || !mb) {
                    provided->Release();
                    err = "MFCreateMemoryBuffer failed";
                    return false;
                }
                HRESULT ahr = provided->AddBuffer(mb);
                mb->Release();
                if (FAILED(ahr)) {
                    provided->Release();
                    err = "AddBuffer failed";
                    return false;
                }
                ob.pSample = provided;
            }
            DWORD status = 0;
            HRESULT hr = mft->ProcessOutput(0, 1, &ob, &status);
            if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) {
                if (ob.pSample) ob.pSample->Release();
                if (ob.pEvents) ob.pEvents->Release();
                return true;
            }
            if (hr == MF_E_TRANSFORM_STREAM_CHANGE) {
                if (ob.pSample) ob.pSample->Release();
                if (ob.pEvents) ob.pEvents->Release();
                if (!select_output_type()) {
                    err = "stream change rejected";
                    return false;
                }
                continue;
            }
            if (FAILED(hr)) {
                if (ob.pSample) ob.pSample->Release();
                if (ob.pEvents) ob.pEvents->Release();
                err = "ProcessOutput failed";
                return false;
            }
            // Event collections (MF_EVENT_FLAG_*) and samples are released every time.
            const bool ok = append_sample(ob.pSample, dst);
            if (ob.pSample) ob.pSample->Release();
            if (ob.pEvents) ob.pEvents->Release();
            if (!ok) {
                err = "PCM conversion failed";
                return false;
            }
        }
        err = "ProcessOutput loop bound";
        return false;
    }

    bool send_au(const uint8_t* data, uint32_t len, int64_t dts_ticks, int64_t duration_ticks, uint32_t timescale,
                 std::vector<int16_t>& out) {
        if (!ensure_stream()) return false;
        if (!data || len == 0) {
            err = "empty AU";
            return false;
        }
        MfApi& api = mf_api();
        LONGLONG ts = 0, dur = 0;
        if (!ticks_to_100ns(dts_ticks, timescale, &ts)) {
            err = "timestamp overflow";
            return false;
        }
        bool have_dur = ticks_to_100ns(duration_ticks, timescale, &dur);
        for (int attempt = 0; attempt < 8; ++attempt) {
            IMFSample* sample = nullptr;
            if (FAILED(api.create_sample(&sample)) || !sample) {
                err = "MFCreateSample failed";
                return false;
            }
            IMFMediaBuffer* mb = nullptr;
            if (FAILED(api.create_buffer(len, &mb)) || !mb) {
                sample->Release();
                err = "MFCreateMemoryBuffer failed";
                return false;
            }
            BYTE* dst = nullptr;
            DWORD cap = 0, cur = 0;
            if (FAILED(mb->Lock(&dst, &cap, &cur)) || cap < len) {
                mb->Release();
                sample->Release();
                err = "buffer lock failed";
                return false;
            }
            std::memcpy(dst, data, len);
            mb->Unlock();
            mb->SetCurrentLength(len);
            HRESULT hr = sample->AddBuffer(mb);
            mb->Release();
            if (FAILED(hr)) {
                sample->Release();
                err = "AddBuffer failed";
                return false;
            }
            sample->SetSampleTime(ts);
            if (have_dur) sample->SetSampleDuration(dur);
            sample->SetUINT32(MFSampleExtension_CleanPoint, 1);
            hr = mft->ProcessInput(0, sample, 0);
            sample->Release();
            if (hr == MF_E_NOTACCEPTING) {
                // Retry the same AU after draining the buffered output.
                if (!pull_output(out)) return false;
                continue;
            }
            if (FAILED(hr)) {
                err = "ProcessInput failed";
                return false;
            }
            return pull_output(out);
        }
        err = "ProcessInput NOTACCEPTING bounded";
        return false;
    }

    bool finish_stream(std::vector<int16_t>& out) {
        if (!mft) return true;
        HRESULT hr = mft->ProcessMessage(MFT_MESSAGE_COMMAND_DRAIN, 0);
        if (FAILED(hr)) { err = "DRAIN failed"; return false; }
        if (!pull_output(out)) return false;
        hr = mft->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
        if (FAILED(hr)) { err = "END_OF_STREAM failed"; return false; }
        if (!pull_output(out)) return false;
        mft->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
        mft->Release();
        mft = nullptr;
        streaming = false;
        return true;
    }
};

}  // namespace

bool aac_probe_lc(int rate) {
    if (rate != 48000 && rate != 44100) return false;
    std::vector<uint8_t> asc = make_lc_asc(rate, 2);
    if (asc.size() < 2) return false;
    std::atomic<bool> ok{false};
    try {
        std::thread th([&] {
            ComScope com;
            if (!com.ok) return;
            MfState mf;
            std::string e;
            AacConfig cfg;
            cfg.sample_rate = rate;
            cfg.channels = 2;
            std::memcpy(cfg.asc, asc.data(), asc.size());
            cfg.asc_len = static_cast<uint32_t>(asc.size());
            if (!mf.configure(cfg, &e)) return;
            const std::vector<uint8_t> au = silent_lc_stereo_au();
            if (au.empty()) return;
            int64_t total_frames = 0;
            std::vector<int16_t> chunk;
            int64_t dts = 0;
            for (int i = 0; i < 6; ++i) {
                chunk.clear();
                if (!mf.send_au(au.data(), static_cast<uint32_t>(au.size()), dts, 1024, static_cast<uint32_t>(rate),
                                chunk)) {
                    return;
                }
                total_frames += static_cast<int64_t>(chunk.size() / 2);
                dts += 1024;
            }
            chunk.clear();
            if (!mf.finish_stream(chunk)) return;
            total_frames += static_cast<int64_t>(chunk.size() / 2);
            ok.store(total_frames >= 1024, std::memory_order_release);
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
int aac_test_lease_count() {
    std::lock_guard<std::mutex> lk(g_mf_mu);
    return g_mf_refs;
}
int aac_test_com_count() { return g_com_active.load(std::memory_order_acquire); }
#endif

struct DecoderContext::Impl {
    AacConfig cfg;
    bool configured = false;
    uint32_t timescale = 0;
    double origin_src = 0.0;
    int64_t presentation_frames = 0;
    MfState mf;
    AbsolutePcmResampler resampler;
    std::vector<int16_t> src;  // stereo s16 at input rate
    int64_t src_base = 0;      // absolute source frame index of src[0]
    int64_t stream_next_src = -1;  // absolute source frame index for the next decoded MFT output frame
    bool have_next_out = false;
    int64_t next_out48 = 0;
    bool finished = false;
    std::string error;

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
            const int64_t avail = pcm_available_frames48(end_abs, origin_src, rate);
            if (max_out <= 0 || avail < max_out) max_out = avail;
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
        // Drop source history no longer needed by future output frames (keep a safety tail).
        if (frames > 16384) {
            const double u_next =
                origin_src + static_cast<double>(next_out48) * static_cast<double>(rate) / 48000.0;
            int64_t need_min = static_cast<int64_t>(std::floor(u_next)) - AbsolutePcmResampler::kHalfTaps - 2;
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

DecoderContext::DecoderContext() : impl_(new Impl()) {}
DecoderContext::~DecoderContext() = default;

bool DecoderContext::configure(const AacConfig& cfg, int64_t trim_origin_ticks, uint32_t ts,
                               int64_t presentation_frames48, std::string* err) {
    if (cfg.sample_rate < 8000 || cfg.sample_rate > 48000 || (cfg.channels != 1 && cfg.channels != 2) ||
        cfg.asc_len < 2 || cfg.asc_len > 256 || ts == 0 || trim_origin_ticks < 0 || presentation_frames48 < 0) {
        if (err) *err = "invalid AAC decoder configuration";
        return false;
    }
    std::string e;
    if (!impl_->mf.configure(cfg, &e)) {
        if (err) *err = e;
        return false;
    }
    if (!impl_->resampler.configure(cfg.sample_rate)) {
        if (err) *err = "resampler configuration failed";
        return false;
    }
    impl_->cfg = cfg;
    impl_->timescale = ts;
    impl_->origin_src = static_cast<double>(trim_origin_ticks) * static_cast<double>(cfg.sample_rate) /
                        static_cast<double>(ts);
    impl_->presentation_frames = presentation_frames48;
    impl_->src.clear();
    impl_->src_base = 0;
    impl_->stream_next_src = -1;
    impl_->have_next_out = false;
    impl_->next_out48 = 0;
    impl_->finished = false;
    impl_->error.clear();
    impl_->configured = true;
    return true;
}

bool DecoderContext::configured() const { return impl_->configured; }
const AacConfig& DecoderContext::config() const { return impl_->cfg; }
const std::string& DecoderContext::error() const { return impl_->error; }
bool DecoderContext::finished() const { return impl_->finished; }

void DecoderContext::reset() {
    if (!impl_->configured) return;
    impl_->mf.reset_stream();
    impl_->src.clear();
    impl_->src_base = 0;
    impl_->stream_next_src = -1;
    impl_->have_next_out = false;
    impl_->next_out48 = 0;
    impl_->finished = false;
    impl_->error.clear();
}

bool DecoderContext::decode_au(const uint8_t* data, uint32_t len, int64_t dts_ticks, int64_t duration_ticks,
                               uint32_t ts, std::vector<int16_t>& out, int64_t* out_start48, bool* got) {
    if (out_start48) *out_start48 = 0;
    if (got) *got = false;
    if (!impl_->configured || !data || len == 0 || !out_start48 || !got) return false;
    if (impl_->finished) {
        impl_->error = "decode after finish";
        return false;
    }
    int64_t au_src = 0;
    if (!aac_ticks_to_src_frames(dts_ticks, ts, impl_->cfg.sample_rate, &au_src)) {
        impl_->error = "source frame overflow";
        return false;
    }
    if (impl_->stream_next_src < 0) impl_->stream_next_src = au_src;
    std::vector<int16_t> decoded;
    if (!impl_->mf.send_au(data, len, dts_ticks, duration_ticks, ts, decoded)) {
        impl_->error = impl_->mf.err.empty() ? "MF decode failed" : impl_->mf.err;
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
        return false;
    }
    impl_->append_source(decoded);
    if (!impl_->pump(true, out, out_start48, got)) return false;
    impl_->finished = true;
    return true;
}

}  // namespace xc

#else  // !_WIN32

namespace xc {

bool aac_probe_lc(int) { return false; }

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
void aac_test_set_factory_failure(bool) {}
int aac_test_lease_count() { return 0; }
int aac_test_com_count() { return 0; }
#endif

struct DecoderContext::Impl {
    AacConfig cfg;
    bool configured = false;
    std::string error = "MF AAC decoder unavailable";
};

DecoderContext::DecoderContext() : impl_(new Impl()) {}
DecoderContext::~DecoderContext() = default;
bool DecoderContext::configure(const AacConfig&, int64_t, uint32_t, int64_t, std::string* err) {
    if (err) *err = "MF AAC decoder unavailable";
    return false;
}
bool DecoderContext::configured() const { return false; }
const AacConfig& DecoderContext::config() const { return impl_->cfg; }
const std::string& DecoderContext::error() const { return impl_->error; }
bool DecoderContext::finished() const { return false; }
void DecoderContext::reset() {}
bool DecoderContext::decode_au(const uint8_t*, uint32_t, int64_t, int64_t, uint32_t, std::vector<int16_t>&,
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
