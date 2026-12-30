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
#include <chrono>
#include <cstring>
#include <mutex>
#include <new>
#include <shared_mutex>
#include <thread>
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
    std::mutex mu;  // serializes calls on this handle only; never serializes across slots
    int rate = 0;
    int channels = 0;
    int64_t total_samples = 0;
    // Bounded setup/decode scratch arena handed to stb_vorbis_alloc. Setup arrays point into this buffer, so
    // it is kept alive for the whole decoder lifetime; the allocation is capped (1..8 MiB) and failure to fit
    // rejects the file instead of growing without bound.
    std::vector<uint8_t> alloc_buf;
};

namespace {
// stb_vorbis.c keeps a file-scope CRC table that crc32_init() rewrites on every open, while seek page
// validation reads it through crc32_update(). Only that shared CRC initializer/reader race needs global
// protection: opens take the unique lock, seeks take a shared lock (concurrent seeks/readers do not block one
// another), and decode reads take no global lock at all. Potentially blocking mapped-memory decode accesses are
// therefore isolated per slot/handle and cannot starve the other decoder worker.
std::shared_mutex g_vorbis_crc_mu;

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
std::atomic<int> g_fault_countdown{0};
std::atomic<bool> g_selftest_fail{false};
std::atomic<bool> g_vorbis_mapped_gate_armed{false};
std::atomic<bool> g_vorbis_mapped_gate_entered{false};
std::atomic<bool> g_vorbis_mapped_gate_release{true};
void vorbis_mapped_gate_wait() {
    if (!g_vorbis_mapped_gate_armed.exchange(false, std::memory_order_acq_rel)) return;
    g_vorbis_mapped_gate_entered.store(true, std::memory_order_release);
    while (!g_vorbis_mapped_gate_release.load(std::memory_order_acquire)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    g_vorbis_mapped_gate_entered.store(false, std::memory_order_release);
}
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
// Deterministically exercises the mapped-read SEH translation path by raising a real
// EXCEPTION_IN_PAGE_ERROR inside the protected leaf call (Windows forbids truncating a file with an
// active section, so this is the only safe way to drive the __except filter).
void test_raise_mapped_fault() {
    if (!fault_injected()) return;
    static ULONG_PTR args[2] = {0, 0};
    RaiseException(EXCEPTION_IN_PAGE_ERROR, 0, 2, args);
}
#define XCORE_TEST_MAPPED_FAULT() test_raise_mapped_fault()
#else
#define XCORE_TEST_MAPPED_FAULT() ((void)0)
#endif

// Only mapped in-page read faults are converted to the explicit Io result; decoder bugs or unrelated
// structured exceptions are not swallowed.
int mapped_fault_filter(unsigned long code) {
    if (code == EXCEPTION_IN_PAGE_ERROR) return EXCEPTION_EXECUTE_HANDLER;
    return EXCEPTION_CONTINUE_SEARCH;
}

stb_vorbis* open_memory_leaf(const uint8_t* data, int len, const stb_vorbis_alloc* alloc, int* err, bool* fault) {
    __try {
        XCORE_TEST_MAPPED_FAULT();
        return stb_vorbis_open_memory(data, len, err, alloc);
    } __except (mapped_fault_filter(GetExceptionCode())) {
        if (fault) *fault = true;
        if (err) *err = VORBIS_unexpected_eof;
        return nullptr;
    }
}

stb_vorbis_info get_info_leaf(stb_vorbis* f, bool* fault) {
    stb_vorbis_info info{};
    __try {
        XCORE_TEST_MAPPED_FAULT();
        info = stb_vorbis_get_info(f);
    } __except (mapped_fault_filter(GetExceptionCode())) {
        if (fault) *fault = true;
        info.channels = 0;
        info.sample_rate = 0;
    }
    return info;
}

unsigned int length_leaf(stb_vorbis* f, bool* fault) {
    __try {
        XCORE_TEST_MAPPED_FAULT();
        return stb_vorbis_stream_length_in_samples(f);
    } __except (mapped_fault_filter(GetExceptionCode())) {
        if (fault) *fault = true;
        return 0;
    }
}

int seek_leaf(stb_vorbis* f, unsigned int sample, bool* fault) {
    __try {
        XCORE_TEST_MAPPED_FAULT();
        return stb_vorbis_seek(f, sample);
    } __except (mapped_fault_filter(GetExceptionCode())) {
        if (fault) *fault = true;
        return 0;
    }
}

int read_leaf(stb_vorbis* f, int channels, short* buffer, int num_shorts, bool* fault) {
    __try {
        XCORE_TEST_MAPPED_FAULT();
        return stb_vorbis_get_samples_short_interleaved(f, channels, buffer, num_shorts);
    } __except (mapped_fault_filter(GetExceptionCode())) {
        if (fault) *fault = true;
        return -1;
    }
}

void close_leaf(stb_vorbis* f) {
    __try {
        stb_vorbis_close(f);
    } __except (mapped_fault_filter(GetExceptionCode())) {
    }
}
}  // namespace

VorbisHandle* vorbis_open_memory(const uint8_t* data, size_t len, int* out_rate, int* out_channels,
                                 int64_t* out_len, VorbisResult* status) {
    if (status) *status = VorbisResult::Invalid;
    if (!data || len == 0 || len > static_cast<size_t>(INT32_MAX)) return nullptr;
    // crc32_init() writes stb's file-scope CRC table during open: serialize against other opens and against
    // seek readers (shared locks), but not against mapped decode reads (those never touch the CRC table).
    std::unique_lock<std::shared_mutex> crc_lk(g_vorbis_crc_mu);
    auto* h = new (std::nothrow) VorbisHandle();
    if (!h) {
        if (status) *status = VorbisResult::Runtime;
        return nullptr;
    }
    const size_t cap = std::min<size_t>(8u << 20, std::max<size_t>(1u << 20, len));
    try {
        h->alloc_buf.resize(cap);
    } catch (...) {
        delete h;
        if (status) *status = VorbisResult::Runtime;
        return nullptr;
    }
    stb_vorbis_alloc alloc{};
    alloc.alloc_buffer = reinterpret_cast<char*>(h->alloc_buf.data());
    alloc.alloc_buffer_length_in_bytes = static_cast<int>(h->alloc_buf.size());
    int err = 0;
    bool fault = false;
    stb_vorbis* f = open_memory_leaf(data, static_cast<int>(len), &alloc, &err, &fault);
    if (!f) {
        const bool out_of_mem = (err == VORBIS_outofmem);
        delete h;
        if (fault) {
            if (status) *status = VorbisResult::Io;
        } else if (out_of_mem) {
            if (status) *status = VorbisResult::Runtime;
        } else {
            if (status) *status = VorbisResult::Invalid;
        }
        return nullptr;
    }
    const stb_vorbis_info info = get_info_leaf(f, &fault);
    if (fault) {
        close_leaf(f);
        delete h;
        if (status) *status = VorbisResult::Io;
        return nullptr;
    }
    if (info.channels <= 0 || info.channels > 2 || info.sample_rate < 8000 || info.sample_rate > 192000) {
        close_leaf(f);
        delete h;
        if (status) *status = VorbisResult::Invalid;
        return nullptr;
    }
    const unsigned int total = length_leaf(f, &fault);
    if (fault || total == 0) {
        close_leaf(f);
        delete h;
        if (status) *status = fault ? VorbisResult::Io : VorbisResult::Invalid;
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
    if (status) *status = VorbisResult::Ok;
    return h;
}

void vorbis_close(VorbisHandle* h) {
    if (!h) return;
    {
        std::lock_guard<std::mutex> lk(h->mu);
        if (h->stb) {
            close_leaf(h->stb);
            h->stb = nullptr;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            local_test_vorbis_closed();
#endif
        }
    }
    delete h;
}

VorbisResult vorbis_seek(VorbisHandle* h, int64_t sample) {
    if (!h || !h->stb || sample < 0 || sample > INT32_MAX) return VorbisResult::Invalid;
    std::lock_guard<std::mutex> lk(h->mu);
    // Seeking validates Ogg page CRCs (reads stb's shared CRC table): shared lock allows concurrent seeks
    // and does not block on an unrelated slot's mapped decode.
    std::shared_lock<std::shared_mutex> crc_lk(g_vorbis_crc_mu);
    bool fault = false;
    const int ok = seek_leaf(h->stb, static_cast<unsigned int>(sample), &fault);
    if (fault) return VorbisResult::Io;
    return ok ? VorbisResult::Ok : VorbisResult::Invalid;
}

int vorbis_read_s16(VorbisHandle* h, int16_t* interleaved, int frames, int channels, VorbisResult* status) {
    if (status) *status = VorbisResult::Invalid;
    if (!h || !h->stb || !interleaved || frames <= 0 || channels <= 0) return -1;
    if (frames > (1 << 20) / channels) return -1;
    // Pull-packet decoding never validates Ogg page CRCs (open already cached total_samples), so only this
    // handle's mutex is needed here: a stalled mapped read in one slot cannot block another slot's seek/read.
    std::lock_guard<std::mutex> lk(h->mu);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    vorbis_mapped_gate_wait();
    local_test_vorbis_read();
#endif
    bool fault = false;
    const int got = read_leaf(h->stb, channels, reinterpret_cast<short*>(interleaved), frames * channels, &fault);
    if (fault) {
        if (status) *status = VorbisResult::Io;
        return -1;
    }
    if (got < 0) {
        if (status) *status = VorbisResult::Invalid;
        return -1;
    }
    if (status) *status = VorbisResult::Ok;
    return got;
}

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
namespace local_test {
void set_vorbis_fault_after(int calls) {
    g_fault_countdown.store(calls > 0 ? calls : 0, std::memory_order_relaxed);
}
void set_vorbis_selftest_failure(bool on) { g_selftest_fail.store(on, std::memory_order_release); }
void vorbis_mapped_gate_arm(bool on) {
    g_vorbis_mapped_gate_entered.store(false, std::memory_order_relaxed);
    g_vorbis_mapped_gate_release.store(!on, std::memory_order_release);
    g_vorbis_mapped_gate_armed.store(on, std::memory_order_release);
}
bool vorbis_mapped_gate_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_vorbis_mapped_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
void vorbis_mapped_gate_release() { g_vorbis_mapped_gate_release.store(true, std::memory_order_release); }
bool vorbis_mapped_gate_entered() {
    return g_vorbis_mapped_gate_entered.load(std::memory_order_acquire);
}
}  // namespace local_test
#endif

bool vorbis_compiled() { return true; }

bool vorbis_self_test() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    if (g_selftest_fail.load(std::memory_order_acquire)) return false;
#endif
    // Self-authored minimal silent Ogg Vorbis stream (48 kHz mono, 256-sample blocks, 9 audio packets,
    // final granule 1024) with the required setup-header framing bit. Generated by the deterministic builder
    // in tests/local_fixtures.h; proves the compiled pull backend initializes, reports length and decodes
    // and seeks at least one sample on every fresh capability probe.
    static const uint8_t kProbeStream[] = {
        0x4f,0x67,0x67,0x53,0x00,0x02,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x78,0x56,
        0x34,0x12,0x00,0x00,0x00,0x00,0xee,0x44,0x6e,0x96,0x01,0x1e,0x01,0x76,0x6f,0x72,
        0x62,0x69,0x73,0x00,0x00,0x00,0x00,0x01,0x80,0xbb,0x00,0x00,0x00,0x00,0x00,0x00,
        0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x88,0x01,0x4f,0x67,0x67,0x53,0x00,0x00,
        0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x78,0x56,0x34,0x12,0x01,0x00,0x00,0x00,
        0xb8,0x40,0xbe,0x21,0x01,0x14,0x03,0x76,0x6f,0x72,0x62,0x69,0x73,0x04,0x00,0x00,
        0x00,0x74,0x65,0x73,0x74,0x00,0x00,0x00,0x00,0x01,0x4f,0x67,0x67,0x53,0x00,0x00,
        0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x78,0x56,0x34,0x12,0x02,0x00,0x00,0x00,
        0x36,0x42,0x76,0x7d,0x01,0x33,0x05,0x76,0x6f,0x72,0x62,0x69,0x73,0x00,0x42,0x43,
        0x56,0x01,0x00,0x01,0x00,0x00,0x00,0x00,0x00,0x00,0x80,0x00,0x00,0x80,0x01,0x00,
        0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,
        0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x00,0x08,0x4f,0x67,0x67,0x53,0x00,0x04,0x00,
        0x04,0x00,0x00,0x00,0x00,0x00,0x00,0x78,0x56,0x34,0x12,0x03,0x00,0x00,0x00,0xa6,
        0xd4,0xee,0xfe,0x09,0x01,0x01,0x01,0x01,0x01,0x01,0x01,0x01,0x01,0x00,0x00,0x00,
        0x00,0x00,0x00,0x00,0x00,0x00,
    };
    int rate = 0, ch = 0;
    int64_t len = 0;
    VorbisResult st = VorbisResult::Invalid;
    VorbisHandle* h = vorbis_open_memory(kProbeStream, sizeof(kProbeStream), &rate, &ch, &len, &st);
    if (!h || st != VorbisResult::Ok) return false;
    bool ok = rate == 48000 && ch == 1 && len == 1024;
    if (ok) {
        ok = vorbis_seek(h, 0) == VorbisResult::Ok;
        if (ok) {
            int16_t pcm[64] = {};
            VorbisResult rst = VorbisResult::Invalid;
            const int got = vorbis_read_s16(h, pcm, 32, 1, &rst);
            ok = rst == VorbisResult::Ok && got == 32;
        }
        if (ok) {
            ok = vorbis_seek(h, 1000) == VorbisResult::Ok;
            int16_t tail[64] = {};
            VorbisResult rst = VorbisResult::Invalid;
            const int got = vorbis_read_s16(h, tail, 24, 1, &rst);
            ok = ok && rst == VorbisResult::Ok && got == 24;
        }
    }
    vorbis_close(h);
    return ok;
}

}  // namespace xc

#else  // !(_WIN32 && XCORE_WITH_VORBIS)

namespace xc {

struct VorbisHandle {};

VorbisHandle* vorbis_open_memory(const uint8_t*, size_t, int*, int*, int64_t*, VorbisResult* status) {
    if (status) *status = VorbisResult::Invalid;
    return nullptr;
}
void vorbis_close(VorbisHandle*) {}
VorbisResult vorbis_seek(VorbisHandle*, int64_t) { return VorbisResult::Invalid; }
int vorbis_read_s16(VorbisHandle*, int16_t*, int, int, VorbisResult* status) {
    if (status) *status = VorbisResult::Invalid;
    return -1;
}
bool vorbis_compiled() { return false; }
bool vorbis_self_test() { return false; }

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
namespace local_test {
void set_vorbis_fault_after(int) {}
void set_vorbis_selftest_failure(bool) {}
void vorbis_mapped_gate_arm(bool) {}
bool vorbis_mapped_gate_wait_entered(int) { return false; }
void vorbis_mapped_gate_release() {}
bool vorbis_mapped_gate_entered() { return false; }
}  // namespace local_test
#endif

}  // namespace xc

#endif
