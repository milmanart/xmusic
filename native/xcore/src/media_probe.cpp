#include "media_probe.h"

#include <algorithm>
#include <atomic>
#include <climits>
#include <cmath>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <new>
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
    ~FileHandle() {
        if (h != INVALID_HANDLE_VALUE) CloseHandle(h);
    }
};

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

bool literal_path_allowed(const wchar_t* path, size_t len, std::wstring* normalized_out) {
    if (len == 0 || len > 32767) return false;
    // Reject UNC, device namespaces, root-relative and drive-relative forms before touching the filesystem.
    if (!((path[0] >= L'A' && path[0] <= L'Z') || (path[0] >= L'a' && path[0] <= L'z'))) return false;
    if (path[1] != L':' || (path[2] != L'\\' && path[2] != L'/')) return false;
    if (len <= 3) return false;  // drive root is not a file path
    std::wstring norm;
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
        size_t slash = norm.find(L'\\', seg);
        std::wstring comp = norm.substr(seg, (slash == std::wstring::npos ? norm.size() : slash) - seg);
        if (comp == L"." || comp == L".." || is_reserved_component(comp)) return false;
        if (slash == std::wstring::npos) break;
        seg = slash + 1;
    }
    *normalized_out = norm;
    return true;
}

// Expand 8.3 short components (e.g. C:\Users\RUNNER~1\... on hosted Windows runners) to the canonical
// long form so final_path_of()/handle identity comparisons see the same spelling. For a missing leaf,
// resolve the deepest existing parent and append the remaining components unchanged. Never follows
// reparse points itself: walk_parent_chain() below still pins/checks every expanded directory.
std::wstring long_path_or_original(const std::wstring& norm) {
    std::wstring probe = norm;
    std::wstring suffix;
    for (;;) {
        std::vector<wchar_t> buf(32768, 0);
        const DWORD n = GetLongPathNameW(probe.c_str(), buf.data(), static_cast<DWORD>(buf.size()));
        if (n > 0 && n < buf.size()) {
            std::wstring result(buf.data(), n);
            for (auto& ch : result) {
                if (ch == L'/') ch = L'\\';
            }
            if (!suffix.empty()) result += suffix;
            return result;
        }
        if (probe.size() <= 3) break;
        const size_t slash = probe.find_last_of(L'\\');
        if (slash == std::wstring::npos || slash < 2) break;
        suffix = probe.substr(slash) + suffix;
        probe = (slash == 2) ? probe.substr(0, 3) : probe.substr(0, slash);
    }
    return norm;
}

bool path_form_allowed(const wchar_t* path, size_t len, std::wstring* normalized_out) {
    std::wstring norm;
    if (!literal_path_allowed(path, len, &norm)) return false;
    const std::wstring expanded = long_path_or_original(norm);
    std::wstring final_norm;
    // The canonical spelling must still be a drive-absolute, component-valid path.
    if (!literal_path_allowed(expanded.c_str(), expanded.size(), &final_norm)) return false;
    *normalized_out = final_norm;
    return true;
}

bool same_path_ci(const std::wstring& a, const std::wstring& b) {
    if (a.size() != b.size()) return false;
    return CompareStringOrdinal(a.c_str(), static_cast<int>(a.size()), b.c_str(), static_cast<int>(b.size()),
                                TRUE) == CSTR_EQUAL;
}

std::wstring final_path_of(HANDLE h) {
    DWORD need = GetFinalPathNameByHandleW(h, nullptr, 0, FILE_NAME_NORMALIZED | VOLUME_NAME_DOS);
    if (need == 0) return {};
    std::vector<wchar_t> buf(need + 1, 0);
    const DWORD n = GetFinalPathNameByHandleW(h, buf.data(), need + 1, FILE_NAME_NORMALIZED | VOLUME_NAME_DOS);
    if (n == 0 || n > need) return {};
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

bool probe_ebml_header(ProbeIo& io, int64_t pos, ebml::Header* eh, int64_t* end_off) {
    if (pos < 0 || pos >= io.size) return false;
    uint8_t hb[12];
    const size_t n = static_cast<size_t>(std::min<int64_t>(12, io.size - pos));
    if (!io.read(pos, hb, n)) return false;
    bool invalid = false;
    if (!ebml::read_header(hb, n, eh, &invalid) || invalid || eh->id == 0 || eh->len <= 0) return false;
    if (eh->size == ebml::kUnknownSize) {
        *end_off = io.size;
        return true;
    }
    if (eh->size > static_cast<uint64_t>(INT64_MAX)) return false;
    const int64_t body = static_cast<int64_t>(eh->size);
    if (pos > io.size - eh->len) return false;
    const int64_t payload = pos + eh->len;
    if (body > io.size - payload) return false;
    if (eh->id == ebml::kSegment) {
        *end_off = payload + body;
    } else {
        *end_off = payload + body;
    }
    return true;
}

bool probe_read_body(ProbeIo& io, int64_t off, int64_t len, int64_t max_len, std::vector<uint8_t>* out,
                     int* rc) {
    if (len <= 0 || len > max_len || off < 0 || off > io.size || len > io.size - off) {
        *rc = kProbeInvalid;
        return false;
    }
    out->resize(static_cast<size_t>(len));
    if (!io.read(off, out->data(), out->size())) {
        *rc = io.budget_exceeded ? kProbeInvalid : kProbeIo;
        return false;
    }
    return true;
}

bool probe_parse_info(const std::vector<uint8_t>& body, WebmHeader* wh) {
    size_t p = 0;
    while (p < body.size()) {
        ebml::Header eh{};
        bool inv = false;
        if (!ebml::read_header(body.data() + p, body.size() - p, &eh, &inv) || inv ||
            eh.size == ebml::kUnknownSize || eh.len > body.size() - p ||
            eh.size > body.size() - p - eh.len) {
            return false;
        }
        const size_t end = p + eh.len + static_cast<size_t>(eh.size);
        if (eh.id == ebml::kTimecodeScale) {
            if (eh.size == 0 || eh.size > 8) return false;
            const uint64_t v = ebml::read_uint(body.data() + p + eh.len, static_cast<size_t>(eh.size));
            if (v == 0) return false;
            wh->timecode_scale = v;
        } else if (eh.id == ebml::kDuration) {
            if (eh.size != 4 && eh.size != 8) return false;
            const double d = ebml::read_float(body.data() + p + eh.len, static_cast<size_t>(eh.size));
            if (!(d >= 0.0) || !std::isfinite(d)) return false;
            wh->duration_units = d;
        }
        p = end;
    }
    wh->have_info = true;
    return true;
}

bool probe_parse_tracks(const std::vector<uint8_t>& body, WebmHeader* wh, int* rc) {
    size_t p = 0;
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
        const size_t tend = p + th.len + static_cast<size_t>(th.size);
        if (th.id == ebml::kTrackEntry) {
            ++track_count;
            uint64_t number = 0, type = 0, delay = 0;
            std::string codec;
            const uint8_t* priv = nullptr;
            size_t priv_n = 0;
            size_t q = p + th.len;
            while (q < tend) {
                ebml::Header ch{};
                bool cinv = false;
                if (!ebml::read_header(body.data() + q, tend - q, &ch, &cinv) || cinv ||
                    ch.size == ebml::kUnknownSize || ch.len > tend - q ||
                    ch.size > tend - q - ch.len) {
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
            wh->track_number = number;
            wh->channels = channels;
            wh->pre_skip = pre_skip;
            wh->codec_delay_ns = static_cast<int64_t>(delay);
        }
        p = tend;
    }
    (void)entries_pos;
    if (track_count != 1) {
        *rc = kProbeUnsupported;
        return false;
    }
    wh->have_tracks = true;
    return true;
}

bool probe_find_next_cluster(ProbeIo& io, int64_t from, int64_t limit, int64_t* found) {
    static const uint8_t pat[4] = {0x1F, 0x43, 0xB6, 0x75};
    *found = -1;
    if (from < 0) from = 0;
    if (limit > io.size) limit = io.size;
    uint8_t buf[64 * 1024];
    int64_t pos = from;
    size_t carry = 0;
    while (pos < limit) {
        const size_t want = static_cast<size_t>(std::min<int64_t>(static_cast<int64_t>(sizeof(buf)) - carry, limit - pos));
        if (want == 0) break;
        if (!io.read(pos, buf + carry, want)) return false;
        const size_t have = carry + want;
        for (size_t i = 0; i + 4 <= have; ++i) {
            if (buf[i] == pat[0] && buf[i + 1] == pat[1] && buf[i + 2] == pat[2] && buf[i + 3] == pat[3]) {
                *found = pos - static_cast<int64_t>(carry) + static_cast<int64_t>(i);
                return true;
            }
        }
        pos += static_cast<int64_t>(want);
        // Keep last 3 bytes as overlap for a pattern crossing the chunk boundary.
        if (have >= 3) {
            buf[0] = buf[have - 3];
            buf[1] = buf[have - 2];
            buf[2] = buf[have - 1];
            carry = 3;
        } else {
            carry = have;
        }
        if (carry == have && have < 3) {
            // next loop appends after carry; pos already advanced by want
            // bytes already read are in buf[0..carry)
            break;
        }
    }
    return true;
}

bool probe_load_cluster(ProbeIo& io, int64_t offset, int64_t end, const WebmHeader& wh, std::vector<uint8_t>* buf,
                        Cluster* c, int* rc) {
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
    if (!io.read(offset, buf->data(), buf->size())) {
        *rc = io.budget_exceeded ? kProbeInvalid : kProbeIo;
        return false;
    }
    Cluster cl;
    cl.offset = offset;
    cl.end = end;
    cl.time_ms = 0;
    const bool parsed = parse_cluster(buf->data(), buf->size(), wh, &cl);
    if (!parsed || cl.packets.empty()) {
        *rc = kProbeInvalid;
        return false;
    }
    *c = std::move(cl);
    return true;
}

int probe_webm_file(HANDLE h, int64_t size, xc_media_probe* out) {
    ProbeIo io;
    io.h = h;
    io.size = size;
    WebmHeader wh;
    try {
        ebml::Header ebml_h{}, seg_h{};
        int64_t end = 0;
        if (!probe_ebml_header(io, 0, &ebml_h, &end)) return kProbeInvalid;
        if (ebml_h.id != ebml::kEBML || ebml_h.size == ebml::kUnknownSize) return kProbeInvalid;
        if (ebml_h.size > (1ll << 20)) return kProbeInvalid;
        const int64_t seg_pos = end;
        if (!probe_ebml_header(io, seg_pos, &seg_h, &end)) return kProbeInvalid;
        if (seg_h.id != ebml::kSegment) return kProbeInvalid;
        wh.segment_data = seg_pos + seg_h.len;
        if (seg_h.size == ebml::kUnknownSize) {
            wh.segment_end = size;
        } else {
            if (end > size || end < wh.segment_data) return kProbeInvalid;
            wh.segment_end = end;
        }
        int64_t pos = wh.segment_data;
        std::vector<std::pair<int64_t, int64_t>> cluster_spans;
        bool before_first_cluster = true;
        int children = 0;
        while (pos < wh.segment_end) {
            if (++children > 200000) return kProbeInvalid;
            ebml::Header eh{};
            int64_t el_end = 0;
            if (!probe_ebml_header(io, pos, &eh, &el_end)) return kProbeInvalid;
            if (eh.size != ebml::kUnknownSize && (el_end > wh.segment_end || el_end <= pos)) return kProbeInvalid;
            if (eh.id == ebml::kCluster) {
                before_first_cluster = false;
                if (eh.size == ebml::kUnknownSize) {
                    int64_t next = -1;
                    if (!probe_find_next_cluster(io, pos + eh.len, wh.segment_end, &next)) {
                        return io.budget_exceeded ? kProbeInvalid : kProbeIo;
                    }
                    const int64_t cend = next < 0 ? wh.segment_end : next;
                    if (cend <= pos + eh.len) return kProbeInvalid;
                    cluster_spans.push_back({pos, cend});
                    pos = cend;
                    if (next < 0) break;
                    continue;
                }
                const int64_t cend = el_end;
                if (cend <= pos) return kProbeInvalid;
                cluster_spans.push_back({pos, cend});
                pos = cend;
                continue;
            }
            if (eh.size == ebml::kUnknownSize) return kProbeInvalid;
            const int64_t body_off = pos + eh.len;
            const int64_t body_len = static_cast<int64_t>(eh.size);
            int rc = kProbeOk;
            if (eh.id == ebml::kInfo) {
                if (!before_first_cluster) return kProbeInvalid;
                std::vector<uint8_t> body;
                if (!probe_read_body(io, body_off, body_len, 1ll << 20, &body, &rc)) return rc;
                if (!probe_parse_info(body, &wh)) return kProbeInvalid;
            } else if (eh.id == ebml::kTracks) {
                if (!before_first_cluster) return kProbeInvalid;
                std::vector<uint8_t> body;
                if (!probe_read_body(io, body_off, body_len, 4ll << 20, &body, &rc)) return rc;
                if (!probe_parse_tracks(body, &wh, &rc)) return rc;
            } else if (eh.id == ebml::kSegment) {
                return kProbeInvalid;
            }
            // SeekHead/Cues/Void/Tags are skipped by validated size without allocation or trust.
            pos = el_end;
        }
        if (!wh.have_tracks) return kProbeInvalid;
        if (cluster_spans.empty()) return kProbeInvalid;
        const auto first_span = cluster_spans.front();
        const auto last_span = cluster_spans.back();

        int opus_err = 0;
        OpusDecoder* dec = opus_decoder_create(48000, wh.channels, &opus_err);
        if (!dec || opus_err != OPUS_OK) {
            if (dec) opus_decoder_destroy(dec);
            return kProbeRuntimeMissing;
        }
        std::vector<uint8_t> buf;
        std::vector<int16_t> pcm(5760 * 2);
        auto decode_packet = [&](const Cluster& c, const OpusPacket& pk, int* n_out) -> bool {
            if (pk.size == 0 || pk.size > (1u << 20) || pk.offset < c.offset || pk.frames <= 0 ||
                pk.trim_end < 0) {
                return false;
            }
            const int64_t rel = pk.offset - c.offset;
            if (rel < 0 || rel > static_cast<int64_t>(buf.size()) ||
                static_cast<int64_t>(pk.size) > static_cast<int64_t>(buf.size()) - rel) {
                return false;
            }
            const int n = opus_decode(dec, buf.data() + rel, static_cast<opus_int32>(pk.size), pcm.data(), 5760, 0);
            if (n <= 0 || n != pk.frames || pk.trim_end > n) return false;
            *n_out = n;
            return true;
        };
        try {
            // First endpoint: presentation coverage [0,960) from physical first cluster forward. A packet
            // error propagates immediately (never skipped to let a later healthy cluster satisfy the count).
            int64_t cov_end = 0;
            bool any_present = false;
            bool reached_end = false;
            constexpr size_t kMaxFirstClusters = 128;
            for (size_t ci = 0; ci < cluster_spans.size() && ci < kMaxFirstClusters; ++ci) {
                int rc = kProbeOk;
                Cluster c;
                if (!probe_load_cluster(io, cluster_spans[ci].first, cluster_spans[ci].second, wh, &buf, &c, &rc)) {
                    opus_decoder_destroy(dec);
                    return rc;
                }
                for (const auto& pk : c.packets) {
                    int n = 0;
                    if (!decode_packet(c, pk, &n)) {
                        opus_decoder_destroy(dec);
                        return kProbeInvalid;
                    }
                    const int64_t pkt_end = pk.start + n - pk.trim_end;
                    if (pkt_end > 0) {
                        const int64_t s = std::max<int64_t>(0, pk.start);
                        if (s > cov_end + 48) {
                            opus_decoder_destroy(dec);
                            return kProbeInvalid;  // timestamp gap in presented coverage
                        }
                        if (pkt_end > cov_end) cov_end = pkt_end;
                        any_present = true;
                    }
                    if (cov_end >= 960) break;
                }
                if (cov_end >= 960) break;
                if (ci + 1 == cluster_spans.size()) reached_end = true;
            }
            if (!any_present) {
                opus_decoder_destroy(dec);
                return kProbeInvalid;
            }
            if (cov_end < 960 && !reached_end) {
                opus_decoder_destroy(dec);
                return kProbeInvalid;  // coverage cap reached before a proven short-clip end
            }
            // Last endpoint: validate the physical last cluster independently and require the last packet
            // to yield non-discarded presentation frames with contiguous internal packet timestamps.
            int rc = kProbeOk;
            Cluster last_c;
            if (!probe_load_cluster(io, last_span.first, last_span.second, wh, &buf, &last_c, &rc)) {
                opus_decoder_destroy(dec);
                return rc;
            }
            opus_decoder_ctl(dec, OPUS_RESET_STATE);
            bool last_present = false;
            bool any_last = false;
            int64_t prev_raw_end = INT64_MIN;
            for (const auto& pk : last_c.packets) {
                int n = 0;
                if (!decode_packet(last_c, pk, &n)) {
                    opus_decoder_destroy(dec);
                    return kProbeInvalid;
                }
                if (prev_raw_end != INT64_MIN && pk.start > prev_raw_end + 48) {
                    opus_decoder_destroy(dec);
                    return kProbeInvalid;  // gap inside last cluster
                }
                prev_raw_end = pk.start + n;
                const bool presented = (n - pk.trim_end) > 0 && (pk.start + n - pk.trim_end) > 0;
                if (presented) last_present = true;
                else last_present = false;
                any_last |= presented;
            }
            if (!any_last || !last_present) {
                opus_decoder_destroy(dec);
                return kProbeInvalid;
            }
        } catch (...) {
            opus_decoder_destroy(dec);
            throw;
        }
        opus_decoder_destroy(dec);
        const int64_t dur_ms = wh.duration_ms();
        out->kind = kDecoderWebmOpus;
        out->rate = 48000;
        out->channels = wh.channels;
        out->frames48 = dur_ms > 0 ? dur_ms * 48 : 0;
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
        note_step();
        if (r == ReadResult::Ready) break;
        if (r == ReadResult::NeedBytes) {
            int e = fill(need, &total_read);
            if (e != kProbeOk) return e;
            if (++steps > 200000) return kProbeInvalid;
            continue;
        }
        if (r == ReadResult::Unsupported) return kProbeUnsupported;
        return kProbeInvalid;
    }
    for (;;) {
        ReadResult r = idx.validate_all(store, need);
        note_step();
        if (r == ReadResult::Ready) break;
        if (r == ReadResult::NeedBytes) {
            int e = fill(need, &total_read);
            if (e != kProbeOk) return e;
            if (++steps > 200000) return kProbeInvalid;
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
        if (!ctx.configure(cfg, info.trim_start_ticks, info.timescale, media_frames, &err)) {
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
        if (!ectx.configure(cfg, info.trim_start_ticks, info.timescale, 0, &eerr)) {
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

// R17/R18: drive-root-aware parent splitter and component-by-component no-reparse walk. Every directory
// prefix from the drive root is opened with FILE_FLAG_OPEN_REPARSE_POINT and checked before its child path
// is even constructed, so an intermediate junction/symlink is rejected rather than traversed. The final
// parent handle stays open (without FILE_SHARE_DELETE) across the probe to anchor its identity.
bool parent_dir_of(const std::wstring& norm, std::wstring* parent) {
    if (!parent || norm.size() <= 3) return false;
    if (!((norm[0] >= L'A' && norm[0] <= L'Z') || (norm[0] >= L'a' && norm[0] <= L'z')) || norm[1] != L':' ||
        norm[2] != L'\\') {
        return false;
    }
    const size_t slash = norm.find_last_of(L'\\');
    if (slash == std::wstring::npos || slash < 2) return false;
    if (slash == 2) *parent = norm.substr(0, 3);  // drive-root file C:\song.webm -> C:\ (never C:)
    else *parent = norm.substr(0, slash);
    return true;
}

bool walk_parent_chain(const std::wstring& norm, FileHandle* out_parent, BY_HANDLE_FILE_INFORMATION* out_info) {
    std::wstring parent_path;
    if (!parent_dir_of(norm, &parent_path)) return false;
    const std::wstring root = norm.substr(0, 3);
    HANDLE current = CreateFileW(root.c_str(), FILE_READ_ATTRIBUTES, FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr,
                                 OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
    if (current == INVALID_HANDLE_VALUE) return false;
    BY_HANDLE_FILE_INFORMATION rinfo{};
    if (!GetFileInformationByHandle(current, &rinfo) || !(rinfo.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) ||
        (rinfo.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT)) {
        CloseHandle(current);
        return false;
    }
    BY_HANDLE_FILE_INFORMATION last_info = rinfo;
    std::wstring cur = root;
    if (parent_path.size() > 3) {
        const std::wstring tail = parent_path.substr(3);
        size_t pos = 0;
        while (pos <= tail.size()) {
            const size_t slash = tail.find(L'\\', pos);
            const std::wstring comp = tail.substr(pos, slash == std::wstring::npos ? std::wstring::npos : slash - pos);
            if (comp.empty()) {
                CloseHandle(current);
                return false;
            }
            if (cur.size() == 3) cur += comp;
            else {
                cur += L'\\';
                cur += comp;
            }
            HANDLE h = CreateFileW(cur.c_str(), FILE_READ_ATTRIBUTES, FILE_SHARE_READ | FILE_SHARE_WRITE, nullptr,
                                   OPEN_EXISTING, FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
            if (h == INVALID_HANDLE_VALUE) {
                CloseHandle(current);
                return false;
            }
            BY_HANDLE_FILE_INFORMATION info{};
            if (!GetFileInformationByHandle(h, &info) || !(info.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) ||
                (info.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) ||
                info.dwVolumeSerialNumber != rinfo.dwVolumeSerialNumber) {
                CloseHandle(h);
                CloseHandle(current);
                return false;
            }
            const std::wstring final_dir = final_path_of(h);
            if (final_dir.empty() || !same_path_ci(final_dir, cur)) {
                CloseHandle(h);
                CloseHandle(current);
                return false;
            }
            CloseHandle(current);
            current = h;
            last_info = info;
            if (slash == std::wstring::npos) break;
            pos = slash + 1;
        }
    } else {
        const std::wstring final_dir = final_path_of(current);
        if (final_dir.empty() || !same_path_ci(final_dir, root)) {
            CloseHandle(current);
            return false;
        }
    }
    if (out_parent) out_parent->h = current;
    else CloseHandle(current);
    if (out_info) *out_info = last_info;
    return true;
}

}  // namespace

int probe_open_private_readonly(const wchar_t* path, int64_t expected_bytes, void** out_handle) {
    if (out_handle) *out_handle = nullptr;
    if (!path || !out_handle || expected_bytes <= 0 || expected_bytes > (128ll << 20)) return kProbeInvalid;
    size_t len = 0;
    while (len <= 32767 && path[len] != 0) ++len;
    if (len == 0 || len > 32767) return kProbeInvalid;
    std::wstring norm;
    if (!path_form_allowed(path, len, &norm)) return kProbeInvalid;
    const DWORD drive_type = GetDriveTypeW(norm.substr(0, 3).c_str());
    if (drive_type != DRIVE_FIXED && drive_type != DRIVE_REMOVABLE) return kProbeInvalid;
    std::wstring parent;
    if (!parent_dir_of(norm, &parent)) return kProbeInvalid;
    try {
        FileHandle parent_h;
        BY_HANDLE_FILE_INFORMATION pinfo{};
        if (!walk_parent_chain(norm, &parent_h, &pinfo)) return kProbeInvalid;
        // Read-only, delete sharing allowed (pending delete/rename waits for our RAII handle), write sharing
        // denied so no writer can mutate the private bytes while the decoder holds the handle.
        FileHandle f;
        f.h = CreateFileW(norm.c_str(), GENERIC_READ, FILE_SHARE_READ | FILE_SHARE_DELETE, nullptr, OPEN_EXISTING,
                          FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_BACKUP_SEMANTICS |
                              FILE_FLAG_OVERLAPPED,
                          nullptr);
        if (f.h == INVALID_HANDLE_VALUE) return kProbeIo;
        if (GetFileType(f.h) != FILE_TYPE_DISK) return kProbeInvalid;
        BY_HANDLE_FILE_INFORMATION finfo{};
        if (!GetFileInformationByHandle(f.h, &finfo)) return kProbeIo;
        constexpr DWORD kCloudRecallAttrs = FILE_ATTRIBUTE_OFFLINE | 0x00400000u | 0x00040000u;
        if (finfo.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT | kCloudRecallAttrs)) {
            return kProbeInvalid;
        }
        if (finfo.nNumberOfLinks != 1) return kProbeInvalid;
        if (finfo.dwVolumeSerialNumber != pinfo.dwVolumeSerialNumber) return kProbeInvalid;
        const std::wstring final_path = final_path_of(f.h);
        if (final_path.empty() || !same_path_ci(final_path, norm)) return kProbeInvalid;
        std::wstring final_parent;
        if (!parent_dir_of(final_path, &final_parent) || !same_path_ci(final_parent, parent)) return kProbeInvalid;
        LARGE_INTEGER sz{};
        if (!GetFileSizeEx(f.h, &sz)) return kProbeIo;
        f.size = sz.QuadPart;
        if (f.size <= 0 || f.size > (128ll << 20)) return kProbeInvalid;
        if (f.size != expected_bytes) return kProbeInvalid;
        FileHandle recheck_parent;
        BY_HANDLE_FILE_INFORMATION rinfo{};
        if (!walk_parent_chain(norm, &recheck_parent, &rinfo)) return kProbeInvalid;
        if (rinfo.nFileIndexHigh != pinfo.nFileIndexHigh || rinfo.nFileIndexLow != pinfo.nFileIndexLow ||
            rinfo.dwVolumeSerialNumber != pinfo.dwVolumeSerialNumber ||
            (rinfo.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT)) {
            return kProbeInvalid;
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
    if (!path || !out || expected_bytes <= 0 || expected_bytes > (8ll << 30)) return kProbeInvalid;
    size_t len = 0;
    while (len <= 32767 && path[len] != 0) ++len;
    if (len == 0 || len > 32767) return kProbeInvalid;
    std::wstring norm;
    if (!path_form_allowed(path, len, &norm)) return kProbeInvalid;
    // Local disk only (reject network/remote drives before opening).
    const DWORD drive_type = GetDriveTypeW(norm.substr(0, 3).c_str());
    if (drive_type != DRIVE_FIXED && drive_type != DRIVE_REMOVABLE) return kProbeInvalid;
    std::wstring parent;
    if (!parent_dir_of(norm, &parent)) return kProbeInvalid;
    try {
        // R17/R18: walk and pin every parent component from the drive root without traversing any reparse
        // point; no intermediate junction is ever opened through.
        FileHandle parent_h;
        BY_HANDLE_FILE_INFORMATION pinfo{};
        if (!walk_parent_chain(norm, &parent_h, &pinfo)) return kProbeInvalid;
        FileHandle f;
        f.h = CreateFileW(norm.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING,
                          FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_BACKUP_SEMANTICS, nullptr);
        if (f.h == INVALID_HANDLE_VALUE) return kProbeIo;
        if (GetFileType(f.h) != FILE_TYPE_DISK) return kProbeInvalid;
        BY_HANDLE_FILE_INFORMATION finfo{};
        if (!GetFileInformationByHandle(f.h, &finfo)) return kProbeIo;
        constexpr DWORD kCloudRecallAttrs = FILE_ATTRIBUTE_OFFLINE | 0x00400000u | 0x00040000u;
        if (finfo.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT | kCloudRecallAttrs)) {
            return kProbeInvalid;
        }
        if (finfo.nNumberOfLinks != 1) return kProbeInvalid;  // reject hardlinks aliasing files outside staging
        if (finfo.dwVolumeSerialNumber != pinfo.dwVolumeSerialNumber) return kProbeInvalid;
        // Open without following the final reparse point and prove the handle resolves to the exact requested
        // normalized path under the same root-aware parent identity.
        const std::wstring final_path = final_path_of(f.h);
        if (final_path.empty() || !same_path_ci(final_path, norm)) return kProbeInvalid;
        std::wstring final_parent;
        if (!parent_dir_of(final_path, &final_parent) || !same_path_ci(final_parent, parent)) return kProbeInvalid;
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
        // Re-walk the parent chain and compare identity at the end (detect parent/link swap during probing);
        // all handles are released before this function returns (rename-after-close safe).
        FileHandle recheck_parent;
        BY_HANDLE_FILE_INFORMATION rinfo{};
        if (!walk_parent_chain(norm, &recheck_parent, &rinfo)) return kProbeInvalid;
        if (rinfo.nFileIndexHigh != pinfo.nFileIndexHigh || rinfo.nFileIndexLow != pinfo.nFileIndexLow ||
            rinfo.dwVolumeSerialNumber != pinfo.dwVolumeSerialNumber ||
            (rinfo.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT)) {
            return kProbeInvalid;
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
