#include "media_probe.h"

#include <algorithm>
#include <array>
#include <atomic>
#include <climits>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <new>
#include <set>
#include <string>
#include <thread>
#include <vector>

#include "aac_mf_decoder.h"
#include "bytestore.h"
#include "local_decoder.h"
#include "mp4_demux.h"
#include "opus.h"
#include "pcm_convert.h"
#include "webm.h"

#if defined(_WIN32)
namespace xc {
namespace {
std::mutex g_probe_mu;
std::condition_variable g_probe_cv;
bool g_probe_in_progress = false;
uint64_t g_probe_running_seq = 0;
uint64_t g_probe_completed_seq = 0;
int g_last_mask = kDecoderWebmOpus;

int compute_mask_fresh() {
    int mask = kDecoderWebmOpus;
    try {
        // Fresh MTA verification on both target rates; no permanent latch. ADTS reuses the raw LC MF path.
        if (aac_probe_lc(48000) && aac_probe_lc(44100)) mask |= kDecoderMp4Lc | kDecoderAdtsLc;
    } catch (...) {
    }
    // Every local bit is derived from a compiled and freshly initialized forced-format decode; nothing is
    // advertised unconditionally or cached across calls.
    try {
        if (local_miniaudio_backend_probe(kDecoderWav)) mask |= kDecoderWav;
    } catch (...) {
    }
    try {
        if (local_miniaudio_backend_probe(kDecoderFlac)) mask |= kDecoderFlac;
    } catch (...) {
    }
    try {
        if (local_miniaudio_backend_probe(kDecoderMp3)) mask |= kDecoderMp3;
    } catch (...) {
    }
    try {
        if (local_ogg_opus_probe()) mask |= kDecoderOggOpus;
    } catch (...) {
    }
    try {
        if (vorbis_compiled() && vorbis_self_test()) mask |= kDecoderOggVorbis;
    } catch (...) {
    }
    return mask;
}
}  // namespace
}  // namespace xc
#endif

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
namespace xc {
namespace {
std::atomic<int64_t> g_probe_test_peak_resident{0};
std::atomic<int64_t> g_probe_test_ops{0};
std::atomic<int> g_probe_test_alloc_step{-1};
std::atomic<int> g_probe_test_active_opus{0};
std::mutex g_probe_test_hook_mu;
ProbeTestPathHook g_probe_test_path_hook = nullptr;
void* g_probe_test_path_ctx = nullptr;
void probe_note_op() { g_probe_test_ops.fetch_add(1, std::memory_order_relaxed); }
void probe_note_resident(int64_t n) {
    int64_t cur = g_probe_test_peak_resident.load(std::memory_order_relaxed);
    while (n > cur && !g_probe_test_peak_resident.compare_exchange_weak(
                          cur, n, std::memory_order_relaxed, std::memory_order_relaxed)) {
    }
}
}  // namespace
void aac_test_reset_mask_cache() {
    // Capability verification is intentionally fresh per call; retained as a no-op test hook.
}
void probe_test_reset_stats() {
    g_probe_test_peak_resident.store(0, std::memory_order_relaxed);
    g_probe_test_ops.store(0, std::memory_order_relaxed);
}
int64_t probe_test_peak_resident() { return g_probe_test_peak_resident.load(std::memory_order_relaxed); }
int64_t probe_test_ops() { return g_probe_test_ops.load(std::memory_order_relaxed); }
void probe_test_note_peak(int64_t bytes) { probe_note_resident(bytes); }
void probe_test_set_alloc_fail_step(int step) {
    g_probe_test_alloc_step.store(step, std::memory_order_relaxed);
}
void probe_test_set_path_hook(ProbeTestPathHook hook, void* ctx) {
    std::lock_guard<std::mutex> lk(g_probe_test_hook_mu);
    g_probe_test_path_hook = hook;
    g_probe_test_path_ctx = ctx;
}
int probe_test_active_opus_decoders() {
    return g_probe_test_active_opus.load(std::memory_order_relaxed);
}
}  // namespace xc
#endif

extern "C" uint32_t xc_decoder_mask(void) {
    using namespace xc;
#if defined(_WIN32)
    std::unique_lock<std::mutex> lk(g_probe_mu);
    if (g_probe_in_progress) {
        const uint64_t target = g_probe_running_seq;
        g_probe_cv.wait(lk, [&] { return g_probe_completed_seq >= target; });
        return static_cast<uint32_t>(g_last_mask);
    }
    g_probe_in_progress = true;
    const uint64_t seq = ++g_probe_running_seq;
    lk.unlock();
    // Capability verification (MF MFT, miniaudio backends, libopus, stb_vorbis self-test) runs on an owned
    // worker thread so callers never execute runtime probes on a control/engine lock or UI thread.
    int mask = kDecoderWebmOpus;
    try {
        std::thread th([&] {
            try {
                mask = compute_mask_fresh();
            } catch (...) {
                mask = kDecoderWebmOpus;
            }
        });
        th.join();
    } catch (...) {
        mask = kDecoderWebmOpus;
    }
    lk.lock();
    g_last_mask = mask;
    g_probe_completed_seq = seq;
    g_probe_in_progress = false;
    g_probe_cv.notify_all();
    return static_cast<uint32_t>(mask);
#else
    return static_cast<uint32_t>(kDecoderWebmOpus);
#endif
}

#if defined(_WIN32)

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

namespace xc {
namespace {

constexpr int64_t kProbeResidentCap = 48ll << 20;
constexpr int64_t kProbeMaxWebmCluster = 16ll << 20;
constexpr int64_t kProbeTimelineMsMax = 24ll * 3600 * 1000;
constexpr int64_t kProbeFrames24h = kProbeTimelineMsMax * 48;
constexpr size_t kProbeMaxClusterPackets = kWebmMaxClusterPackets;
constexpr int64_t kProbeMaxPacketMetaBytes = kWebmMaxPacketMetaBytes;
constexpr size_t kProbeMaxCueEntries = kWebmMaxCueEntries;
constexpr int64_t kProbeMaxCueMetadataBytes = kWebmMaxCueMetadataBytes;
constexpr int kMaxProbeDecodeCalls = 8192;
constexpr int kMaxProbeSteps = 200000;
constexpr DWORD kCloudRecallAttrs = FILE_ATTRIBUTE_OFFLINE | 0x00400000u | 0x00040000u;

inline void probe_metric_op() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    probe_note_op();
#endif
}
inline void probe_metric_bytes(int64_t n) {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    probe_note_resident(n);
#else
    (void)n;
#endif
}
bool probe_finite_in_timeline_ms(long double ms) {
    return std::isfinite(static_cast<double>(ms)) && ms >= 0.0L &&
           ms <= static_cast<long double>(kProbeTimelineMsMax);
}
// RFC 8794 section 11.3.1: CRC-32 must be the first child of its parent and appear only once.
bool probe_crc_child_ok(uint32_t id, uint64_t payload_size, size_t child_index, bool* seen_crc) {
    if (id != 0xBFu) return true;
    if (!seen_crc || payload_size != 4 || child_index != 0 || *seen_crc) return false;
    *seen_crc = true;
    return true;
}

bool add_i64(int64_t a, int64_t b, int64_t* out) {
    if ((b > 0 && a > INT64_MAX - b) || (b < 0 && a < INT64_MIN - b)) return false;
    *out = a + b;
    return true;
}

bool mp4_ticks_from_src(int64_t src_frames, uint32_t timescale, uint32_t sample_rate, int64_t* out) {
    if (!out || timescale == 0 || sample_rate == 0 || src_frames < 0) return false;
    const int64_t q = src_frames / sample_rate;
    const int64_t r = src_frames % sample_rate;
    if (q > INT64_MAX / timescale) return false;
    const int64_t qv = q * static_cast<int64_t>(timescale);
    const int64_t rv = r * static_cast<int64_t>(timescale);
    int64_t add = rv / static_cast<int64_t>(sample_rate);
    if ((rv % static_cast<int64_t>(sample_rate)) * 2 >= static_cast<int64_t>(sample_rate)) ++add;
    if (qv > INT64_MAX - add) return false;
    *out = qv + add;
    return true;
}

struct FileHandle {
    HANDLE h = INVALID_HANDLE_VALUE;
    int64_t size = 0;
    FileHandle() = default;
    FileHandle(const FileHandle&) = delete;
    FileHandle& operator=(const FileHandle&) = delete;
    FileHandle(FileHandle&& o) noexcept : h(o.h), size(o.size) {
        o.h = INVALID_HANDLE_VALUE;
        o.size = 0;
    }
    FileHandle& operator=(FileHandle&& o) noexcept {
        if (this != &o) {
            reset();
            h = o.h;
            size = o.size;
            o.h = INVALID_HANDLE_VALUE;
            o.size = 0;
        }
        return *this;
    }
    void reset(HANDLE nh = INVALID_HANDLE_VALUE) {
        if (h != INVALID_HANDLE_VALUE) CloseHandle(h);
        h = nh;
        size = 0;
    }
    ~FileHandle() { reset(); }
};

// Test-only allocation fault injection for the cached probe error/RAII paths (M7).
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
void probe_alloc_point() {
    int v = g_probe_test_alloc_step.load(std::memory_order_relaxed);
    while (v >= 0) {
        if (v == 0) {
            g_probe_test_alloc_step.store(-1, std::memory_order_relaxed);
            throw std::bad_alloc();
        }
        if (g_probe_test_alloc_step.compare_exchange_weak(v, v - 1, std::memory_order_relaxed)) return;
    }
}
void probe_path_hook_point(int point, void* ctx = nullptr) {
    ProbeTestPathHook hook = nullptr;
    void* hook_ctx = nullptr;
    {
        std::lock_guard<std::mutex> lk(g_probe_test_hook_mu);
        hook = g_probe_test_path_hook;
        hook_ctx = g_probe_test_path_ctx;
    }
    if (hook) hook(point, hook_ctx ? hook_ctx : ctx);
}
inline void probe_opus_note(int delta) {
    g_probe_test_active_opus.fetch_add(delta, std::memory_order_relaxed);
}
#else
inline void probe_alloc_point() {}
inline void probe_path_hook_point(int, void* = nullptr) {}
inline void probe_opus_note(int) {}
#endif

bool read_file_exact(HANDLE h, int64_t size, int64_t off, uint8_t* dst, size_t len) {
    if (h == INVALID_HANDLE_VALUE || off < 0 || len == 0 || off > size ||
        static_cast<int64_t>(len) > size - off) {
        return false;
    }
    size_t done = 0;
    while (done < len) {
        LARGE_INTEGER pos{};
        pos.QuadPart = off + static_cast<int64_t>(done);
        if (!SetFilePointerEx(h, pos, nullptr, FILE_BEGIN)) return false;
        const DWORD want = static_cast<DWORD>(std::min<size_t>(len - done, 1u << 20));
        DWORD got = 0;
        if (!ReadFile(h, dst + done, want, &got, nullptr) || got == 0) return false;
        done += got;
    }
    return true;
}

bool read_into_store(HANDLE h, int64_t size, ByteStore& store, int64_t from, int64_t to) {
    if (from < 0 || to <= from || to > size) return false;
    std::vector<uint8_t> buf(static_cast<size_t>(std::min<int64_t>(to - from, 256 * 1024)));
    int64_t p = from;
    while (p < to) {
        const size_t n = static_cast<size_t>(std::min<int64_t>(to - p, static_cast<int64_t>(buf.size())));
        if (!read_file_exact(h, size, p, buf.data(), n)) return false;
        store.write(p, buf.data(), n);
        p += static_cast<int64_t>(n);
    }
    return true;
}

// R4/R21: page-aware probe retention. Keeps the active parser pin and/or the requested range, counting
// page zero and both rounded page endpoints against the 48 MiB compressed budget; never keeps a 192-page
// interval plus page zero (that would be 193 pages / 48.25 MiB).
void cap_probe_store(ByteStore& store, int64_t size, int64_t near_from, int64_t near_to,
                     const int64_t* pin_from = nullptr, const int64_t* pin_to = nullptr) {
    if (size <= 0) return;
    const int64_t P = ByteStore::kPage;
    auto fits = [&](int64_t a, int64_t b) -> bool {
        if (a < 0) a = 0;
        if (b > size) b = size;
        if (b <= a) return false;
        const int64_t pa = a / P;
        const int64_t pb = (b - 1) / P;
        int64_t total = std::min<int64_t>(size, (pb + 1) * P) - pa * P;
        if (pa > 0) total += std::min<int64_t>(size, P);
        return total <= kProbeResidentCap;
    };
    int64_t keep_a = 0, keep_b = 0;
    bool have_keep = false;
    if (pin_from && pin_to && *pin_to > *pin_from && fits(*pin_from, *pin_to)) {
        keep_a = *pin_from;
        keep_b = *pin_to;
        have_keep = true;
        if (near_to > near_from) {
            const int64_t na = std::min(keep_a, near_from);
            const int64_t nb = std::max(keep_b, near_to);
            if (fits(na, nb)) {
                keep_a = na;
                keep_b = nb;
            }
        }
    } else if (near_to > near_from && fits(near_from, near_to)) {
        keep_a = near_from;
        keep_b = near_to;
        have_keep = true;
    } else if (near_to > near_from) {
        // Too large for one interval: keep the largest prefix around near_from that fits pages.
        int64_t lo = near_from;
        int64_t hi = std::min<int64_t>(size, near_to);
        for (int i = 0; i < 40 && hi - lo > 1; ++i) {
            const int64_t mid = lo + (hi - lo) / 2;
            if (fits(near_from, mid)) lo = mid;
            else hi = mid;
        }
        if (lo > near_from && fits(near_from, lo)) {
            keep_a = near_from;
            keep_b = lo;
            have_keep = true;
        }
    }
    if (have_keep) {
        store.evict_outside(keep_a, keep_b);
    } else {
        store.evict_outside(size, size);
    }
}

// ---- H16 path / handle contract ----
bool is_reserved_component(const std::wstring& comp) {
    if (comp.empty()) return true;
    if (comp.back() == L' ' || comp.back() == L'.') return true;  // Win32 strips these into an alias
    std::wstring base = comp.substr(0, comp.find(L'.'));
    while (!base.empty() && base.back() == L' ') base.pop_back();
    if (base.empty()) return true;
    for (auto& c : base) {
        if (c >= L'a' && c <= L'z') c = static_cast<wchar_t>(c - L'a' + L'A');
    }
    if (base == L"CON" || base == L"PRN" || base == L"AUX" || base == L"NUL" || base == L"CONIN$" ||
        base == L"CONOUT$") {
        return true;
    }
    if (base.size() == 4 && (base.rfind(L"COM", 0) == 0 || base.rfind(L"LPT", 0) == 0) && base[3] >= L'1' &&
        base[3] <= L'9') {
        return true;
    }
    return false;
}

// Lexical path validation only: never touches the filesystem (drive-type check and the verified handle chain
// run afterwards). 8.3 short aliases are resolved per component inside walk_parent_chain() after the parent
// handles are opened/pinned, not via a full-path GetLongPathNameW() pre-walk.
bool path_form_allowed(const wchar_t* path, size_t len, std::wstring* normalized_out) {
    probe_alloc_point();
    if (len == 0 || len > 32767) return false;
    // Reject UNC, device namespaces, root-relative and drive-relative forms before touching the filesystem.
    if (!((path[0] >= L'A' && path[0] <= L'Z') || (path[0] >= L'a' && path[0] <= L'z'))) return false;
    if (path[1] != L':' || (path[2] != L'\\' && path[2] != L'/')) return false;
    if (len <= 3) return false;  // drive root is not a file path
    std::wstring norm;
    probe_alloc_point();
    norm.reserve(len);
    norm.push_back(path[0]);
    norm.push_back(L':');
    norm.push_back(L'\\');
    size_t i = 3;
    bool last_sep = true;
    while (i < len) {
        wchar_t c = path[i++];
        if (c == L'/') c = L'\\';
        if (c < 0x20) return false;
        if (c == L':' || c == L'*' || c == L'?' || c == L'"' || c == L'<' || c == L'>' || c == L'|') return false;
        if (c == L'\\') {
            if (last_sep) return false;  // empty component / double separator
            norm.push_back(c);
            last_sep = true;
            continue;
        }
        last_sep = false;
        norm.push_back(c);
    }
    if (last_sep) return false;  // trailing separator
    // Reject "." / ".." components (traversal / alias).
    size_t seg = 3;
    while (seg <= norm.size()) {
        probe_alloc_point();
        size_t slash = norm.find(L'\\', seg);
        std::wstring comp = norm.substr(seg, (slash == std::wstring::npos ? norm.size() : slash) - seg);
        if (comp == L"." || comp == L".." || is_reserved_component(comp)) return false;
        if (slash == std::wstring::npos) break;
        seg = slash + 1;
    }
    *normalized_out = norm;
    return true;
}

bool same_path_ci(const std::wstring& a, const std::wstring& b) {
    if (a.size() != b.size()) return false;
    return CompareStringOrdinal(a.c_str(), static_cast<int>(a.size()), b.c_str(), static_cast<int>(b.size()),
                                TRUE) == CSTR_EQUAL;
}

std::wstring final_path_of(HANDLE h) {
    probe_alloc_point();
    DWORD need = GetFinalPathNameByHandleW(h, nullptr, 0, FILE_NAME_NORMALIZED | VOLUME_NAME_DOS);
    if (need == 0) return {};
    probe_alloc_point();
    std::vector<wchar_t> buf(need + 1, 0);
    const DWORD n = GetFinalPathNameByHandleW(h, buf.data(), need + 1, FILE_NAME_NORMALIZED | VOLUME_NAME_DOS);
    if (n == 0 || n > need) return {};
    probe_alloc_point();
    std::wstring s(buf.data(), n);
    if (s.rfind(L"\\\\?\\", 0) == 0) s = s.substr(4);
    for (auto& ch : s) {
        if (ch == L'/') ch = L'\\';
    }
    return s;
}

// ---- WebM probe: bounded direct structural scan + physical first/last Opus endpoint decode ----
// R20/R21: headers are read into fixed scratch storage, every file read is accounted against a total
// probe I/O cap, element sizes are bounded before any allocation, cues are never trusted for endpoint
// coverage, and physical first/last clusters are decoded independently with immediate error propagation.
constexpr int64_t kProbeWebmIoCap = 64ll << 20;

struct ProbeIo {
    HANDLE h = INVALID_HANDLE_VALUE;
    int64_t size = 0;
    int64_t total = 0;
    bool budget_exceeded = false;
    bool read(int64_t off, void* dst, size_t len) {
        if (len == 0) return true;
        if (off < 0 || off > size || static_cast<int64_t>(len) > size - off) return false;
        if (total > kProbeWebmIoCap - static_cast<int64_t>(len)) {
            budget_exceeded = true;
            return false;
        }
        if (!read_file_exact(h, size, off, static_cast<uint8_t*>(dst), len)) return false;
        total += static_cast<int64_t>(len);
        return true;
    }
};

bool probe_ebml_header_ex(ProbeIo& io, int64_t pos, ebml::Header* eh, int64_t* end_off, int* err) {
    if (err) *err = 0;
    if (pos < 0 || pos >= io.size) {
        if (err) *err = 1;
        return false;
    }
    uint8_t hb[12];
    const size_t n = static_cast<size_t>(std::min<int64_t>(12, io.size - pos));
    if (!io.read(pos, hb, n)) {
        if (err) *err = 2;
        return false;
    }
    bool invalid = false;
    if (!ebml::read_header(hb, n, eh, &invalid) || invalid || eh->id == 0 || eh->len <= 0) {
        if (err) *err = 1;
        return false;
    }
    if (eh->size == ebml::kUnknownSize) {
        *end_off = io.size;
        return true;
    }
    if (eh->size > static_cast<uint64_t>(INT64_MAX)) {
        if (err) *err = 1;
        return false;
    }
    const int64_t body = static_cast<int64_t>(eh->size);
    if (pos > io.size - eh->len) {
        if (err) *err = 1;
        return false;
    }
    const int64_t payload = pos + eh->len;
    if (body > io.size - payload) {
        if (err) *err = 1;
        return false;
    }
    *end_off = payload + body;
    return true;
}

bool probe_ebml_header(ProbeIo& io, int64_t pos, ebml::Header* eh, int64_t* end_off) {
    int err = 0;
    return probe_ebml_header_ex(io, pos, eh, end_off, &err);
}

bool probe_read_body(ProbeIo& io, int64_t off, int64_t len, int64_t max_len, std::vector<uint8_t>* out,
                     int* rc, int64_t base_scratch_bytes = 0) {
    if (len <= 0 || len > max_len || off < 0 || off > io.size || len > io.size - off) {
        *rc = kProbeInvalid;
        return false;
    }
    out->resize(static_cast<size_t>(len));
    probe_metric_bytes(base_scratch_bytes + static_cast<int64_t>(out->capacity()));
    if (!io.read(off, out->data(), out->size())) {
        *rc = io.budget_exceeded ? kProbeInvalid : kProbeIo;
        return false;
    }
    return true;
}

bool probe_parse_info(const std::vector<uint8_t>& body, WebmHeader* wh) {
    size_t p = 0;
    size_t child_index = 0;
    bool seen_crc = false;
    bool have_duration = false;
    double duration_units = 0.0;
    uint64_t scale = 1000000;
    while (p < body.size()) {
        probe_metric_op();
        ebml::Header eh{};
        bool inv = false;
        if (!ebml::read_header(body.data() + p, body.size() - p, &eh, &inv) || inv ||
            eh.size == ebml::kUnknownSize || eh.len > body.size() - p ||
            eh.size > body.size() - p - eh.len) {
            return false;
        }
        if (!probe_crc_child_ok(eh.id, eh.size, child_index, &seen_crc)) return false;
        const size_t end = p + eh.len + static_cast<size_t>(eh.size);
        if (eh.id == ebml::kTimecodeScale) {
            if (eh.size == 0 || eh.size > 8) return false;
            const uint64_t v = ebml::read_uint(body.data() + p + eh.len, static_cast<size_t>(eh.size));
            if (v == 0 || v > static_cast<uint64_t>(kProbeTimelineMsMax) * 1000000ULL) return false;
            scale = v;
        } else if (eh.id == ebml::kDuration) {
            if (eh.size != 4 && eh.size != 8) return false;
            const double d = ebml::read_float(body.data() + p + eh.len, static_cast<size_t>(eh.size));
            if (!(d >= 0.0) || !std::isfinite(d)) return false;
            duration_units = d;
            have_duration = true;
        }
        p = end;
        ++child_index;
    }
    wh->timecode_scale = scale;
    if (have_duration) {
        const long double ms = static_cast<long double>(duration_units) * static_cast<long double>(scale) /
                               1.0e6L;
        if (!probe_finite_in_timeline_ms(ms)) return false;
        wh->duration_units = duration_units;
    } else {
        wh->duration_units = 0.0;
    }
    wh->have_info = true;
    return true;
}

bool probe_parse_tracks(const std::vector<uint8_t>& body, WebmHeader* wh, int* rc) {
    size_t p = 0;
    size_t outer_index = 0;
    bool outer_seen_crc = false;
    int track_count = 0;
    const size_t entries_pos = p;
    while (p < body.size()) {
        ebml::Header th{};
        bool inv = false;
        if (!ebml::read_header(body.data() + p, body.size() - p, &th, &inv) || inv ||
            th.size == ebml::kUnknownSize || th.len > body.size() - p ||
            th.size > body.size() - p - th.len) {
            *rc = kProbeInvalid;
            return false;
        }
        if (!probe_crc_child_ok(th.id, th.size, outer_index, &outer_seen_crc)) {
            *rc = kProbeInvalid;
            return false;
        }
        const size_t tend = p + th.len + static_cast<size_t>(th.size);
        if (th.id == ebml::kTrackEntry) {
            ++track_count;
            uint64_t number = 0, type = 0, delay = 0;
            std::string codec;
            const uint8_t* priv = nullptr;
            size_t priv_n = 0;
            size_t q = p + th.len;
            size_t child_index = 0;
            bool seen_crc = false;
            while (q < tend) {
                ebml::Header ch{};
                bool cinv = false;
                if (!ebml::read_header(body.data() + q, tend - q, &ch, &cinv) || cinv ||
                    ch.size == ebml::kUnknownSize || ch.len > tend - q ||
                    ch.size > tend - q - ch.len) {
                    *rc = kProbeInvalid;
                    return false;
                }
                if (!probe_crc_child_ok(ch.id, ch.size, child_index, &seen_crc)) {
                    *rc = kProbeInvalid;
                    return false;
                }
                const size_t cend = q + ch.len + static_cast<size_t>(ch.size);
                if (ch.id == ebml::kTrackNumber) {
                    number = ebml::read_uint(body.data() + q + ch.len, static_cast<size_t>(ch.size));
                } else if (ch.id == ebml::kTrackType) {
                    type = ebml::read_uint(body.data() + q + ch.len, static_cast<size_t>(ch.size));
                } else if (ch.id == ebml::kCodecID) {
                    codec.assign(reinterpret_cast<const char*>(body.data() + q + ch.len),
                                 static_cast<size_t>(ch.size));
                } else if (ch.id == ebml::kCodecPrivate) {
                    priv = body.data() + q + ch.len;
                    priv_n = static_cast<size_t>(ch.size);
                } else if (ch.id == 0x56AA) {  // CodecDelay
                    delay = ebml::read_uint(body.data() + q + ch.len, static_cast<size_t>(ch.size));
                }
                q = cend;
                ++child_index;
            }
            while (!codec.empty() && codec.back() == '\0') codec.pop_back();
            if (type != 2 || codec != "A_OPUS") {
                *rc = kProbeUnsupported;  // video/subtitle/other codec tracks fail closed
                return false;
            }
            if (!priv || priv_n < 19 || std::memcmp(priv, "OpusHead", 8) != 0) {
                *rc = kProbeInvalid;
                return false;
            }
            const int channels = priv[9];
            const int pre_skip = priv[10] | (priv[11] << 8);
            const int mapping = priv[18];
            if (channels < 1 || channels > 2 || mapping != 0) {
                *rc = kProbeUnsupported;
                return false;
            }
            if (number == 0) {
                *rc = kProbeInvalid;
                return false;
            }
            if (delay > static_cast<uint64_t>(kProbeTimelineMsMax) * 1000000ULL) {
                *rc = kProbeInvalid;
                return false;
            }
            wh->track_number = number;
            wh->channels = channels;
            wh->pre_skip = pre_skip;
            wh->codec_delay_ns = static_cast<int64_t>(delay);
        }
        p = tend;
        ++outer_index;
    }
    (void)entries_pos;
    if (track_count != 1) {
        *rc = kProbeUnsupported;
        return false;
    }
    wh->have_tracks = true;
    return true;
}

class ProbeScanIo : public WebmScanIo {
public:
    explicit ProbeScanIo(ProbeIo& io) : io_(io) {}
    int64_t size() const override { return io_.size; }
    int header(int64_t pos, ebml::Header* eh, int64_t* end_off) override {
        probe_metric_op();
        if (pos < 0 || pos >= io_.size || !eh) return -1;
        uint8_t hb[12];
        const size_t n = static_cast<size_t>(std::min<int64_t>(12, io_.size - pos));
        if (!io_.read(pos, hb, n)) {
            io_error_ = true;
            return -1;
        }
        bool invalid = false;
        if (!ebml::read_header(hb, n, eh, &invalid) || invalid || eh->id == 0 || eh->len <= 0) return -1;
        if (eh->size == ebml::kUnknownSize) {
            *end_off = -1;
            return 1;
        }
        if (eh->size > static_cast<uint64_t>(INT64_MAX)) return -1;
        if (static_cast<int64_t>(eh->len) > io_.size - pos) return -1;
        const int64_t payload = pos + static_cast<int64_t>(eh->len);
        const int64_t body = static_cast<int64_t>(eh->size);
        if (body > io_.size - payload) return -1;
        *end_off = payload + body;
        return 1;
    }
    int read(int64_t pos, uint8_t* dst, size_t n) override {
        probe_metric_op();
        if (n == 0) return 1;
        if (pos < 0 || pos > io_.size || static_cast<int64_t>(n) > io_.size - pos) return -1;
        if (!io_.read(pos, dst, n)) {
            io_error_ = true;
            return -1;
        }
        return 1;
    }
    bool io_error() const { return io_error_; }
private:
    ProbeIo& io_;
    bool io_error_ = false;
};

bool probe_vint_raw(const uint8_t* d, size_t n, size_t* p, uint64_t* out, int* len) {
    if (!d || !p || *p >= n) return false;
    const uint8_t first = d[*p];
    if (first == 0) return false;
    int l = 1;
    uint8_t mask = 0x80;
    while (l <= 8 && (first & mask) == 0) {
        mask >>= 1;
        ++l;
    }
    if (l > 8 || *p + static_cast<size_t>(l) > n) return false;
    uint64_t v = first & (mask - 1);
    for (int i = 1; i < l; ++i) v = (v << 8) | d[*p + static_cast<size_t>(i)];
    *p += static_cast<size_t>(l);
    if (out) *out = v;
    if (len) *len = l;
    return true;
}

bool probe_parse_cluster_block(const uint8_t* buf_base, const uint8_t* body, size_t bn, const WebmHeader& wh,
                               int64_t cluster_file_off, int64_t cluster_tc, int64_t discard_ns,
                               int64_t* packet_meta_bytes, std::vector<OpusPacket>* packets,
                               int64_t scratch_base = 0, size_t* cap_slots = nullptr) {
    if (!body || bn < 4 || !packets || !packet_meta_bytes) return false;
    size_t bp = 0;
    uint64_t track = 0;
    int tlen = 0;
    if (!probe_vint_raw(body, bn, &bp, &track, &tlen) || tlen <= 0) return false;
    if (track != wh.track_number) return false;
    if (bn - bp < 3) return false;
    const int16_t rel = static_cast<int16_t>((static_cast<uint16_t>(body[bp]) << 8) | body[bp + 1]);
    const uint8_t flags = body[bp + 2];
    bp += 3;
    const int lacing = (flags >> 1) & 3;
    size_t frame_count = 1;
    std::array<size_t, 256> fsz{};
    if (lacing != 0) {
        if (bp >= bn) return false;
        frame_count = static_cast<size_t>(body[bp]) + 1;
        // M9: a lacing flag with declared frame count 1 is malformed/ambiguous; reject it.
        if (frame_count < 2 || frame_count > 256) return false;
        ++bp;
    }
    if (bp >= bn) return false;
    const size_t remaining = bn - bp;
    if (lacing == 0) {
        fsz[0] = remaining;
    } else if (lacing == 2) {
        // RFC 9559 fixed-size lacing: exact divisibility by the declared frame count.
        if (frame_count == 0 || remaining % frame_count != 0) return false;
        const size_t each = remaining / frame_count;
        if (each == 0) return false;
        for (size_t i = 0; i < frame_count; ++i) fsz[i] = each;
    } else if (lacing == 1) {
        // Xiph lacing: count-1 byte-summed sizes, last frame takes the remaining bytes.
        size_t used = 0;
        for (size_t i = 0; i + 1 < frame_count; ++i) {
            uint64_t s = 0;
            bool done = false;
            while (bp < bn) {
                const uint8_t v = body[bp++];
                s += v;
                if (s > 1048576) return false;
                if (v != 255) {
                    done = true;
                    break;
                }
            }
            if (!done || s == 0) return false;
            fsz[i] = static_cast<size_t>(s);
            used += fsz[i];
            if (used > 16u * 1024u * 1024u) return false;
        }
        const size_t rem_payload = bn - bp;
        if (used >= rem_payload) return false;
        fsz[frame_count - 1] = rem_payload - used;
    } else if (lacing == 3) {
        // RFC 9559 EBML lacing: first size unsigned vint, subsequent sizes signed deltas around bias.
        size_t used = 0;
        int64_t prev = 0;
        for (size_t i = 0; i + 1 < frame_count; ++i) {
            uint64_t raw = 0;
            int vl = 0;
            if (!probe_vint_raw(body, bn, &bp, &raw, &vl) || vl <= 0 || vl > 8) return false;
            // M9: lace integers are not EBML element sizes; all-ones values are valid (one-byte 0xFF
            // encodes first size 127 or signed delta +64 after the bias).
            int64_t sz = 0;
            if (i == 0) {
                if (raw == 0 || raw > static_cast<uint64_t>(INT64_MAX)) return false;
                sz = static_cast<int64_t>(raw);
            } else {
                const int64_t bias = (int64_t(1) << (7 * vl - 1)) - 1;
                if (raw > static_cast<uint64_t>(INT64_MAX)) return false;
                const int64_t delta = static_cast<int64_t>(raw) - bias;
                if ((delta > 0 && prev > INT64_MAX - delta) || (delta < 0 && prev < INT64_MIN - delta)) {
                    return false;
                }
                sz = prev + delta;
            }
            if (sz <= 0 || sz > 1048576) return false;
            prev = sz;
            fsz[i] = static_cast<size_t>(sz);
            used += fsz[i];
            if (used > 16u * 1024u * 1024u) return false;
        }
        const size_t rem_payload = bn - bp;
        if (used >= rem_payload) return false;
        fsz[frame_count - 1] = rem_payload - used;
    } else {
        return false;
    }
    size_t total_payload = 0;
    for (size_t i = 0; i < frame_count; ++i) {
        if (fsz[i] == 0 || fsz[i] > kWebmMaxLacedFrameBytes) return false;
        if (static_cast<int64_t>(total_payload) > kWebmMaxLacedPayloadBytes - static_cast<int64_t>(fsz[i])) {
            return false;
        }
        total_payload += fsz[i];
    }
    if (packets->size() + frame_count > kProbeMaxClusterPackets) return false;
    if (frame_count > SIZE_MAX / sizeof(OpusPacket)) return false;
    const int64_t add_meta = static_cast<int64_t>(frame_count * sizeof(OpusPacket));
    if (*packet_meta_bytes > kProbeMaxPacketMetaBytes - add_meta) return false;

    const int64_t rel64 = static_cast<int64_t>(rel);
    if ((rel64 > 0 && cluster_tc > INT64_MAX - rel64) ||
        (rel64 < 0 && cluster_tc < INT64_MIN - rel64)) {
        return false;
    }
    const int64_t units = cluster_tc + rel64;
    const long double samples_per_unit =
        static_cast<long double>(wh.timecode_scale) * 48000.0L / 1.0e9L;
    if (!(samples_per_unit > 0.0L) || !std::isfinite(static_cast<double>(samples_per_unit))) return false;
    const long double raw_start = static_cast<long double>(units) * samples_per_unit;
    if (!std::isfinite(static_cast<double>(raw_start)) || raw_start < -static_cast<long double>(kProbeFrames24h) ||
        raw_start > static_cast<long double>(kProbeFrames24h) * 2.0L) {
        return false;
    }
    const uint8_t* first_ptr = body + bp;
    if (fsz.empty() || fsz[0] == 0 || fsz[0] > (1u << 20)) return false;
    int first_nb = opus_packet_get_nb_samples(first_ptr, static_cast<opus_int32>(fsz[0]), 48000);
    if (first_nb <= 0 || first_nb > 5760) return false;
    int64_t start = sample_start(units, samples_per_unit, wh.pre_skip, first_nb);
    if (start < -kProbeFrames24h || start > kProbeFrames24h * 2) return false;
    size_t rel_off = static_cast<size_t>(first_ptr - buf_base);
    const size_t packet_start = packets->size();
    for (size_t i = 0; i < frame_count; ++i) {
        if (fsz[i] == 0 || fsz[i] > (1u << 20)) return false;
        const uint8_t* fp = body + bp;
        const int nb = opus_packet_get_nb_samples(fp, static_cast<opus_int32>(fsz[i]), 48000);
        if (nb <= 0 || nb > 5760) return false;
        OpusPacket pk;
        pk.offset = cluster_file_off + static_cast<int64_t>(rel_off);
        pk.size = static_cast<uint32_t>(fsz[i]);
        pk.start = start;
        pk.frames = nb;
        pk.trim_end = 0;
        start += nb;
        if (start > kProbeFrames24h * 3) return false;
        packets->push_back(pk);
        if (cap_slots) *cap_slots = packets->capacity();
        if (scratch_base > 0) {
            probe_metric_bytes(scratch_base + static_cast<int64_t>(packets->capacity() * sizeof(OpusPacket)));
        }
        bp += fsz[i];
        rel_off += fsz[i];
    }
    if (discard_ns > 0) {
        if (discard_ns > kProbeTimelineMsMax * 1000000LL) return false;
        if (!webm_distribute_discard_padding(packets->data() + packet_start, frame_count, discard_ns)) return false;
    }
    *packet_meta_bytes += add_meta;
    return true;
}

struct ProbeCuePoint {
    uint64_t cluster_pos = 0;  // relative to segment_data
    uint64_t time_units = 0;
    bool have_time = false;
};

bool probe_cue_charge(size_t* entries, int64_t* meta_bytes, int64_t bytes) {
    if (!entries || !meta_bytes || bytes < 0) return false;
    if (*entries >= kProbeMaxCueEntries) return false;
    if (*meta_bytes > kProbeMaxCueMetadataBytes - bytes) return false;
    ++*entries;
    *meta_bytes += bytes;
    return true;
}


bool probe_read_ebml_strict(const uint8_t* body, size_t pos, size_t limit, ebml::Header* h) {
    if (!body || !h || pos >= limit) return false;
    bool inv = false;
    if (!ebml::read_header(body + pos, limit - pos, h, &inv) || inv || h->id == 0 || h->len <= 0 ||
        h->size == ebml::kUnknownSize || static_cast<size_t>(h->len) > limit - pos ||
        h->size > limit - pos - static_cast<size_t>(h->len)) {
        return false;
    }
    return true;
}

// H10/H11: strict bounded Cues parser matching the effective playback index: one CueTrackPositions and
// one unambiguous CueClusterPosition per CuePoint, no duplicate/ambiguous positions, aggregate entry and
// metadata budgets charged before any insertion, and scaled CueTime range checked at insertion.
struct ProbeCueScratchNote {
    int64_t base = 0;
    const std::vector<ProbeCuePoint>* points = nullptr;
    ~ProbeCueScratchNote() {
        if (points) {
            probe_metric_bytes(base + static_cast<int64_t>(points->capacity() * sizeof(ProbeCuePoint)));
        }
    }
};

bool probe_parse_cues_body(const uint8_t* body, size_t n, int64_t segment_data, int64_t segment_end,
                           std::vector<ProbeCuePoint>* points, size_t* entry_count, int64_t* meta_bytes, int* rc,
                           int64_t base_scratch_bytes = 0) {
    if (!body || !points || !entry_count || !meta_bytes || segment_end < segment_data) {
        *rc = kProbeInvalid;
        return false;
    }
    ProbeCueScratchNote cue_note{base_scratch_bytes, points};
    const uint64_t seg_len = static_cast<uint64_t>(segment_end - segment_data);
    size_t p = 0;
    size_t direct_children = 0;
    bool direct_seen_crc = false;
    while (p < n) {
        probe_metric_op();
        ebml::Header ph{};
        if (!probe_read_ebml_strict(body, p, n, &ph)) {
            *rc = kProbeInvalid;
            return false;
        }
        if (!probe_crc_child_ok(ph.id, ph.size, static_cast<size_t>(p), &direct_seen_crc)) {
            *rc = kProbeInvalid;
            return false;
        }
        if (!webm_cue_direct_child_charge(&direct_children)) {
            *rc = kProbeInvalid;
            return false;
        }
        const size_t pend = p + static_cast<size_t>(ph.len) + static_cast<size_t>(ph.size);
        if (ph.id == 0xBB) {  // CuePoint
            int64_t cb = 0;
            if (!webm_cue_element_bytes(ph.len, ph.size, &cb) ||
                !probe_cue_charge(entry_count, meta_bytes, cb)) {
                *rc = kProbeInvalid;
                return false;
            }
            size_t q = p + static_cast<size_t>(ph.len);
            int cue_times = 0;
            int track_positions = 0;
            bool have_pos = false;
            uint64_t cluster_pos = 0;
            uint64_t raw_time = 0;
            bool have_time = false;
            size_t q_guard = 0;
            bool q_seen_crc = false;
            while (q < pend) {
                if (++q_guard > kProbeMaxCueEntries) {
                    *rc = kProbeInvalid;
                    return false;
                }
                probe_metric_op();
                ebml::Header ch{};
                if (!probe_read_ebml_strict(body, q, pend, &ch)) {
                    *rc = kProbeInvalid;
                    return false;
                }
                const size_t cend = q + static_cast<size_t>(ch.len) + static_cast<size_t>(ch.size);
                if (!probe_crc_child_ok(ch.id, ch.size, static_cast<size_t>(q - (p + static_cast<size_t>(ph.len))),
                                        &q_seen_crc)) {
                    *rc = kProbeInvalid;
                    return false;
                }
                if (ch.id == 0xB3) {  // CueTime
                    if (++cue_times > 1 || ch.size < 1 || ch.size > 8) {
                        *rc = kProbeInvalid;
                        return false;
                    }
                    int64_t cb = 0;
                    if (!webm_cue_element_bytes(ch.len, ch.size, &cb) ||
                        !probe_cue_charge(entry_count, meta_bytes, cb)) {
                        *rc = kProbeInvalid;
                        return false;
                    }
                    raw_time = ebml::read_uint(body + q + ch.len, static_cast<size_t>(ch.size));
                    if (raw_time > static_cast<uint64_t>(INT64_MAX)) {
                        *rc = kProbeInvalid;
                        return false;
                    }
                    have_time = true;
                } else if (ch.id == 0xB7) {  // CueTrackPositions
                    if (++track_positions > 1) {
                        *rc = kProbeInvalid;
                        return false;
                    }
                    int64_t cb = 0;
                    if (!webm_cue_element_bytes(ch.len, ch.size, &cb) ||
                        !probe_cue_charge(entry_count, meta_bytes, cb)) {
                        *rc = kProbeInvalid;
                        return false;
                    }
                    int pos_count = 0;
                    size_t r = q + static_cast<size_t>(ch.len);
                    const size_t rend = cend;
                    size_t r_guard = 0;
                    bool r_seen_crc = false;
                    while (r < rend) {
                        if (++r_guard > kProbeMaxCueEntries) {
                            *rc = kProbeInvalid;
                            return false;
                        }
                        probe_metric_op();
                        ebml::Header sh{};
                        if (!probe_read_ebml_strict(body, r, rend, &sh)) {
                            *rc = kProbeInvalid;
                            return false;
                        }
                        const size_t send = r + static_cast<size_t>(sh.len) + static_cast<size_t>(sh.size);
                        if (!probe_crc_child_ok(sh.id, sh.size, static_cast<size_t>(r - (q + static_cast<size_t>(ch.len))),
                                                &r_seen_crc)) {
                            *rc = kProbeInvalid;
                            return false;
                        }
                        if (sh.id == 0xF1) {  // CueClusterPosition
                            if (++pos_count > 1 || sh.size < 1 || sh.size > 8) {
                                *rc = kProbeInvalid;
                                return false;
                            }
                            int64_t cb = 0;
                            if (!webm_cue_element_bytes(sh.len, sh.size, &cb) ||
                                !probe_cue_charge(entry_count, meta_bytes, cb)) {
                                *rc = kProbeInvalid;
                                return false;
                            }
                            const uint64_t v = ebml::read_uint(body + r + sh.len, static_cast<size_t>(sh.size));
                            if (v > static_cast<uint64_t>(INT64_MAX) || seg_len == 0 || v >= seg_len) {
                                *rc = kProbeInvalid;
                                return false;
                            }
                            cluster_pos = v;
                            have_pos = true;
                        }
                        r = send;
                    }
                }
                q = cend;
            }
            if (track_positions != 1 || !have_pos || cue_times != 1 || !have_time) {
                *rc = kProbeInvalid;
                return false;
            }
            points->push_back(ProbeCuePoint{cluster_pos, raw_time, have_time});
            probe_metric_bytes(base_scratch_bytes +
                               static_cast<int64_t>(points->capacity() * sizeof(ProbeCuePoint)));
        }
        p = pend;
    }
    return true;
}

bool probe_parse_seekhead_body(const uint8_t* body, size_t n, bool* have_cues_pos, uint64_t* cues_pos,
                               int* rc) {
    if (!body || !have_cues_pos || !cues_pos) {
        *rc = kProbeInvalid;
        return false;
    }
    size_t p = 0;
    size_t guard = 0;
    bool outer_seen_crc = false;
    while (p < n) {
        probe_metric_op();
        if (++guard > kProbeMaxCueEntries) {
            *rc = kProbeInvalid;
            return false;
        }
        ebml::Header eh{};
        if (!probe_read_ebml_strict(body, p, n, &eh)) {
            *rc = kProbeInvalid;
            return false;
        }
        const size_t eend = p + static_cast<size_t>(eh.len) + static_cast<size_t>(eh.size);
        if (!probe_crc_child_ok(eh.id, eh.size, static_cast<size_t>(p), &outer_seen_crc)) {
            *rc = kProbeInvalid;
            return false;
        }
        if (eh.id == 0x4DBB) {  // Seek
            size_t q = p + static_cast<size_t>(eh.len);
            uint64_t sid = 0, spos = 0;
            bool have_id = false, have_pos = false;
            bool inner_seen_crc = false;
            while (q < eend) {
                probe_metric_op();
                ebml::Header sh{};
                if (!probe_read_ebml_strict(body, q, eend, &sh)) {
                    *rc = kProbeInvalid;
                    return false;
                }
                const size_t send = q + static_cast<size_t>(sh.len) + static_cast<size_t>(sh.size);
                if (!probe_crc_child_ok(sh.id, sh.size, static_cast<size_t>(q - (p + static_cast<size_t>(eh.len))),
                                        &inner_seen_crc)) {
                    *rc = kProbeInvalid;
                    return false;
                }
                if (sh.id == 0x53AB) {  // SeekID
                    if (have_id || sh.size < 1 || sh.size > 4) {
                        *rc = kProbeInvalid;
                        return false;
                    }
                    sid = ebml::read_uint(body + q + sh.len, static_cast<size_t>(sh.size));
                    have_id = true;
                } else if (sh.id == 0x53AC) {  // SeekPosition
                    if (have_pos || sh.size < 1 || sh.size > 8) {
                        *rc = kProbeInvalid;
                        return false;
                    }
                    spos = ebml::read_uint(body + q + sh.len, static_cast<size_t>(sh.size));
                    if (spos > static_cast<uint64_t>(INT64_MAX)) {
                        *rc = kProbeInvalid;
                        return false;
                    }
                    have_pos = true;
                }
                q = send;
            }
            if (have_id && sid == 0x1C53BB6Bu && have_pos) {  // Cues
                if (*have_cues_pos) {
                    *rc = kProbeInvalid;  // competing/duplicate Cues references
                    return false;
                }
                *have_cues_pos = true;
                *cues_pos = spos;
            }
        }
        p = eend;
    }
    return true;
}

struct ProbeScratchNote {
    int64_t base = 0;
    const size_t* slots = nullptr;
    ~ProbeScratchNote() {
        if (slots) probe_metric_bytes(base + static_cast<int64_t>(*slots * sizeof(OpusPacket)));
        else probe_metric_bytes(base);
    }
};

bool probe_parse_cluster_strict(const uint8_t* buf, size_t n, int64_t file_off, const WebmHeader& wh, Cluster* c,
                                int* rc, int64_t* packet_meta_bytes, int64_t scratch_base = 0) {
    if (!buf || n == 0 || !c || !packet_meta_bytes) {
        *rc = kProbeInvalid;
        return false;
    }
    size_t packet_capacity_slots = 0;
    ProbeScratchNote scratch_note{scratch_base, &packet_capacity_slots};
    ebml::Header ch{};
    bool inv = false;
    if (!ebml::read_header(buf, n, &ch, &inv) || inv || ch.id != ebml::kCluster || ch.len <= 0 ||
        static_cast<size_t>(ch.len) > n) {
        *rc = kProbeInvalid;
        return false;
    }
    size_t pay_end = n;
    if (ch.size != ebml::kUnknownSize) {
        if (ch.size > n - static_cast<size_t>(ch.len) ||
            static_cast<size_t>(ch.len) + static_cast<size_t>(ch.size) != n) {
            *rc = kProbeInvalid;
            return false;
        }
        pay_end = static_cast<size_t>(ch.len) + static_cast<size_t>(ch.size);
    }
    int64_t cluster_tc = 0;
    bool have_tc = false;
    int child_guard = 0;
    size_t q = static_cast<size_t>(ch.len);
    const size_t pay_start = q;
    bool seen_crc = false;
    std::vector<OpusPacket> packets;
    auto note_packet_scratch = [&]() {
        packet_capacity_slots = packets.capacity();
        probe_metric_bytes(scratch_base + static_cast<int64_t>(packet_capacity_slots * sizeof(OpusPacket)));
    };
    auto parse_block = [&](const uint8_t* body, size_t bn, int64_t discard_ns) -> bool {
        const bool ok = probe_parse_cluster_block(buf, body, bn, wh, file_off, cluster_tc, discard_ns,
                                                  packet_meta_bytes, &packets, scratch_base,
                                                  &packet_capacity_slots);
        note_packet_scratch();
        return ok;
    };
    while (q < pay_end) {
        if (++child_guard > 200000) {
            *rc = kProbeInvalid;
            return false;
        }
        probe_metric_op();
        ebml::Header eh{};
        bool einv = false;
        if (!ebml::read_header(buf + q, pay_end - q, &eh, &einv) || einv || eh.id == 0 || eh.len <= 0 ||
            static_cast<size_t>(eh.len) > pay_end - q) {
            *rc = kProbeInvalid;
            return false;
        }
        if (eh.size == ebml::kUnknownSize || eh.size > pay_end - q - static_cast<size_t>(eh.len)) {
            *rc = kProbeInvalid;
            return false;
        }
        const size_t body = q + static_cast<size_t>(eh.len);
        const size_t blen = static_cast<size_t>(eh.size);
        const size_t eend = body + blen;
        if (!probe_crc_child_ok(eh.id, eh.size, q - pay_start, &seen_crc)) {
            *rc = kProbeInvalid;
            return false;
        }
        if (eh.id == ebml::kTimecode) {
            if (have_tc || blen < 1 || blen > 8) {
                *rc = kProbeInvalid;
                return false;
            }
            const uint64_t v = ebml::read_uint(buf + body, blen);
            if (v > static_cast<uint64_t>(INT64_MAX)) {
                *rc = kProbeInvalid;
                return false;
            }
            cluster_tc = static_cast<int64_t>(v);
            const long double ms = static_cast<long double>(cluster_tc) *
                                   static_cast<long double>(wh.timecode_scale) / 1.0e6L;
            if (!probe_finite_in_timeline_ms(ms)) {
                *rc = kProbeInvalid;
                return false;
            }
            have_tc = true;
        } else if (eh.id == ebml::kSimpleBlock) {
            if (!parse_block(buf + body, blen, 0)) {
                *rc = kProbeInvalid;
                return false;
            }
        } else if (eh.id == ebml::kBlockGroup) {
            const uint8_t* block_p = nullptr;
            size_t block_n = 0;
            int64_t discard_ns = 0;
            size_t r = body;
            int gc = 0;
            bool group_seen_crc = false;
            while (r < eend) {
                if (++gc > 1024) {
                    *rc = kProbeInvalid;
                    return false;
                }
                ebml::Header sub{};
                bool sinv = false;
                if (!ebml::read_header(buf + r, eend - r, &sub, &sinv) || sinv || sub.id == 0 || sub.len <= 0 ||
                    sub.size == ebml::kUnknownSize || static_cast<size_t>(sub.len) > eend - r ||
                    sub.size > eend - r - static_cast<size_t>(sub.len)) {
                    *rc = kProbeInvalid;
                    return false;
                }
                if (!probe_crc_child_ok(sub.id, sub.size, r - body, &group_seen_crc)) {
                    *rc = kProbeInvalid;
                    return false;
                }
                const size_t sbody = r + static_cast<size_t>(sub.len);
                const size_t slen = static_cast<size_t>(sub.size);
                const size_t send = sbody + slen;
                if (sub.id == ebml::kBlock) {
                    if (block_p) {
                        *rc = kProbeInvalid;
                        return false;
                    }
                    block_p = buf + sbody;
                    block_n = slen;
                } else if (sub.id == 0x75A2) {  // DiscardPadding
                    if (slen < 1 || slen > 8) {
                        *rc = kProbeInvalid;
                        return false;
                    }
                    discard_ns = ebml::read_sint(buf + sbody, slen);
                    if (discard_ns < -kProbeTimelineMsMax * 1000000LL ||
                        discard_ns > kProbeTimelineMsMax * 1000000LL) {
                        *rc = kProbeInvalid;
                        return false;
                    }
                } else if (sub.id == 0x9B || sub.id == 0xFB) {  // BlockDuration / ReferenceBlock (signed)
                    if (slen < 1 || slen > 8) {
                        *rc = kProbeInvalid;
                        return false;
                    }
                } else if (sub.id == 0xEC) {  // EBML Void
                } else if (sub.id == 0xBF) {  // EBML CRC-32
                    if (slen != 4) {
                        *rc = kProbeInvalid;
                        return false;
                    }
                } else {
                    *rc = kProbeInvalid;
                    return false;
                }
                r = send;
            }
            if (!block_p || !parse_block(block_p, block_n, discard_ns)) {
                *rc = kProbeInvalid;
                return false;
            }
        } else if (eh.id == 0xA7 || eh.id == 0xAB || eh.id == 0xEC || eh.id == 0xBF || eh.id == 0x5854) {
            // Position, PrevSize, Void, CRC32, SilentTracks: structurally validated metadata only.
        } else {
            *rc = kProbeInvalid;
            return false;
        }
        q = eend;
    }
    if (!have_tc && cluster_tc == 0) {
        // Absent timecode defaults to 0 (same as the shared reader); still validate cluster bounds.
    }
    if (packets.empty()) {
        *rc = kProbeInvalid;
        return false;
    }
    c->offset = file_off;
    c->end = file_off + static_cast<int64_t>(n);
    const long double ms = static_cast<long double>(cluster_tc) *
                           static_cast<long double>(wh.timecode_scale) / 1.0e6L;
    if (!probe_finite_in_timeline_ms(ms)) {
        *rc = kProbeInvalid;
        return false;
    }
    c->time_ms = static_cast<int64_t>(ms);
    packet_capacity_slots = packets.capacity();
    c->packets = std::move(packets);
    c->parsed = true;
    return true;
}

bool probe_load_cluster(ProbeIo& io, int64_t offset, int64_t end, const WebmHeader& wh, std::vector<uint8_t>* buf,
                        Cluster* c, int* rc, int64_t outer_scratch_base = 0) {
    if (offset < 0 || end <= offset || end > io.size) {
        *rc = kProbeInvalid;
        return false;
    }
    const int64_t len = end - offset;
    if (len > kProbeMaxWebmCluster) {
        *rc = kProbeInvalid;  // explicit unproven endpoint rejection instead of truncating to a prefix
        return false;
    }
    buf->resize(static_cast<size_t>(len));
    const int64_t scratch_base = outer_scratch_base + static_cast<int64_t>(buf->capacity());
    probe_metric_bytes(scratch_base);  // account scratch even when the read/fill fails
    if (!io.read(offset, buf->data(), buf->size())) {
        *rc = io.budget_exceeded ? kProbeInvalid : kProbeIo;
        return false;
    }
    int64_t packet_meta_bytes = 0;
    int parse_rc = 0;
    if (!probe_parse_cluster_strict(buf->data(), buf->size(), offset, wh, c, &parse_rc, &packet_meta_bytes,
                                    scratch_base)) {
        *rc = parse_rc == kProbeInvalid ? kProbeInvalid : parse_rc;
        return false;
    }
    probe_metric_bytes(scratch_base + static_cast<int64_t>(c->packets.capacity() * sizeof(OpusPacket)));
    *rc = kProbeOk;
    return true;
}

struct ProbeOpusDecoderGuard {
    OpusDecoder* p = nullptr;
    ~ProbeOpusDecoderGuard() {
        if (p) {
            opus_decoder_destroy(p);
            probe_opus_note(-1);
        }
    }
};

int probe_webm_file(HANDLE h, int64_t size, xc_media_probe* out) {
    ProbeIo io;
    io.h = h;
    io.size = size;
    WebmHeader wh;
    try {
        ebml::Header ebml_h{}, seg_h{};
        int64_t end = 0;
        int herr = 0;
        if (!probe_ebml_header_ex(io, 0, &ebml_h, &end, &herr)) return herr == 2 ? (io.budget_exceeded ? kProbeInvalid : kProbeIo) : kProbeInvalid;
        if (ebml_h.id != ebml::kEBML || ebml_h.size == ebml::kUnknownSize) return kProbeInvalid;
        if (ebml_h.size > (1ll << 20)) return kProbeInvalid;
        const int64_t seg_pos = end;
        if (!probe_ebml_header_ex(io, seg_pos, &seg_h, &end, &herr)) return herr == 2 ? (io.budget_exceeded ? kProbeInvalid : kProbeIo) : kProbeInvalid;
        if (seg_h.id != ebml::kSegment) return kProbeInvalid;
        wh.segment_data = seg_pos + seg_h.len;
        if (seg_h.size == ebml::kUnknownSize) {
            wh.segment_end = size;
        } else {
            if (end > size || end < wh.segment_data) return kProbeInvalid;
            wh.segment_end = end;
        }
        int64_t pos = wh.segment_data;
        struct ProbeClusterSpan {
            int64_t offset = 0;
            int64_t end = 0;
            int64_t time_units = 0;
            bool have_time = false;
        };
        std::vector<ProbeClusterSpan> cluster_spans;
        std::vector<ProbeCuePoint> cue_points;
        size_t cue_entries = 0;
        int64_t cue_meta_bytes = 0;
        bool have_cues_box = false;
        int64_t cues_box_off = -1;
        bool cues_before_cluster = false;
        bool have_seekhead = false;
        bool have_seek_cues = false;
        uint64_t seek_cues_pos = 0;
        int64_t first_cluster_off = -1;
        bool before_first_cluster = true;
        bool segment_seen_crc = false;
        auto persistent_without_cues = [&]() -> int64_t {
            return static_cast<int64_t>(cluster_spans.capacity() * sizeof(ProbeClusterSpan));
        };
        auto persistent_scratch = [&]() -> int64_t {
            return persistent_without_cues() +
                   static_cast<int64_t>(cue_points.capacity() * sizeof(ProbeCuePoint));
        };
        ProbeScanIo scan_io(io);
        int scan_guard = 0;
        constexpr int kMaxStructuralOps = 200000;
        int children = 0;
        while (pos < wh.segment_end) {
            if (++children > 200000) return kProbeInvalid;
            probe_metric_op();
            ebml::Header eh{};
            int64_t el_end = 0;
            int err = 0;
            if (!probe_ebml_header_ex(io, pos, &eh, &el_end, &err)) {
                return err == 2 ? (io.budget_exceeded ? kProbeInvalid : kProbeIo) : kProbeInvalid;
            }
            if (eh.size != ebml::kUnknownSize && (el_end > wh.segment_end || el_end <= pos)) return kProbeInvalid;
            if (eh.id == ebml::kCRC32) {
                // RFC 8794 section 11.3.1: Segment CRC-32 is the unique first child with a 4-byte payload.
                if (eh.size != 4 || pos != wh.segment_data || segment_seen_crc) return kProbeInvalid;
                segment_seen_crc = true;
                pos = el_end;
                continue;
            }
            if (eh.id == ebml::kCluster) {
                before_first_cluster = false;
                if (first_cluster_off < 0) first_cluster_off = pos;
                WebmClusterGeometry geo;
                const WebmScanResult sr =
                    webm_cluster_geometry(scan_io, pos, wh.segment_end, &scan_guard, kMaxStructuralOps, &geo);
                if (sr != WebmScanResult::Ok || geo.offset != pos || geo.end <= pos || geo.end > wh.segment_end) {
                    if (io.budget_exceeded) return kProbeInvalid;
                    return scan_io.io_error() ? kProbeIo : kProbeInvalid;
                }
                cluster_spans.push_back({pos, geo.end, geo.time_units, geo.have_time});
                probe_metric_bytes(persistent_scratch());
                pos = geo.end;
                continue;
            }
            if (eh.size == ebml::kUnknownSize) return kProbeInvalid;
            const int64_t body_off = pos + eh.len;
            const int64_t body_len = static_cast<int64_t>(eh.size);
            int rc = kProbeOk;
            if (eh.id == ebml::kInfo) {
                if (!before_first_cluster) return kProbeInvalid;
                std::vector<uint8_t> body;
                if (!probe_read_body(io, body_off, body_len, 1ll << 20, &body, &rc, persistent_scratch())) return rc;
                probe_metric_bytes(persistent_scratch() + static_cast<int64_t>(body.capacity()));
                if (!probe_parse_info(body, &wh)) return kProbeInvalid;
            } else if (eh.id == ebml::kTracks) {
                if (!before_first_cluster) return kProbeInvalid;
                std::vector<uint8_t> body;
                if (!probe_read_body(io, body_off, body_len, 4ll << 20, &body, &rc, persistent_scratch())) return rc;
                probe_metric_bytes(persistent_scratch() + static_cast<int64_t>(body.capacity()));
                if (!probe_parse_tracks(body, &wh, &rc)) return rc;
            } else if (eh.id == ebml::kSeekHead) {
                if (!before_first_cluster || have_seekhead) return kProbeInvalid;
                have_seekhead = true;
                std::vector<uint8_t> body;
                if (!probe_read_body(io, body_off, body_len, 64ll * 1024, &body, &rc, persistent_scratch())) return rc;
                probe_metric_bytes(persistent_scratch() + static_cast<int64_t>(body.capacity()));
                if (!probe_parse_seekhead_body(body.data(), body.size(), &have_seek_cues, &seek_cues_pos, &rc)) {
                    return rc;
                }
            } else if (eh.id == ebml::kCues) {
                if (have_cues_box) return kProbeInvalid;  // competing/duplicate Cues elements
                if (body_len <= 0 || body_len > (4ll << 20)) return kProbeInvalid;
                std::vector<uint8_t> body;
                if (!probe_read_body(io, body_off, body_len, 4ll << 20, &body, &rc, persistent_scratch())) return rc;
                probe_metric_bytes(persistent_scratch() + static_cast<int64_t>(body.capacity()));
                have_cues_box = true;
                cues_box_off = pos;
                cues_before_cluster = before_first_cluster;
                const int64_t cue_base = persistent_without_cues() + static_cast<int64_t>(body.capacity());
                if (!probe_parse_cues_body(body.data(), body.size(), wh.segment_data, wh.segment_end, &cue_points,
                                           &cue_entries, &cue_meta_bytes, &rc, cue_base)) {
                    return rc;
                }
                probe_metric_bytes(persistent_scratch() + static_cast<int64_t>(body.capacity()));
            } else if (eh.id == ebml::kSegment) {
                return kProbeInvalid;
            }
            pos = el_end;
        }
        if (!wh.have_tracks) return kProbeInvalid;
        if (cluster_spans.empty()) return kProbeInvalid;
        int64_t cues_abs = -1;
        if (have_seek_cues) {
            if (!have_cues_box) return kProbeInvalid;
            if (seek_cues_pos > static_cast<uint64_t>(INT64_MAX) ||
                !add_i64(wh.segment_data, static_cast<int64_t>(seek_cues_pos), &cues_abs)) {
                return kProbeInvalid;
            }
            if (cues_abs != cues_box_off) return kProbeInvalid;  // SeekHead selection disagrees with Cues
        }
        if (have_cues_box) {
            if (!cues_before_cluster) {
                // Playback only fetches post-cluster Cues when SeekHead selects it after the first Cluster.
                if (!have_seek_cues || first_cluster_off < 0 || cues_abs <= first_cluster_off) return kProbeInvalid;
            }
            if (cue_points.empty()) return kProbeInvalid;
            std::sort(cue_points.begin(), cue_points.end(),
                      [](const ProbeCuePoint& a, const ProbeCuePoint& b) { return a.cluster_pos < b.cluster_pos; });
            int64_t prev_cue_ms = -1;
            for (const auto& cp : cue_points) {
                if (!cp.have_time) return kProbeInvalid;
                int64_t ms = 0;
                if (!webm_units_to_ms(cp.time_units, wh.timecode_scale, &ms)) return kProbeInvalid;
                if (prev_cue_ms >= 0 && ms <= prev_cue_ms) return kProbeInvalid;
                prev_cue_ms = ms;
            }
            struct ProbeCueValidationScratch {
                int64_t base = 0;
                const std::vector<int64_t>* a = nullptr;
                const std::vector<int64_t>* b = nullptr;
                ~ProbeCueValidationScratch() {
                    if (a && b) {
                        probe_metric_bytes(base + static_cast<int64_t>(a->capacity() * sizeof(int64_t) +
                                                                       b->capacity() * sizeof(int64_t)));
                    }
                }
            };
            const int64_t validation_base = persistent_scratch();
            std::vector<int64_t> cue_rel;
            cue_rel.reserve(cue_points.size());
            std::vector<int64_t> physical;
            physical.reserve(cluster_spans.size());
            ProbeCueValidationScratch cue_validation_note{validation_base, &cue_rel, &physical};
            probe_metric_bytes(validation_base + static_cast<int64_t>(cue_rel.capacity() * sizeof(int64_t) +
                                                                      physical.capacity() * sizeof(int64_t)));
            for (const auto& cp : cue_points) cue_rel.push_back(static_cast<int64_t>(cp.cluster_pos));
            for (const auto& sp : cluster_spans) {
                if (sp.offset < wh.segment_data) return kProbeInvalid;
                physical.push_back(sp.offset - wh.segment_data);
            }
            probe_metric_bytes(validation_base + static_cast<int64_t>(cue_rel.capacity() * sizeof(int64_t) +
                                                                      physical.capacity() * sizeof(int64_t)));
            if (std::adjacent_find(cue_rel.begin(), cue_rel.end()) != cue_rel.end()) return kProbeInvalid;
            if (physical != cue_rel) return kProbeInvalid;
            for (size_t i = 0; i < cue_points.size(); ++i) {
                const auto& sp = cluster_spans[i];
                int64_t pms = 0;
                if (!webm_units_to_ms(sp.have_time ? static_cast<uint64_t>(sp.time_units) : 0,
                                      wh.timecode_scale, &pms)) {
                    return kProbeInvalid;
                }
                int64_t cms = 0;
                if (!webm_units_to_ms(cue_points[i].time_units, wh.timecode_scale, &cms) || pms != cms) {
                    return kProbeInvalid;
                }
            }
            probe_metric_bytes(validation_base + static_cast<int64_t>(cue_rel.capacity() * sizeof(int64_t) +
                                                                      physical.capacity() * sizeof(int64_t)));
        }

        int opus_err = 0;
        ProbeOpusDecoderGuard dec_guard;
        dec_guard.p = opus_decoder_create(48000, wh.channels, &opus_err);
        if (!dec_guard.p || opus_err != OPUS_OK) return kProbeRuntimeMissing;
        probe_opus_note(1);
        probe_alloc_point();  // M7: inject allocation failure immediately after adopting the decoder in RAII.
        std::vector<uint8_t> buf;
        std::vector<int16_t> pcm(5760 * 2);
        auto live_scratch = [&]() -> int64_t {
            return persistent_scratch() + static_cast<int64_t>(pcm.capacity() * sizeof(int16_t));
        };
        probe_metric_bytes(live_scratch());
        int decode_calls = 0;
        auto decode_packet = [&](const Cluster& c, const OpusPacket& pk, int* n_out) -> bool {
            if (++decode_calls > kMaxProbeDecodeCalls) return false;
            probe_metric_op();
            if (pk.size == 0 || pk.size > (1u << 20) || pk.offset < c.offset || pk.frames <= 0 ||
                pk.trim_end < 0) {
                return false;
            }
            const int64_t rel = pk.offset - c.offset;
            if (rel < 0 || rel > static_cast<int64_t>(buf.size()) ||
                static_cast<int64_t>(pk.size) > static_cast<int64_t>(buf.size()) - rel) {
                return false;
            }
            const int n = opus_decode(dec_guard.p, buf.data() + rel, static_cast<opus_int32>(pk.size), pcm.data(), 5760,
                                      0);
            if (n <= 0 || n != pk.frames || pk.trim_end > n) return false;
            *n_out = n;
            return true;
        };
        // First endpoint: presentation coverage [0,960) from physical first cluster forward. A packet error
        // propagates immediately (never skipped to let a later healthy cluster satisfy the count).
        int64_t cov_end = 0;
        bool any_present = false;
        bool reached_end = false;
        constexpr size_t kMaxFirstClusters = 128;
        for (size_t ci = 0; ci < cluster_spans.size() && ci < kMaxFirstClusters; ++ci) {
            int rc = kProbeOk;
            Cluster c;
            if (!probe_load_cluster(io, cluster_spans[ci].offset, cluster_spans[ci].end, wh, &buf, &c, &rc,
                                    live_scratch())) {
                return rc;
            }
            for (const auto& pk : c.packets) {
                int n = 0;
                if (!decode_packet(c, pk, &n)) return kProbeInvalid;
                const int64_t s = std::max<int64_t>(0, pk.start);
                const int64_t pkt_end = pk.start + n - pk.trim_end;
                if (pkt_end > s) {
                    if (s > cov_end + 48) return kProbeInvalid;  // timestamp gap in presented coverage
                    if (pkt_end > cov_end) cov_end = pkt_end;
                    any_present = true;
                }
                if (cov_end >= 960) break;
            }
            if (cov_end >= 960) break;
            if (ci + 1 == cluster_spans.size()) reached_end = true;
        }
        if (!any_present) return kProbeInvalid;
        if (cov_end < 960 && !reached_end) return kProbeInvalid;

        // H10: strict physical last-presented coverage across clusters (after pre-skip/discard), walking
        // backward as needed to cover the whole final 960-frame mixer block slice ending at the last sample.
        opus_decoder_ctl(dec_guard.p, OPUS_RESET_STATE);
        bool any_last = false;
        int64_t target_end = 0;
        constexpr size_t kMaxTailClusters = 256;
        size_t last_ci = cluster_spans.size();
        for (size_t rev = 0; rev < cluster_spans.size() && rev < kMaxTailClusters; ++rev) {
            const size_t ci = cluster_spans.size() - 1 - rev;
            int rc = kProbeOk;
            Cluster c;
            if (!probe_load_cluster(io, cluster_spans[ci].offset, cluster_spans[ci].end, wh, &buf, &c, &rc,
                                    live_scratch())) {
                return rc;
            }
            for (const auto& pk : c.packets) {
                const int64_t s = std::max<int64_t>(0, pk.start);
                const int64_t e = pk.start + static_cast<int64_t>(pk.frames) - pk.trim_end;
                if (e > s) {
                    any_last = true;
                    if (e > target_end) target_end = e;
                }
            }
            if (any_last) {
                last_ci = ci;
                break;
            }
        }
        if (!any_last || last_ci >= cluster_spans.size() || target_end <= 0) return kProbeInvalid;
        const int64_t target_block_start = ((target_end - 1) / 960) * 960;
        int64_t covered_start = target_end;
        bool tail_covered = false;
        for (size_t rev = 0; rev < cluster_spans.size() && rev < kMaxTailClusters; ++rev) {
            if (last_ci < rev) break;
            const size_t ci = last_ci - rev;
            int rc = kProbeOk;
            Cluster c;
            if (!probe_load_cluster(io, cluster_spans[ci].offset, cluster_spans[ci].end, wh, &buf, &c, &rc,
                                    live_scratch())) {
                return rc;
            }
            // Validate every packet in this endpoint cluster (including trailing discarded blocks).
            for (const auto& pk : c.packets) {
                int n = 0;
                if (!decode_packet(c, pk, &n)) return kProbeInvalid;
            }
            for (size_t pi = c.packets.size(); pi > 0; --pi) {
                const OpusPacket& pk = c.packets[pi - 1];
                const int64_t s = std::max<int64_t>(0, pk.start);
                const int64_t e = pk.start + static_cast<int64_t>(pk.frames) - pk.trim_end;
                if (e <= s) continue;
                if (e < target_block_start) break;
                if (e < covered_start - 48) return kProbeInvalid;  // gap inside final presented mixer block
                if (s < covered_start) covered_start = s;
                if (covered_start <= target_block_start) {
                    tail_covered = true;
                    break;
                }
            }
            if (tail_covered) break;
        }
        if (!tail_covered) return kProbeInvalid;
        int64_t dur_ms = 0;
        if (wh.duration_units > 0.0) {
            const long double ms = static_cast<long double>(wh.duration_units) *
                                   static_cast<long double>(wh.timecode_scale) / 1.0e6L;
            if (!probe_finite_in_timeline_ms(ms)) return kProbeInvalid;
            dur_ms = static_cast<int64_t>(ms);
        }
        if (dur_ms > kProbeTimelineMsMax) return kProbeInvalid;
        const int64_t frames48 = dur_ms > 0 ? dur_ms * 48 : 0;
        if (frames48 > kProbeFrames24h) return kProbeInvalid;
        out->kind = kDecoderWebmOpus;
        out->rate = 48000;
        out->channels = wh.channels;
        out->frames48 = frames48;
        return kProbeOk;
    } catch (const std::bad_alloc&) {
        return kProbeRuntimeMissing;
    } catch (...) {
        return kProbeInvalid;
    }
}

int probe_mp4_verify(HANDLE h, int64_t size, xc_media_probe* out);

int probe_mp4_file(HANDLE h, int64_t size, xc_media_probe* out) {
    struct ThreadResult {
        int rc = kProbeRuntimeMissing;
        xc_media_probe probe{};
    };
    ThreadResult result;
    try {
        std::thread th([&] {
            try {
                MtaThreadScope scope;
                if (!scope.ok()) {
                    result.rc = kProbeRuntimeMissing;
                    return;
                }
                result.probe = xc_media_probe{};
                result.rc = probe_mp4_verify(h, size, &result.probe);
            } catch (const std::bad_alloc&) {
                result.rc = kProbeRuntimeMissing;
            } catch (...) {
                result.rc = kProbeInvalid;
            }
        });
        th.join();
    } catch (...) {
        return kProbeRuntimeMissing;
    }
    if (result.rc == kProbeOk) *out = result.probe;
    return result.rc;
}

int probe_mp4_verify(HANDLE h, int64_t size, xc_media_probe* out) {
    ByteStore store(size);
    Mp4Index idx;
    Need need;
    int steps = 0;
    int64_t total_read = 0;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    auto note_step = [] { probe_note_op(); };
#else
    auto note_step = [] {};
#endif
    auto fill = [&](const Need& n, int64_t* total_out) -> int {
        note_step();
        if (++steps > kMaxProbeSteps) return kProbeInvalid;  // L3: central cap covers endpoint fill loops too
        if (n.from < 0 || n.to <= n.from || n.to > size) return kProbeInvalid;
        if (n.to - n.from > 64ll * 1024 * 1024) return kProbeInvalid;
        if (store.has(n.from, n.to)) return kProbeInvalid;
        if (*total_out > (512ll << 20) - (n.to - n.from)) return kProbeInvalid;
        int64_t pin_a = 0, pin_b = 0;
        const bool have_pin = idx.active_pin(&pin_a, &pin_b);
        // Pre-cap before reading so old pages + a full new box never peak above the compressed budget.
        if (store.resident() > 0) {
            cap_probe_store(store, size, n.from, n.to, have_pin ? &pin_a : nullptr, have_pin ? &pin_b : nullptr);
        }
        if (!read_into_store(h, size, store, n.from, n.to)) return kProbeIo;
        *total_out += n.to - n.from;
        cap_probe_store(store, size, n.from, n.to, have_pin ? &pin_a : nullptr, have_pin ? &pin_b : nullptr);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        probe_note_resident(store.resident());
#endif
        return kProbeOk;
    };
    for (;;) {
        ReadResult r = idx.parse(store, need);
        if (r == ReadResult::Yield) continue;  // CPU-only continuation: retry without a fill/step count
        note_step();
        if (r == ReadResult::Ready) break;
        if (r == ReadResult::NeedBytes) {
            int e = fill(need, &total_read);
            if (e != kProbeOk) return e;
            continue;
        }
        if (r == ReadResult::Unsupported) return kProbeUnsupported;
        return kProbeInvalid;
    }
    for (;;) {
        ReadResult r = idx.validate_all(store, need);
        if (r == ReadResult::Yield) continue;  // CPU-only continuation
        note_step();
        if (r == ReadResult::Ready) break;
        if (r == ReadResult::NeedBytes) {
            int e = fill(need, &total_read);
            if (e != kProbeOk) return e;
            continue;
        }
        if (r == ReadResult::Unsupported) return kProbeUnsupported;
        return kProbeInvalid;
    }
    const Mp4Info& info = idx.info();
    if (info.object_type != 2) return kProbeUnsupported;
    if (!idx.presentation_length_exact()) return kProbeInvalid;
    const int64_t media_frames = idx.media_frames48();
    if (media_frames <= 0) return kProbeInvalid;
    AacConfig cfg;
    cfg.sample_rate = info.sample_rate;
    cfg.channels = info.channels;
    if (info.asc_len < 2 || info.asc_len > 256) return kProbeInvalid;
    std::memcpy(cfg.asc, info.asc, info.asc_len);
    cfg.asc_len = info.asc_len;

    auto read_au = [&](const AccessUnit& au, std::vector<uint8_t>& bytes) -> int {
        if (au.size == 0 || au.size > (1u << 20) || au.offset < 0 ||
            static_cast<int64_t>(au.size) > size - au.offset) {
            return kProbeInvalid;
        }
        bytes.resize(au.size);
        note_step();
        if (!read_file_exact(h, size, au.offset, bytes.data(), bytes.size())) return kProbeIo;
        return kProbeOk;
    };

    auto decode_coverage = [&](int64_t need_from, int64_t need_to) -> int {
        if (need_to <= need_from) return kProbeOk;
        DecoderContext ctx;
        std::string err;
        const int64_t origin_src_frames = idx.trim_origin_source_frames();
        const double origin_override = origin_src_frames >= 0 ? static_cast<double>(origin_src_frames) : -1.0;
        if (!ctx.configure(cfg, info.trim_start_ticks, info.timescale, media_frames, &err, origin_override)) {
            const DecoderErrorKind k = ctx.error_kind();
            if (k == DecoderErrorKind::Unsupported) return kProbeUnsupported;
            if (k == DecoderErrorKind::Invalid) return kProbeInvalid;
            return kProbeRuntimeMissing;
        }
        // Preroll before the presentation window (including pre-trim history) so the decoder/filter are
        // primed before the actual first/last presentation block.
        const int64_t preroll_src = 4 * 1024 + 128;
        int64_t preroll_ticks = 0;
        if (!mp4_ticks_from_src(preroll_src, info.timescale, static_cast<uint32_t>(info.sample_rate),
                                &preroll_ticks)) {
            return kProbeInvalid;
        }
        int64_t media_ticks = 0;
        if (!mp4_frames48_to_ticks(need_from, info.timescale, &media_ticks)) return kProbeInvalid;
        int64_t target_tick = 0;
        if (!add_i64(info.trim_start_ticks, media_ticks, &target_tick)) return kProbeInvalid;
        const int64_t start_tick = std::max<int64_t>(0, target_tick - preroll_ticks);
        AccessUnit au;
        for (;;) {
            ReadResult r = idx.locate_media_tick(store, start_tick, au, need);
            if (r == ReadResult::Yield) continue;  // CPU-only continuation
            note_step();
            if (r == ReadResult::NeedBytes) {
                int e = fill(need, &total_read);
                if (e != kProbeOk) return e;
                continue;
            }
            if (r == ReadResult::Unsupported) return kProbeUnsupported;
            if (r != ReadResult::Ready) return kProbeInvalid;
            break;
        }
        // H5: locate_media_tick() may prove the exact source-frame edit origin after configure().
        {
            const int64_t proven_origin = idx.trim_origin_source_frames();
            if (proven_origin >= 0) ctx.set_origin_source_frames(proven_origin);
        }
        int64_t end_ticks = 0;
        if (!mp4_frames48_to_ticks(need_to, info.timescale, &end_ticks)) return kProbeInvalid;
        int64_t end_tick = 0;
        if (!add_i64(info.trim_start_ticks, end_ticks, &end_tick)) return kProbeInvalid;
        int64_t lookahead_ticks = 0;
        if (!mp4_ticks_from_src(3 * 1024 + 256, info.timescale, static_cast<uint32_t>(info.sample_rate),
                                &lookahead_ticks)) {
            return kProbeInvalid;
        }
        bool got_any = false;
        int64_t first_out = 0;
        int64_t last_out_end = 0;
        int fed = 0;
        for (;;) {
            note_step();
            if (fed > 512) break;
            if (au.dts > end_tick + lookahead_ticks && got_any) break;
            std::vector<uint8_t> ab;
            int e = read_au(au, ab);
            if (e != kProbeOk) return e;
            std::vector<int16_t> pcm;
            int64_t start = 0;
            bool got = false;
            const int64_t src_pos = idx.last_au_source_pos();
            if (!ctx.decode_au(ab.data(), static_cast<uint32_t>(ab.size()), au.dts, au.duration, info.timescale,
                               src_pos, pcm, &start, &got)) {
                const DecoderErrorKind k = ctx.error_kind();
                if (k == DecoderErrorKind::Runtime) return kProbeRuntimeMissing;
                if (k == DecoderErrorKind::Unsupported) return kProbeUnsupported;
                return kProbeInvalid;
            }
            if (got && !pcm.empty()) {
                if (!got_any) {
                    got_any = true;
                    first_out = start;
                }
                const int64_t frames = static_cast<int64_t>(pcm.size() / 2);
                if (start < first_out) first_out = start;
                if (start + frames > last_out_end) last_out_end = start + frames;
                if (last_out_end >= need_to && au.dts >= end_tick) break;
            }
            ++fed;
            AccessUnit nxt;
            for (;;) {
                ReadResult r = idx.next(store, nxt, need);
                if (r == ReadResult::Yield) continue;  // CPU-only continuation
                note_step();
                if (r == ReadResult::NeedBytes) {
                    int fe = fill(need, &total_read);
                    if (fe != kProbeOk) return fe;
                    continue;
                }
                if (r == ReadResult::End) { nxt.size = 0; nxt.offset = -1; break; }
                if (r == ReadResult::Unsupported) return kProbeUnsupported;
                if (r != ReadResult::Ready) return kProbeInvalid;
                break;
            }
            if (nxt.offset < 0) {
                // EOS: finish drain once.
                break;
            }
            au = nxt;
        }
        std::vector<int16_t> tail;
        int64_t tail_start = 0;
        bool tail_got = false;
        if (!ctx.finish(tail, &tail_start, &tail_got)) {
            const DecoderErrorKind k = ctx.error_kind();
            if (k == DecoderErrorKind::Runtime) return kProbeRuntimeMissing;
            if (k == DecoderErrorKind::Unsupported) return kProbeUnsupported;
            return kProbeInvalid;
        }
        if (tail_got && !tail.empty()) {
            if (!got_any) {
                got_any = true;
                first_out = tail_start;
            }
            const int64_t frames = static_cast<int64_t>(tail.size() / 2);
            if (tail_start < first_out) first_out = tail_start;
            if (tail_start + frames > last_out_end) last_out_end = tail_start + frames;
        }
        // Require contiguous coverage of the exact presentation block interval.
        if (!got_any || first_out > need_from || last_out_end < need_to) return kProbeInvalid;
        return kProbeOk;
    };

    // First actual presentation block [0, min(960, media_frames)).
    int e = decode_coverage(0, std::min<int64_t>(960, media_frames));
    if (e != kProbeOk) return e;
    // Last actual presentation block (including a partial final block).
    const int64_t last_block_start = ((media_frames - 1) / 960) * 960;
    e = decode_coverage(last_block_start, media_frames);
    if (e != kProbeOk) return e;
    // M5/M-E: verify the first and last presented AUs standalone in fresh decoder contexts. A decoder may
    // conceal a damaged AU in the middle/end of a sequential stream and still emit frame-count-sized output;
    // starting a fresh context directly on a corrupt endpoint AU fails the frame-count consistency check.
    auto verify_endpoint_alone = [&](int64_t media_tick) -> int {
        AccessUnit eau;
        for (;;) {
            ReadResult r = idx.locate_media_tick(store, media_tick, eau, need);
            if (r == ReadResult::Yield) continue;  // CPU-only continuation
            note_step();
            if (r == ReadResult::NeedBytes) {
                int fe = fill(need, &total_read);
                if (fe != kProbeOk) return fe;
                continue;
            }
            if (r == ReadResult::Unsupported) return kProbeUnsupported;
            if (r != ReadResult::Ready) return kProbeInvalid;
            break;
        }
        std::vector<uint8_t> eb;
        int re = read_au(eau, eb);
        if (re != kProbeOk) return re;
        DecoderContext ectx;
        std::string eerr;
        const int64_t eorigin = idx.trim_origin_source_frames();
        const double eorigin_override = eorigin >= 0 ? static_cast<double>(eorigin) : -1.0;
        if (!ectx.configure(cfg, info.trim_start_ticks, info.timescale, 0, &eerr, eorigin_override)) {
            const DecoderErrorKind k = ectx.error_kind();
            if (k == DecoderErrorKind::Unsupported) return kProbeUnsupported;
            if (k == DecoderErrorKind::Invalid) return kProbeInvalid;
            return kProbeRuntimeMissing;
        }
        const int64_t esrc = idx.last_au_source_pos();
        std::vector<int16_t> epcm;
        int64_t estart = 0;
        bool egot = false;
        if (!ectx.decode_au(eb.data(), static_cast<uint32_t>(eb.size()), eau.dts, eau.duration, info.timescale,
                            esrc, epcm, &estart, &egot)) {
            const DecoderErrorKind k = ectx.error_kind();
            if (k == DecoderErrorKind::Runtime) return kProbeRuntimeMissing;
            if (k == DecoderErrorKind::Unsupported) return kProbeUnsupported;
            return kProbeInvalid;
        }
        std::vector<int16_t> etail;
        int64_t etstart = 0;
        bool etgot = false;
        if (!ectx.finish(etail, &etstart, &etgot)) {
            const DecoderErrorKind k = ectx.error_kind();
            if (k == DecoderErrorKind::Runtime) return kProbeRuntimeMissing;
            if (k == DecoderErrorKind::Unsupported) return kProbeUnsupported;
            return kProbeInvalid;
        }
        const int64_t produced = static_cast<int64_t>((epcm.size() + etail.size()) / 2);
        return produced > 0 ? kProbeOk : kProbeInvalid;
    };
    e = verify_endpoint_alone(info.trim_start_ticks);
    if (e != kProbeOk) return e;
    const int64_t last_presented_tick =
        info.presentation_end_ticks > info.trim_start_ticks ? info.presentation_end_ticks - 1 : info.trim_start_ticks;
    e = verify_endpoint_alone(last_presented_tick);
    if (e != kProbeOk) return e;

    out->kind = kDecoderMp4Lc;
    out->rate = info.sample_rate;
    out->channels = info.channels;
    out->frames48 = idx.total_frames48();
    return kProbeOk;
}

// Local cached-file probe (W3-G): same LocalDecoder open/seek/read implementation as Track rendering.
// Runs in its own checked MTA thread so ADTS can configure/destroy its short-lived MF session safely;
// releases every mapping/decoder/handle before returning (rename-after-probe safe).
int probe_local_file(HANDLE h, int64_t size, xc_media_probe* out) {
    if (size > (128ll << 20)) return kProbeInvalid;  // private cache copy ceiling for local decoders
    struct Result {
        int rc = kProbeInvalid;
        xc_media_probe probe{};
    };
    Result result;
    try {
        std::thread th([&] {
            // The complete worker body is wrapped: an escaping allocation/decoder exception would call
            // std::terminate and take down the desktop process.
            try {
                MtaThreadScope scope;
                (void)scope;
                LocalReader reader;
                reader.adopt_borrowed(h, size);
                LocalDecoder dec;
                LocalStatus st = dec.open(reader, 0);
                if (st == LocalStatus::Ok) {
                    if (dec.kind() == kDecoderAdtsLc && !scope.ok()) {
                        st = LocalStatus::Runtime;
                    } else {
                        st = local_validate_decoder(dec);
                    }
                }
                if (st != LocalStatus::Ok) {
                    if (st == LocalStatus::Unsupported) result.rc = kProbeUnsupported;
                    else if (st == LocalStatus::Runtime) result.rc = kProbeRuntimeMissing;
                    else if (st == LocalStatus::Io) result.rc = kProbeIo;
                    else result.rc = kProbeInvalid;
                    dec.release_backend();
                    reader.unmap();
                    return;
                }
                const int kind = dec.kind();
                const int rate = dec.rate();
                const int channels = dec.channels();
                const int64_t frames48 = dec.length_frames48();
                if (kind == 0 || (kind & (kind - 1)) != 0 || rate <= 0 || (channels != 1 && channels != 2) ||
                    frames48 <= 0) {
                    result.rc = kProbeInvalid;
                } else {
                    result.probe.kind = kind;
                    result.probe.rate = rate;
                    result.probe.channels = channels;
                    result.probe.frames48 = frames48;
                    result.rc = kProbeOk;
                }
                dec.release_backend();
                reader.unmap();
            } catch (const std::bad_alloc&) {
                result.probe = xc_media_probe{};
                result.rc = kProbeRuntimeMissing;
            } catch (...) {
                result.probe = xc_media_probe{};
                result.rc = kProbeInvalid;
            }
        });
        th.join();
    } catch (...) {
        return kProbeRuntimeMissing;
    }
    if (result.rc == kProbeOk) *out = result.probe;
    return result.rc;
}

int probe_audio_file_impl(HANDLE h, int64_t size, xc_media_probe* out) {
    if (size < 8) return kProbeInvalid;
    uint8_t magic[16] = {0};
    if (!read_file_exact(h, size, 0, magic, static_cast<size_t>(std::min<int64_t>(16, size)))) return kProbeIo;
    if (magic[0] == 0x1A && magic[1] == 0x45 && magic[2] == 0xDF && magic[3] == 0xA3) {
        try {
            return probe_webm_file(h, size, out);
        } catch (const std::bad_alloc&) {
            return kProbeRuntimeMissing;
        } catch (...) {
            return kProbeInvalid;
        }
    }
    const uint32_t type = (static_cast<uint32_t>(magic[4]) << 24) | (static_cast<uint32_t>(magic[5]) << 16) |
                          (static_cast<uint32_t>(magic[6]) << 8) | magic[7];
    auto allowed = [](uint32_t t) {
        return t == 0x66747970u || t == 0x66726565u || t == 0x736B6970u || t == 0x73747970u ||
               t == 0x73696478u;
    };
    if (allowed(type)) return probe_mp4_file(h, size, out);
    return probe_local_file(h, size, out);
}

// R17/R18/H8: drive-root-aware parent splitter and component-by-component no-reparse walk. Every directory
// prefix from the drive root stays open (read-only share) with FILE_FLAG_OPEN_REPARSE_POINT, verified
// identity/path/volume and no cloud/offline attributes before descending, so no ancestor can be swapped
// during probing.
bool parent_dir_of(const std::wstring& norm, std::wstring* parent) {
    probe_alloc_point();
    if (!parent || norm.size() <= 3) return false;
    if (!((norm[0] >= L'A' && norm[0] <= L'Z') || (norm[0] >= L'a' && norm[0] <= L'z')) || norm[1] != L':' ||
        norm[2] != L'\\') {
        return false;
    }
    const size_t slash = norm.find_last_of(L'\\');
    if (slash == std::wstring::npos || slash < 2) return false;
    probe_alloc_point();
    if (slash == 2) *parent = norm.substr(0, 3);  // drive-root file C:\song.webm -> C:\ (never C:)
    else *parent = norm.substr(0, slash);
    return true;
}

std::wstring join_child_path(const std::wstring& parent, const std::wstring& component) {
    std::wstring p = parent;
    if (p.empty() || p.back() != L'\\') p.push_back(L'\\');
    p += component;
    return p;
}

// Resolve one child component spelling (including 8.3 short names such as RUNNER~1) to its canonical long
// path. This is only called after the parent directory handle is open/pinned with OPEN_REPARSE_POINT and its
// identity/final path verified, so filesystem resolution cannot wander through a swapped prefix.
bool canonical_child_path(const std::wstring& parent_canonical, const std::wstring& component,
                          std::wstring* out) {
    if (!out || component.empty() || parent_canonical.empty()) return false;
    probe_alloc_point();
    const std::wstring probe = join_child_path(parent_canonical, component);
    probe_alloc_point();
    std::vector<wchar_t> buf(32768, 0);
    const DWORD n = GetLongPathNameW(probe.c_str(), buf.data(), static_cast<DWORD>(buf.size()));
    if (n == 0 || n >= buf.size()) return false;
    probe_alloc_point();
    std::wstring s(buf.data(), n);
    for (auto& ch : s) {
        if (ch == L'/') ch = L'\\';
    }
    std::wstring par;
    if (!parent_dir_of(s, &par) || !same_path_ci(par, parent_canonical)) return false;
    *out = std::move(s);
    return true;
}

bool walk_parent_chain(const std::wstring& norm, std::vector<FileHandle>* chain,
                       std::vector<BY_HANDLE_FILE_INFORMATION>* infos, std::vector<std::wstring>* paths,
                       BY_HANDLE_FILE_INFORMATION* out_info, std::wstring* out_parent_canonical = nullptr) {
    if (!chain || !infos || !paths) return false;
    chain->clear();
    infos->clear();
    paths->clear();
    std::wstring parent_path;
    if (!parent_dir_of(norm, &parent_path)) return false;
    const std::wstring root = norm.substr(0, 3);
    probe_alloc_point();
    std::vector<std::wstring> comps;
    if (parent_path.size() > 3) {
        const std::wstring tail = parent_path.substr(3);
        size_t pos = 0;
        while (pos <= tail.size()) {
            probe_alloc_point();
            const size_t slash = tail.find(L'\\', pos);
            const std::wstring comp =
                tail.substr(pos, slash == std::wstring::npos ? std::wstring::npos : slash - pos);
            if (comp.empty()) return false;
            comps.push_back(comp);
            if (slash == std::wstring::npos) break;
            pos = slash + 1;
        }
    }
    DWORD root_volume = 0;
    auto push_checked = [&](FileHandle&& fh, const std::wstring& canonical, DWORD volume) -> bool {
        probe_alloc_point();
        BY_HANDLE_FILE_INFORMATION info{};
        if (!GetFileInformationByHandle(fh.h, &info) || !(info.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) ||
            (info.dwFileAttributes & (FILE_ATTRIBUTE_REPARSE_POINT | kCloudRecallAttrs))) {
            return false;
        }
        if (volume == 0) root_volume = info.dwVolumeSerialNumber;
        else if (info.dwVolumeSerialNumber != volume) {
            return false;
        }
        chain->push_back(std::move(fh));
        infos->push_back(info);
        paths->push_back(canonical);
        return true;
    };
    {
        probe_alloc_point();
        FileHandle root_fh;
        // H8: a data-access directory open (FILE_LIST_DIRECTORY) with read-only sharing genuinely denies
        // concurrent delete/write access (directory replacement/rename), unlike a metadata-only open.
        root_fh.h = CreateFileW(root.c_str(), FILE_LIST_DIRECTORY | FILE_READ_ATTRIBUTES, FILE_SHARE_READ, nullptr,
                                OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
        if (root_fh.h == INVALID_HANDLE_VALUE) return false;
        probe_alloc_point();
        const std::wstring final_root = final_path_of(root_fh.h);
        if (final_root.empty() || !same_path_ci(final_root, root)) return false;
        if (!push_checked(std::move(root_fh), final_root, 0)) return false;
    }
    std::wstring canonical_parent = paths->back();
    DWORD parent_volume = infos->back().dwVolumeSerialNumber;
    for (const auto& comp : comps) {
        probe_alloc_point();
        const std::wstring open_path = join_child_path(canonical_parent, comp);
        probe_alloc_point();
        FileHandle fh;
        fh.h = CreateFileW(open_path.c_str(), FILE_LIST_DIRECTORY | FILE_READ_ATTRIBUTES, FILE_SHARE_READ, nullptr,
                           OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
        if (fh.h == INVALID_HANDLE_VALUE) return false;
        probe_alloc_point();
        const std::wstring final_dir = final_path_of(fh.h);
        if (final_dir.empty()) return false;
        probe_alloc_point();
        std::wstring canonical;
        if (!canonical_child_path(canonical_parent, comp, &canonical)) return false;
        if (!same_path_ci(final_dir, canonical)) return false;
        if (!push_checked(std::move(fh), canonical, parent_volume)) return false;
        canonical_parent = canonical;
    }
    if (chain->empty()) return false;
    if (out_info) *out_info = infos->back();
    if (out_parent_canonical) *out_parent_canonical = canonical_parent;
    return true;
}

bool resolve_private_leaf(const std::wstring& canonical_parent, const std::wstring& raw_leaf,
                          std::wstring* open_path, std::wstring* canonical_file) {
    if (!open_path || !canonical_file || raw_leaf.empty()) return false;
    probe_alloc_point();
    const std::wstring candidate = join_child_path(canonical_parent, raw_leaf);
    std::wstring canonical;
    if (canonical_child_path(canonical_parent, raw_leaf, &canonical)) {
        // H8: open the requested leaf spelling directly (under the pinned canonical parent); the handle's
        // final path is compared against this canonical entry, so a short-alias reassignment between
        // resolution and open cannot pass by comparing the expanded spelling with itself.
        *open_path = candidate;
        *canonical_file = canonical;
        return true;
    }
    // Missing leaf: let CreateFileW report the typed I/O error (tests expect kProbeIo). If an object exists
    // but its canonical spelling cannot be proven under the verified parent, fail closed.
    if (GetFileAttributesW(candidate.c_str()) == INVALID_FILE_ATTRIBUTES) {
        *open_path = candidate;
        canonical_file->clear();
        return true;
    }
    return false;
}

}  // namespace

int probe_open_private_readonly(const wchar_t* path, int64_t expected_bytes, void** out_handle) {
    if (out_handle) *out_handle = nullptr;
    try {
        if (!path || !out_handle || expected_bytes <= 0 || expected_bytes > (128ll << 20)) return kProbeInvalid;
        size_t len = 0;
        while (len <= 32767 && path[len] != 0) ++len;
        if (len == 0 || len > 32767) return kProbeInvalid;
        probe_alloc_point();
        std::wstring norm;
        if (!path_form_allowed(path, len, &norm)) return kProbeInvalid;
        probe_alloc_point();
        const DWORD drive_type = GetDriveTypeW(norm.substr(0, 3).c_str());
        if (drive_type != DRIVE_FIXED && drive_type != DRIVE_REMOVABLE) return kProbeInvalid;
        probe_alloc_point();
        const size_t slash = norm.find_last_of(L'\\');
        if (slash == std::wstring::npos || slash < 2 || slash + 1 >= norm.size()) return kProbeInvalid;
        std::wstring parent;
        if (!parent_dir_of(norm, &parent)) return kProbeInvalid;
        const std::wstring raw_leaf = norm.substr(slash + 1);
        // R17/H8: keep the whole ancestor handle chain open (read-only share, no reparse traversal) across
        // the open; every ancestor identity/path/volume is rechecked at the end.
        probe_alloc_point();
        std::vector<FileHandle> chain;
        std::vector<BY_HANDLE_FILE_INFORMATION> chain_infos;
        std::vector<std::wstring> chain_paths;
        BY_HANDLE_FILE_INFORMATION pinfo{};
        std::wstring canonical_parent;
        if (!walk_parent_chain(norm, &chain, &chain_infos, &chain_paths, &pinfo, &canonical_parent)) {
            return kProbeInvalid;
        }
        probe_path_hook_point(1);  // parent chain opened (H8 test hook point)
        std::wstring open_path, canonical_file;
        if (!resolve_private_leaf(canonical_parent, raw_leaf, &open_path, &canonical_file)) return kProbeInvalid;
        probe_path_hook_point(2);  // leaf canonical resolved, before raw leaf open
        // Read-only, delete sharing allowed (pending delete/rename waits for our RAII handle), write sharing
        // denied so no writer can mutate the private bytes while the decoder holds the handle.
        FileHandle f;
        probe_alloc_point();
        f.h = CreateFileW(open_path.c_str(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_DELETE, nullptr,
                          OPEN_EXISTING,
                          FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_BACKUP_SEMANTICS |
                              FILE_FLAG_OVERLAPPED,
                          nullptr);
        if (f.h == INVALID_HANDLE_VALUE) return kProbeIo;
        probe_path_hook_point(3);  // leaf handle open
        if (GetFileType(f.h) != FILE_TYPE_DISK) return kProbeInvalid;
        BY_HANDLE_FILE_INFORMATION finfo{};
        if (!GetFileInformationByHandle(f.h, &finfo)) return kProbeIo;
        if (finfo.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT | kCloudRecallAttrs)) {
            return kProbeInvalid;
        }
        if (finfo.nNumberOfLinks != 1) return kProbeInvalid;
        if (finfo.dwVolumeSerialNumber != pinfo.dwVolumeSerialNumber) return kProbeInvalid;
        probe_alloc_point();
        const std::wstring final_path = final_path_of(f.h);
        if (canonical_file.empty() || final_path.empty() || !same_path_ci(final_path, canonical_file)) {
            return kProbeInvalid;
        }
        probe_alloc_point();
        std::wstring final_parent;
        if (!parent_dir_of(final_path, &final_parent) || !same_path_ci(final_parent, canonical_parent)) {
            return kProbeInvalid;
        }
        LARGE_INTEGER sz{};
        if (!GetFileSizeEx(f.h, &sz)) return kProbeIo;
        f.size = sz.QuadPart;
        if (f.size <= 0 || f.size > (128ll << 20)) return kProbeInvalid;
        if (f.size != expected_bytes) return kProbeInvalid;
        // Recheck every held ancestor handle (identity/path/volume/no reparse/cloud attrs) before handing out.
        probe_alloc_point();
        for (size_t i = 0; i < chain.size(); ++i) {
            BY_HANDLE_FILE_INFORMATION ci{};
            if (!GetFileInformationByHandle(chain[i].h, &ci) ||
                !(ci.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) ||
                (ci.dwFileAttributes & (FILE_ATTRIBUTE_REPARSE_POINT | kCloudRecallAttrs)) ||
                ci.nFileIndexHigh != chain_infos[i].nFileIndexHigh ||
                ci.nFileIndexLow != chain_infos[i].nFileIndexLow ||
                ci.dwVolumeSerialNumber != chain_infos[i].dwVolumeSerialNumber) {
                return kProbeInvalid;
            }
            probe_alloc_point();
            const std::wstring fp = final_path_of(chain[i].h);
            if (fp.empty() || !same_path_ci(fp, chain_paths[i])) return kProbeInvalid;
        }
        BY_HANDLE_FILE_INFORMATION finfo2{};
        if (!GetFileInformationByHandle(f.h, &finfo2) || finfo2.nNumberOfLinks != 1 ||
            finfo2.nFileIndexHigh != finfo.nFileIndexHigh || finfo2.nFileIndexLow != finfo.nFileIndexLow ||
            finfo2.dwVolumeSerialNumber != finfo.dwVolumeSerialNumber) {
            return kProbeInvalid;
        }
        *out_handle = f.h;
        f.h = INVALID_HANDLE_VALUE;  // ownership transferred to the caller
        return kProbeOk;
    } catch (const std::bad_alloc&) {
        return kProbeRuntimeMissing;
    } catch (...) {
        return kProbeInvalid;
    }
}

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
bool probe_test_parent_dir(const wchar_t* norm, wchar_t* out, size_t cap) {
    std::wstring parent;
    if (!norm || !out || cap == 0 || !parent_dir_of(norm, &parent)) return false;
    if (parent.size() + 1 > cap) return false;
    std::memcpy(out, parent.c_str(), (parent.size() + 1) * sizeof(wchar_t));
    return true;
}
#endif
}  // namespace xc

extern "C" int xc_probe_cached_audio(const wchar_t* path, int64_t expected_bytes, xc_media_probe* out) {
    using namespace xc;
    if (out) std::memset(out, 0, sizeof(*out));
    try {
        if (!path || !out || expected_bytes <= 0 || expected_bytes > (8ll << 30)) return kProbeInvalid;
        size_t len = 0;
        while (len <= 32767 && path[len] != 0) ++len;
        if (len == 0 || len > 32767) return kProbeInvalid;
        probe_alloc_point();
        std::wstring norm;
        if (!path_form_allowed(path, len, &norm)) return kProbeInvalid;
        // Local disk only (reject network/remote drives before opening).
        probe_alloc_point();
        const std::wstring root = norm.substr(0, 3);
        const DWORD drive_type = GetDriveTypeW(root.c_str());
        if (drive_type != DRIVE_FIXED && drive_type != DRIVE_REMOVABLE) return kProbeInvalid;
        probe_alloc_point();
        const size_t slash = norm.find_last_of(L'\\');
        if (slash == std::wstring::npos || slash < 2 || slash + 1 >= norm.size()) return kProbeInvalid;
        std::wstring parent;
        if (!parent_dir_of(norm, &parent)) return kProbeInvalid;
        const std::wstring raw_leaf = norm.substr(slash + 1);
        // R17/H8: keep the full ancestor handle chain open (read-only share, no reparse traversal) across
        // the whole probe; every ancestor identity/path/volume is rechecked at the end.
        probe_alloc_point();
        std::vector<FileHandle> chain;
        std::vector<BY_HANDLE_FILE_INFORMATION> chain_infos;
        std::vector<std::wstring> chain_paths;
        BY_HANDLE_FILE_INFORMATION pinfo{};
        std::wstring canonical_parent;
        if (!walk_parent_chain(norm, &chain, &chain_infos, &chain_paths, &pinfo, &canonical_parent)) {
            return kProbeInvalid;
        }
        probe_path_hook_point(1);  // parent chain opened (H8 test hook point)
        std::wstring open_path, canonical_file;
        if (!resolve_private_leaf(canonical_parent, raw_leaf, &open_path, &canonical_file)) return kProbeInvalid;
        probe_path_hook_point(2);  // leaf canonical resolved, before raw leaf open
        FileHandle f;
        probe_alloc_point();
        f.h = CreateFileW(open_path.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING,
                          FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_BACKUP_SEMANTICS, nullptr);
        if (f.h == INVALID_HANDLE_VALUE) return kProbeIo;
        probe_path_hook_point(3);  // leaf handle open
        if (GetFileType(f.h) != FILE_TYPE_DISK) return kProbeInvalid;
        BY_HANDLE_FILE_INFORMATION finfo{};
        if (!GetFileInformationByHandle(f.h, &finfo)) return kProbeIo;
        if (finfo.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT | kCloudRecallAttrs)) {
            return kProbeInvalid;
        }
        if (finfo.nNumberOfLinks != 1) return kProbeInvalid;  // reject hardlinks aliasing files outside staging
        if (finfo.dwVolumeSerialNumber != pinfo.dwVolumeSerialNumber) return kProbeInvalid;
        // Open without following the final reparse point and prove the handle resolves to the exact requested
        // canonical path under the same root-aware parent identity.
        probe_alloc_point();
        const std::wstring final_path = final_path_of(f.h);
        if (canonical_file.empty() || final_path.empty() || !same_path_ci(final_path, canonical_file)) {
            return kProbeInvalid;
        }
        probe_alloc_point();
        std::wstring final_parent;
        if (!parent_dir_of(final_path, &final_parent) || !same_path_ci(final_parent, canonical_parent)) {
            return kProbeInvalid;
        }
        LARGE_INTEGER sz{};
        if (!GetFileSizeEx(f.h, &sz)) return kProbeIo;
        f.size = sz.QuadPart;
        if (f.size <= 0 || f.size > (8ll << 30)) return kProbeInvalid;
        if (f.size != expected_bytes) return kProbeInvalid;
        xc_media_probe local{};
        int rc = probe_audio_file_impl(f.h, f.size, &local);
        if (rc != kProbeOk) return rc;
        if (local.kind == 0 || (local.kind & (local.kind - 1)) != 0) return kProbeInvalid;
        if (local.rate <= 0 || (local.channels != 1 && local.channels != 2)) return kProbeInvalid;
        // Recheck every held ancestor handle (identity/path/no reparse/cloud attrs) at the end; all handles
        // are released before this function returns (rename-after-close safe).
        probe_alloc_point();
        for (size_t i = 0; i < chain.size(); ++i) {
            BY_HANDLE_FILE_INFORMATION ci{};
            if (!GetFileInformationByHandle(chain[i].h, &ci) ||
                !(ci.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) ||
                (ci.dwFileAttributes & (FILE_ATTRIBUTE_REPARSE_POINT | kCloudRecallAttrs)) ||
                ci.nFileIndexHigh != chain_infos[i].nFileIndexHigh ||
                ci.nFileIndexLow != chain_infos[i].nFileIndexLow ||
                ci.dwVolumeSerialNumber != chain_infos[i].dwVolumeSerialNumber) {
                return kProbeInvalid;
            }
            probe_alloc_point();
            const std::wstring fp = final_path_of(chain[i].h);
            if (fp.empty() || !same_path_ci(fp, chain_paths[i])) return kProbeInvalid;
        }
        BY_HANDLE_FILE_INFORMATION finfo2{};
        if (!GetFileInformationByHandle(f.h, &finfo2) || finfo2.nNumberOfLinks != 1 ||
            finfo2.nFileIndexHigh != finfo.nFileIndexHigh || finfo2.nFileIndexLow != finfo.nFileIndexLow ||
            finfo2.dwVolumeSerialNumber != finfo.dwVolumeSerialNumber) {
            return kProbeInvalid;
        }
        *out = local;
        return kProbeOk;
    } catch (const std::bad_alloc&) {
        return kProbeRuntimeMissing;
    } catch (...) {
        return kProbeInvalid;
    }
}

#endif  // _WIN32
