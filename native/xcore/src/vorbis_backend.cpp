// Windows Ogg Vorbis backend: the ONLY translation unit that includes the reviewed vendored
// third_party/stb_vorbis/stb_vorbis.h (upstream stb_vorbis.c commit 21866938dc8288aec83f31bb02e655a0d3847cd7,
// SHA-256 97a8febc738e6a29fafc8d8bc557c7f17ad3db7ba6544485f59395cc6008b764, no content changes). Pull API only,
// no stdio, single private include. Compiled on Windows only when CMake XCORE_WITH_VORBIS verified the reviewed
// header; every other configuration links the explicit unsupported stubs below.
#include "local_decoder.h"
#include "ogg_decoder.h"

#if defined(_WIN32) && defined(XCORE_WITH_VORBIS)

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

#include <algorithm>
#include <atomic>
#include <cstring>
#include <new>
#include <vector>

#define STB_VORBIS_NO_STDIO
#if defined(_MSC_VER)
#pragma warning(push)
#pragma warning(disable : 4100 4244 4267 4456 4457 4305 4701 4996)
#endif
#include "stb_vorbis.h"
#if defined(_MSC_VER)
#pragma warning(pop)
#endif

namespace xc {

struct VorbisHandle {
    stb_vorbis* stb = nullptr;
    int rate = 0;
    int channels = 0;
    int64_t total_samples = 0;
    // Bounded setup/decode scratch arena handed to stb_vorbis_alloc. Setup arrays point into this buffer, so
    // it is kept alive for the whole decoder lifetime; the allocation is capped (1..8 MiB) and failure to fit
    // rejects the file instead of growing without bound.
    std::vector<uint8_t> alloc_buf;
};

namespace {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
std::atomic<int> g_fault_countdown{0};
bool fault_injected() {
    int v = g_fault_countdown.load(std::memory_order_relaxed);
    if (v <= 0) return false;
    if (v == 1) {
        g_fault_countdown.store(0, std::memory_order_relaxed);
        return true;
    }
    g_fault_countdown.fetch_sub(1, std::memory_order_relaxed);
    return false;
}
#endif

// Leaf SEH guards: an in-page read failure on a mapped view raises a structured exception. Catching it at the
// leaf keeps stb_vorbis state alive long enough for the caller to release the view/handle, never crossing C++.
stb_vorbis* open_memory_leaf(const uint8_t* data, int len, int* err, const stb_vorbis_alloc* alloc) {
    __try {
        return stb_vorbis_open_memory(data, len, err, alloc);
    } __except (EXCEPTION_EXECUTE_HANDLER) {
        if (err) *err = VORBIS_unexpected_eof;
        return nullptr;
    }
}

stb_vorbis_info get_info_leaf(stb_vorbis* f) {
    stb_vorbis_info info{};
    __try {
        info = stb_vorbis_get_info(f);
    } __except (EXCEPTION_EXECUTE_HANDLER) {
        info.channels = 0;
        info.sample_rate = 0;
    }
    return info;
}

unsigned int length_leaf(stb_vorbis* f) {
    __try {
        return stb_vorbis_stream_length_in_samples(f);
    } __except (EXCEPTION_EXECUTE_HANDLER) {
        return 0;
    }
}

int seek_leaf(stb_vorbis* f, unsigned int sample) {
    __try {
        return stb_vorbis_seek(f, sample);
    } __except (EXCEPTION_EXECUTE_HANDLER) {
        return 0;
    }
}

int read_leaf(stb_vorbis* f, int channels, short* buffer, int num_shorts) {
    __try {
        return stb_vorbis_get_samples_short_interleaved(f, channels, buffer, num_shorts);
    } __except (EXCEPTION_EXECUTE_HANDLER) {
        return -1;
    }
}

void close_leaf(stb_vorbis* f) {
    __try {
        stb_vorbis_close(f);
    } __except (EXCEPTION_EXECUTE_HANDLER) {
    }
}
}  // namespace

VorbisHandle* vorbis_open_memory(const uint8_t* data, size_t len, int* out_rate, int* out_channels,
                                 int64_t* out_len, bool* io_fault) {
    if (io_fault) *io_fault = false;
    if (!data || len == 0 || len > static_cast<size_t>(INT32_MAX)) return nullptr;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    if (fault_injected()) {
        if (io_fault) *io_fault = true;
        return nullptr;
    }
#endif
    auto* h = new (std::nothrow) VorbisHandle();
    if (!h) return nullptr;
    size_t cap = std::min<size_t>(8u << 20, std::max<size_t>(1u << 20, len));
    try {
        h->alloc_buf.resize(cap);
    } catch (...) {
        delete h;
        return nullptr;
    }
    stb_vorbis_alloc alloc{};
    alloc.alloc_buffer = reinterpret_cast<char*>(h->alloc_buf.data());
    alloc.alloc_buffer_length_in_bytes = static_cast<int>(h->alloc_buf.size());
    int err = 0;
    stb_vorbis* f = open_memory_leaf(data, static_cast<int>(len), &err, &alloc);
    if (!f) {
        delete h;
        if (err == VORBIS_outofmem || err == VORBIS_unexpected_eof) {
            if (io_fault) *io_fault = true;
        }
        return nullptr;
    }
    const stb_vorbis_info info = get_info_leaf(f);
    if (info.channels <= 0 || info.channels > 2 || info.sample_rate < 8000 || info.sample_rate > 192000) {
        close_leaf(f);
        delete h;
        return nullptr;
    }
    const unsigned int total = length_leaf(f);
    if (total == 0) {
        close_leaf(f);
        delete h;
        return nullptr;
    }
    h->stb = f;
    h->rate = info.sample_rate;
    h->channels = info.channels;
    h->total_samples = static_cast<int64_t>(total);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    local_test_vorbis_opened();
#endif
    if (out_rate) *out_rate = h->rate;
    if (out_channels) *out_channels = h->channels;
    if (out_len) *out_len = h->total_samples;
    return h;
}

void vorbis_close(VorbisHandle* h) {
    if (!h) return;
    if (h->stb) {
        close_leaf(h->stb);
        h->stb = nullptr;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        local_test_vorbis_closed();
#endif
    }
    delete h;
}

bool vorbis_seek(VorbisHandle* h, int64_t sample, bool* io_fault) {
    if (io_fault) *io_fault = false;
    if (!h || !h->stb || sample < 0 || sample > INT32_MAX) return false;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    if (fault_injected()) {
        if (io_fault) *io_fault = true;
        return false;
    }
#endif
    const int ok = seek_leaf(h->stb, static_cast<unsigned int>(sample));
    if (!ok && io_fault) *io_fault = true;
    return ok != 0;
}

int vorbis_read_s16(VorbisHandle* h, int16_t* interleaved, int frames, int channels, bool* io_fault) {
    if (io_fault) *io_fault = false;
    if (!h || !h->stb || !interleaved || frames <= 0 || channels <= 0) return -1;
    if (frames > (1 << 20) / channels) return -1;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    if (fault_injected()) {
        if (io_fault) *io_fault = true;
        return -1;
    }
#endif
    const int got = read_leaf(h->stb, channels, reinterpret_cast<short*>(interleaved), frames * channels);
    if (got < 0) {
        if (io_fault) *io_fault = true;
        return -1;
    }
    return got;
}

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
namespace local_test {
void set_vorbis_fault_after(int calls) { g_fault_countdown.store(calls > 0 ? calls : 0, std::memory_order_relaxed); }
}  // namespace local_test
#endif

bool vorbis_compiled() { return true; }

bool vorbis_self_test() {
    // Self-authored minimal silent Ogg Vorbis stream (48 kHz mono, 256-sample blocks, 9 audio packets,
    // final granule 1024). Generated by the deterministic builder in tests/local_fixtures.h; proves the
    // compiled pull backend initializes, reports length and decodes at least one sample.
    static const uint8_t kProbeStream[] = {
        0x4f,0x67,0x67,0x53,0x00,0x02,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x78,0x56,
        0x34,0x12,0x00,0x00,0x00,0x00,0xee,0x44,0x6e,0x96,0x01,0x1e,0x01,0x76,0x6f,0x72,
        0x62,0x69,0x73,0x00,0x00,0x00,0x00,0x01,0x80,0xbb,0x00,0x00,0x00,0x00,0x00,0x00,
        0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x88,0x01,0x4f,0x67,0x67,0x53,0x00,0x00,
        0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x78,0x56,0x34,0x12,0x01,0x00,0x00,0x00,
        0xb8,0x40,0xbe,0x21,0x01,0x14,0x03,0x76,0x6f,0x72,0x62,0x69,0x73,0x04,0x00,0x00,
        0x00,0x74,0x65,0x73,0x74,0x00,0x00,0x00,0x00,0x01,0x4f,0x67,0x67,0x53,0x00,0x00,
        0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x78,0x56,0x34,0x12,0x02,0x00,0x00,0x00,
        0x8e,0xaf,0x7e,0x5b,0x01,0x33,0x05,0x76,0x6f,0x72,0x62,0x69,0x73,0x00,0x42,0x43,
        0x56,0x01,0x00,0x01,0x00,0x00,0x00,0x00,0x00,0x00,0x80,0x00,0x00,0x80,0x01,0x00,
        0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,
        0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x4f,0x67,0x67,0x53,0x00,0x04,0x00,
        0x04,0x00,0x00,0x00,0x00,0x00,0x00,0x78,0x56,0x34,0x12,0x03,0x00,0x00,0x00,0xa6,
        0xd4,0xee,0xfe,0x09,0x01,0x01,0x01,0x01,0x01,0x01,0x01,0x01,0x01,0x00,0x00,0x00,
        0x00,0x00,0x00,0x00,0x00,0x00,
    };
    int rate = 0, ch = 0;
    int64_t len = 0;
    bool fault = false;
    VorbisHandle* h = vorbis_open_memory(kProbeStream, sizeof(kProbeStream), &rate, &ch, &len, &fault);
    if (!h) return false;
    bool ok = !fault && rate == 48000 && ch == 1 && len == 1024;
    if (ok) {
        int16_t pcm[64] = {};
        ok = vorbis_seek(h, 0, &fault) && !fault;
        if (ok) {
            const int got = vorbis_read_s16(h, pcm, 32, 1, &fault);
            ok = got == 32 && !fault;
        }
        if (ok) {
            ok = vorbis_seek(h, 1000, &fault) && !fault;
            int16_t tail[64] = {};
            const int got = vorbis_read_s16(h, tail, 24, 1, &fault);
            ok = ok && got == 24 && !fault;
        }
    }
    vorbis_close(h);
    return ok;
}

}  // namespace xc

#else  // !(_WIN32 && XCORE_WITH_VORBIS)

namespace xc {

struct VorbisHandle {};

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
namespace local_test {
void set_vorbis_fault_after(int) {}
}  // namespace local_test
#endif

VorbisHandle* vorbis_open_memory(const uint8_t*, size_t, int*, int*, int64_t*, bool* io_fault) {
    if (io_fault) *io_fault = false;
    return nullptr;
}
void vorbis_close(VorbisHandle*) {}
bool vorbis_seek(VorbisHandle*, int64_t, bool* io_fault) {
    if (io_fault) *io_fault = false;
    return false;
}
int vorbis_read_s16(VorbisHandle*, int16_t*, int, int, bool* io_fault) {
    if (io_fault) *io_fault = false;
    return -1;
}
bool vorbis_compiled() { return false; }
bool vorbis_self_test() { return false; }

}  // namespace xc

#endif
