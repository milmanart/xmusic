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
#include <cstdint>
#include <cstring>
#include <mutex>
#include <new>
#include <thread>
#include <vector>

// stb_vorbis keeps a file-scope CRC table (crc32_init rewrites it on every open while crc32_update reads
// it during seek). To isolate CRC state without touching the reviewed vendored header, redirect its
// crc_table token to a per-thread immutable-initialized table before including the single header. Open,
// header/length parsing and seek on different threads no longer share mutable CRC state, so mapped header
// parsing never needs a global lock that could starve current-track seeks/playback.
namespace {
thread_local unsigned int g_vorbis_crc_storage[256] = {
    0x00000000u, 0x04c11db7u, 0x09823b6eu, 0x0d4326d9u, 0x130476dcu, 0x17c56b6bu, 0x1a864db2u, 0x1e475005u,
    0x2608edb8u, 0x22c9f00fu, 0x2f8ad6d6u, 0x2b4bcb61u, 0x350c9b64u, 0x31cd86d3u, 0x3c8ea00au, 0x384fbdbdu,
    0x4c11db70u, 0x48d0c6c7u, 0x4593e01eu, 0x4152fda9u, 0x5f15adacu, 0x5bd4b01bu, 0x569796c2u, 0x52568b75u,
    0x6a1936c8u, 0x6ed82b7fu, 0x639b0da6u, 0x675a1011u, 0x791d4014u, 0x7ddc5da3u, 0x709f7b7au, 0x745e66cdu,
    0x9823b6e0u, 0x9ce2ab57u, 0x91a18d8eu, 0x95609039u, 0x8b27c03cu, 0x8fe6dd8bu, 0x82a5fb52u, 0x8664e6e5u,
    0xbe2b5b58u, 0xbaea46efu, 0xb7a96036u, 0xb3687d81u, 0xad2f2d84u, 0xa9ee3033u, 0xa4ad16eau, 0xa06c0b5du,
    0xd4326d90u, 0xd0f37027u, 0xddb056feu, 0xd9714b49u, 0xc7361b4cu, 0xc3f706fbu, 0xceb42022u, 0xca753d95u,
    0xf23a8028u, 0xf6fb9d9fu, 0xfbb8bb46u, 0xff79a6f1u, 0xe13ef6f4u, 0xe5ffeb43u, 0xe8bccd9au, 0xec7dd02du,
    0x34867077u, 0x30476dc0u, 0x3d044b19u, 0x39c556aeu, 0x278206abu, 0x23431b1cu, 0x2e003dc5u, 0x2ac12072u,
    0x128e9dcfu, 0x164f8078u, 0x1b0ca6a1u, 0x1fcdbb16u, 0x018aeb13u, 0x054bf6a4u, 0x0808d07du, 0x0cc9cdcau,
    0x7897ab07u, 0x7c56b6b0u, 0x71159069u, 0x75d48ddeu, 0x6b93dddbu, 0x6f52c06cu, 0x6211e6b5u, 0x66d0fb02u,
    0x5e9f46bfu, 0x5a5e5b08u, 0x571d7dd1u, 0x53dc6066u, 0x4d9b3063u, 0x495a2dd4u, 0x44190b0du, 0x40d816bau,
    0xaca5c697u, 0xa864db20u, 0xa527fdf9u, 0xa1e6e04eu, 0xbfa1b04bu, 0xbb60adfcu, 0xb6238b25u, 0xb2e29692u,
    0x8aad2b2fu, 0x8e6c3698u, 0x832f1041u, 0x87ee0df6u, 0x99a95df3u, 0x9d684044u, 0x902b669du, 0x94ea7b2au,
    0xe0b41de7u, 0xe4750050u, 0xe9362689u, 0xedf73b3eu, 0xf3b06b3bu, 0xf771768cu, 0xfa325055u, 0xfef34de2u,
    0xc6bcf05fu, 0xc27dede8u, 0xcf3ecb31u, 0xcbffd686u, 0xd5b88683u, 0xd1799b34u, 0xdc3abdedu, 0xd8fba05au,
    0x690ce0eeu, 0x6dcdfd59u, 0x608edb80u, 0x644fc637u, 0x7a089632u, 0x7ec98b85u, 0x738aad5cu, 0x774bb0ebu,
    0x4f040d56u, 0x4bc510e1u, 0x46863638u, 0x42472b8fu, 0x5c007b8au, 0x58c1663du, 0x558240e4u, 0x51435d53u,
    0x251d3b9eu, 0x21dc2629u, 0x2c9f00f0u, 0x285e1d47u, 0x36194d42u, 0x32d850f5u, 0x3f9b762cu, 0x3b5a6b9bu,
    0x0315d626u, 0x07d4cb91u, 0x0a97ed48u, 0x0e56f0ffu, 0x1011a0fau, 0x14d0bd4du, 0x19939b94u, 0x1d528623u,
    0xf12f560eu, 0xf5ee4bb9u, 0xf8ad6d60u, 0xfc6c70d7u, 0xe22b20d2u, 0xe6ea3d65u, 0xeba91bbcu, 0xef68060bu,
    0xd727bbb6u, 0xd3e6a601u, 0xdea580d8u, 0xda649d6fu, 0xc423cd6au, 0xc0e2d0ddu, 0xcda1f604u, 0xc960ebb3u,
    0xbd3e8d7eu, 0xb9ff90c9u, 0xb4bcb610u, 0xb07daba7u, 0xae3afba2u, 0xaafbe615u, 0xa7b8c0ccu, 0xa379dd7bu,
    0x9b3660c6u, 0x9ff77d71u, 0x92b45ba8u, 0x9675461fu, 0x8832161au, 0x8cf30badu, 0x81b02d74u, 0x857130c3u,
    0x5d8a9099u, 0x594b8d2eu, 0x5408abf7u, 0x50c9b640u, 0x4e8ee645u, 0x4a4ffbf2u, 0x470cdd2bu, 0x43cdc09cu,
    0x7b827d21u, 0x7f436096u, 0x7200464fu, 0x76c15bf8u, 0x68860bfdu, 0x6c47164au, 0x61043093u, 0x65c52d24u,
    0x119b4be9u, 0x155a565eu, 0x18197087u, 0x1cd86d30u, 0x029f3d35u, 0x065e2082u, 0x0b1d065bu, 0x0fdc1becu,
    0x3793a651u, 0x3352bbe6u, 0x3e119d3fu, 0x3ad08088u, 0x2497d08du, 0x2056cd3au, 0x2d15ebe3u, 0x29d4f654u,
    0xc5a92679u, 0xc1683bceu, 0xcc2b1d17u, 0xc8ea00a0u, 0xd6ad50a5u, 0xd26c4d12u, 0xdf2f6bcbu, 0xdbee767cu,
    0xe3a1cbc1u, 0xe760d676u, 0xea23f0afu, 0xeee2ed18u, 0xf0a5bd1du, 0xf464a0aau, 0xf9278673u, 0xfde69bc4u,
    0x89b8fd09u, 0x8d79e0beu, 0x803ac667u, 0x84fbdbd0u, 0x9abc8bd5u, 0x9e7d9662u, 0x933eb0bbu, 0x97ffad0cu,
    0xafb010b1u, 0xab710d06u, 0xa6322bdfu, 0xa2f33668u, 0xbcb4666du, 0xb8757bdau, 0xb5365d03u, 0xb1f740b4u,
};
}  // namespace
static unsigned int (*vorbis_crc_table_ptr())[256] {
    return &g_vorbis_crc_storage;
}
#define crc_table (*vorbis_crc_table_ptr())

#define STB_VORBIS_NO_STDIO
#if defined(_MSC_VER)
#pragma warning(push)
#pragma warning(disable : 4100 4244 4267 4456 4457 4305 4701 4996)
#endif
#include "stb_vorbis.h"
#undef crc_table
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
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
std::atomic<int> g_fault_countdown{0};
std::atomic<bool> g_selftest_fail{false};
std::atomic<bool> g_vorbis_mapped_gate_armed{false};
std::atomic<bool> g_vorbis_mapped_gate_entered{false};
std::atomic<bool> g_vorbis_mapped_gate_release{true};
std::atomic<bool> g_vorbis_open_gate_armed{false};
std::atomic<bool> g_vorbis_open_gate_entered{false};
std::atomic<bool> g_vorbis_open_gate_release{true};
void vorbis_mapped_gate_wait() {
    if (!g_vorbis_mapped_gate_armed.exchange(false, std::memory_order_acq_rel)) return;
    g_vorbis_mapped_gate_entered.store(true, std::memory_order_release);
    while (!g_vorbis_mapped_gate_release.load(std::memory_order_acquire)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    g_vorbis_mapped_gate_entered.store(false, std::memory_order_release);
}
void vorbis_open_gate_wait() {
    if (!g_vorbis_open_gate_armed.exchange(false, std::memory_order_acq_rel)) return;
    g_vorbis_open_gate_entered.store(true, std::memory_order_release);
    while (!g_vorbis_open_gate_release.load(std::memory_order_acquire)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    g_vorbis_open_gate_entered.store(false, std::memory_order_release);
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
inline void vorbis_open_gate_wait() {}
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
    // CRC state is thread-local (see crc_table redirection above); mapped header/length parsing and open
    // take no global lock, so a stalled next-slot open cannot block current-track seeks or reads.
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    vorbis_open_gate_wait();
#endif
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
    // Seeking validates Ogg page CRCs against this thread's immutable-initialized CRC table; no global lock.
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
void vorbis_open_gate_arm(bool on) {
    g_vorbis_open_gate_entered.store(false, std::memory_order_relaxed);
    g_vorbis_open_gate_release.store(!on, std::memory_order_release);
    g_vorbis_open_gate_armed.store(on, std::memory_order_release);
}
bool vorbis_open_gate_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_vorbis_open_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
void vorbis_open_gate_release() { g_vorbis_open_gate_release.store(true, std::memory_order_release); }
bool vorbis_open_gate_entered() {
    return g_vorbis_open_gate_entered.load(std::memory_order_acquire);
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
void vorbis_open_gate_arm(bool) {}
bool vorbis_open_gate_wait_entered(int) { return false; }
void vorbis_open_gate_release() {}
bool vorbis_open_gate_entered() { return false; }
}  // namespace local_test
#endif

}  // namespace xc

#endif
