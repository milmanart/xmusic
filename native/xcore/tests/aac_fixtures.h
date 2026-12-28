// Test-only AAC fixtures: in-tree silent LC access units and the Windows encoder MFT fixture factory.
// The encoder MFT is used only by the test executable; production probes use in-tree silent LC AUs.
// mfplat entry points are loaded dynamically so no test binary imports mfplat/mf/mfreadwrite statically.
#pragma once

#include <algorithm>
#include <atomic>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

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
#endif

namespace testmedia {

struct BitWriter {
    std::vector<uint8_t> bytes;
    uint8_t cur = 0;
    int nbits = 0;
    void put(uint32_t v, int bits) {
        for (int i = bits - 1; i >= 0; --i) {
            cur = static_cast<uint8_t>((cur << 1) | ((v >> i) & 1u));
            if (++nbits == 8) {
                bytes.push_back(cur);
                cur = 0;
                nbits = 0;
            }
        }
    }
    std::vector<uint8_t> finish() {
        if (nbits > 0) {
            bytes.push_back(static_cast<uint8_t>(cur << (8 - nbits)));
            cur = 0;
            nbits = 0;
        }
        return bytes;
    }
};

inline std::vector<uint8_t> silent_lc_mono_au() {
    BitWriter w;
    w.put(0, 3);    // SCE
    w.put(0, 4);    // tag
    w.put(100, 8);  // global_gain
    w.put(0, 1);    // ics_reserved
    w.put(0, 2);    // ONLY_LONG
    w.put(0, 1);    // window_shape
    w.put(0, 6);    // max_sfb = 0
    w.put(0, 1);    // predictor
    w.put(0, 1);    // pulse
    w.put(0, 1);    // tns
    w.put(0, 1);    // gain_control
    w.put(7, 3);    // END
    return w.finish();
}

inline std::vector<uint8_t> silent_lc_stereo_au() {
    BitWriter w;
    w.put(1, 3);  // CPE
    w.put(0, 4);  // tag
    w.put(0, 1);  // common_window
    for (int ch = 0; ch < 2; ++ch) {
        w.put(100, 8);
        w.put(0, 1); w.put(0, 2); w.put(0, 1);
        w.put(0, 6); w.put(0, 1);
        w.put(0, 1); w.put(0, 1); w.put(0, 1);
    }
    w.put(7, 3);
    return w.finish();
}

inline std::vector<uint8_t> lc_asc(int rate, int channels) {
    static const int rates[13] = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
                                  16000, 12000, 11025, 8000, 7350};
    int sfi = -1;
    for (int i = 0; i < 13; ++i) {
        if (rates[i] == rate) { sfi = i; break; }
    }
    if (sfi < 0 || (channels != 1 && channels != 2)) return {};
    BitWriter w;
    w.put(2, 5);
    w.put(static_cast<uint32_t>(sfi), 4);
    w.put(static_cast<uint32_t>(channels), 4);
    w.put(0, 1); w.put(0, 1); w.put(0, 1);
    return w.finish();
}

struct AacFixture {
    int rate = 0;
    int channels = 0;
    std::vector<std::vector<uint8_t>> aus;
    std::vector<uint8_t> asc;
    int64_t presentation_frames = 0;  // desired presented frames at `rate`
    int64_t trim_delay_ticks = 0;     // media_time / iTunSMPB delay in media ticks (timescale == rate)
    int64_t total_decode_frames = 0;  // aus.size() * 1024
    bool from_encoder = false;
};

inline AacFixture synthetic_fixture(int rate, int channels, int aus_count = 24) {
    AacFixture f;
    f.rate = rate;
    f.channels = channels;
    f.asc = lc_asc(rate, channels);
    const std::vector<uint8_t> au = channels == 2 ? silent_lc_stereo_au() : silent_lc_mono_au();
    for (int i = 0; i < aus_count; ++i) f.aus.push_back(au);
    f.total_decode_frames = static_cast<int64_t>(aus_count) * 1024;
    f.trim_delay_ticks = 0;
    f.presentation_frames = f.total_decode_frames - 500;  // partial final block
    f.from_encoder = false;
    return f;
}

#if defined(_WIN32)

namespace detail {

using FnStartup = HRESULT(WINAPI*)(ULONG, DWORD);
using FnShutdown = HRESULT(WINAPI*)();
using FnCreateMediaType = HRESULT(WINAPI*)(IMFMediaType**);
using FnCreateSample = HRESULT(WINAPI*)(IMFSample**);
using FnCreateMemoryBuffer = HRESULT(WINAPI*)(DWORD, IMFMediaBuffer**);

struct TestMf {
    HMODULE mod = nullptr;
    FnStartup startup = nullptr;
    FnShutdown shutdown = nullptr;
    FnCreateMediaType create_media_type = nullptr;
    FnCreateSample create_sample = nullptr;
    FnCreateMemoryBuffer create_buffer = nullptr;
    bool ok = false;
    TestMf() {
        mod = LoadLibraryExW(L"mfplat.dll", nullptr, LOAD_LIBRARY_SEARCH_SYSTEM32);
        if (!mod) return;
        startup = reinterpret_cast<FnStartup>(reinterpret_cast<void*>(GetProcAddress(mod, "MFStartup")));
        shutdown = reinterpret_cast<FnShutdown>(reinterpret_cast<void*>(GetProcAddress(mod, "MFShutdown")));
        create_media_type = reinterpret_cast<FnCreateMediaType>(
            reinterpret_cast<void*>(GetProcAddress(mod, "MFCreateMediaType")));
        create_sample =
            reinterpret_cast<FnCreateSample>(reinterpret_cast<void*>(GetProcAddress(mod, "MFCreateSample")));
        create_buffer = reinterpret_cast<FnCreateMemoryBuffer>(
            reinterpret_cast<void*>(GetProcAddress(mod, "MFCreateMemoryBuffer")));
        ok = startup && shutdown && create_media_type && create_sample && create_buffer;
    }
};

inline TestMf& test_mf() {
    static TestMf mf;
    return mf;
}

struct TestCom {
    bool ok = false;
    TestCom() {
        HRESULT hr = CoInitializeEx(nullptr, COINIT_MULTITHREADED);
        ok = SUCCEEDED(hr);
    }
    ~TestCom() {
        if (ok) CoUninitialize();
    }
};

struct TestMfLease {
    bool active = false;
    TestMfLease() {
        TestMf& mf = test_mf();
        if (mf.ok && SUCCEEDED(mf.startup(MF_VERSION, MFSTARTUP_LITE))) active = true;
    }
    ~TestMfLease() {
        if (active) test_mf().shutdown();
    }
};

}  // namespace detail

inline bool encode_aac_with_encoder(int rate, int channels, const std::vector<int16_t>& pcm, int frames,
                                    std::vector<std::vector<uint8_t>>& aus, std::vector<uint8_t>& asc) {
    detail::TestMf& mf = detail::test_mf();
    if (!mf.ok) return false;
    detail::TestCom com;
    if (!com.ok) return false;
    detail::TestMfLease lease;
    if (!lease.active) return false;
    IMFTransform* enc = nullptr;
    if (FAILED(CoCreateInstance(CLSID_AACMFTEncoder, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&enc))) || !enc) {
        return false;
    }
    bool ok = false;
    IMFMediaType* in = nullptr;
    IMFMediaType* out = nullptr;
    auto cleanup = [&]() {
        if (enc) { enc->Release(); enc = nullptr; }
        if (in) { in->Release(); in = nullptr; }
        if (out) { out->Release(); out = nullptr; }
    };
    do {
        if (FAILED(mf.create_media_type(&in)) || !in) break;
        in->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio);
        in->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_PCM);
        in->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 16);
        in->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, static_cast<UINT32>(rate));
        in->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, static_cast<UINT32>(channels));
        in->SetUINT32(MF_MT_AUDIO_BLOCK_ALIGNMENT, static_cast<UINT32>(channels * 2));
        in->SetUINT32(MF_MT_AUDIO_AVG_BYTES_PER_SECOND, static_cast<UINT32>(rate * channels * 2));
        if (FAILED(enc->SetInputType(0, in, 0))) break;
        if (FAILED(mf.create_media_type(&out)) || !out) break;
        out->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio);
        out->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_AAC);
        out->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, static_cast<UINT32>(rate));
        out->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, static_cast<UINT32>(channels));
        out->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 16);
        out->SetUINT32(MF_MT_AAC_PAYLOAD_TYPE, 0);
        out->SetUINT32(MF_MT_AUDIO_AVG_BYTES_PER_SECOND, 16000);
        if (FAILED(enc->SetOutputType(0, out, 0))) break;
        IMFMediaType* got = nullptr;
        if (FAILED(enc->GetOutputCurrentType(0, &got)) || !got) break;
        UINT32 sz = 0;
        got->GetBlobSize(MF_MT_USER_DATA, &sz);
        std::vector<uint8_t> ud(sz);
        if (sz > 0) got->GetBlob(MF_MT_USER_DATA, ud.data(), sz, &sz);
        got->Release();
        // AAC encoder user data: 12-byte MF prefix followed by the full AudioSpecificConfig.
        if (ud.size() < 14 || ud.size() > 12 + 256) break;
        asc.assign(ud.begin() + 12, ud.begin() + static_cast<ptrdiff_t>(sz));
        if (asc.size() < 2 || asc.size() > 256) break;
        if ((asc[0] >> 3) != 2) break;  // must advertise AAC-LC object type 2 (not silent fallback)
        MFT_OUTPUT_STREAM_INFO esi{};
        if (FAILED(enc->GetOutputStreamInfo(0, &esi))) break;
        enc->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
        enc->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
        auto pull = [&]() -> bool {
            for (int guard = 0; guard < 100000; ++guard) {
                MFT_OUTPUT_DATA_BUFFER ob{};
                IMFSample* s = nullptr;
                if (!(esi.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES)) {
                    if (FAILED(mf.create_sample(&s)) || !s) return false;
                    IMFMediaBuffer* mb = nullptr;
                    if (FAILED(mf.create_buffer(esi.cbSize ? esi.cbSize : 65536, &mb)) || !mb) {
                        s->Release();
                        return false;
                    }
                    s->AddBuffer(mb);
                    mb->Release();
                    ob.pSample = s;
                }
                DWORD status = 0;
                HRESULT hr = enc->ProcessOutput(0, 1, &ob, &status);
                if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) {
                    if (ob.pSample) ob.pSample->Release();
                    if (ob.pEvents) ob.pEvents->Release();
                    return true;
                }
                if (FAILED(hr)) {
                    if (ob.pSample) ob.pSample->Release();
                    if (ob.pEvents) ob.pEvents->Release();
                    return false;
                }
                IMFMediaBuffer* buf = nullptr;
                if (SUCCEEDED(ob.pSample->ConvertToContiguousBuffer(&buf)) && buf) {
                    BYTE* d = nullptr;
                    DWORD maxl = 0, cur = 0;
                    if (SUCCEEDED(buf->Lock(&d, &maxl, &cur))) {
                        aus.emplace_back(d, d + cur);
                        buf->Unlock();
                    }
                    buf->Release();
                }
                if (ob.pSample) ob.pSample->Release();
                if (ob.pEvents) ob.pEvents->Release();
            }
            return false;
        };
        int pos = 0;
        bool feed_ok = true;
        while (pos < frames) {
            const int n = std::min(1024, frames - pos);
            IMFSample* s = nullptr;
            if (FAILED(mf.create_sample(&s)) || !s) { feed_ok = false; break; }
            IMFMediaBuffer* mb = nullptr;
            if (FAILED(mf.create_buffer(static_cast<DWORD>(n * channels * 2), &mb)) || !mb) {
                s->Release();
                feed_ok = false;
                break;
            }
            BYTE* d = nullptr;
            DWORD maxl = 0, cur = 0;
            if (FAILED(mb->Lock(&d, &maxl, &cur))) {
                mb->Release();
                s->Release();
                feed_ok = false;
                break;
            }
            std::memcpy(d, pcm.data() + static_cast<size_t>(pos) * channels,
                        static_cast<size_t>(n) * channels * 2);
            mb->Unlock();
            mb->SetCurrentLength(static_cast<DWORD>(n * channels * 2));
            s->AddBuffer(mb);
            mb->Release();
            s->SetSampleTime(static_cast<LONGLONG>(pos) * 10000000LL / rate);
            s->SetSampleDuration(static_cast<LONGLONG>(n) * 10000000LL / rate);
            HRESULT hr = enc->ProcessInput(0, s, 0);
            s->Release();
            if (FAILED(hr)) { feed_ok = false; break; }
            pos += n;
            if (!pull()) { feed_ok = false; break; }
        }
        if (!feed_ok) break;
        enc->ProcessMessage(MFT_MESSAGE_COMMAND_DRAIN, 0);
        if (!pull()) break;
        enc->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
        enc->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
        ok = !aus.empty();
    } while (false);
    cleanup();
    return ok;
}

// Real encoder fixture for the required four (rate, channels) pairs. Returns false (never substitutes
// synthetic silence) when the Windows encoder MFT or its ASC output is unavailable.
inline bool try_encoded_fixture(int rate, int channels, AacFixture* out) {
    if (!out) return false;
    AacFixture f;
    f.rate = rate;
    f.channels = channels;
    // 6 seconds minus a partial tail: non-multiple of 1024 and of the 960-frame 48 kHz block grid.
    const int frames = rate * 6 - 777;
    std::vector<int16_t> pcm(static_cast<size_t>(frames) * channels);
    for (int i = 0; i < frames; ++i) {
        const double t = static_cast<double>(i) / static_cast<double>(rate);
        double l = 5200.0 * std::sin(2.0 * 3.14159265358979323846 * 330.0 * t);
        double r = 4700.0 * std::sin(2.0 * 3.14159265358979323846 * 495.0 * t);
        // Put short impulses/clicks at the beginning, middle and near the end for alignment checks.
        if (i == 2000 || i == frames / 2 || i == frames - 4000) {
            l += 12000.0;
            r -= 9000.0;
        }
        double cl = std::max(-28000.0, std::min(28000.0, l));
        double cr = std::max(-28000.0, std::min(28000.0, r));
        pcm[static_cast<size_t>(i) * channels] = static_cast<int16_t>(std::lrint(cl));
        if (channels == 2) pcm[static_cast<size_t>(i) * 2 + 1] = static_cast<int16_t>(std::lrint(cr));
    }
    std::vector<std::vector<uint8_t>> aus;
    std::vector<uint8_t> asc;
    if (!encode_aac_with_encoder(rate, channels, pcm, frames, aus, asc)) return false;
    f.aus = std::move(aus);
    f.asc = std::move(asc);
    f.total_decode_frames = static_cast<int64_t>(f.aus.size()) * 1024;
    // Trim metadata: small delay plus dropping enough tail to leave a partial final block.
    f.trim_delay_ticks = 128;
    int64_t pres = static_cast<int64_t>(frames) - 512;
    if (pres > f.total_decode_frames - f.trim_delay_ticks) pres = f.total_decode_frames - f.trim_delay_ticks;
    if (pres < f.total_decode_frames - f.trim_delay_ticks - 1024) pres = f.total_decode_frames - f.trim_delay_ticks - 333;
    f.presentation_frames = pres;
    f.from_encoder = true;
    *out = std::move(f);
    return true;
}

// Independent MF decode loop (test reference): decodes all AUs sequentially into interleaved stereo s16 at
// the source rate. Not used by production code.
struct RefDecode {
    std::vector<int16_t> pcm;  // stereo s16 at source rate
    int frames = 0;
    bool ok = false;
};

inline RefDecode reference_decode(const AacFixture& f) {
    RefDecode res;
    detail::TestMf& mf = detail::test_mf();
    if (!mf.ok) return res;
    detail::TestCom com;
    if (!com.ok) return res;
    detail::TestMfLease lease;
    if (!lease.active) return res;
    IMFTransform* dec = nullptr;
    if (FAILED(CoCreateInstance(CLSID_CMSAACDecMFT, nullptr, CLSCTX_INPROC_SERVER, IID_PPV_ARGS(&dec))) || !dec) {
        return res;
    }
    IMFMediaType* in = nullptr;
    IMFMediaType* outmt = nullptr;
    auto cleanup = [&]() {
        if (dec) { dec->Release(); dec = nullptr; }
        if (in) { in->Release(); in = nullptr; }
        if (outmt) { outmt->Release(); outmt = nullptr; }
    };
    do {
        if (FAILED(mf.create_media_type(&in)) || !in) break;
        in->SetGUID(MF_MT_MAJOR_TYPE, MFMediaType_Audio);
        in->SetGUID(MF_MT_SUBTYPE, MFAudioFormat_AAC);
        in->SetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, static_cast<UINT32>(f.rate));
        in->SetUINT32(MF_MT_AUDIO_NUM_CHANNELS, static_cast<UINT32>(f.channels));
        in->SetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, 16);
        in->SetUINT32(MF_MT_AAC_PAYLOAD_TYPE, 0);
        in->SetUINT32(MF_MT_AAC_AUDIO_PROFILE_LEVEL_INDICATION, 0x29);
        uint8_t ud[12 + 256] = {0};
        ud[2] = 0x29;
        std::memcpy(ud + 12, f.asc.data(), std::min<size_t>(f.asc.size(), 256));
        if (FAILED(in->SetBlob(MF_MT_USER_DATA, ud, static_cast<UINT32>(12 + f.asc.size())))) break;
        if (FAILED(dec->SetInputType(0, in, 0))) break;
        // Prefer 16-bit PCM else float.
        for (int pass = 0; pass < 2 && !outmt; ++pass) {
            for (DWORD i = 0;; ++i) {
                IMFMediaType* mt = nullptr;
                if (FAILED(dec->GetOutputAvailableType(0, i, &mt)) || !mt) break;
                GUID sub{};
                UINT32 bits = 0, rate = 0, ch = 0;
                mt->GetGUID(MF_MT_SUBTYPE, &sub);
                mt->GetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, &bits);
                mt->GetUINT32(MF_MT_AUDIO_SAMPLES_PER_SECOND, &rate);
                mt->GetUINT32(MF_MT_AUDIO_NUM_CHANNELS, &ch);
                bool match = pass == 0 ? (IsEqualGUID(sub, MFAudioFormat_PCM) && bits == 16)
                                       : (IsEqualGUID(sub, MFAudioFormat_Float) && bits == 32);
                if (match && rate == static_cast<UINT32>(f.rate) && ch == static_cast<UINT32>(f.channels)) {
                    if (SUCCEEDED(dec->SetOutputType(0, mt, 0))) outmt = mt;
                    else mt->Release();
                    break;
                }
                mt->Release();
            }
        }
        if (!outmt) break;
        GUID sub{};
        UINT32 bits = 0;
        outmt->GetGUID(MF_MT_SUBTYPE, &sub);
        outmt->GetUINT32(MF_MT_AUDIO_BITS_PER_SAMPLE, &bits);
        const bool is_float = IsEqualGUID(sub, MFAudioFormat_Float);
        MFT_OUTPUT_STREAM_INFO si{};
        if (FAILED(dec->GetOutputStreamInfo(0, &si))) break;
        dec->ProcessMessage(MFT_MESSAGE_NOTIFY_BEGIN_STREAMING, 0);
        dec->ProcessMessage(MFT_MESSAGE_NOTIFY_START_OF_STREAM, 0);
        auto append = [&](IMFSample* s) -> bool {
            if (!s) return true;
            IMFMediaBuffer* buf = nullptr;
            if (FAILED(s->ConvertToContiguousBuffer(&buf)) || !buf) return false;
            BYTE* d = nullptr;
            DWORD maxl = 0, cur = 0;
            if (FAILED(buf->Lock(&d, &maxl, &cur))) { buf->Release(); return false; }
            if (cur > 0) {
                if (is_float) {
                    const size_t n = cur / 4;
                    const float* fp = reinterpret_cast<const float*>(d);
                    const size_t frames = n / static_cast<size_t>(f.channels);
                    const size_t base = res.pcm.size();
                    res.pcm.resize(base + frames * 2);
                    for (size_t i = 0; i < frames; ++i) {
                        auto cv = [&](float v) -> int16_t {
                            if (!std::isfinite(v)) return 0;
                            if (v > 1.f) v = 1.f;
                            if (v < -1.f) v = -1.f;
                            return static_cast<int16_t>(std::max(-32768, std::min(32767, static_cast<int>(std::lrint(v * 32767.0)))));
                        };
                        int16_t l = cv(fp[i * f.channels]);
                        int16_t r = f.channels == 2 ? cv(fp[i * 2 + 1]) : l;
                        res.pcm[base + i * 2] = l;
                        res.pcm[base + i * 2 + 1] = r;
                    }
                } else {
                    const int16_t* sp = reinterpret_cast<const int16_t*>(d);
                    const size_t n = cur / 2;
                    const size_t frames = n / static_cast<size_t>(f.channels);
                    const size_t base = res.pcm.size();
                    res.pcm.resize(base + frames * 2);
                    for (size_t i = 0; i < frames; ++i) {
                        int16_t l = sp[i * f.channels];
                        int16_t r = f.channels == 2 ? sp[i * 2 + 1] : l;
                        res.pcm[base + i * 2] = l;
                        res.pcm[base + i * 2 + 1] = r;
                    }
                }
            }
            buf->Unlock();
            buf->Release();
            return true;
        };
        auto pull = [&]() -> bool {
            for (int guard = 0; guard < 100000; ++guard) {
                MFT_OUTPUT_DATA_BUFFER ob{};
                IMFSample* s = nullptr;
                if (!(si.dwFlags & MFT_OUTPUT_STREAM_PROVIDES_SAMPLES)) {
                    if (FAILED(mf.create_sample(&s)) || !s) return false;
                    IMFMediaBuffer* mb = nullptr;
                    if (FAILED(mf.create_buffer(si.cbSize ? si.cbSize : 65536, &mb)) || !mb) {
                        s->Release();
                        return false;
                    }
                    s->AddBuffer(mb);
                    mb->Release();
                    ob.pSample = s;
                }
                DWORD status = 0;
                HRESULT hr = dec->ProcessOutput(0, 1, &ob, &status);
                if (hr == MF_E_TRANSFORM_NEED_MORE_INPUT) {
                    if (ob.pSample) ob.pSample->Release();
                    if (ob.pEvents) ob.pEvents->Release();
                    return true;
                }
                if (FAILED(hr)) {
                    if (ob.pSample) ob.pSample->Release();
                    if (ob.pEvents) ob.pEvents->Release();
                    return false;
                }
                bool ok = append(ob.pSample);
                if (ob.pSample) ob.pSample->Release();
                if (ob.pEvents) ob.pEvents->Release();
                if (!ok) return false;
            }
            return false;
        };
        bool stream_ok = true;
        int64_t dts = 0;
        for (const auto& au : f.aus) {
            IMFSample* s = nullptr;
            if (FAILED(mf.create_sample(&s)) || !s) { stream_ok = false; break; }
            IMFMediaBuffer* mb = nullptr;
            if (FAILED(mf.create_buffer(static_cast<DWORD>(au.size()), &mb)) || !mb) {
                s->Release();
                stream_ok = false;
                break;
            }
            BYTE* d = nullptr;
            DWORD maxl = 0, cur = 0;
            if (FAILED(mb->Lock(&d, &maxl, &cur))) { mb->Release(); s->Release(); stream_ok = false; break; }
            std::memcpy(d, au.data(), au.size());
            mb->Unlock();
            mb->SetCurrentLength(static_cast<DWORD>(au.size()));
            s->AddBuffer(mb);
            mb->Release();
            s->SetSampleTime(dts * 10000000LL / f.rate);
            s->SetSampleDuration(1024LL * 10000000LL / f.rate);
            HRESULT hr = dec->ProcessInput(0, s, 0);
            s->Release();
            if (FAILED(hr)) { stream_ok = false; break; }
            dts += 1024;
            if (!pull()) { stream_ok = false; break; }
        }
        if (stream_ok) {
            dec->ProcessMessage(MFT_MESSAGE_COMMAND_DRAIN, 0);
            if (pull()) {
                dec->ProcessMessage(MFT_MESSAGE_NOTIFY_END_OF_STREAM, 0);
                if (pull()) {
                    res.frames = static_cast<int>(res.pcm.size() / 2);
                    res.ok = true;
                }
            }
            dec->ProcessMessage(MFT_MESSAGE_NOTIFY_END_STREAMING, 0);
        }
    } while (false);
    if (dec && outmt) {
        // cleanup releases transform and types after streaming messages
    }
    cleanup();
    return res;
}

// Independent reference conversion to 48 kHz stereo using a 64-tap Kaiser-windowed sinc (beta 12), evaluated
// at the exact absolute grid position. Deliberately separate from production pcm_convert.cpp.
inline void reference_convert48(const RefDecode& ref, const AacFixture& f, uint32_t media_timescale,
                                int64_t trim_origin_ticks, int64_t presentation_frames48,
                                std::vector<int16_t>& out) {
    out.assign(static_cast<size_t>(std::max<int64_t>(0, presentation_frames48)) * 2, 0);
    if (!ref.ok || ref.frames <= 0 || presentation_frames48 <= 0) return;
    const int rate = f.rate;
    const double origin = static_cast<double>(trim_origin_ticks) * static_cast<double>(rate) /
                          static_cast<double>(media_timescale ? media_timescale : rate);
    constexpr int kHalf = 32;
    constexpr int kTaps = 2 * kHalf;
    const double beta = 12.0;
    auto bessel0 = [](double x) {
        double sum = 1.0, term = 1.0;
        const double h = x * 0.5;
        for (int k = 1; k < 60; ++k) {
            term *= (h / k) * (h / k);
            sum += term;
            if (term < 1e-17 * sum) break;
        }
        return sum;
    };
    const double ib0 = bessel0(beta);
    std::vector<double> kernel(kTaps);
    const int64_t nout = presentation_frames48;
    const bool direct = (rate == 48000) && (std::fabs(origin - std::floor(origin)) < 1e-12);
    for (int64_t of = 0; of < nout; ++of) {
        double l = 0.0, rch = 0.0;
        if (direct) {
            const int64_t si = of + static_cast<int64_t>(std::llround(origin));
            if (si >= 0 && si < ref.frames) {
                l = ref.pcm[static_cast<size_t>(si) * 2];
                rch = ref.pcm[static_cast<size_t>(si) * 2 + 1];
            }
        } else {
            const double u = origin + static_cast<double>(of) * static_cast<double>(rate) / 48000.0;
            const double uf = std::floor(u);
            const int64_t i0 = static_cast<int64_t>(uf);
            const double frac = u - uf;
            double sum = 0.0;
            for (int t = 0; t < kTaps; ++t) {
                const double x = static_cast<double>(t - (kHalf - 1)) - frac;
                double h;
                if (std::fabs(x) < 1e-12) h = 1.0;
                else if (std::fabs(x) >= kHalf) h = 0.0;
                else {
                    const double pix = 3.14159265358979323846 * x;
                    const double rr = x / kHalf;
                    const double win = bessel0(beta * std::sqrt(std::max(0.0, 1.0 - rr * rr))) / ib0;
                    h = (std::sin(pix) / pix) * win;
                }
                kernel[static_cast<size_t>(t)] = h;
                sum += h;
            }
            if (sum != 0.0) for (double& kv : kernel) kv /= sum;
            const int64_t first = i0 - (kHalf - 1);
            for (int t = 0; t < kTaps; ++t) {
                const int64_t si = first + t;
                if (si < 0 || si >= ref.frames) continue;
                l += kernel[static_cast<size_t>(t)] * ref.pcm[static_cast<size_t>(si) * 2];
                rch += kernel[static_cast<size_t>(t)] * ref.pcm[static_cast<size_t>(si) * 2 + 1];
            }
        }
        const double cl = std::max(-32768.0, std::min(32767.0, static_cast<double>(std::lrint(l))));
        const double cr = std::max(-32768.0, std::min(32767.0, static_cast<double>(std::lrint(rch))));
        out[static_cast<size_t>(of) * 2] = static_cast<int16_t>(cl);
        out[static_cast<size_t>(of) * 2 + 1] = static_cast<int16_t>(cr);
    }
}

#else  // !_WIN32: portable parser/no-MF target stubs; decode-only tests are skipped explicitly.

inline bool try_encoded_fixture(int, int, AacFixture*) { return false; }
struct RefDecode {
    std::vector<int16_t> pcm;
    int frames = 0;
    bool ok = false;
};
inline RefDecode reference_decode(const AacFixture&) { return {}; }
inline void reference_convert48(const RefDecode&, const AacFixture&, uint32_t, int64_t, int64_t,
                                std::vector<int16_t>& out) {
    out.clear();
}

#endif  // _WIN32

}  // namespace testmedia
