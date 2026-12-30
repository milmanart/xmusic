#include "mp4_demux.h"

#include <algorithm>
#include <atomic>
#include <cctype>
#include <climits>
#include <cstring>
#include <limits>
#include <map>
#include <set>
#include <utility>

#include "bytestore.h"

namespace xc {

namespace {

constexpr int64_t kMaxResourceBytes = 8ll << 30;       // 8 GiB addressable stream resource
constexpr int64_t kMaxMoovBytes = 16ll << 20;          // retained index data cap
constexpr int64_t kMaxMoofBytes = 4ll << 20;
constexpr int64_t kMaxSidxBytes = 1ll << 20;
constexpr int64_t kMaxFtypBytes = 4096;
constexpr int64_t kMaxAscBytes = 256;
constexpr int64_t kMaxAuBytes = 1ll << 20;              // 1 MiB per access unit
constexpr int64_t kMaxAuEntries = 1000000;
constexpr int64_t kMaxBoxes = 65536;
constexpr int kMaxDepth = 16;
constexpr int64_t kMaxPresentationFrames = 24ll * 3600 * 48000;  // 24 h at 48 kHz output
constexpr int64_t kIndexBudgetBytes = 16ll << 20;                // shared retained index budget
constexpr uint64_t kWorkQuota = 4000000;                         // per-call CPU work ceiling
std::atomic<int64_t> g_test_index_budget{kIndexBudgetBytes};
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
std::atomic<uint64_t> g_test_work_ops{0};          // last call work ops
std::atomic<uint64_t> g_test_work_total{0};        // cumulative work ops since reset
std::atomic<uint64_t> g_test_work_peak{0};         // peak per-call work ops since reset
std::atomic<uint64_t> g_test_work_yields{0};       // total Yield continuations
std::atomic<uint64_t> g_test_work_ceiling{0};      // 0 = production kWorkQuota
std::atomic<int64_t> g_test_box_count{0};
std::atomic<int64_t> g_test_trun_reserve{0};
#endif
int64_t index_budget_bytes() { return g_test_index_budget.load(std::memory_order_relaxed); }
constexpr int64_t kMaxSampleRate = 192000;
constexpr uint32_t kMaxTimescale = 0x7FFFFFFFu;

inline uint16_t be16(const uint8_t* p) { return static_cast<uint16_t>((p[0] << 8) | p[1]); }
inline uint32_t be32(const uint8_t* p) {
    return (static_cast<uint32_t>(p[0]) << 24) | (static_cast<uint32_t>(p[1]) << 16) |
           (static_cast<uint32_t>(p[2]) << 8) | static_cast<uint32_t>(p[3]);
}
inline uint64_t be64(const uint8_t* p) {
    return (static_cast<uint64_t>(be32(p)) << 32) | static_cast<uint64_t>(be32(p + 4));
}
inline int64_t be_signed(const uint8_t* p, int bytes) {
    int64_t v = 0;
    if (bytes == 1) v = static_cast<int8_t>(p[0]);
    else if (bytes == 2) v = static_cast<int16_t>(be16(p));
    else if (bytes == 3) {
        int32_t x = (static_cast<int32_t>(p[0]) << 16) | (static_cast<int32_t>(p[1]) << 8) | p[2];
        if (x & 0x800000) x |= ~0xFFFFFF;
        v = x;
    } else if (bytes == 4) v = static_cast<int32_t>(be32(p));
    else if (bytes == 8) v = static_cast<int64_t>(be64(p));
    return v;
}

inline uint32_t fourcc(const char* s) {
    return (static_cast<uint32_t>(static_cast<uint8_t>(s[0])) << 24) |
           (static_cast<uint32_t>(static_cast<uint8_t>(s[1])) << 16) |
           (static_cast<uint32_t>(static_cast<uint8_t>(s[2])) << 8) | static_cast<uint8_t>(s[3]);
}
constexpr uint32_t FCC_moov = 0x6D6F6F76u;
constexpr uint32_t FCC_mdat = 0x6D646174u;
constexpr uint32_t FCC_ftyp = 0x66747970u;
constexpr uint32_t FCC_free = 0x66726565u;
constexpr uint32_t FCC_skip = 0x736B6970u;
constexpr uint32_t FCC_styp = 0x73747970u;
constexpr uint32_t FCC_sidx = 0x73696478u;
constexpr uint32_t FCC_moof = 0x6D6F6F66u;
constexpr uint32_t FCC_mfra = 0x6D667261u;
constexpr uint32_t FCC_wide = 0x77696465u;
constexpr uint32_t FCC_uuid = 0x75756964u;
constexpr uint32_t FCC_meta = 0x6D657461u;

bool add_overflow(int64_t a, int64_t b, int64_t* out) {
    if ((b > 0 && a > INT64_MAX - b) || (b < 0 && a < INT64_MIN - b)) return true;
    *out = a + b;
    return false;
}
bool mul_overflow(int64_t a, int64_t b, int64_t* out) {
    if (a == 0 || b == 0) { *out = 0; return false; }
    if (a > 0 && b > 0 && a > INT64_MAX / b) return true;
    if (a < 0 && b < 0 && a < INT64_MAX / b) return true;
    if (a > 0 && b < 0 && b < INT64_MIN / a) return true;
    if (a < 0 && b > 0 && a < INT64_MIN / b) return true;
    *out = a * b;
    return false;
}

struct Box {
    uint32_t type = 0;
    int64_t off = 0;
    int64_t size = 0;
    int64_t hdr = 0;
    bool to_eof = false;
};

struct Slice {
    const uint8_t* p = nullptr;
    size_t n = 0;
    size_t pos = 0;
    bool ok = true;
    bool need(size_t k) {
        if (!ok || pos > n || k > n - pos) { ok = false; return false; }
        return true;
    }
    bool skip(size_t k) {
        if (!need(k)) return false;
        pos += k;
        return true;
    }
    uint8_t u8() {
        if (!need(1)) return 0;
        return p[pos++];
    }
    uint16_t u16() {
        if (!need(2)) return 0;
        uint16_t v = be16(p + pos);
        pos += 2;
        return v;
    }
    uint32_t u32() {
        if (!need(4)) return 0;
        uint32_t v = be32(p + pos);
        pos += 4;
        return v;
    }
    uint64_t u64() {
        if (!need(8)) return 0;
        uint64_t v = be64(p + pos);
        pos += 8;
        return v;
    }
};

bool read_fullbox_header(Slice& s, uint8_t max_version, uint8_t* version_out, uint32_t* flags_out) {
    if (!s.need(4)) return false;
    const uint8_t ver = s.u8();
    const uint32_t flags = (static_cast<uint32_t>(s.u8()) << 16) |
                           (static_cast<uint32_t>(s.u8()) << 8) | static_cast<uint32_t>(s.u8());
    if (!s.ok || ver > max_version) return false;
    if (version_out) *version_out = ver;
    if (flags_out) *flags_out = flags;
    return true;
}

struct RawBox {
    uint32_t type = 0;
    int64_t off = 0;
    int64_t payload_off = 0;
    int64_t size = 0;
    int64_t hdr = 0;
};

// Iterates child boxes in a memory buffer [base, base+len).
struct ChildIter {
    const uint8_t* data = nullptr;
    size_t len = 0;
    size_t pos = 0;
    int64_t base = 0;
    bool bad = false;
    int64_t* box_counter = nullptr;
    bool next(RawBox* out) {
        if (bad || pos >= len) return false;
        if (len - pos < 8) { bad = true; return false; }
        const uint8_t* p = data + pos;
        uint64_t size = be32(p);
        uint32_t type = be32(p + 4);
        uint64_t hdr = 8;
        if (size == 1) {
            if (len - pos < 16) { bad = true; return false; }
            size = be64(p + 8);
            hdr = 16;
        } else if (size == 0) {
            size = len - pos;
        }
        if (size < hdr || size > len - pos) { bad = true; return false; }
        if (box_counter && ++(*box_counter) > kMaxBoxes) { bad = true; return false; }
        out->type = type;
        out->off = base + static_cast<int64_t>(pos);
        out->hdr = static_cast<int64_t>(hdr);
        out->payload_off = out->off + out->hdr;
        out->size = static_cast<int64_t>(size);
        pos += static_cast<size_t>(size);
        return true;
    }
};

// ---- checked helpers ----
bool convert_ticks(int64_t value, uint32_t from_ts, uint32_t to_ts, int64_t* out) {
    if (from_ts == 0 || to_ts == 0 || value < 0 || !out) return false;
    const int64_t q = value / static_cast<int64_t>(from_ts);
    const int64_t r = value % static_cast<int64_t>(from_ts);
    int64_t qv = 0;
    if (mul_overflow(q, static_cast<int64_t>(to_ts), &qv)) return false;
    const int64_t rv = r * static_cast<int64_t>(to_ts);  // r < 2^31, to_ts <= 2^31 -> < 2^62
    int64_t frac = (rv + static_cast<int64_t>(from_ts) / 2) / static_cast<int64_t>(from_ts);
    return !add_overflow(qv, frac, out);
}

int64_t max_duration_ticks(uint32_t ts) {
    return 86400LL * static_cast<int64_t>(ts);  // 86,400 * 2,147,483,647 < 2^47
}

// ---- AAC-LC AudioSpecificConfig parsing ----
struct AscReader {
    const uint8_t* p;
    size_t nbits;
    size_t bit = 0;
    bool ok = true;
    bool get(int bits, uint32_t* out) {
        if (!ok || bits < 0 || bits > 32 || static_cast<size_t>(bits) > nbits - std::min(bit, nbits)) {
            ok = false;
            return false;
        }
        if (bit > nbits || static_cast<size_t>(bits) > nbits - bit) {
            ok = false;
            return false;
        }
        uint32_t v = 0;
        for (int i = 0; i < bits; ++i) {
            uint8_t b = p[bit >> 3];
            v = (v << 1) | ((b >> (7 - (bit & 7))) & 1u);
            ++bit;
        }
        *out = v;
        return true;
    }
    size_t remaining() const { return bit < nbits ? nbits - bit : 0; }
};

int aac_rate_from_index(int idx) {
    static const int rates[16] = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
                                  16000, 12000, 11025, 8000, 7350, 0, 0, 0};
    return (idx >= 0 && idx < 16) ? rates[idx] : 0;
}

// Parses ASC. Supports AAC-LC only (object type 2); reports Unsupported for HE/PS/other profiles and Invalid
// for truncated configurations/extensions.
ReadResult parse_asc(const uint8_t* asc, uint32_t len, int* rate, int* channels, int* object_type,
                     std::string* err) {
    if (len < 2 || len > kMaxAscBytes) { *err = "ASC length"; return ReadResult::Invalid; }
    AscReader r{asc, static_cast<size_t>(len) * 8, 0, true};
    uint32_t aot = 0;
    if (!r.get(5, &aot)) { *err = "ASC truncated"; return ReadResult::Invalid; }
    if (aot == 31) {
        if (!r.get(6, &aot)) { *err = "ASC truncated"; return ReadResult::Invalid; }
        aot += 32;
    }
    int sfi = 0;
    uint32_t sfi_u = 0;
    if (!r.get(4, &sfi_u)) { *err = "ASC truncated"; return ReadResult::Invalid; }
    sfi = static_cast<int>(sfi_u);
    int sr = 0;
    if (sfi == 15) {
        uint32_t sr_u = 0;
        if (!r.get(24, &sr_u)) { *err = "ASC truncated"; return ReadResult::Invalid; }
        sr = static_cast<int>(sr_u);
    } else {
        sr = aac_rate_from_index(sfi);
    }
    int chcfg = 0;
    uint32_t chcfg_u = 0;
    if (!r.get(4, &chcfg_u)) { *err = "ASC truncated"; return ReadResult::Invalid; }
    chcfg = static_cast<int>(chcfg_u);
    if (aot == 5 || aot == 29) {
        *err = "HE-AAC profile is not supported";
        return ReadResult::Unsupported;
    }
    if (aot != 2) {
        *err = "AAC profile not supported";
        return ReadResult::Unsupported;
    }
    if (sr < 8000 || sr > 48000) {
        *err = "ASC sample rate";
        return ReadResult::Unsupported;
    }
    int chans = 0;
    if (chcfg == 1) chans = 1;
    else if (chcfg == 2) chans = 2;
    else { *err = "ASC channel configuration"; return ReadResult::Unsupported; }
    // GASpecificConfig: frameLengthFlag, dependsOnCoreCoder (+14-bit delay), extensionFlag.
    uint32_t frame_len_flag = 0, depends = 0, ext = 0;
    if (!r.get(1, &frame_len_flag) || !r.get(1, &depends)) {
        *err = "ASC truncated GASpecificConfig";
        return ReadResult::Invalid;
    }
    if (frame_len_flag != 0) { *err = "960-frame AAC"; return ReadResult::Unsupported; }
    if (depends != 0) {
        // Core-coder dependency is outside the raw AAC-LC subset.
        *err = "AAC core coder dependency";
        return ReadResult::Unsupported;
    }
    if (!r.get(1, &ext)) { *err = "ASC truncated GASpecificConfig"; return ReadResult::Invalid; }
    if (ext != 0) {
        *err = "AAC extension flag";
        return ReadResult::Unsupported;
    }
    // Explicit backward-compatible SBR signaling (syncExtensionType 0x2b7). When present it must be
    // complete; after the supported config/extension every remaining bit must be zero padding (R26).
    while (r.remaining() > 0) {
        if (r.remaining() < 11) {
            uint32_t pad = 0;
            if (!r.get(static_cast<int>(r.remaining()), &pad) || pad != 0) {
                *err = "ASC truncated extension";
                return ReadResult::Invalid;
            }
            break;
        }
        uint32_t sync = 0;
        if (!r.get(11, &sync)) { *err = "ASC truncated extension"; return ReadResult::Invalid; }
        if (sync != 0x2B7) {
            // Trailing zero padding is tolerated only as all-zero bits.
            if (sync != 0) { *err = "ASC unexpected trailing bits"; return ReadResult::Invalid; }
            while (r.remaining() > 0) {
                uint32_t pad = 0;
                const int take = static_cast<int>(std::min<size_t>(32, r.remaining()));
                if (!r.get(take, &pad) || pad != 0) {
                    *err = "ASC non-zero padding";
                    return ReadResult::Invalid;
                }
            }
            break;
        }
        uint32_t ext_aot = 0;
        if (!r.get(5, &ext_aot)) { *err = "ASC truncated SBR extension"; return ReadResult::Invalid; }
        if (ext_aot != 5) { *err = "ASC unexpected sync extension"; return ReadResult::Unsupported; }
        uint32_t sbr_present = 0;
        if (!r.get(1, &sbr_present)) { *err = "ASC truncated SBR extension"; return ReadResult::Invalid; }
        if (sbr_present != 0) { *err = "HE-AAC signaled"; return ReadResult::Unsupported; }
        // Explicitly absent SBR: core AAC-LC only. Any remaining bits must be zero-only padding.
        while (r.remaining() > 0) {
            uint32_t pad = 0;
            const int take = static_cast<int>(std::min<size_t>(32, r.remaining()));
            if (!r.get(take, &pad) || pad != 0) {
                *err = "ASC non-zero padding after SBR extension";
                return ReadResult::Invalid;
            }
        }
        break;
    }
    if (!r.ok) { *err = "ASC truncated"; return ReadResult::Invalid; }
    *rate = sr;
    *channels = chans;
    *object_type = 2;
    return ReadResult::Ready;
}

}  // namespace

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
void mp4_test_set_index_budget(int64_t bytes) {
    if (bytes < 4096) bytes = 4096;
    if (bytes > kIndexBudgetBytes) bytes = kIndexBudgetBytes;
    g_test_index_budget.store(bytes, std::memory_order_relaxed);
}
void mp4_test_set_work_ceiling(uint64_t ops) {
    // One fragment parse is an atomic bounded unit (at most ~4M work at the default index budget), so
    // values below 1.5M are clamped to keep 500k-AU continuation tests meaningful rather than
    // unachievable.
    if (ops != 0 && ops < 1500000) ops = 1500000;
    g_test_work_ceiling.store(ops, std::memory_order_relaxed);
}
uint64_t mp4_test_reset_counters() {
    g_test_work_ops.store(0, std::memory_order_relaxed);
    g_test_work_total.store(0, std::memory_order_relaxed);
    g_test_work_peak.store(0, std::memory_order_relaxed);
    g_test_work_yields.store(0, std::memory_order_relaxed);
    g_test_box_count.store(0, std::memory_order_relaxed);
    g_test_trun_reserve.store(0, std::memory_order_relaxed);
    return 0;
}
uint64_t mp4_test_last_work_ops() { return g_test_work_ops.load(std::memory_order_relaxed); }
uint64_t mp4_test_total_work_ops() { return g_test_work_total.load(std::memory_order_relaxed); }
uint64_t mp4_test_peak_call_work_ops() { return g_test_work_peak.load(std::memory_order_relaxed); }
uint64_t mp4_test_work_yield_count() { return g_test_work_yields.load(std::memory_order_relaxed); }
int64_t mp4_test_box_count() { return g_test_box_count.load(std::memory_order_relaxed); }
int64_t mp4_test_last_trun_reserve_bytes() { return g_test_trun_reserve.load(std::memory_order_relaxed); }
uint64_t mp4_test_default_work_ceiling() { return kWorkQuota; }
#endif

bool mp4_ticks_to_frames48(int64_t ticks, uint32_t timescale, int64_t* out) {
    if (timescale == 0 || !out) return false;
    if (ticks < 0) return false;
    const int64_t q = ticks / timescale;
    const int64_t r = ticks % timescale;
    int64_t q48 = 0;
    if (mul_overflow(q, 48000, &q48)) return false;
    int64_t r48 = 0;
    if (mul_overflow(r, 48000, &r48)) return false;  // r < timescale <= 2^32-1 => fits
    int64_t frac = (r48 + static_cast<int64_t>(timescale) / 2) / static_cast<int64_t>(timescale);
    if (add_overflow(q48, frac, out)) return false;
    return true;
}

bool mp4_frames48_to_ticks(int64_t frames, uint32_t timescale, int64_t* out) {
    if (timescale == 0 || !out || frames < 0) return false;
    // floor(frames * timescale / 48000) with quotient/remainder to avoid overflow.
    const int64_t q = frames / 48000;
    const int64_t r = frames % 48000;
    int64_t q_t = 0;
    if (mul_overflow(q, timescale, &q_t)) return false;
    const int64_t r_t = r * static_cast<int64_t>(timescale);  // r < 48000, timescale <= 2^32 => < 2^58
    int64_t res = 0;
    if (add_overflow(q_t, r_t / 48000, &res)) return false;
    *out = res;
    return true;
}

namespace {
// AAC-LC always decodes 1024 source frames per AU. The stable source grid is anchored at media tick 0:
// AU index N starts at source frame N*1024 and its rounded decode timestamp is round(N*1024*ts/rate).
// A one-tick allowance covers nearest-vs-floor rounding in container timestamps; edits may start/end
// between grid samples (presentation boundary), but every submitted AU's start/end must stay on the grid.
constexpr int64_t kGridToleranceTicks = 1;

bool lc_grid_tick_for_src(int64_t src_frames, int rate, uint32_t ts, int64_t* out) {
    if (rate <= 0 || ts == 0 || src_frames < 0 || !out) return false;
    return convert_ticks(src_frames, static_cast<uint32_t>(rate), ts, out);
}

bool lc_grid_tick_for_au(int64_t au_index, int rate, uint32_t ts, int64_t* out) {
    if (au_index < 0 || au_index > (INT64_MAX / 1024) || rate <= 0 || ts == 0 || !out) return false;
    return lc_grid_tick_for_src(au_index * 1024, rate, ts, out);
}

inline bool grid_tick_close(int64_t a, int64_t b) {
    const int64_t d = a > b ? a - b : b - a;
    return d <= kGridToleranceTicks;
}

// Recovers an unambiguous AU index N whose rounded grid tick matches `tick` within the tolerance.
enum class GridMatch { None, Unique, Ambiguous };
GridMatch lc_grid_index_from_tick(int64_t tick, int rate, uint32_t ts, int64_t* out) {
    if (!out || tick < 0 || rate <= 0 || ts == 0) return GridMatch::None;
    const long double est = static_cast<long double>(tick) * static_cast<long double>(rate) /
                            (static_cast<long double>(1024) * static_cast<long double>(ts));
    if (est < 0 || est > static_cast<long double>(kMaxAuEntries) + 8) return GridMatch::None;
    const int64_t center = static_cast<int64_t>(est);
    int64_t start = center - 3;
    if (start < 0) start = 0;
    int64_t found = -1;
    int matches = 0;
    for (int64_t n = start; n <= center + 3 && n <= kMaxAuEntries; ++n) {
        int64_t t = 0;
        if (!lc_grid_tick_for_au(n, rate, ts, &t)) continue;
        if (grid_tick_close(t, tick)) {
            found = n;
            if (++matches > 1) return GridMatch::Ambiguous;
        }
    }
    if (matches == 1) {
        *out = found;
        return GridMatch::Unique;
    }
    return GridMatch::None;
}
}  // namespace

// ============================================================================================
// Implementation
// ============================================================================================

struct Mp4Index::Impl {
    // Sniffed/format state
    enum class Sniff { Unknown, Iso, Bad };
    Sniff sniff_state = Sniff::Unknown;

    bool header_done = false;
    bool failed = false;
    ReadResult fail_result = ReadResult::Invalid;
    std::string error;

    Mp4Info info;
    int64_t frames48_exact = 0;
    bool have_trim = false;
    bool have_edit_trim = false;
    bool have_itun_trim = false;
    int64_t trim_origin_ticks = 0;
    int64_t trim_duration_ticks = 0;  // presented media duration; 0 = until total end
    bool trim_duration_known = false;
    bool trim_applied = false;
    bool trim_duration_proven = false;
    // H6/H7: exact source-frame presentation origin / length when derived from iTunSMPB sample counts or
    // the integral validated AU count (converted once to 48 kHz output frames).
    int64_t trim_origin_src_frames = -1;
    int64_t presentation_frames_exact_src = -1;
    int64_t total_src_frames = -1;
    int64_t lead_silence_movie_ticks = 0;
    int64_t lead_empty_duration_movie = 0;
    bool have_lead_empty = false;
    bool have_itun_candidate = false;
    bool have_edit_candidate = false;
    int64_t edit_origin_candidate = 0;
    int64_t edit_duration_candidate = 0;
    int64_t itun_delay_samples = 0;
    int64_t itun_padding_samples = 0;
    int64_t itun_original_samples = 0;
    int64_t provisional_total_ticks = 0;  // declared movie/mehd/sidx estimate (not proven)
    bool have_provisional_total = false;
    bool total_proven = false;            // progressive stts total or fragmented EOF validation
    bool presentation_exact = false;
    int64_t located_ordinal = -1;
    int64_t located_src_pos = -1;
    // Current parse/box extent that must remain resident across sparse fills.
    int64_t pin_from = 0;
    int64_t pin_to = 0;
    void set_pin(int64_t a, int64_t b) {
        if (a < 0) a = 0;
        if (b <= a) return;
        pin_from = a;
        pin_to = b;
    }
    void clear_pin() { pin_from = pin_to = 0; }

    // top-level scan state
    int64_t scan_pos = 0;
    int64_t boxes_seen = 0;
    bool have_ftyp = false;
    bool have_moov = false;
    int64_t moov_off = -1, moov_size = 0;
    std::vector<std::pair<int64_t, int64_t>> mdats;  // payload ranges
    bool moov_parsed = false;
    bool fragmented = false;
    int64_t first_physical_moof = -1;
    bool have_first_physical_moof = false;

    // parsed moov/track data
    uint32_t movie_timescale = 0;
    int64_t movie_duration = 0;
    bool have_movie_timescale = false;
    uint32_t track_id = 0;
    bool have_track = false;
    bool found_audio_track = false;
    bool rejected_other_track = false;
    uint32_t timescale = 0;
    int sample_rate = 0;
    int channels = 0;
    int object_type = 0;
    uint8_t asc[256] = {};
    uint32_t asc_len = 0;
    std::vector<uint32_t> sample_sizes;
    bool constant_sample_size = false;
    uint32_t const_sample_size = 0;
    uint32_t total_samples = 0;
    struct SttsRun { uint64_t count = 0; uint32_t delta = 0; };
    std::vector<SttsRun> stts;
    struct StscRun { uint32_t first_chunk = 0; uint32_t samples_per_chunk = 0; uint32_t desc_idx = 1; };
    std::vector<StscRun> stsc;
    std::vector<int64_t> chunk_offsets;
    bool have_ctts = false;
    bool ctts_nonzero = false;
    // mvex/trex
    struct Trex { uint32_t track_id = 0; uint32_t desc = 1; uint32_t dur = 0; uint32_t size = 0; uint32_t flags = 0; };
    std::vector<Trex> trex;
    bool have_trex_for_track = false;
    Trex trk_defaults;
    int64_t mehd_duration = 0;
    bool have_mehd = false;
    // stbl presence flags for fragmented validation
    bool stbl_has_samples = false;

    // progressive / fragment detail (compact 24-byte entries charged against the shared 16 MiB budget)
    struct PackedAu {
        int64_t offset = 0;
        int64_t dts = 0;
        uint32_t duration = 0;
        uint32_t size = 0;
    };
    // Compact progressive representation: retained sample_sizes (non-constant) + chunk_offsets + cumulative
    // size checkpoints every 256 samples + stts/stsc run tables. Avoids expanding 24 B/AU (which cannot fit
    // 1M AUs in the 16 MiB retained budget) while keeping O(log runs + 256) lookup (H-E).
    static constexpr size_t kProgCheckpoint = 256;
    std::vector<uint64_t> prog_size_cp;
    std::vector<uint32_t> prog_stts_start;
    std::vector<uint32_t> prog_stts_delta;
    std::vector<int64_t> prog_stts_dts;
    std::vector<uint32_t> prog_stsc_first_chunk;
    std::vector<uint32_t> prog_stsc_spc;
    std::vector<uint32_t> prog_stsc_start;
    bool prog_ready = false;
    int64_t cursor = -1;  // last located/returned progressive index
    int64_t retained_index_bytes = 0;
    uint64_t frags_epoch = 0;
    // Resumable LRU detail eviction: scans one slot per work tick and preserves progress across yields.
    struct EvictState {
        bool active = false;
        int64_t target = 0;
        int64_t keep_moof = -1;
        uint64_t epoch = 0;
        size_t scan = 0;
        bool have_best = false;
        size_t best_idx = SIZE_MAX;
        uint64_t best_last_use = UINT64_MAX;
    } evict_state;
    void refresh_located_ordinal(int64_t ordinal) { located_ordinal = ordinal; }

    // edit list
    bool have_elst = false;
    bool elst_unsupported = false;
    bool elst_has_empty = false;
    int64_t elst_empty_duration = 0;
    int64_t elst_media_time = -1;
    int64_t elst_segment_duration = 0;
    int elst_entries = 0;

    // iTunSMPB
    bool have_itun = false;
    uint64_t itun_delay = 0, itun_padding = 0, itun_original = 0;

    // fragmented state: parsed slot metadata is retained compactly; sample detail is paged under the shared
    // retained-index budget and re-parsed on demand.
    // Kept at exactly 80 bytes; grid_info packs bit31=validated and low bits=absolute AU index (<=1,000,000)
    // into the padding after samples_loaded so the R8 budget layout remains 167*24 + 80 == 4088.
    struct FragSlot {
        int64_t moof_offset = 0;
        int64_t byte_size = 0;  // moof + following mdats/free boxes consumed before the next fragment
        int64_t dts_begin = 0;
        int64_t dts_end = 0;
        uint64_t sample_count = 0;
        bool samples_loaded = false;
        uint32_t grid_info = 0;  // bit31 validated, low 31 bits = absolute AU index of sample 0
        uint64_t last_use = 0;
        std::vector<PackedAu> samples;
    };
    static_assert(sizeof(FragSlot) == 80, "FragSlot budget layout changed");
    std::vector<FragSlot> frags;  // sorted by dts_begin
    bool frags_sorted_by_offset = true;  // true while frags is also sorted by moof_offset
    static constexpr uint32_t kGridValidBit = 0x80000000u;
    static constexpr uint32_t kGridIndexMask = 0x7FFFFFFFu;
    static bool slot_grid_valid(const FragSlot& s) { return (s.grid_info & kGridValidBit) != 0; }
    static int64_t slot_grid_au(const FragSlot& s) { return static_cast<int64_t>(s.grid_info & kGridIndexMask); }
    static void set_slot_grid(FragSlot& s, int64_t au) {
        s.grid_info = kGridValidBit | (static_cast<uint32_t>(au) & kGridIndexMask);
    }
    int64_t first_nonempty_moof = -1;
    bool first_nonempty_proven = false;
    int64_t first_grid_au = 0;
    int64_t linear_next_au = 0;
    int64_t validate_next_au = 0;
    // Resumable/lazily proven scan state kept outside FragSlot to preserve its 80-byte budget layout.
    std::map<int64_t, int64_t> succ_scan_pos;   // moof_offset -> resumable top-level scan position
    std::map<int64_t, int64_t> proven_next;     // moof_offset -> next nonempty moof offset (-1 = proven EOF)
    std::map<int64_t, int64_t> hint_scan_pos;   // hint index -> resumable scan position
    int64_t boxes_charged_count = 0;            // test/debug logical box accounting (boxes_seen)
    // M3: monotonic top-level scan frontier for sequential walks; only out-of-order offsets (hint/successor)
    // need retained entries and are charged against the shared index budget.
    int64_t top_seq_frontier = 0;
    std::set<int64_t> top_ooo_boxes;
    static constexpr int64_t kTopOooEntryBytes = 48;
    static constexpr int64_t kMapEntryBytes = 64;
    ReadResult map_put(std::map<int64_t, int64_t>& m, int64_t k, int64_t v) {
        auto it = m.find(k);
        if (it != m.end()) {
            it->second = v;
            return ReadResult::Ready;
        }
        ReadResult cr = charge_budget_evict_r(kMapEntryBytes, -1);
        if (cr != ReadResult::Ready) return cr;
        m.emplace(k, v);
        return ReadResult::Ready;
    }
    void map_erase(std::map<int64_t, int64_t>& m, int64_t k) {
        auto it = m.find(k);
        if (it != m.end()) {
            m.erase(it);
            release_budget(kMapEntryBytes);
        }
    }
    void prune_top_ooo() {
        for (auto it = top_ooo_boxes.begin(); it != top_ooo_boxes.end() &&
                                               *it < top_seq_frontier;) {
            it = top_ooo_boxes.erase(it);
            release_budget(kTopOooEntryBytes);
        }
    }
    ReadResult count_top_box_r(int64_t off, bool sequential) {
        if (off < 0) return ReadResult::Invalid;
        if (off < top_seq_frontier) return ReadResult::Ready;
        if (top_ooo_boxes.find(off) != top_ooo_boxes.end()) {
            if (sequential) {
                top_seq_frontier = std::max(top_seq_frontier, off + 1);
                prune_top_ooo();
            }
            return ReadResult::Ready;
        }
        if (boxes_seen >= kMaxBoxes) return ReadResult::Invalid;
        if (sequential) {
            ++boxes_seen;
            top_seq_frontier = std::max(top_seq_frontier, off + 1);
            prune_top_ooo();
        } else {
            ReadResult cr = charge_budget_evict_r(kTopOooEntryBytes, -1);
            if (cr != ReadResult::Ready) return cr;
            top_ooo_boxes.insert(off);
            ++boxes_seen;
        }
        boxes_charged_count = boxes_seen;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        g_test_box_count.store(boxes_seen, std::memory_order_relaxed);
#endif
        return ReadResult::Ready;
    }
    ReadResult count_top_box(int64_t off) { return count_top_box_r(off, false); }
    ReadResult count_top_seq(int64_t off) { return count_top_box_r(off, true); }
    int64_t trun_reserve_bytes_last = 0;
    uint64_t work_ops_last = 0;
    bool call_yielded = false;
    uint64_t call_limit() const {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        const uint64_t override_lim = g_test_work_ceiling.load(std::memory_order_relaxed);
        if (override_lim != 0) return override_lim;
#endif
        return kWorkQuota;
    }
    void begin_call() {
        work_ops = 0;
        call_yielded = false;
    }
    void end_call() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        g_test_work_ops.store(work_ops, std::memory_order_relaxed);
        g_test_work_total.fetch_add(work_ops, std::memory_order_relaxed);
        uint64_t p = g_test_work_peak.load(std::memory_order_relaxed);
        while (work_ops > p &&
               !g_test_work_peak.compare_exchange_weak(p, work_ops, std::memory_order_relaxed)) {
        }
        if (call_yielded) g_test_work_yields.fetch_add(1, std::memory_order_relaxed);
#endif
        work_ops_last = work_ops;
    }
    void work_tick() {
        if (work_ops != UINT64_MAX) ++work_ops;
    }
    void work_add(uint64_t n) {
        if (n > UINT64_MAX - work_ops) work_ops = UINT64_MAX;
        else work_ops += n;
    }
    bool work_over(uint64_t add = 0) const {
        const uint64_t lim = call_limit();
        if (work_ops > lim) return true;
        return add > lim - work_ops;
    }
    bool can_work(uint64_t add = 1) const {
        const uint64_t lim = call_limit();
        return work_ops <= lim && add <= lim - work_ops;
    }
    ReadResult yield_now() {
        call_yielded = true;
        clear_pin();
        return ReadResult::Yield;
    }
    struct CallScope {
        Impl* im;
        explicit CallScope(Impl* i) : im(i) { im->begin_call(); }
        ~CallScope() { im->end_call(); }
        CallScope(const CallScope&) = delete;
        CallScope& operator=(const CallScope&) = delete;
    };
    struct SidxHint {
        int64_t offset = 0;
        int64_t size = 0;
        int64_t time_start = 0;  // media ticks
        int64_t time_duration = 0;
    };
    std::vector<SidxHint> sidx_hints;
    int64_t hint_budget_accounted = 0;
    int64_t sidx_hints_end = -1;  // monotonic byte end of all retained hint extents
    bool sidx_present = false;
    bool sidx_usable = false;
    bool sidx_parse_failed = false;
    bool provisional_from_sidx = false;
    int64_t sidx_file_len_hint = 0;
    int64_t fragments_area_start = 0;  // top-level offset right after moov (first candidate fragment area)
    // H1: resumable physical top-level boundary frontier for hint provenance. All box starts from
    // fragments_area_start up to prefix_scan_pos have been validated as real top-level boxes; boxes are
    // skipped by their declared size without fetching payload bytes.
    int64_t prefix_scan_pos = -1;
    bool prefix_started = false;
    void disable_sidx_hints() {
        sidx_usable = false;
        while (!hint_scan_pos.empty()) {
            map_erase(hint_scan_pos, hint_scan_pos.begin()->first);
        }
        if (!sidx_hints.empty() || hint_budget_accounted != 0) {
            std::vector<SidxHint>().swap(sidx_hints);
            release_budget(hint_budget_accounted);
            hint_budget_accounted = 0;
        }
        sidx_hints_end = -1;
        if (provisional_from_sidx) {
            provisional_from_sidx = false;
            if (!have_mehd_or_timeline_seed()) {
                provisional_total_ticks = 0;
                have_provisional_total = false;
                info.total_duration_ticks = 0;
                if (!trim_duration_known) {
                    info.presentation_end_ticks = 0;
                    presentation_exact = false;
                    refresh_frames48();
                }
            }
        }
    }
    bool have_mehd_or_timeline_seed() const { return have_mehd; }
    int64_t linear_scan_pos = 0;
    bool linear_scan_done = false;
    bool linear_scan_started = false;
    int64_t linear_expected_end = 0;
    bool linear_have_expected = false;
    bool frag_eof = false;
    uint32_t frag_box_walk = 0;
    int64_t frag_sample_total = 0;
    uint64_t lru_clock = 0;
    // decode/next cursor (independent from fetch/validation scans)
    bool cursor_valid = false;
    int64_t cursor_moof = -1;
    int64_t cursor_sample = -1;
    bool end_reached = false;
    // resumable validation state
    bool validated_all = false;
    bool validate_started = false;
    bool validate_done = false;
    int64_t validate_scan_pos = 0;
    bool validate_any = false;
    int64_t validate_prev_end = 0;
    int64_t validate_sample_total = 0;
    int64_t validated_sample_total = -1;  // complete physical sample count after validate_all reaches EOF
    // Resumable progressive-map build state (parse returns Yield at the work ceiling and resumes).
    bool prog_build_started = false;
    int prog_phase = 0;  // 1 = stts run arrays, 2 = chunk/sample walk
    size_t prog_stts_build_i = 0;
    uint64_t prog_stts_start_acc = 0;
    int64_t prog_stts_dts_acc = 0;
    size_t prog_c = 0;
    size_t prog_run_index = 0;
    size_t prog_stts_i = 0;
    uint64_t prog_stts_left = 0;
    int64_t prog_dts = 0;
    int64_t prog_off = 0;
    uint32_t prog_j = 0;
    uint32_t prog_chunk_spc = 0;
    bool prog_in_chunk = false;
    size_t prog_au_index = 0;
    size_t prog_mdat_cursor = 0;
    int64_t prog_prev_chunk_end = -1;
    size_t prog_recorded_run = SIZE_MAX;
    uint64_t prog_cum_bytes = 0;
    size_t prog_chunks = 0;
    // Resumable first_missing state (same request across continuations resumes its scan position).
    struct FirstMissingState {
        bool active = false;
        int64_t from_frame = 0;
        int64_t to_frame = 0;
        bool fragmented = false;
        int64_t t0 = 0;
        int64_t t1 = 0;
        bool prog_started = false;
        size_t prog_i = 0;
        bool frag_started = false;
        int64_t slot_moof = -1;
        int64_t sample = 0;
        int64_t guard = 0;
    } fm;
    uint64_t work_ops = 0;

    // ---------------- helpers ----------------
    enum class Fetch { Ok, Need, Bad };
    Fetch fetch(const ByteStore& store, int64_t from, int64_t to, Need& need) {
        const int64_t L = store.length();
        if (from < 0 || to < from || to > L) return Fetch::Bad;
        if (from == to) return Fetch::Ok;
        auto g = store.first_gap(from, to);
        if (g.first < g.second) {
            if (g.first < from || g.second > to || g.first >= g.second) return Fetch::Bad;
            need.from = g.first;
            need.to = g.second;
            return Fetch::Need;
        }
        return Fetch::Ok;
    }

    // Reads a box header. Result: 1 ok, 0 need, -1 bad, 2 eof (at end).
    int read_box_header(const ByteStore& store, int64_t off, Box& b, Need& need) {
        const int64_t L = store.length();
        if (off < 0 || off > L) return -1;
        if (off == L) return 2;
        // H2: a suspended parse keeps its validated moof header; callers rescanning top-level boxes must
        // not re-fetch/evict the moof page while a distant following mdat header is being filled.
        if (pending_frag.active && pending_frag.moof_off == off && pending_frag.moof_box.size > 0) {
            b = pending_frag.moof_box;
            return 1;
        }
        if (L - off < 8) return -1;
        Fetch f = fetch(store, off, off + 8, need);
        if (f == Fetch::Need) return 0;
        if (f == Fetch::Bad) return -1;
        uint8_t h[16];
        if (!store.read(off, h, 8)) return -1;
        uint32_t size32 = be32(h);
        b.type = be32(h + 4);
        b.off = off;
        b.hdr = 8;
        b.to_eof = false;
        int64_t size = size32;
        if (size32 == 1) {
            if (L - off < 16) return -1;
            f = fetch(store, off + 8, off + 16, need);
            if (f == Fetch::Need) return 0;
            if (f == Fetch::Bad) return -1;
            if (!store.read(off + 8, h + 8, 8)) return -1;
            uint64_t large = be64(h + 8);
            if (large > static_cast<uint64_t>(L - off)) return -1;
            size = static_cast<int64_t>(large);
            b.hdr = 16;
        } else if (size32 == 0) {
            size = L - off;
            b.to_eof = true;
        }
        if (size < b.hdr || size > L - off) return -1;
        b.size = size;
        return 1;
    }

    ReadResult fail(ReadResult r, const char* msg) {
        if (!failed) {
            failed = true;
            fail_result = r;
            error = msg ? msg : "invalid mp4";
        }
        return fail_result;
    }

    // Parses child boxes of a full moov buffer (excluding its header? includes full box bytes starting at box
    // payload). We pass payload only (after 8/16 byte box header).
    void parse_moov(const uint8_t* data, size_t len, const int64_t payload_off) {
        ChildIter it{data, len, 0, payload_off, false, &boxes_seen};
        RawBox b;
        bool seen_mvhd = false;
        while (it.next(&b)) {
            if (b.type == fourcc("mvhd")) {
                if (seen_mvhd) { fail(ReadResult::Invalid, "duplicate mvhd"); return; }
                Slice s{data + (b.payload_off - payload_off), static_cast<size_t>(b.size - b.hdr), 0, true};
                uint8_t ver = 0;
                uint32_t mflags = 0;
                if (!read_fullbox_header(s, 1, &ver, &mflags) || mflags != 0) {
                    fail(ReadResult::Invalid, "mvhd version/flags");
                    return;
                }
                if (ver == 1) {
                    s.skip(8 + 8);
                    movie_timescale = s.u32();
                    uint64_t md = s.u64();
                    if (md > static_cast<uint64_t>(INT64_MAX)) { fail(ReadResult::Invalid, "mvhd duration overflow"); return; }
                    movie_duration = static_cast<int64_t>(md);
                } else if (ver == 0) {
                    s.skip(4 + 4);
                    movie_timescale = s.u32();
                    movie_duration = static_cast<int64_t>(s.u32());
                } else { fail(ReadResult::Invalid, "mvhd version"); return; }
                if (!s.ok || movie_timescale == 0 || movie_timescale > kMaxTimescale) {
                    fail(ReadResult::Invalid, "mvhd");
                    return;
                }
                have_movie_timescale = true;
                seen_mvhd = true;
            } else if (b.type == fourcc("trak")) {
                parse_trak(data + (b.payload_off - payload_off), static_cast<size_t>(b.size - b.hdr), payload_off + (b.payload_off - payload_off));
                if (failed) return;
            } else if (b.type == fourcc("mvex")) {
                if (mvex_seen) { fail(ReadResult::Invalid, "duplicate mvex"); return; }
                parse_mvex(data + (b.payload_off - payload_off), static_cast<size_t>(b.size - b.hdr));
                if (failed) return;
            } else if (b.type == fourcc("udta")) {
                parse_udta(data + (b.payload_off - payload_off), static_cast<size_t>(b.size - b.hdr));
            } else if (b.type == fourcc("meta")) {
                // meta is a full box: skip 4 bytes version/flags then children
                parse_meta(data + (b.payload_off - payload_off), static_cast<size_t>(b.size - b.hdr));
            } else if (b.type == fourcc("moov")) {
                fail(ReadResult::Invalid, "nested moov");
                return;
            }
        }
        if (it.bad) { fail(ReadResult::Invalid, "moov child boxes"); return; }
        if (!seen_mvhd || movie_timescale == 0) { fail(ReadResult::Invalid, "missing mvhd"); return; }
        if (!have_track || !found_audio_track) { fail(ReadResult::Invalid, "no audio track"); return; }
        if (rejected_other_track) { fail(ReadResult::Unsupported, "non-audio track"); return; }
        if (sample_rate <= 0 || channels <= 0 || timescale == 0) { fail(ReadResult::Invalid, "track parameters"); return; }
        // Determine fragmented from mvex presence.
        fragmented = !trex.empty() || have_mehd || mvex_seen;
        for (const auto& t : trex) {
            if (t.track_id == track_id) {
                trk_defaults = t;
                have_trex_for_track = true;
                break;
            }
        }
        if (fragmented) std::vector<Trex>().swap(trex);  // only trk_defaults is retained; release auxiliary table
        info.fragmented = fragmented;
        info.timescale = timescale;
        info.sample_rate = sample_rate;
        info.channels = channels;
        info.object_type = object_type;
        std::memcpy(info.asc, asc, asc_len);
        info.asc_len = asc_len;
        // Validate stbl tables if progressive; fragmented requires empty stbl.
        if (fragmented) {
            if (stbl_has_samples) { fail(ReadResult::Unsupported, "hybrid mp4"); return; }
            if (!have_trex_for_track) { fail(ReadResult::Invalid, "missing trex"); return; }
            if (trk_defaults.desc != 1) { fail(ReadResult::Unsupported, "unsupported sample description"); return; }
        } else {
            if (total_samples == 0) {
                fail(ReadResult::Invalid, "empty sample table");
                return;
            }
        }
        // Edit list / iTunSMPB resolution with checked arithmetic.
        if (elst_unsupported) { fail(ReadResult::Unsupported, "unsupported edit list"); return; }
        if (elst_entries > 2) { fail(ReadResult::Unsupported, "too many edits"); return; }
        const int64_t max_ticks = max_duration_ticks(timescale);
        if (have_elst && elst_media_time >= 0) {
            if (movie_timescale == 0 || movie_timescale > kMaxTimescale) {
                fail(ReadResult::Invalid, "edit timescale");
                return;
            }
            int64_t dur = 0;
            if (!convert_ticks(elst_segment_duration, movie_timescale, timescale, &dur) || dur <= 0) {
                fail(ReadResult::Invalid, "edit duration");
                return;
            }
            if (elst_media_time > max_ticks || dur > max_ticks) { fail(ReadResult::Unsupported, "edit too long"); return; }
            int64_t pend = 0;
            if (add_overflow(elst_media_time, dur, &pend) || pend > max_ticks) {
                fail(ReadResult::Unsupported, "edit too long");
                return;
            }
            if (elst_has_empty) {
                int64_t lead48 = 0;
                if (!convert_ticks(elst_empty_duration, movie_timescale, 48000, &lead48) ||
                    lead48 < 0 || lead48 > kMaxPresentationFrames) {
                    fail(ReadResult::Unsupported, "empty edit too long");
                    return;
                }
                info.lead_silence_frames48 = lead48;
            }
            have_edit_candidate = true;
            edit_origin_candidate = elst_media_time;
            edit_duration_candidate = dur;
            have_edit_trim = true;
            trim_origin_ticks = elst_media_time;
            trim_duration_ticks = dur;
            trim_duration_known = true;
            trim_duration_proven = true;
            have_trim = true;
            // H5: a zero edit origin is exactly source frame 0; a nonzero origin may match the first
            // proven nonempty fragment once it is parsed (see note_first_recorded).
            trim_origin_src_frames = (elst_media_time == 0) ? 0 : -1;
        } else if (have_itun) {
            const int64_t max_samples = 86400LL * static_cast<int64_t>(sample_rate);
            if (itun_delay > static_cast<uint64_t>(max_samples) ||
                itun_padding > static_cast<uint64_t>(max_samples) ||
                itun_original == 0 || itun_original > static_cast<uint64_t>(max_samples)) {
                fail(ReadResult::Invalid, "iTunSMPB values");
                return;
            }
            int64_t origin = 0, dur = 0;
            if (!convert_ticks(static_cast<int64_t>(itun_delay), static_cast<uint32_t>(sample_rate), timescale,
                               &origin) ||
                !convert_ticks(static_cast<int64_t>(itun_original), static_cast<uint32_t>(sample_rate), timescale,
                               &dur) ||
                dur <= 0 || origin > max_ticks || dur > max_ticks) {
                fail(ReadResult::Invalid, "iTunSMPB");
                return;
            }
            int64_t pend = 0;
            if (add_overflow(origin, dur, &pend) || pend > max_ticks) {
                fail(ReadResult::Unsupported, "iTunSMPB too long");
                return;
            }
            have_itun_candidate = true;
            itun_delay_samples = static_cast<int64_t>(itun_delay);
            itun_padding_samples = static_cast<int64_t>(itun_padding);
            itun_original_samples = static_cast<int64_t>(itun_original);
            trim_origin_ticks = origin;
            trim_duration_ticks = dur;
            trim_origin_src_frames = itun_delay_samples;
            if (fragmented) {
                // R11: with fragmented media the total decode length is not known until EOF, so an
                // iTunSMPB tag cannot prove delay+original+padding at header time. Keep the delay for
                // decoder grid alignment but do not commit the optional trim or force-finish early;
                // validate_all/reconcile_fragmented_eof prove or reject it at EOF on both paths.
                have_itun_trim = false;
                trim_duration_known = false;
                trim_duration_proven = false;
                have_trim = true;
            } else {
                have_itun_trim = true;
                trim_duration_known = true;
                trim_duration_proven = true;
                have_trim = true;
                presentation_frames_exact_src = itun_original_samples;
            }
        } else {
            // No trim: presentation starts at media 0 and runs to the end of media.
            have_trim = false;
            trim_origin_ticks = 0;
            trim_origin_src_frames = 0;
            trim_duration_known = false;
            trim_duration_proven = false;
            have_edit_trim = false;
            have_itun_trim = false;
            presentation_frames_exact_src = -1;
        }
        info.trim_start_ticks = trim_origin_ticks;
        if (fragmented) {
            // Provisional total from mehd/mvhd (checked); refined when fragments are validated.
            int64_t total = 0;
            bool have_total = false;
            if (have_mehd && movie_timescale) {
                if (mehd_duration < 0 || !convert_ticks(mehd_duration, movie_timescale, timescale, &total)) {
                    fail(ReadResult::Invalid, "mehd overflow");
                    return;
                }
                have_total = total > 0;
            } else if (movie_duration > 0 && movie_timescale) {
                if (!convert_ticks(movie_duration, movie_timescale, timescale, &total)) {
                    fail(ReadResult::Invalid, "mvhd duration overflow");
                    return;
                }
                have_total = total > 0;
            }
            if (have_total) {
                if (total > max_ticks) { fail(ReadResult::Unsupported, "duration cap"); return; }
                provisional_total_ticks = total;
                have_provisional_total = true;
                info.total_duration_ticks = total;
            }
            if (trim_duration_known) {
                int64_t pend = 0;
                if (add_overflow(trim_origin_ticks, trim_duration_ticks, &pend)) {
                    fail(ReadResult::Invalid, "trim overflow");
                    return;
                }
                info.presentation_end_ticks = pend;
                presentation_exact = true;
                trim_applied = true;
            } else if (have_total) {
                info.presentation_end_ticks = total;
                presentation_exact = false;
                trim_applied = false;
            } else {
                info.presentation_end_ticks = 0;
                presentation_exact = false;
                trim_applied = false;
            }
        } else {
            // Progressive: total proven from stts sum.
            int64_t total = 0;
            for (const auto& r : stts) {
                int64_t part = 0;
                if (mul_overflow(static_cast<int64_t>(r.count), static_cast<int64_t>(r.delta), &part)) {
                    fail(ReadResult::Invalid, "stts duration overflow");
                    return;
                }
                if (add_overflow(total, part, &total)) { fail(ReadResult::Invalid, "stts duration overflow"); return; }
            }
            if (total <= 0) { fail(ReadResult::Invalid, "zero duration"); return; }
            if (total > max_ticks) { fail(ReadResult::Unsupported, "duration cap"); return; }
            total_proven = true;
            info.total_duration_ticks = total;
            if (have_edit_trim) {
                if (trim_origin_ticks >= total) { fail(ReadResult::Invalid, "trim beyond media"); return; }
                int64_t pend = 0;
                if (add_overflow(trim_origin_ticks, trim_duration_ticks, &pend) || pend > total) {
                    fail(ReadResult::Invalid, "edit exceeds media");
                    return;
                }
                info.presentation_end_ticks = pend;
                trim_applied = true;
                presentation_exact = true;
            } else if (have_itun_trim) {
                // H6: iTunSMPB sample counts sum exactly against the integral AU source-frame count.
                if (total_samples > static_cast<uint32_t>(kMaxAuEntries) ||
                    static_cast<int64_t>(total_samples) > INT64_MAX / 1024) {
                    fail(ReadResult::Invalid, "iTunSMPB timeline overflow");
                    return;
                }
                total_src_frames = static_cast<int64_t>(total_samples) * 1024;
                int64_t run = 0, sum = 0;
                if (add_overflow(itun_delay_samples, itun_original_samples, &run) ||
                    add_overflow(run, itun_padding_samples, &sum) || sum != total_src_frames) {
                    fail(ReadResult::Invalid, "iTunSMPB inconsistent media length");
                    return;
                }
                int64_t pend = 0;
                // H6: the exact source-sample sum above proves the tag; tick conversion rounding may differ
                // from the container's rounded stts total by at most the one-tick grid tolerance.
                if (trim_origin_ticks > total + kGridToleranceTicks ||
                    add_overflow(trim_origin_ticks, trim_duration_ticks, &pend) ||
                    pend > total + kGridToleranceTicks) {
                    fail(ReadResult::Invalid, "iTunSMPB exceeds media");
                    return;
                }
                if (pend > total) pend = total;
                info.presentation_end_ticks = pend;
                trim_applied = true;
                presentation_exact = true;
                presentation_frames_exact_src = itun_original_samples;
                trim_origin_src_frames = itun_delay_samples;
            } else {
                info.presentation_end_ticks = total;
                trim_applied = false;
                presentation_exact = true;
                if (total_samples > static_cast<uint32_t>(kMaxAuEntries) ||
                    static_cast<int64_t>(total_samples) > INT64_MAX / 1024) {
                    fail(ReadResult::Invalid, "presentation timeline overflow");
                    return;
                }
                total_src_frames = static_cast<int64_t>(total_samples) * 1024;
                presentation_frames_exact_src = total_src_frames;
            }
        }
        // H7: for deferred fragmented iTunSMPB the total decode end is unknown until EOF (a positive
        // provisional mvhd/sidx estimate is not a proven end), so only compare when a proven end exists:
        // progressive stts total or an explicit edit segment.
        if ((!fragmented || trim_duration_known) && info.presentation_end_ticks < info.trim_start_ticks) {
            fail(ReadResult::Invalid, "negative presentation duration");
            return;
        }
        refresh_frames48();
        {
            ReadResult cr = check_presentation_bounds();
            if (cr != ReadResult::Ready) return;
        }
        if (fragmented && have_mehd) {
            // mehd duration is in movie timescale; reconcile with resolved presentation bound.
            int64_t mv = 0;
            if (movie_timescale == 0 || !convert_ticks(mehd_duration, movie_timescale, timescale, &mv) ||
                mv > max_ticks) {
                fail(ReadResult::Invalid, "mehd overflow");
                return;
            }
        }
        (void)lead_silence_movie_ticks;
        (void)have_lead_empty;
        (void)lead_empty_duration_movie;
        moov_parsed = true;
    }

    void refresh_frames48() {
        if (presentation_frames_exact_src > 0 && sample_rate > 0) {
            int64_t frames = 0;
            if (mp4_ticks_to_frames48(presentation_frames_exact_src, static_cast<uint32_t>(sample_rate),
                                      &frames)) {
                frames48_exact = frames;
            } else {
                frames48_exact = 0;
            }
        } else if (info.presentation_end_ticks > info.trim_start_ticks) {
            int64_t frames = 0;
            if (mp4_ticks_to_frames48(info.presentation_end_ticks - info.trim_start_ticks, info.timescale, &frames)) {
                frames48_exact = frames;
            } else {
                frames48_exact = 0;
            }
        } else {
            frames48_exact = 0;
        }
        info.presentation_frames48 = frames48_exact;
    }

    // Shared H6/M4 presentation capacity check: use the exact integral source-frame conversion when it is
    // known, otherwise the tick-derived duration. Accepts the exact 24 h boundary (4,147,200,000 frames).
    ReadResult check_presentation_bounds() {
        int64_t pf = 0;
        if (presentation_frames_exact_src > 0 && sample_rate > 0) {
            if (!mp4_ticks_to_frames48(presentation_frames_exact_src, static_cast<uint32_t>(sample_rate),
                                       &pf)) {
                return fail(ReadResult::Unsupported, "presentation too long");
            }
        } else if (info.presentation_end_ticks > info.trim_start_ticks) {
            if (!mp4_ticks_to_frames48(info.presentation_end_ticks - info.trim_start_ticks, info.timescale,
                                       &pf)) {
                return fail(ReadResult::Unsupported, "presentation too long");
            }
        }
        if (pf > kMaxPresentationFrames) {
            return fail(ReadResult::Unsupported, "presentation too long");
        }
        if (info.lead_silence_frames48 > kMaxPresentationFrames - pf) {
            return fail(ReadResult::Unsupported, "lead edit plus presentation too long");
        }
        return ReadResult::Ready;
    }

    // H5: anchor a matching explicit edit origin to the first physically proven nonempty fragment's source
    // grid position so presentation frame zero has no fractional leading gap.
    void note_first_recorded(int64_t dts_begin, int64_t au) {
        if (have_edit_trim && dts_begin == trim_origin_ticks && au >= 0 && au <= INT64_MAX / 1024) {
            trim_origin_src_frames = au * 1024;
        }
    }

    enum class FirstCheck { Ok, Invalid, Unsupported, Yield };
    // Validates a not-yet-accepted slot as the first nonempty fragment candidate (H1/H5/R2/R9).
    FirstCheck check_first_candidate(const FragSlot& slot, int64_t* au_out) {
        *au_out = -1;
        if (slot.sample_count == 0) return FirstCheck::Ok;
        if (slot.dts_begin != 0) {
            if (!(have_edit_trim && trim_origin_ticks >= slot.dts_begin)) return FirstCheck::Invalid;
        }
        int64_t au = -1;
        if (slot_grid_valid(slot)) {
            au = slot_grid_au(slot);
        } else if (slot.dts_begin == 0) {
            au = 0;
        } else {
            GridMatch gm = lc_grid_index_from_tick(slot.dts_begin, sample_rate, timescale, &au);
            if (gm == GridMatch::None) return FirstCheck::Invalid;
            if (gm == GridMatch::Ambiguous) return FirstCheck::Unsupported;
        }
        if (!slot_grid_valid(slot)) {
            if (work_ops > 0 && work_over(slot.samples.capacity() + 16)) return FirstCheck::Yield;
            work_add(16);
            ReadResult vr = check_sample_grid(slot.samples, au, "AAC sample grid mismatch");
            if (vr != ReadResult::Ready) return FirstCheck::Invalid;
        }
        *au_out = au;
        return FirstCheck::Ok;
    }

    void parse_trak(const uint8_t* data, size_t len, int64_t base) {
        ChildIter it{data, len, 0, base, false, &boxes_seen};
        RawBox b;
        bool is_audio = false;
        bool has_hdlr = false;
        uint32_t tk_id = 0;
        uint32_t md_timescale = 0;
        bool have_tkhd = false, have_mdhd = false;
        // defer nested parse until we know it's audio
        const uint8_t* mdia_data = nullptr;
        size_t mdia_len = 0;
        int64_t mdia_base = 0;
        bool have_edts = false;
        const uint8_t* edts_data = nullptr;
        size_t edts_len = 0;
        int64_t edts_base = 0;
        while (it.next(&b)) {
            if (b.type == fourcc("tkhd")) {
                if (have_tkhd) { fail(ReadResult::Invalid, "duplicate tkhd"); return; }
                Slice s{data + (b.payload_off - base), static_cast<size_t>(b.size - b.hdr), 0, true};
                uint8_t ver = 0;
                uint32_t tflags = 0;
                if (!read_fullbox_header(s, 1, &ver, &tflags) || (tflags & ~0x7u) != 0) {
                    fail(ReadResult::Invalid, "tkhd version/flags");
                    return;
                }
                if (ver == 1) s.skip(8 + 8);
                else if (ver == 0) s.skip(4 + 4);
                else { fail(ReadResult::Invalid, "tkhd version"); return; }
                tk_id = s.u32();
                s.skip(4);  // reserved
                if (ver == 1) s.skip(8); else s.skip(4);  // duration
                s.skip(8 + 2 + 2 + 2 + 2 + 36);  // reserved, layer, altgroup, volume, matrix
                s.u32();  // width
                s.u32();  // height
                if (!s.ok || tk_id == 0) { fail(ReadResult::Invalid, "tkhd"); return; }
                have_tkhd = true;
            } else if (b.type == fourcc("edts")) {
                if (have_edts) { fail(ReadResult::Invalid, "duplicate edts"); return; }
                edts_data = data + (b.payload_off - base);
                edts_len = static_cast<size_t>(b.size - b.hdr);
                edts_base = b.payload_off;
                have_edts = true;
            } else if (b.type == fourcc("mdia")) {
                if (mdia_data) { fail(ReadResult::Invalid, "duplicate mdia"); return; }
                mdia_data = data + (b.payload_off - base);
                mdia_len = static_cast<size_t>(b.size - b.hdr);
                mdia_base = b.payload_off;
            }
        }
        if (it.bad || !have_tkhd) { fail(ReadResult::Invalid, "trak"); return; }
        if (!mdia_data) { fail(ReadResult::Invalid, "missing mdia"); return; }
        // Parse mdia: mdhd, hdlr, minf/stbl
        ChildIter mi{mdia_data, mdia_len, 0, mdia_base, false, &boxes_seen};
        RawBox mb;
        const uint8_t* minf_data = nullptr;
        size_t minf_len = 0;
        int64_t minf_base = 0;
        while (mi.next(&mb)) {
            if (mb.type == fourcc("mdhd")) {
                if (have_mdhd) { fail(ReadResult::Invalid, "duplicate mdhd"); return; }
                Slice s{mdia_data + (mb.payload_off - mdia_base), static_cast<size_t>(mb.size - mb.hdr), 0, true};
                uint8_t ver = 0;
                uint32_t dflags = 0;
                if (!read_fullbox_header(s, 1, &ver, &dflags) || dflags != 0) {
                    fail(ReadResult::Invalid, "mdhd version/flags");
                    return;
                }
                if (ver == 1) s.skip(8 + 8);
                else if (ver == 0) s.skip(4 + 4);
                else { fail(ReadResult::Invalid, "mdhd version"); return; }
                md_timescale = s.u32();
                if (ver == 1) s.skip(8); else s.skip(4);
                s.skip(2 + 2);
                if (!s.ok || md_timescale == 0 || md_timescale > kMaxTimescale) {
                    fail(ReadResult::Invalid, "mdhd");
                    return;
                }
                have_mdhd = true;
            } else if (mb.type == fourcc("hdlr")) {
                if (has_hdlr) { fail(ReadResult::Invalid, "duplicate hdlr"); return; }
                Slice s{mdia_data + (mb.payload_off - mdia_base), static_cast<size_t>(mb.size - mb.hdr), 0, true};
                uint8_t hver = 0;
                uint32_t hflags = 0;
                if (!read_fullbox_header(s, 0, &hver, &hflags) || hver != 0 || hflags != 0) {
                    fail(ReadResult::Invalid, "hdlr version/flags");
                    return;
                }
                s.skip(4);  // pre_defined
                uint32_t ht = s.u32();
                if (!s.ok) { fail(ReadResult::Invalid, "hdlr"); return; }
                has_hdlr = true;
                is_audio = (ht == fourcc("soun"));
            } else if (mb.type == fourcc("minf")) {
                if (minf_data) { fail(ReadResult::Invalid, "duplicate minf"); return; }
                minf_data = mdia_data + (mb.payload_off - mdia_base);
                minf_len = static_cast<size_t>(mb.size - mb.hdr);
                minf_base = mb.payload_off;
            }
        }
        if (mi.bad || !have_mdhd || !has_hdlr) { fail(ReadResult::Invalid, "mdia children"); return; }
        if (!is_audio) {
            // Video/metadata tracks are unsupported for this single audio-track reader.
            rejected_other_track = true;
            return;
        }
        if (have_track) { fail(ReadResult::Unsupported, "multiple audio tracks"); return; }
        // Parse minf/stbl
        if (!minf_data) { fail(ReadResult::Invalid, "missing minf"); return; }
        const uint8_t* stbl_data = nullptr;
        size_t stbl_len = 0;
        int64_t stbl_base = 0;
        bool have_dinf = false, have_dref = false, dref_ok = false;
        ChildIter ni{minf_data, minf_len, 0, minf_base, false, &boxes_seen};
        RawBox nb;
        while (ni.next(&nb)) {
            if (nb.type == fourcc("dinf")) {
                if (have_dinf) { fail(ReadResult::Invalid, "duplicate dinf"); return; }
                have_dinf = true;
                ChildIter di{minf_data + (nb.payload_off - minf_base), static_cast<size_t>(nb.size - nb.hdr), 0, nb.payload_off, false, &boxes_seen};
                RawBox db;
                while (di.next(&db)) {
                    if (db.type != fourcc("dref")) { dref_ok = false; continue; }
                    if (have_dref) { fail(ReadResult::Invalid, "duplicate dref"); return; }
                    have_dref = true;
                    Slice s{minf_data + (db.payload_off - minf_base), static_cast<size_t>(db.size - db.hdr), 0, true};
                    uint8_t dver = 0;
                    uint32_t dflags = 0;
                    if (!read_fullbox_header(s, 0, &dver, &dflags) || dver != 0 || dflags != 0) {
                        fail(ReadResult::Invalid, "dref version/flags");
                        return;
                    }
                    uint32_t n = s.u32();
                    if (!s.ok || n == 0 || n > 8) { fail(ReadResult::Invalid, "dref count"); return; }
                    for (uint32_t i = 0; i < n; ++i) {
                        const uint32_t sz = s.u32();
                        const uint32_t ty = s.u32();
                        const uint32_t vf = s.u32();
                        if (!s.ok || sz != 12) { fail(ReadResult::Invalid, "dref entry size"); return; }
                        if ((vf >> 24) != 0) { fail(ReadResult::Invalid, "dref entry version"); return; }
                        const uint32_t flags = vf & 0x00FFFFFFu;
                        const bool local_type = ty == fourcc("url ") || ty == fourcc("urn ");
                        if (!local_type) { fail(ReadResult::Unsupported, "dref entry type"); return; }
                        if ((flags & 1u) == 0) { fail(ReadResult::Unsupported, "external data reference"); return; }
                    }
                    if (!s.ok || s.pos != s.n) { fail(ReadResult::Invalid, "dref trailing bytes"); return; }
                    dref_ok = true;
                }
                if (di.bad) { fail(ReadResult::Invalid, "dinf child boxes"); return; }
                if (!dref_ok) { fail(ReadResult::Invalid, "empty dinf"); return; }
            } else if (nb.type == fourcc("stbl")) {
                if (stbl_data) { fail(ReadResult::Invalid, "duplicate stbl"); return; }
                stbl_data = minf_data + (nb.payload_off - minf_base);
                stbl_len = static_cast<size_t>(nb.size - nb.hdr);
                stbl_base = nb.payload_off;
            }
        }
        if (ni.bad) { fail(ReadResult::Invalid, "minf child boxes"); return; }
        if (!have_dinf) { fail(ReadResult::Unsupported, "missing dinf"); return; }
        if (!have_dref) { fail(ReadResult::Unsupported, "missing dref"); return; }
        if (!dref_ok) { fail(ReadResult::Unsupported, "invalid data reference"); return; }
        if (!stbl_data) { fail(ReadResult::Invalid, "missing stbl"); return; }
        // edit list
        if (have_edts) {
            ChildIter ei{edts_data, edts_len, 0, edts_base, false, &boxes_seen};
            RawBox eb;
            bool elst_seen = false;
            bool other_child = false;
            while (ei.next(&eb)) {
                if (eb.type != fourcc("elst")) {
                    other_child = true;
                    continue;
                }
                if (elst_seen) { fail(ReadResult::Invalid, "duplicate elst"); return; }
                elst_seen = true;
                Slice s{edts_data + (eb.payload_off - edts_base), static_cast<size_t>(eb.size - eb.hdr), 0, true};
                uint8_t ver = 0;
                uint32_t eflags = 0;
                if (!read_fullbox_header(s, 1, &ver, &eflags) || eflags != 0) {
                    fail(ReadResult::Invalid, "elst version/flags");
                    return;
                }
                uint32_t n = s.u32();
                if (!s.ok || n == 0 || n > 8) { fail(ReadResult::Invalid, "elst count"); return; }
                elst_entries = static_cast<int>(n);
                for (uint32_t i = 0; i < n; ++i) {
                    int64_t dur = 0, mt = 0;
                    if (ver == 1) {
                        const uint64_t dr = s.u64();
                        const uint64_t mr = s.u64();
                        if (!s.ok || dr > static_cast<uint64_t>(INT64_MAX)) {
                            fail(ReadResult::Invalid, "elst v1 duration overflow");
                            return;
                        }
                        dur = static_cast<int64_t>(dr);
                        if (mr == UINT64_MAX) mt = -1;
                        else if (mr > static_cast<uint64_t>(INT64_MAX)) {
                            fail(ReadResult::Invalid, "elst v1 media_time overflow");
                            return;
                        } else {
                            mt = static_cast<int64_t>(mr);
                        }
                    } else if (ver == 0) {
                        dur = static_cast<int64_t>(s.u32());
                        mt = static_cast<int64_t>(static_cast<int32_t>(s.u32()));
                    } else { fail(ReadResult::Unsupported, "elst version"); return; }
                    int32_t rate = static_cast<int32_t>(s.u32());
                    if (!s.ok) { fail(ReadResult::Invalid, "elst truncated"); return; }
                    if (rate != 0x00010000) { fail(ReadResult::Unsupported, "edit rate"); return; }
                    if (mt == -1) {
                        if (i != 0 || elst_has_empty || dur <= 0) { fail(ReadResult::Unsupported, "edit layout"); return; }
                        elst_has_empty = true;
                        elst_empty_duration = dur;
                    } else if (mt >= 0) {
                        if (elst_media_time >= 0) { fail(ReadResult::Unsupported, "multiple media edits"); return; }
                        if (elst_has_empty && i != 1) { fail(ReadResult::Unsupported, "edit layout"); return; }
                        if (dur <= 0) { fail(ReadResult::Invalid, "edit duration"); return; }
                        elst_media_time = mt;
                        elst_segment_duration = dur;
                        have_elst = true;
                    } else {
                        fail(ReadResult::Unsupported, "edit media_time");
                        return;
                    }
                }
                if (s.ok && s.pos != s.n) { fail(ReadResult::Invalid, "elst trailing bytes"); return; }
            }
            if (ei.bad) { fail(ReadResult::Invalid, "edts child boxes"); return; }
            if (other_child) { fail(ReadResult::Invalid, "unexpected edts child"); return; }
            if (!elst_seen) { fail(ReadResult::Invalid, "missing elst"); return; }
            if (elst_has_empty && !have_elst) { fail(ReadResult::Unsupported, "edit layout"); return; }
            if (!have_elst) { fail(ReadResult::Unsupported, "edit without media segment"); return; }
        }
        // stbl children
        uint32_t chunk_count_stco = 0;
        bool seen_co64 = false;
        uint64_t ctts_count_sum = 0;
        ChildIter si{stbl_data, stbl_len, 0, stbl_base, false, &boxes_seen};
        RawBox sb;
        bool seen_stsd = false, seen_stts = false, seen_stsc = false, seen_stsz = false, seen_stco = false;
        while (si.next(&sb)) {
            const uint8_t* payload = stbl_data + (sb.payload_off - stbl_base);
            size_t plen = static_cast<size_t>(sb.size - sb.hdr);
            Slice s{payload, plen, 0, true};
            if (sb.type == fourcc("stsd")) {
                if (seen_stsd) { fail(ReadResult::Invalid, "duplicate stsd"); return; }
                seen_stsd = true;
                if (plen < 16) { fail(ReadResult::Invalid, "stsd truncated"); return; }
                uint8_t sver = 0;
                uint32_t sflags = 0;
                if (!read_fullbox_header(s, 0, &sver, &sflags) || sver != 0 || sflags != 0) {
                    fail(ReadResult::Invalid, "stsd version/flags");
                    return;
                }
                uint32_t entries = s.u32();
                if (!s.ok || entries != 1) { fail(ReadResult::Unsupported, "stsd entries"); return; }
                uint32_t esz = s.u32();
                uint32_t ety = s.u32();
                if (!s.ok || esz < 36 || esz > plen - 8) { fail(ReadResult::Invalid, "stsd entry"); return; }
                const size_t entry_end = 8 + esz;
                if (entry_end != plen) { fail(ReadResult::Invalid, "stsd trailing bytes"); return; }
                if (ety != fourcc("mp4a")) {
                    if (ety == fourcc("enca") || ety == fourcc("encv") || ety == fourcc("drms") ||
                        ety == fourcc("enct") || ety == fourcc("encs")) {
                        fail(ReadResult::Unsupported, "encrypted audio entry");
                    } else {
                        fail(ReadResult::Unsupported, "unsupported sample entry");
                    }
                    return;
                }
                s.skip(6);  // reserved[6]
                uint16_t dri = s.u16();
                if (!s.ok || dri != 1) { fail(ReadResult::Unsupported, "data reference index"); return; }
                uint16_t version = s.u16();
                s.skip(6);  // revision(2) + vendor(4)
                uint16_t ch = s.u16();
                uint16_t sample_bits = s.u16();
                s.u16();  // pre_defined
                s.u16();  // reserved
                uint32_t sr16 = s.u32();
                if (!s.ok || sample_bits != 16) { fail(ReadResult::Invalid, "mp4a fields"); return; }
                if (version != 0) { fail(ReadResult::Unsupported, "mp4a version"); return; }
                uint32_t mp4a_rate = sr16 >> 16;
                if (ch != 1 && ch != 2) { fail(ReadResult::Unsupported, "mp4a channels"); return; }
                if (mp4a_rate < 8000 || mp4a_rate > 48000) { fail(ReadResult::Unsupported, "mp4a rate"); return; }
                channels = ch;
                sample_rate = static_cast<int>(mp4a_rate);
                // In the stsd payload: fullbox header + count (8), entry header (8) + 28 fixed fields = 44.
                const size_t child_off = 44;
                bool have_esds = false;
                if (entry_end > 44) {
                    ChildIter ci{payload + child_off, entry_end - child_off, 0, sb.payload_off + static_cast<int64_t>(child_off), false, &boxes_seen};
                    RawBox cb;
                    while (ci.next(&cb)) {
                        if (cb.type == fourcc("sinf") || cb.type == fourcc("schm") || cb.type == fourcc("tenc") ||
                            cb.type == fourcc("saiz") || cb.type == fourcc("saio") || cb.type == fourcc("pssh") ||
                            cb.type == fourcc("senc") || cb.type == fourcc("frma") || cb.type == fourcc("schi") ||
                            cb.type == fourcc("enda")) {
                            fail(ReadResult::Unsupported, "protection metadata");
                            return;
                        }
                        if (cb.type != fourcc("esds")) continue;
                        if (have_esds) { fail(ReadResult::Invalid, "duplicate esds"); return; }
                        have_esds = true;
                        ReadResult rr = parse_esds(payload + (cb.payload_off - sb.payload_off),
                                                   static_cast<size_t>(cb.size - cb.hdr));
                        if (rr != ReadResult::Ready) return;
                    }
                    if (ci.bad) { fail(ReadResult::Invalid, "malformed sample entry children"); return; }
                }
                if (!have_esds) { fail(ReadResult::Invalid, "missing esds"); return; }
                if (object_type == 0) { fail(ReadResult::Invalid, "missing ASC"); return; }
                if (sample_rate != static_cast<int>(mp4a_rate)) {
                    fail(ReadResult::Invalid, "rate mismatch");
                    return;
                }
                if (channels != ch) {
                    fail(ReadResult::Invalid, "channel mismatch");
                    return;
                }
            } else if (sb.type == fourcc("stts")) {
                if (seen_stts) { fail(ReadResult::Invalid, "duplicate stts"); return; }
                seen_stts = true;
                uint8_t tv = 0;
                uint32_t tf = 0;
                if (!read_fullbox_header(s, 0, &tv, &tf) || tv != 0 || tf != 0) {
                    fail(ReadResult::Invalid, "stts version/flags");
                    return;
                }
                uint32_t entries = s.u32();
                if (!s.ok || entries > kMaxBoxes) { fail(ReadResult::Invalid, "stts entries"); return; }
                if (static_cast<uint64_t>(entries) * 8 > s.n - s.pos) { fail(ReadResult::Invalid, "stts truncated"); return; }
                uint64_t total = 0;
                for (uint32_t i = 0; i < entries; ++i) {
                    work_tick();
                    uint32_t cnt = s.u32();
                    uint32_t delta = s.u32();
                    if (!s.ok || cnt == 0 || delta == 0) { fail(ReadResult::Invalid, "stts run"); return; }
                    if (total > static_cast<uint64_t>(kMaxAuEntries) || cnt > static_cast<uint64_t>(kMaxAuEntries) - total) {
                        fail(ReadResult::Unsupported, "too many samples");
                        return;
                    }
                    total += cnt;
                    stts.push_back({cnt, delta});
                }
                if (!s.ok || s.pos != s.n) { fail(ReadResult::Invalid, "stts trailing bytes"); return; }
                total_samples = static_cast<uint32_t>(total);
            } else if (sb.type == fourcc("stsc")) {
                if (seen_stsc) { fail(ReadResult::Invalid, "duplicate stsc"); return; }
                seen_stsc = true;
                uint8_t scv = 0;
                uint32_t scf = 0;
                if (!read_fullbox_header(s, 0, &scv, &scf) || scv != 0 || scf != 0) {
                    fail(ReadResult::Invalid, "stsc version/flags");
                    return;
                }
                uint32_t entries = s.u32();
                if (!s.ok || entries > kMaxBoxes) { fail(ReadResult::Invalid, "stsc entries"); return; }
                if (static_cast<uint64_t>(entries) * 12 > s.n - s.pos) { fail(ReadResult::Invalid, "stsc truncated"); return; }
                uint32_t prev = 0;
                for (uint32_t i = 0; i < entries; ++i) {
                    work_tick();
                    StscRun r;
                    r.first_chunk = s.u32();
                    r.samples_per_chunk = s.u32();
                    r.desc_idx = s.u32();
                    if (!s.ok || r.first_chunk == 0 || r.samples_per_chunk == 0 || r.samples_per_chunk > 1000000 ||
                        r.desc_idx != 1) {
                        fail(ReadResult::Invalid, "stsc run");
                        return;
                    }
                    if (i == 0 && r.first_chunk != 1) { fail(ReadResult::Invalid, "stsc start"); return; }
                    if (r.first_chunk <= prev) { fail(ReadResult::Invalid, "stsc order"); return; }
                    prev = r.first_chunk;
                    stsc.push_back(r);
                }
                if (!s.ok || s.pos != s.n) { fail(ReadResult::Invalid, "stsc trailing bytes"); return; }
            } else if (sb.type == fourcc("stsz")) {
                if (seen_stsz) { fail(ReadResult::Invalid, "duplicate stsz"); return; }
                seen_stsz = true;
                uint8_t szv = 0;
                uint32_t szf = 0;
                if (!read_fullbox_header(s, 0, &szv, &szf) || szv != 0 || szf != 0) {
                    fail(ReadResult::Invalid, "stsz version/flags");
                    return;
                }
                uint32_t fixed = s.u32();
                uint32_t count = s.u32();
                if (!s.ok || count > kMaxAuEntries) { fail(ReadResult::Invalid, "stsz count"); return; }
                if (stsz_count_seen && stsz_count_seen != count) { fail(ReadResult::Invalid, "stsz conflict"); return; }
                stsz_count_seen = count;
                if (fixed != 0) {
                    if (count > 0 && fixed > kMaxAuBytes) { fail(ReadResult::Invalid, "stsz fixed size"); return; }
                    if (s.pos != s.n) { fail(ReadResult::Invalid, "stsz trailing bytes"); return; }
                    if (count > 0) {
                        constant_sample_size = true;
                        const_sample_size = fixed;
                    }
                } else {
                    if (static_cast<uint64_t>(count) * 4 > s.n - s.pos) { fail(ReadResult::Invalid, "stsz truncated"); return; }
                    sample_sizes.reserve(count);
                    for (uint32_t i = 0; i < count; ++i) {
                        work_tick();
                        uint32_t sz = s.u32();
                        if (!s.ok || sz == 0 || sz > kMaxAuBytes) { fail(ReadResult::Invalid, "stsz entry"); return; }
                        sample_sizes.push_back(sz);
                    }
                    if (!s.ok || s.pos != s.n) { fail(ReadResult::Invalid, "stsz trailing bytes"); return; }
                }
                // stash count temporarily in total_samples if stts absent yet? Validate after parse.
                stsz_total_seen = count;
            } else if (sb.type == fourcc("stco") || sb.type == fourcc("co64")) {
                if (seen_stco) { fail(ReadResult::Invalid, "duplicate chunk offset table"); return; }
                seen_stco = true;
                const bool is64 = (sb.type == fourcc("co64"));
                seen_co64 = is64;
                uint8_t cfv = 0;
                uint32_t cff = 0;
                if (!read_fullbox_header(s, 0, &cfv, &cff) || cfv != 0 || cff != 0) {
                    fail(ReadResult::Invalid, "chunk offset version/flags");
                    return;
                }
                uint32_t entries = s.u32();
                if (!s.ok || entries > kMaxAuEntries) { fail(ReadResult::Invalid, "stco entries"); return; }
                size_t need_bytes = static_cast<size_t>(entries) * (is64 ? 8 : 4);
                if (need_bytes > s.n - s.pos) { fail(ReadResult::Invalid, "stco truncated"); return; }
                chunk_offsets.reserve(entries);
                for (uint32_t i = 0; i < entries; ++i) {
                    work_tick();
                    int64_t off = is64 ? static_cast<int64_t>(s.u64()) : static_cast<int64_t>(s.u32());
                    if (!s.ok || off < 0) { fail(ReadResult::Invalid, "chunk offset"); return; }
                    chunk_offsets.push_back(off);
                }
                if (!s.ok || s.pos != s.n) { fail(ReadResult::Invalid, "stco trailing bytes"); return; }
                chunk_count_stco = entries;
            } else if (sb.type == fourcc("ctts")) {
                if (have_ctts) { fail(ReadResult::Invalid, "duplicate ctts"); return; }
                have_ctts = true;
                uint8_t cv = 0;
                uint32_t cflags = 0;
                if (!read_fullbox_header(s, 0, &cv, &cflags) || cv != 0 || cflags != 0) {
                    fail(ReadResult::Invalid, "ctts version/flags");
                    return;
                }
                uint32_t entries = s.u32();
                if (!s.ok || entries == 0 || entries > kMaxBoxes) { fail(ReadResult::Invalid, "ctts"); return; }
                if (static_cast<uint64_t>(entries) * 8 > s.n - s.pos) { fail(ReadResult::Invalid, "ctts truncated"); return; }
                for (uint32_t i = 0; i < entries; ++i) {
                    work_tick();
                    uint32_t cnt = s.u32();
                    uint32_t off = s.u32();
                    if (!s.ok || cnt == 0) { fail(ReadResult::Invalid, "ctts run"); return; }
                    if (cnt > kMaxAuEntries || ctts_count_sum > static_cast<uint64_t>(kMaxAuEntries) - cnt) {
                        fail(ReadResult::Unsupported, "ctts count");
                        return;
                    }
                    ctts_count_sum += cnt;
                    if (off != 0) ctts_nonzero = true;
                }
                if (!s.ok || s.pos != s.n) { fail(ReadResult::Invalid, "ctts trailing bytes"); return; }
            }
        }
        if (si.bad) { fail(ReadResult::Invalid, "stbl child boxes"); return; }
        if (!seen_stsd) { fail(ReadResult::Invalid, "missing stsd"); return; }
        if (have_ctts && ctts_nonzero) { fail(ReadResult::Unsupported, "composition offsets"); return; }
        if (have_ctts && total_samples != 0 && ctts_count_sum != total_samples) {
            fail(ReadResult::Invalid, "ctts sample total mismatch");
            return;
        }
        (void)seen_co64;
        // Tables may be absent/empty for fragmented files. Non-empty tables must be complete.
        const bool any_nonempty = (total_samples != 0) || (stsz_total_seen != 0) || !chunk_offsets.empty() ||
                                  !stts.empty() || !stsc.empty() || !sample_sizes.empty() || constant_sample_size;
        if (any_nonempty) {
            stbl_has_samples = true;
            if (!seen_stts || !seen_stsz || !seen_stsc || !seen_stco) {
                fail(ReadResult::Invalid, "incomplete sample tables");
                return;
            }
            if (stsz_total_seen != total_samples) { fail(ReadResult::Invalid, "sample count mismatch"); return; }
            if (stsc.empty() || chunk_offsets.empty() || total_samples == 0) { fail(ReadResult::Invalid, "empty tables"); return; }
            if (chunk_count_stco != chunk_offsets.size()) { fail(ReadResult::Invalid, "chunk count"); return; }
            if (!constant_sample_size && sample_sizes.size() != total_samples) { fail(ReadResult::Invalid, "stsz count"); return; }
        }
        track_id = tk_id;
        timescale = md_timescale;
        have_track = true;
        found_audio_track = true;
    }

    bool fragmented_candidate() const { return !trex.empty() || have_mehd || mvex_seen; }
    bool mvex_seen = false;
    uint32_t stsz_count_seen = 0;
    uint32_t stsz_total_seen = 0;

    ReadResult parse_esds(const uint8_t* p, size_t n) {
        if (n < 4 || n > 4096) return fail(ReadResult::Invalid, "esds size");
        Slice s{p, n, 0, true};
        uint8_t ver = 0;
        uint32_t esflags = 0;
        if (!read_fullbox_header(s, 0, &ver, &esflags) || ver != 0 || esflags != 0) {
            return fail(ReadResult::Invalid, "esds version");
        }
        // Read descriptors with variable length (1-4 bytes, 7 bits each, high bit continuation).
        auto read_desc = [&](uint8_t* tag, uint32_t* dlen) -> bool {
            if (!s.need(1)) return false;
            *tag = s.u8();
            uint32_t len = 0;
            int count = 0;
            while (true) {
                if (!s.need(1)) return false;
                uint8_t b = s.u8();
                ++count;
                if (count > 4) return false;
                len = (len << 7) | (b & 0x7F);
                if ((b & 0x80) == 0) break;
            }
            if (len > s.n - s.pos) return false;
            *dlen = len;
            return true;
        };
        uint8_t tag = 0;
        uint32_t dlen = 0;
        if (!read_desc(&tag, &dlen) || tag != 0x03) return fail(ReadResult::Invalid, "esds ES descriptor");
        size_t es_end = s.pos + dlen;
        if (es_end > s.n) return fail(ReadResult::Invalid, "esds ES length");
        // ES_ID (2) + flags (1)
        if (dlen < 3) return fail(ReadResult::Invalid, "esds ES header");
        s.skip(2);
        uint8_t flags = s.u8();
        if (flags & 0x80) { s.skip(2); }           // streamDependenceFlag
        if (flags & 0x40) { uint8_t ul = s.u8(); s.skip(ul); }  // URL_Flag
        if (flags & 0x20) { s.skip(2); }           // OCRstreamFlag
        if (!s.ok || s.pos > es_end) return fail(ReadResult::Invalid, "esds ES flags");
        // DecoderConfigDescriptor
        if (!read_desc(&tag, &dlen) || tag != 0x04) return fail(ReadResult::Invalid, "esds DecoderConfig");
        if (dlen < 13) return fail(ReadResult::Invalid, "esds DecoderConfig length");
        size_t dc_start = s.pos;
        size_t dc_end = dc_start + dlen;
        if (dc_end > es_end) return fail(ReadResult::Invalid, "esds DecoderConfig bounds");
        uint8_t oti = s.u8();
        uint8_t stream_type = s.u8();
        if (oti != 0x40) return fail(ReadResult::Unsupported, "objectTypeIndication");
        if (((stream_type >> 2) & 0x3F) != 5) return fail(ReadResult::Unsupported, "streamType");
        s.skip(3 + 4 + 4);  // bufferSizeDB, maxBitrate, avgBitrate
        if (!s.ok || s.pos > dc_end) return fail(ReadResult::Invalid, "esds DecoderConfig fields");
        // DecoderSpecificInfo tag 0x05
        if (!read_desc(&tag, &dlen)) return fail(ReadResult::Invalid, "esds DecoderSpecificInfo");
        if (tag != 0x05) return fail(ReadResult::Invalid, "esds missing DecoderSpecificInfo");
        if (dlen < 2 || dlen > kMaxAscBytes) return fail(ReadResult::Invalid, "esds ASC length");
        if (s.pos + dlen > dc_end) return fail(ReadResult::Invalid, "esds ASC bounds");
        const uint8_t* asc_bytes = s.p + s.pos;
        int rate = 0, ch = 0, aot = 0;
        std::string err;
        ReadResult rr = parse_asc(asc_bytes, dlen, &rate, &ch, &aot, &err);
        if (rr != ReadResult::Ready) return fail(rr, err.c_str());
        if (rate != sample_rate) {
            // sample_entry rate is checked after stsd completes; store and compare later
        }
        sample_rate = rate;
        channels = ch;
        object_type = aot;
        std::memcpy(asc, asc_bytes, dlen);
        asc_len = dlen;
        s.pos += dlen;
        if (s.pos != dc_end) return fail(ReadResult::Invalid, "esds DecoderConfig trailing bytes");
        // Require the ES descriptor to be fully and exactly consumed; SLConfigDescriptor is the only
        // remaining allowed descriptor in the MPEG-4 Audio ES descriptor subset.
        if (s.pos < es_end) {
            if (!read_desc(&tag, &dlen)) return fail(ReadResult::Invalid, "esds trailing descriptor");
            if (tag != 0x06) return fail(ReadResult::Unsupported, "esds unexpected descriptor");
            if (s.pos + dlen > es_end) return fail(ReadResult::Invalid, "esds SLConfig bounds");
            s.pos += dlen;
        }
        if (s.pos != es_end) return fail(ReadResult::Invalid, "esds ES trailing bytes");
        if (es_end != s.n) return fail(ReadResult::Invalid, "esds trailing bytes");
        return ReadResult::Ready;
    }

    void parse_mvex(const uint8_t* data, size_t len) {
        mvex_seen = true;
        ChildIter it{data, len, 0, 0, false, &boxes_seen};
        RawBox b;
        std::vector<uint8_t> seen_trex(65536, 0);
        while (it.next(&b)) {
            work_tick();
            if (b.type == fourcc("trex")) {
                Slice s{data + b.payload_off, static_cast<size_t>(b.size - b.hdr), 0, true};
                uint8_t ver = 0;
                uint32_t trex_flags = 0;
                if (!read_fullbox_header(s, 0, &ver, &trex_flags) || ver != 0 || trex_flags != 0) {
                    fail(ReadResult::Invalid, "trex version/flags");
                    return;
                }
                Trex t;
                t.track_id = s.u32();
                t.desc = s.u32();
                t.dur = s.u32();
                t.size = s.u32();
                t.flags = s.u32();
                if (!s.ok || s.pos != s.n) { fail(ReadResult::Invalid, "trex fields"); return; }
                if (t.track_id == 0 || t.track_id > 0xFFFF) { fail(ReadResult::Invalid, "trex"); return; }
                if (t.desc == 0) { fail(ReadResult::Invalid, "trex description index"); return; }
                if (seen_trex[t.track_id]) { fail(ReadResult::Invalid, "duplicate trex"); return; }
                seen_trex[t.track_id] = 1;
                if (trex.size() >= 65535) { fail(ReadResult::Invalid, "trex count"); return; }
                trex.push_back(t);
            } else if (b.type == fourcc("mehd")) {
                if (have_mehd) { fail(ReadResult::Invalid, "duplicate mehd"); return; }
                Slice s{data + b.payload_off, static_cast<size_t>(b.size - b.hdr), 0, true};
                uint8_t ver = 0;
                uint32_t mehd_flags = 0;
                if (!read_fullbox_header(s, 1, &ver, &mehd_flags) || mehd_flags != 0) {
                    fail(ReadResult::Invalid, "mehd version/flags");
                    return;
                }
                if (ver == 1) {
                    const uint64_t md = s.u64();
                    if (!s.ok || md > static_cast<uint64_t>(INT64_MAX)) { fail(ReadResult::Invalid, "mehd"); return; }
                    mehd_duration = static_cast<int64_t>(md);
                } else if (ver == 0) {
                    mehd_duration = static_cast<int64_t>(s.u32());
                } else {
                    fail(ReadResult::Invalid, "mehd version");
                    return;
                }
                if (!s.ok || s.pos != s.n) { fail(ReadResult::Invalid, "mehd"); return; }
                have_mehd = true;
            }
        }
        if (it.bad) { fail(ReadResult::Invalid, "mvex"); return; }
    }

    void parse_udta(const uint8_t* data, size_t len) {
        ChildIter it{data, len, 0, 0, false, &boxes_seen};
        RawBox b;
        while (it.next(&b)) {
            if (b.type == fourcc("meta")) {
                parse_meta(data + b.payload_off, static_cast<size_t>(b.size - b.hdr));
            }
        }
    }

    void parse_meta(const uint8_t* data, size_t len) {
        if (len < 4) return;
        if (data[0] != 0 || data[1] != 0 || data[2] != 0 || data[3] != 0) return;
        ChildIter it{data + 4, len - 4, 0, 0, false, &boxes_seen};
        RawBox b;
        while (it.next(&b)) {
            if (b.type == fourcc("ilst")) parse_ilst(data + 4 + b.payload_off, static_cast<size_t>(b.size - b.hdr));
        }
    }

    void parse_ilst(const uint8_t* data, size_t len) {
        ChildIter it{data, len, 0, 0, false, &boxes_seen};
        RawBox b;
        while (it.next(&b)) {
            if (b.type != fourcc("----")) continue;
            ChildIter ci{data + b.payload_off, static_cast<size_t>(b.size - b.hdr), 0, 0, false, &boxes_seen};
            RawBox cb;
            std::string mean_name;
            const uint8_t* data_payload = nullptr;
            size_t data_len = 0;
            while (ci.next(&cb)) {
                if (cb.type == fourcc("mean") || cb.type == fourcc("name")) {
                    const uint8_t* p = data + b.payload_off + cb.payload_off;
                    size_t n = static_cast<size_t>(cb.size - cb.hdr);
                    if (n > 4) {
                        std::string str(reinterpret_cast<const char*>(p + 4), n - 4);
                        if (cb.type == fourcc("name")) mean_name = str;
                    }
                } else if (cb.type == fourcc("data")) {
                    data_payload = data + b.payload_off + cb.payload_off;
                    data_len = static_cast<size_t>(cb.size - cb.hdr);
                }
            }
            if (ci.bad || !data_payload || mean_name.rfind("iTunSMPB", 0) != 0 || data_len < 8 + 10) continue;
            // data: 4 bytes type/version + 4 bytes locale + string
            std::string str(reinterpret_cast<const char*>(data_payload + 8), data_len - 8);
            parse_itun_smpb(str);
        }
    }

    void parse_itun_smpb(const std::string& str) {
        // Format: " 00000000 DDDDDDDD PPPPPPPP OOOOOOOOOOOOOOOO"
        std::vector<uint64_t> vals;
        size_t i = 0;
        while (i < str.size() && vals.size() < 4) {
            while (i < str.size() && !std::isxdigit(static_cast<unsigned char>(str[i]))) ++i;
            size_t start = i;
            while (i < str.size() && std::isxdigit(static_cast<unsigned char>(str[i]))) ++i;
            if (i - start == 0) break;
            if (i - start > 16) { vals.clear(); break; }
            uint64_t v = 0;
            for (size_t k = start; k < i; ++k) {
                char c = str[k];
                int d = (c >= '0' && c <= '9') ? c - '0' : (c >= 'a' && c <= 'f') ? c - 'a' + 10 : c - 'A' + 10;
                v = (v << 4) | static_cast<uint64_t>(d);
            }
            vals.push_back(v);
        }
        if (vals.size() < 4) return;
        // vals[0] = unknown/0, vals[1] = encoder delay, vals[2] = encoder padding, vals[3] = original frames.
        if (vals[1] > 1000000 || vals[2] > 1000000 || vals[3] == 0) return;
        have_itun = true;
        itun_delay = vals[1];
        itun_padding = vals[2];
        itun_original = vals[3];
    }

    // Parses a flat sidx box payload into seek hints only. Invalid/hierarchical/partial hints disable the hint
    // path (never the file) so bounded linear box discovery remains authoritative. Returns false when the
    // CPU work ceiling was hit inside this box (no hint/scan state mutated; caller yields and retries).
    bool parse_sidx(const uint8_t* p, size_t n, int64_t box_end) {
        sidx_present = true;
        Slice s{p, n, 0, true};
        uint8_t ver = 0;
        uint32_t sidx_flags = 0;
        if (!read_fullbox_header(s, 1, &ver, &sidx_flags) || sidx_flags != 0) {
            disable_sidx_hints();
            return true;
        }
        const uint32_t ref_id = s.u32();
        const uint32_t ts = s.u32();
        int64_t ept = 0, first_off = 0;
        if (ver == 1) {
            const uint64_t a = s.u64();
            const uint64_t b = s.u64();
            if (!s.ok || a > static_cast<uint64_t>(INT64_MAX) || b > static_cast<uint64_t>(INT64_MAX)) {
                disable_sidx_hints();
                return true;
            }
            ept = static_cast<int64_t>(a);
            first_off = static_cast<int64_t>(b);
        } else if (ver == 0) {
            ept = static_cast<int64_t>(s.u32());
            first_off = static_cast<int64_t>(s.u32());
        } else {
            disable_sidx_hints();
            return true;
        }
        s.skip(2);  // reserved
        const uint32_t refs = s.u16();
        if (!s.ok || refs == 0 || ts == 0 || ts > kMaxTimescale || ref_id != track_id) {
            disable_sidx_hints();
            return true;
        }
        if (static_cast<uint64_t>(refs) * 12 > s.n - s.pos) {
            disable_sidx_hints();
            return true;
        }
        int64_t cursor = 0;
        if (add_overflow(box_end, first_off, &cursor) || cursor < 0) {
            disable_sidx_hints();
            return true;
        }
        int64_t sidx_time = ept;
        std::vector<SidxHint> added;
        added.reserve(std::min<uint32_t>(refs, 4096));
        bool ok = true;
        int64_t converted_start = 0;
        if (!convert_ticks(sidx_time, ts, timescale, &converted_start)) ok = false;
        int64_t t_media = converted_start;
        for (uint32_t i = 0; ok && i < refs; ++i) {
            if (!can_work(4)) return false;  // CPU ceiling: abort without mutating hint state
            work_add(4);
            const uint32_t a = s.u32();
            const uint32_t dur = s.u32();
            s.u32();  // starts_with_SAP / SAP_type / delta
            if (!s.ok) { ok = false; break; }
            const bool type_hier = (a >> 31) != 0;
            const uint32_t rsize = a & 0x7FFFFFFFu;
            if (type_hier || rsize == 0 || dur == 0) { ok = false; break; }
            if (cursor < 0 || static_cast<int64_t>(rsize) > sidx_file_len_hint ||
                cursor > sidx_file_len_hint - static_cast<int64_t>(rsize)) {
                ok = false;
                break;
            }
            if (sidx_time < 0 || static_cast<int64_t>(dur) > INT64_MAX - sidx_time) { ok = false; break; }
            int64_t dur_media = 0;
            if (!convert_ticks(static_cast<int64_t>(dur), ts, timescale, &dur_media) || dur_media <= 0) {
                ok = false;
                break;
            }
            int64_t next_media = 0;
            if (add_overflow(t_media, dur_media, &next_media)) { ok = false; break; }
            if (added.size() >= 4096) { ok = false; break; }
            added.push_back({cursor, static_cast<int64_t>(rsize), t_media, dur_media});
            cursor += static_cast<int64_t>(rsize);
            sidx_time += static_cast<int64_t>(dur);
            t_media = next_media;
        }
        if (!ok || added.empty()) {
            disable_sidx_hints();
            return true;
        }
        // Keep earlier hints only if they are consistent with this box; append in file order. Conflicting
        // file-range/time-range evidence disables the hint path instead of letting one caller cache a
        // moof that contradicts authoritative file order (R2).
        if (added.size() > 16384 || sidx_hints.size() > 16384 - added.size()) {
            disable_sidx_hints();
            return true;
        }
        int64_t last_end = sidx_hints_end;
        // `added` was constructed cumulatively in file order; a single adjacent pass proves non-overlap.
        for (const auto& nh : added) {
            const int64_t ne = nh.offset + nh.size;
            if (nh.offset < 0 || ne <= nh.offset || nh.offset < last_end) {
                disable_sidx_hints();
                return true;
            }
            last_end = ne;
        }
        const size_t need_size = sidx_hints.size() + added.size();
        if (need_size > sidx_hints.capacity()) {
            size_t nc = std::max<size_t>(sidx_hints.capacity() * 2, need_size);
            if (nc > 16384) nc = 16384;
            if (need_size > nc) {
                disable_sidx_hints();
                return true;
            }
            const int64_t old_bytes = static_cast<int64_t>(sidx_hints.capacity() * sizeof(SidxHint));
            const int64_t new_bytes = static_cast<int64_t>(nc * sizeof(SidxHint));
            if (new_bytes < old_bytes) {
                disable_sidx_hints();
                return true;
            }
            ReadResult br = charge_budget_evict_r(new_bytes - old_bytes, -1);
            if (br == ReadResult::Yield) return false;  // CPU-only continuation; hints not mutated yet
            if (br != ReadResult::Ready) {
                disable_sidx_hints();
                return true;
            }
            sidx_hints.reserve(nc);
            const int64_t actual_bytes = static_cast<int64_t>(sidx_hints.capacity() * sizeof(SidxHint));
            if (actual_bytes < old_bytes) {
                disable_sidx_hints();
                return true;
            }
            if (actual_bytes != new_bytes) {
                if (actual_bytes > new_bytes) {
                    if (!charge_budget(actual_bytes - new_bytes)) {
                        disable_sidx_hints();
                        return true;
                    }
                } else {
                    release_budget(new_bytes - actual_bytes);
                }
            }
            hint_budget_accounted += actual_bytes - old_bytes;
        }
        sidx_hints.insert(sidx_hints.end(), added.begin(), added.end());
        sidx_hints_end = last_end;
        sidx_usable = true;
        info.have_sidx = true;
        if (!trim_duration_known && !have_provisional_total && ept == 0) {
            int64_t total = 0;
            for (const auto& h : added) {
                if (add_overflow(total, h.time_duration, &total) || total > max_duration_ticks(timescale)) {
                    total = 0;
                    break;
                }
            }
            if (total > 0) {
                provisional_total_ticks = total;
                have_provisional_total = true;
                provisional_from_sidx = true;
                info.total_duration_ticks = total;
                info.presentation_end_ticks = total;
                presentation_exact = false;
                refresh_frames48();
            }
        }
        return true;
    }

    // Reads the full box bytes into a buffer, requesting missing bytes.
    Fetch read_box_bytes(const ByteStore& store, const Box& b, Need& need, std::vector<uint8_t>& out,
                         int64_t cap) {
        if (b.size > cap) return Fetch::Bad;
        Fetch f = fetch(store, b.off, b.off + b.size, need);
        if (f != Fetch::Ok) return f;
        out.resize(static_cast<size_t>(b.size));
        if (!store.read(b.off, out.data(), out.size())) return Fetch::Bad;
        return Fetch::Ok;
    }

    // ---- retained index budget helpers ----
    static int64_t samples_bytes(const std::vector<PackedAu>& v) {
        return static_cast<int64_t>(v.capacity() * sizeof(PackedAu));
    }
    bool charge_budget(int64_t bytes) {
        const int64_t budget = index_budget_bytes();
        if (bytes < 0 || retained_index_bytes > budget || bytes > budget - retained_index_bytes) return false;
        retained_index_bytes += bytes;
        return true;
    }
    void release_budget(int64_t bytes) {
        retained_index_bytes -= bytes;
        if (retained_index_bytes < 0) retained_index_bytes = 0;
    }
    // M3/H4: resumable LRU detail eviction to a retained-bytes target. Every candidate comparison is
    // charged to the per-call work ceiling; scan/best state survives Yield and resumes next call.
    ReadResult evict_to_target(int64_t target, int64_t keep_moof) {
        if (target < 0) return ReadResult::Unsupported;
        if (retained_index_bytes <= target) {
            evict_state = EvictState{};
            return ReadResult::Ready;
        }
        if (!evict_state.active || evict_state.target != target || evict_state.keep_moof != keep_moof ||
            evict_state.epoch != frags_epoch) {
            evict_state = EvictState{};
            evict_state.active = true;
            evict_state.target = target;
            evict_state.keep_moof = keep_moof;
            evict_state.epoch = frags_epoch;
        }
        while (retained_index_bytes > target) {
            if (evict_state.scan >= frags.size()) {
                if (!evict_state.have_best || evict_state.best_idx >= frags.size()) {
                    evict_state = EvictState{};
                    return ReadResult::Unsupported;
                }
                FragSlot& victim = frags[evict_state.best_idx];
                if (!victim.samples_loaded || victim.moof_offset == keep_moof) {
                    evict_state.scan = 0;
                    evict_state.have_best = false;
                    evict_state.best_idx = SIZE_MAX;
                    continue;
                }
                release_budget(samples_bytes(victim.samples));
                std::vector<PackedAu>().swap(victim.samples);
                victim.samples_loaded = false;
                evict_state.scan = 0;
                evict_state.have_best = false;
                evict_state.best_idx = SIZE_MAX;
                evict_state.best_last_use = UINT64_MAX;
                continue;
            }
            if (!can_work(1)) return ReadResult::Yield;
            work_tick();
            const FragSlot& cand = frags[evict_state.scan];
            if (cand.samples_loaded && cand.moof_offset != keep_moof &&
                (!evict_state.have_best || cand.last_use < evict_state.best_last_use)) {
                evict_state.have_best = true;
                evict_state.best_idx = evict_state.scan;
                evict_state.best_last_use = cand.last_use;
            }
            ++evict_state.scan;
        }
        evict_state = EvictState{};
        return ReadResult::Ready;
    }
    ReadResult charge_budget_evict_r(int64_t bytes, int64_t keep_moof = -1) {
        if (bytes < 0) return ReadResult::Unsupported;
        const int64_t budget = index_budget_bytes();
        if (bytes > budget) return ReadResult::Unsupported;
        ReadResult r = evict_to_target(budget - bytes, keep_moof);
        if (r != ReadResult::Ready) return r;
        if (!charge_budget(bytes)) return ReadResult::Unsupported;
        return ReadResult::Ready;
    }
    bool sync_pending_charge(int64_t& charged, int64_t actual) {
        if (actual < 0) return false;
        if (actual > charged) {
            if (!charge_budget(actual - charged)) return false;
        } else if (actual < charged) {
            release_budget(charged - actual);
        }
        charged = actual;
        return true;
    }
    ReadResult ensure_pending_bytes(int64_t& charged, int64_t want_bytes, int64_t keep_moof = -1) {
        if (want_bytes < charged) want_bytes = charged;
        const int64_t delta = want_bytes - charged;
        if (delta == 0) return ReadResult::Ready;
        ReadResult r = charge_budget_evict_r(delta, keep_moof);
        if (r != ReadResult::Ready) return r;
        charged = want_bytes;
        return ReadResult::Ready;
    }

    size_t find_slot_by_offset(int64_t moof_offset) const {
        if (frags_sorted_by_offset) {
            size_t lo = 0, hi = frags.size();
            while (lo < hi) {
                const size_t mid = lo + (hi - lo) / 2;
                if (frags[mid].moof_offset < moof_offset) lo = mid + 1;
                else hi = mid;
            }
            if (lo < frags.size() && frags[lo].moof_offset == moof_offset) return lo;
            return frags.size();
        }
        for (size_t i = 0; i < frags.size(); ++i) {
            if (frags[i].moof_offset == moof_offset) return i;
        }
        return frags.size();
    }

    // H2/H4/M2: resumable fragment parse state. A sparse fill can evict the moof and every earlier
    // following-box header page; the validated parse (samples, run extents, following-box scan frontier)
    // stays here so retries never reconstruct samples or revisit earlier headers, and CPU ceilings yield
    // from a saved position without fabricating a byte request.
    struct PendingFragmentParse {
        bool active = false;
        int64_t moof_off = 0;
        int64_t expected_base = 0;
        bool expected_known = false;
        bool charge_new_boxes = true;
        bool sequential_boxes = false;
        bool check_grid = true;
        int phase = 0;  // 0 load/parse moof, 1 implicit first-mdat search, 2 samples, 3 box scan, 4 mdat validate, 5 grid
        Box moof_box;
        std::vector<uint8_t> moof_bytes;
        struct TrunP {
            size_t off = 0;
            size_t n = 0;
            uint8_t ver = 0;
            uint32_t flags = 0;
            uint32_t count = 0;
            uint64_t per_sample = 0;
            uint64_t fixed = 0;
            int64_t data_offset = 0;
        };
        std::vector<TrunP> trun_pre;
        uint32_t def_dur = 0;
        uint32_t def_size = 0;
        int64_t base_dts = 0;
        int64_t base_off = 0;
        bool base_present = false;
        bool dur_is_empty = false;
        bool need_first_mdat = false;
        bool have_first_mdat = false;
        int64_t implicit_scan = 0;
        int64_t implicit_scanned = 0;
        int64_t first_mdat_payload = -1;
        uint64_t pre_total = 0;
        // sample-build progress
        bool build_started = false;
        size_t build_trun_i = 0;
        uint32_t build_sample_i = 0;
        int64_t build_run_pos = 0;
        int64_t build_run_start = 0;
        int64_t build_dts = 0;
        int64_t build_next_data_pos = 0;
        int64_t build_total_out = 0;
        std::vector<PackedAu> samples;
        struct RunExtent { int64_t a = 0, b = 0; };
        std::vector<RunExtent> run_extents;
        int64_t max_sample_end = 0;
        // following-box scan progress
        bool scan_done = false;
        int64_t scan = 0;
        int64_t scanned_boxes = 0;
        int64_t after_pos = 0;
        struct MdatRange { int64_t a = 0, b = 0; };
        std::vector<MdatRange> local_mdats;
        std::vector<int64_t> following_box_offsets;
        int64_t local_boxes = 0;
        size_t mdat_validate_i = 0;
        bool grid_done = false;
        uint32_t grid_info = 0;
        // Persistently charged pending index allocations (H4/M3): every capacity increase reserves room in
        // the shared retained-index budget before allocating; completion transfers the sample charge exactly
        // once. moof_bytes is transient compressed parse scratch bounded separately by kMaxMoofBytes and is
        // released at the end of phase 2 before following-box discovery.
        int64_t charged_trun_bytes = 0;
        int64_t charged_samples_bytes = 0;
        int64_t charged_run_bytes = 0;
        int64_t charged_mdat_bytes = 0;
        int64_t charged_follow_bytes = 0;
        bool moof_ready = false;
        size_t traf_rel_off = 0;
        size_t traf_len = 0;
        size_t trun_box_count = 0;
        bool trun_ready = false;
        bool samples_reserved = false;
        bool run_reserved = false;
        // Completed parse retained across caller-side yields (insertion/eviction/grid checks) so nested box
        // charges are committed once and valid media is never invalidated by a Yield retry.
        bool completed_ready = false;
        FragSlot completed;
        bool box_moof_done = false;
        size_t box_commit_i = 0;
        bool boxes_committed = false;
    };
    PendingFragmentParse pending_frag;
    void release_pending_field(int64_t& f) {
        if (f != 0) {
            release_budget(f);
            f = 0;
        }
    }
    void clear_pending_frag() {
        release_pending_field(pending_frag.charged_trun_bytes);
        release_pending_field(pending_frag.charged_samples_bytes);
        release_pending_field(pending_frag.charged_run_bytes);
        release_pending_field(pending_frag.charged_mdat_bytes);
        release_pending_field(pending_frag.charged_follow_bytes);
        pending_frag = PendingFragmentParse{};
    }
    void near_pin_for_need(int64_t L, int64_t off, const Need& need) {
        const int64_t want = need.valid() ? std::min<int64_t>(L, std::max<int64_t>(need.to, off + 16))
                                          : std::min<int64_t>(L, off + 16);
        set_pin(off, want);
    }

    // Parses one moof at `moof_off` plus the top-level mdat boxes that follow directly before any other
    // box type. Returns 1 ok, 0 need bytes, -1 invalid/box-cap, -2 unsupported, -3 base unavailable, -4 yield.
    // Box/work quota is charged once per validated logical extent when the completed slot is inserted (R7);
    // pending sample/run/extent/following metadata reserves budget before expansion, overlap validation
    // is O(n log n) (R6), and all phases resume from saved work/Need/Yield state.
    int parse_fragment_at(const ByteStore& store, int64_t moof_off, int64_t expected_base, bool expected_known,
                          FragSlot** out_slot, Need& need, bool charge_new_boxes = true, bool sequential_boxes = false,
                          bool check_grid = true) {
        const int64_t L = store.length();
        auto match = [&](const PendingFragmentParse& pf) {
            return pf.active && pf.moof_off == moof_off && pf.expected_base == expected_base &&
                   pf.expected_known == expected_known && pf.charge_new_boxes == charge_new_boxes &&
                   pf.sequential_boxes == sequential_boxes && pf.check_grid == check_grid;
        };
        if (pending_frag.active && !match(pending_frag)) clear_pending_frag();
        PendingFragmentParse& pf = pending_frag;
        if (!pf.active) {
            pf = PendingFragmentParse{};
            pf.active = true;
            pf.moof_off = moof_off;
            pf.expected_base = expected_base;
            pf.expected_known = expected_known;
            pf.charge_new_boxes = charge_new_boxes;
            pf.sequential_boxes = sequential_boxes;
            pf.check_grid = check_grid;
            pf.phase = 0;
        }
        auto yield_pending = [&]() -> int {
            need = Need{};
            return -4;
        };
        auto abort_pending = [&]() { clear_pending_frag(); };
        using TrunP = PendingFragmentParse::TrunP;
        using RunExtent = PendingFragmentParse::RunExtent;
        if (pf.completed_ready) {
            need = Need{};
            if (out_slot) *out_slot = &pf.completed;
            return 1;
        }

        // ---- phase 0: load and parse the moof bytes into resumable structure ----
        if (pf.phase == 0) {
            if (!pf.moof_ready) {
                if (work_ops > 0 && work_over(900000)) return yield_pending();
                Box moof_box;
                int bh = read_box_header(store, moof_off, moof_box, need);
                if (bh == 0) {
                    if (need.valid()) near_pin_for_need(L, moof_off, need);
                    return 0;
                }
                if (bh != 1) { abort_pending(); return -1; }
                if (moof_box.type != FCC_moof) { abort_pending(); return -1; }
                if (moof_box.size > kMaxMoofBytes) { abort_pending(); return -2; }
                if (moof_off > L - moof_box.size) { abort_pending(); return -1; }
                // Keep the validated top-level header in the pending state before fetching the body: callers
                // rescanning top-level boxes after a sparse fill must not re-read/evict the moof header page.
                pf.moof_box = moof_box;
                set_pin(moof_off, moof_off + moof_box.size);
                Fetch f = fetch(store, moof_off, moof_off + moof_box.size, need);
                if (f == Fetch::Need) return 0;
                if (f == Fetch::Bad) { abort_pending(); return -1; }
                // The compressed moof copy is transient parse scratch bounded by kMaxMoofBytes; retained-index
                // accounting below charges the persistent sample/run/extent/following-box containers.
                pf.moof_bytes.reserve(static_cast<size_t>(moof_box.size));
                pf.moof_bytes.resize(static_cast<size_t>(moof_box.size));
                if (!store.read(moof_off, pf.moof_bytes.data(), pf.moof_bytes.size())) {
                    abort_pending();
                    return -1;
                }
                auto abs_ptr = [&](int64_t abs_off) -> const uint8_t* {
                    return pf.moof_bytes.data() + static_cast<size_t>(abs_off - moof_off);
                };
                const int64_t payload_abs = moof_off + moof_box.hdr;
                const size_t payload_len = static_cast<size_t>(moof_box.size - moof_box.hdr);
                int64_t local_boxes = 0;
                ChildIter mi{pf.moof_bytes.data() + moof_box.hdr, payload_len, 0, payload_abs, false, &local_boxes};
                RawBox box;
                int traf_count = 0;
                int mfhd_count = 0;
                int64_t traf_payload_off = 0;
                size_t traf_payload_len = 0;
                while (mi.next(&box)) {
                    work_tick();
                    if (box.type == fourcc("mfhd")) {
                        if (++mfhd_count > 1) { abort_pending(); return -1; }
                        if (box.size - box.hdr < 8) { abort_pending(); return -1; }
                        Slice ms{abs_ptr(box.payload_off), static_cast<size_t>(box.size - box.hdr), 0, true};
                        uint8_t mv = 0;
                        uint32_t mf = 0;
                        if (!read_fullbox_header(ms, 0, &mv, &mf) || mv != 0 || mf != 0 || ms.n != 8) {
                            abort_pending();
                            return -1;
                        }
                        continue;
                    }
                    if (box.type == fourcc("traf")) {
                        if (++traf_count > 1) { abort_pending(); return -2; }
                        traf_payload_off = box.payload_off;
                        traf_payload_len = static_cast<size_t>(box.size - box.hdr);
                        continue;
                    }
                    if (box.type == fourcc("pssh")) { abort_pending(); return -2; }
                }
                if (mi.bad) { abort_pending(); return -1; }
                if (traf_count != 1 || traf_payload_len < 8) { abort_pending(); return -1; }
                const uint8_t* traf_ptr = abs_ptr(traf_payload_off);
                ChildIter ti{traf_ptr, traf_payload_len, 0, traf_payload_off, false, &local_boxes};
                RawBox cb;
                bool got_tfhd = false;
                bool have_tfdt = false;
                int64_t tfdt_val = 0;
                pf.def_dur = trk_defaults.dur;
                pf.def_size = trk_defaults.size;
                int64_t base_off = -1;
                bool base_present = false;
                bool dur_is_empty = false;
                size_t trun_count = 0;
                while (ti.next(&cb)) {
                    work_tick();
                    const uint8_t* pp = abs_ptr(cb.payload_off);
                    const size_t plen = static_cast<size_t>(cb.size - cb.hdr);
                    if (cb.type == fourcc("tfhd")) {
                        if (got_tfhd) { abort_pending(); return -1; }
                        Slice s{pp, plen, 0, true};
                        const uint8_t ver = s.u8();
                        const uint32_t flags = (static_cast<uint32_t>(s.u8()) << 16) |
                                               (static_cast<uint32_t>(s.u8()) << 8) | s.u8();
                        const uint32_t kKnownTfhdFlags = 0x000001u | 0x000002u | 0x000008u | 0x000010u |
                                                         0x000020u | 0x010000u | 0x020000u;
                        if (!s.ok || ver != 0) { abort_pending(); return -1; }
                        if (flags & ~kKnownTfhdFlags) { abort_pending(); return -2; }
                        const uint32_t tid = s.u32();
                        if (!s.ok || tid != track_id) { abort_pending(); return -1; }
                        got_tfhd = true;
                        if (flags & 0x000001) {
                            const uint64_t bo = s.u64();
                            if (!s.ok || bo > static_cast<uint64_t>(INT64_MAX)) { abort_pending(); return -1; }
                            base_off = static_cast<int64_t>(bo);
                            base_present = true;
                        }
                        if (flags & 0x000002) {
                            const uint32_t sdi = s.u32();
                            if (!s.ok || sdi != 1) { abort_pending(); return -2; }
                        }
                        if (flags & 0x000008) pf.def_dur = s.u32();
                        if (flags & 0x000010) pf.def_size = s.u32();
                        if (flags & 0x000020) s.u32();
                        if (flags & 0x010000) dur_is_empty = true;
                        if (!s.ok || s.pos != s.n) { abort_pending(); return -1; }
                    } else if (cb.type == fourcc("tfdt")) {
                        if (have_tfdt) { abort_pending(); return -1; }
                        Slice s{pp, plen, 0, true};
                        const uint8_t ver = s.u8();
                        const uint32_t flags = (static_cast<uint32_t>(s.u8()) << 16) |
                                               (static_cast<uint32_t>(s.u8()) << 8) | s.u8();
                        if (!s.ok || flags != 0) { abort_pending(); return -1; }
                        if (ver == 1) {
                            const uint64_t v = s.u64();
                            if (!s.ok || v > static_cast<uint64_t>(INT64_MAX)) { abort_pending(); return -1; }
                            tfdt_val = static_cast<int64_t>(v);
                        } else if (ver == 0) {
                            tfdt_val = static_cast<int64_t>(s.u32());
                        } else {
                            abort_pending();
                            return -1;
                        }
                        if (!s.ok || s.pos != s.n || tfdt_val < 0) { abort_pending(); return -1; }
                        have_tfdt = true;
                    } else if (cb.type == fourcc("trun")) {
                        ++trun_count;
                    } else if (cb.type == fourcc("senc") || cb.type == fourcc("saiz") ||
                               cb.type == fourcc("saio") || cb.type == fourcc("pssh")) {
                        abort_pending();
                        return -2;
                    }
                }
                if (ti.bad || !got_tfhd) { abort_pending(); return -1; }
                const int64_t max_ticks = max_duration_ticks(timescale);
                int64_t base_dts = 0;
                if (have_tfdt) {
                    base_dts = tfdt_val;
                } else if (expected_known) {
                    base_dts = expected_base;
                } else {
                    abort_pending();
                    return -3;
                }
                if (base_dts < 0 || base_dts > max_ticks) { abort_pending(); return -2; }
                const int64_t base_for_offsets = base_present ? base_off : moof_off;
                if (base_for_offsets < 0 || base_for_offsets > L) { abort_pending(); return -1; }
                if (trun_count > static_cast<size_t>(kMaxBoxes) ||
                    trun_count > static_cast<size_t>(kMaxAuEntries)) {
                    abort_pending();
                    return -1;
                }
                pf.base_dts = base_dts;
                pf.base_off = base_present ? base_off : moof_off;
                pf.base_present = base_present;
                pf.dur_is_empty = dur_is_empty;
                pf.local_boxes = local_boxes;
                pf.traf_rel_off = static_cast<size_t>(traf_payload_off - moof_off);
                pf.traf_len = traf_payload_len;
                pf.trun_box_count = trun_count;
                pf.moof_ready = true;
            }
            if (!pf.trun_ready) {
                if (work_ops > 0 && work_over(800000)) return yield_pending();
                const int64_t want_trun = static_cast<int64_t>(pf.trun_box_count * sizeof(TrunP));
                ReadResult br = ensure_pending_bytes(pf.charged_trun_bytes, want_trun, -1);
                if (br == ReadResult::Yield) return yield_pending();
                if (br != ReadResult::Ready) { fail(ReadResult::Unsupported, "fragment sample index budget"); abort_pending(); return -2; }
                // H4/M2: eviction/charging inside ensure_pending_bytes can consume most of the remaining
                // quota. Recheck before the trun loop; the charge state is already advanced, so a resumed
                // call does not repeat the LRU work.
                if (work_ops > 0 && work_over(800000)) return yield_pending();
                pf.trun_pre.reserve(pf.trun_box_count);
                if (!sync_pending_charge(
                        pf.charged_trun_bytes,
                        static_cast<int64_t>(pf.trun_pre.capacity() * sizeof(TrunP)))) {
                    fail(ReadResult::Unsupported, "fragment sample index budget");
                    abort_pending();
                    return -2;
                }
                const uint8_t* traf_ptr = pf.moof_bytes.data() + pf.traf_rel_off;
                const int64_t traf_payload_off = moof_off + static_cast<int64_t>(pf.traf_rel_off);
                ChildIter ti2{traf_ptr, pf.traf_len, 0, traf_payload_off, false, nullptr};
                RawBox cb;
                const uint32_t kKnownTrunFlags = 0x000001u | 0x000004u | 0x000100u | 0x000200u |
                                                 0x000400u | 0x000800u;
                size_t trun_ord = 0;
                while (ti2.next(&cb)) {
                    if (cb.type != fourcc("trun")) {
                        if (work_ops >= call_limit()) return yield_pending();
                        work_tick();
                        continue;
                    }
                    if (trun_ord < pf.trun_pre.size()) {
                        ++trun_ord;  // resume after the already validated prefix of trun boxes
                        continue;
                    }
                    if (work_ops >= call_limit()) return yield_pending();
                    work_tick();
                    work_add(4);
                    const uint8_t* pp =
                        pf.moof_bytes.data() + static_cast<size_t>(cb.payload_off - moof_off);
                    const size_t plen = static_cast<size_t>(cb.size - cb.hdr);
                    Slice s{pp, plen, 0, true};
                    TrunP tp;
                    tp.off = static_cast<size_t>(cb.payload_off - moof_off);
                    tp.n = plen;
                    tp.ver = s.u8();
                    tp.flags = (static_cast<uint32_t>(s.u8()) << 16) |
                               (static_cast<uint32_t>(s.u8()) << 8) | s.u8();
                    if (!s.ok || tp.ver > 1 || (tp.flags & ~kKnownTrunFlags) != 0) {
                        abort_pending();
                        return -1;
                    }
                    const bool has_off = (tp.flags & 0x000001) != 0;
                    const bool has_first_flags = (tp.flags & 0x000004) != 0;
                    const bool has_dur = (tp.flags & 0x000100) != 0;
                    const bool has_size = (tp.flags & 0x000200) != 0;
                    const bool has_flags = (tp.flags & 0x000400) != 0;
                    const bool has_cto = (tp.flags & 0x000800) != 0;
                    tp.per_sample = (has_dur ? 4u : 0u) + (has_size ? 4u : 0u) + (has_flags ? 4u : 0u) +
                                    (has_cto ? 4u : 0u);
                    tp.fixed = 4u + (has_off ? 4u : 0u) + (has_first_flags ? 4u : 0u);
                    if (!s.need(static_cast<size_t>(tp.fixed))) { abort_pending(); return -1; }
                    tp.count = s.u32();
                    if (!s.ok || tp.count > kMaxAuEntries) { abort_pending(); return -1; }
                    if (tp.count == 0) {
                        if (!pf.dur_is_empty || s.pos != s.n) { abort_pending(); return -1; }
                        pf.trun_pre.push_back(tp);
                        ++trun_ord;
                        continue;
                    }
                    const uint64_t need_bytes =
                        (tp.fixed - 4u) + static_cast<uint64_t>(tp.count) * tp.per_sample;
                    if (need_bytes > s.n - s.pos) { abort_pending(); return -1; }
                    if (s.pos + need_bytes != s.n) { abort_pending(); return -1; }
                    if (has_off) {
                        const uint32_t raw = s.u32();
                        if (!s.ok) { abort_pending(); return -1; }
                        tp.data_offset = static_cast<int64_t>(static_cast<int32_t>(raw));
                    }
                    if (has_first_flags) {
                        s.u32();
                        if (!s.ok) { abort_pending(); return -1; }
                    }
                    pf.pre_total += tp.count;
                    if (pf.pre_total > static_cast<uint64_t>(kMaxAuEntries)) {
                        abort_pending();
                        return -2;
                    }
                    pf.trun_pre.push_back(tp);
                    ++trun_ord;
                }
                if (ti2.bad || pf.trun_pre.size() != pf.trun_box_count) {
                    abort_pending();
                    return -1;
                }
                pf.trun_ready = true;
                pf.need_first_mdat = false;
                if (!pf.base_present) {
                    for (const auto& tp : pf.trun_pre) {
                        if (tp.count > 0) {
                            pf.need_first_mdat = (tp.flags & 0x000001u) == 0;
                            break;
                        }
                    }
                }
                if (pf.need_first_mdat) {
                    pf.implicit_scan = moof_off + pf.moof_box.size;
                    pf.implicit_scanned = 0;
                } else {
                    pf.first_mdat_payload = -1;
                    pf.have_first_mdat = true;
                }
                pf.phase = 1;
                need = Need{};
                if (work_ops >= call_limit()) return yield_pending();
            }
        }

        // ---- phase 1: persistent budget reservations + bounded implicit first-mdat search ----
        if (pf.phase == 1) {
            if (!pf.samples_reserved) {
                const int64_t budget = index_budget_bytes();
                const uint64_t max_budget_samples =
                    static_cast<uint64_t>(budget / static_cast<int64_t>(sizeof(PackedAu)));
                if (pf.pre_total > max_budget_samples) {
                    fail(ReadResult::Unsupported, "fragment sample index budget");
                    abort_pending();
                    return -2;
                }
                const int64_t want_samples = static_cast<int64_t>(pf.pre_total * sizeof(PackedAu));
                ReadResult br = ensure_pending_bytes(pf.charged_samples_bytes, want_samples, -1);
                if (br == ReadResult::Yield) return yield_pending();
                if (br != ReadResult::Ready) { fail(ReadResult::Unsupported, "fragment sample index budget"); abort_pending(); return -2; }
                pf.samples.reserve(static_cast<size_t>(pf.pre_total));
                trun_reserve_bytes_last = static_cast<int64_t>(pf.samples.capacity() * sizeof(PackedAu));
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
                g_test_trun_reserve.store(trun_reserve_bytes_last, std::memory_order_relaxed);
#endif
                if (!sync_pending_charge(pf.charged_samples_bytes, trun_reserve_bytes_last)) {
                    fail(ReadResult::Unsupported, "fragment sample index budget");
                    abort_pending();
                    return -2;
                }
                pf.samples_reserved = true;
            }
            if (!pf.run_reserved) {
                const int64_t want_run = static_cast<int64_t>(pf.trun_pre.size() * sizeof(RunExtent));
                ReadResult br = ensure_pending_bytes(pf.charged_run_bytes, want_run, -1);
                if (br == ReadResult::Yield) return yield_pending();
                if (br != ReadResult::Ready) { fail(ReadResult::Unsupported, "fragment sample index budget"); abort_pending(); return -2; }
                pf.run_extents.reserve(pf.trun_pre.size());
                if (!sync_pending_charge(pf.charged_run_bytes,
                                         static_cast<int64_t>(pf.run_extents.capacity() * sizeof(RunExtent)))) {
                    fail(ReadResult::Unsupported, "fragment sample index budget");
                    abort_pending();
                    return -2;
                }
                pf.run_reserved = true;
            }
            if (pf.need_first_mdat && !pf.have_first_mdat) {
                for (;;) {
                    if (work_ops >= call_limit()) return yield_pending();
                    if (pf.implicit_scanned >= kMaxBoxes) { abort_pending(); return -1; }
                    work_tick();
                    if (pf.implicit_scan >= L) { abort_pending(); return -1; }
                    Box nb;
                    int nh = read_box_header(store, pf.implicit_scan, nb, need);
                    if (nh == 0) {
                        if (need.valid()) near_pin_for_need(L, pf.implicit_scan, need);
                        return 0;
                    }
                    if (nh == 2 || nh != 1) { abort_pending(); return -1; }
                    ++pf.implicit_scanned;
                    if (nb.type == FCC_mdat) {
                        pf.first_mdat_payload = nb.off + nb.hdr;
                        pf.have_first_mdat = true;
                        break;
                    }
                    if (nb.type != FCC_free && nb.type != FCC_skip) { abort_pending(); return -1; }
                    if (nb.off + nb.size <= nb.off) { abort_pending(); return -1; }
                    pf.implicit_scan = nb.off + nb.size;
                    if (nb.to_eof) { abort_pending(); return -1; }
                }
            }
            pf.build_next_data_pos = pf.base_present
                                         ? pf.base_off
                                         : (pf.have_first_mdat || !pf.need_first_mdat
                                                ? (pf.first_mdat_payload >= 0 ? pf.first_mdat_payload
                                                                              : (pf.moof_off + pf.moof_box.size))
                                                : (pf.moof_off + pf.moof_box.size));
            // fall through to sample build
            pf.phase = 2;
        }

        // ---- phase 2: resumable sample expansion + overlap validation ----
        if (pf.phase == 2) {
            const int64_t base_for_offsets = pf.base_present ? pf.base_off : pf.moof_off;
            if (!pf.build_started) {
                pf.build_started = true;
                pf.build_trun_i = 0;
                pf.build_sample_i = 0;
                pf.build_run_pos = 0;
                pf.build_run_start = 0;
                pf.build_dts = pf.base_dts;
                pf.build_total_out = 0;
                pf.max_sample_end = 0;
                pf.after_pos = pf.moof_off + pf.moof_box.size;
            }
            const int64_t max_ticks = max_duration_ticks(timescale);
            while (pf.build_trun_i < pf.trun_pre.size()) {
                const auto& tp = pf.trun_pre[pf.build_trun_i];
                if (tp.count == 0) {
                    ++pf.build_trun_i;
                    pf.build_sample_i = 0;
                    continue;
                }
                const bool has_off = (tp.flags & 0x000001) != 0;
                const bool has_first_flags = (tp.flags & 0x000004) != 0;
                const bool has_dur = (tp.flags & 0x000100) != 0;
                const bool has_size = (tp.flags & 0x000200) != 0;
                const bool has_flags = (tp.flags & 0x000400) != 0;
                const bool has_cto = (tp.flags & 0x000800) != 0;
                if (pf.build_sample_i == 0) {
                    int64_t run_pos = 0;
                    if (tp.data_offset != 0 || has_off) {
                        if (add_overflow(base_for_offsets, tp.data_offset, &run_pos)) { abort_pending(); return -1; }
                    } else {
                        run_pos = pf.build_next_data_pos;
                    }
                    if (run_pos < 0 || run_pos > L) { abort_pending(); return -1; }
                    pf.build_run_pos = run_pos;
                    pf.build_run_start = run_pos;
                }
                while (pf.build_sample_i < tp.count) {
                    if (work_ops >= call_limit()) return yield_pending();
                    const size_t header_fixed = 8 + (has_off ? 4u : 0u) + (has_first_flags ? 4u : 0u);
                    const size_t sample_off = header_fixed +
                                              static_cast<size_t>(pf.build_sample_i) * static_cast<size_t>(tp.per_sample);
                    if (sample_off > tp.n) { abort_pending(); return -1; }
                    Slice s{pf.moof_bytes.data() + tp.off, tp.n, sample_off, true};
                    uint32_t sdur = pf.def_dur;
                    uint32_t ssize = pf.def_size;
                    if (has_dur) {
                        sdur = s.u32();
                        if (!s.ok) { abort_pending(); return -1; }
                    }
                    if (has_size) {
                        ssize = s.u32();
                        if (!s.ok) { abort_pending(); return -1; }
                    }
                    if (has_flags) {
                        s.u32();
                        if (!s.ok) { abort_pending(); return -1; }
                    }
                    if (has_cto) {
                        const uint32_t raw = s.u32();
                        if (!s.ok) { abort_pending(); return -1; }
                        const int64_t cto = tp.ver == 1 ? static_cast<int64_t>(static_cast<int32_t>(raw))
                                                         : static_cast<int64_t>(raw);
                        if (cto != 0) { abort_pending(); return -2; }
                    }
                    if (sdur == 0 || ssize == 0 || ssize > kMaxAuBytes) { abort_pending(); return -1; }
                    if (pf.build_dts < 0 || static_cast<int64_t>(sdur) > max_ticks ||
                        pf.build_dts > max_ticks - static_cast<int64_t>(sdur)) {
                        abort_pending();
                        return -2;
                    }
                    int64_t off = pf.build_run_pos;
                    int64_t end = 0;
                    if (add_overflow(off, static_cast<int64_t>(ssize), &end)) { abort_pending(); return -1; }
                    if (off < 0 || end > L) { abort_pending(); return -1; }
                    pf.samples.push_back({off, pf.build_dts, sdur, ssize});
                    pf.build_run_pos = end;
                    pf.build_dts += static_cast<int64_t>(sdur);
                    ++pf.build_sample_i;
                    if (++pf.build_total_out > kMaxAuEntries) { abort_pending(); return -2; }
                    work_tick();
                }
                pf.run_extents.push_back({pf.build_run_start, pf.build_run_pos});
                pf.build_next_data_pos = pf.build_run_pos;
                ++pf.build_trun_i;
                pf.build_sample_i = 0;
            }
            if (pf.samples.empty() && !pf.dur_is_empty) { abort_pending(); return -1; }
            if (pf.samples.size() > static_cast<size_t>(kMaxAuEntries)) { abort_pending(); return -2; }
            if (pf.run_extents.size() > 1) {
                size_t run_log = 0;
                {
                    size_t t = pf.run_extents.size();
                    while (t != 0) {
                        ++run_log;
                        t >>= 1;
                    }
                    if (run_log == 0) run_log = 1;
                }
                const uint64_t add = static_cast<uint64_t>(pf.run_extents.size()) * run_log;
                if (work_ops > 0 && work_over(add)) return yield_pending();
                work_add(add);
                std::sort(pf.run_extents.begin(), pf.run_extents.end(),
                          [](const PendingFragmentParse::RunExtent& a, const PendingFragmentParse::RunExtent& b) {
                              return a.a < b.a;
                          });
                for (size_t i = 1; i < pf.run_extents.size(); ++i) {
                    if (pf.run_extents[i].a < pf.run_extents[i - 1].b) { abort_pending(); return -1; }
                }
            }
            for (const auto& re : pf.run_extents) {
                if (re.b > pf.max_sample_end) pf.max_sample_end = re.b;
            }
            pf.scan = pf.moof_off + pf.moof_box.size;
            pf.after_pos = pf.scan;
            pf.scanned_boxes = 0;
            std::vector<uint8_t>().swap(pf.moof_bytes);
            pf.phase = 3;
        }

        // ---- phase 3: resumable following-box header discovery to the declared sample extent ----
        if (pf.phase == 3) {
            if (!pf.samples.empty() && !pf.scan_done) {
                while (pf.scan < pf.max_sample_end) {
                    if (work_ops >= call_limit()) return yield_pending();
                    if (pf.scanned_boxes >= kMaxBoxes) { abort_pending(); return -1; }
                    work_tick();
                    Box nb;
                    int nh = read_box_header(store, pf.scan, nb, need);
                    if (nh == 0) {
                        if (need.valid()) near_pin_for_need(L, pf.scan, need);
                        return 0;
                    }
                    if (nh == 2 || nh != 1) { abort_pending(); return -1; }
                    if (nb.type != FCC_mdat && nb.type != FCC_free && nb.type != FCC_skip) {
                        abort_pending();
                        return -1;
                    }
                    if (nb.off + nb.size <= nb.off) { abort_pending(); return -1; }
                    if (pf.local_mdats.size() >= static_cast<size_t>(kMaxBoxes) ||
                        pf.following_box_offsets.size() >= static_cast<size_t>(kMaxBoxes)) {
                        abort_pending();
                        return -1;
                    }
                    if (nb.type == FCC_mdat && pf.local_mdats.size() + 1 > pf.local_mdats.capacity()) {
                        size_t nc = pf.local_mdats.capacity() ? pf.local_mdats.capacity() * 2 : 1;
                        if (nc < pf.local_mdats.size() + 1) nc = pf.local_mdats.size() + 1;
                        if (nc > static_cast<size_t>(kMaxBoxes)) nc = static_cast<size_t>(kMaxBoxes);
                        if (nc < pf.local_mdats.size() + 1) { abort_pending(); return -1; }
                        ReadResult br = ensure_pending_bytes(
                            pf.charged_mdat_bytes,
                            static_cast<int64_t>(nc * sizeof(PendingFragmentParse::MdatRange)), -1);
                        if (br == ReadResult::Yield) return yield_pending();
                        if (br != ReadResult::Ready) { fail(ReadResult::Unsupported, "fragment sample index budget"); abort_pending(); return -2; }
                        pf.local_mdats.reserve(nc);
                        if (!sync_pending_charge(
                                pf.charged_mdat_bytes,
                                static_cast<int64_t>(pf.local_mdats.capacity() *
                                                     sizeof(PendingFragmentParse::MdatRange)))) {
                            abort_pending();
                            return -2;
                        }
                    }
                    if (pf.following_box_offsets.size() + 1 > pf.following_box_offsets.capacity()) {
                        size_t nc = pf.following_box_offsets.capacity() ? pf.following_box_offsets.capacity() * 2 : 1;
                        if (nc < pf.following_box_offsets.size() + 1) nc = pf.following_box_offsets.size() + 1;
                        if (nc > static_cast<size_t>(kMaxBoxes)) nc = static_cast<size_t>(kMaxBoxes);
                        if (nc < pf.following_box_offsets.size() + 1) { abort_pending(); return -1; }
                        ReadResult br = ensure_pending_bytes(
                            pf.charged_follow_bytes, static_cast<int64_t>(nc * sizeof(int64_t)), -1);
                        if (br == ReadResult::Yield) return yield_pending();
                        if (br != ReadResult::Ready) { fail(ReadResult::Unsupported, "fragment sample index budget"); abort_pending(); return -2; }
                        pf.following_box_offsets.reserve(nc);
                        if (!sync_pending_charge(
                                pf.charged_follow_bytes,
                                static_cast<int64_t>(pf.following_box_offsets.capacity() * sizeof(int64_t)))) {
                            abort_pending();
                            return -2;
                        }
                    }
                    ++pf.scanned_boxes;
                    if (nb.type == FCC_mdat) pf.local_mdats.push_back({nb.off + nb.hdr, nb.off + nb.size});
                    pf.following_box_offsets.push_back(nb.off);
                    pf.scan = nb.off + nb.size;
                    pf.after_pos = pf.scan;
                    if (nb.to_eof) break;
                }
                if (pf.scan < pf.max_sample_end) { abort_pending(); return -1; }
            }
            pf.scan_done = true;
            pf.phase = 4;
        }

        // ---- phase 4: resumable mdat extent validation ----
        if (pf.phase == 4) {
            if (!pf.samples.empty()) {
                size_t mdat_log = 0;
                {
                    size_t t = pf.local_mdats.size();
                    while (t != 0) {
                        ++mdat_log;
                        t >>= 1;
                    }
                    if (mdat_log == 0) mdat_log = 1;
                }
                while (pf.mdat_validate_i < pf.run_extents.size()) {
                    if (work_ops > 0 && work_over(static_cast<uint64_t>(mdat_log))) return yield_pending();
                    work_add(static_cast<uint64_t>(mdat_log));
                    const auto& re = pf.run_extents[pf.mdat_validate_i];
                    auto it = std::upper_bound(
                        pf.local_mdats.begin(), pf.local_mdats.end(), re.a,
                        [](int64_t v, const PendingFragmentParse::MdatRange& m) { return v < m.a; });
                    if (it == pf.local_mdats.begin()) { abort_pending(); return -1; }
                    --it;
                    if (re.a < it->a || re.b > it->b) { abort_pending(); return -1; }
                    ++pf.mdat_validate_i;
                }
            }
            pf.phase = 5;
        }

        // ---- phase 5: grid validation, box quota, slot construction ----
        if (pf.phase == 5) {
            if (!pf.grid_done) {
                pf.grid_info = 0;
                if (pf.check_grid && !pf.samples.empty()) {
                    int64_t au = -1;
                    GridMatch gm = GridMatch::Ambiguous;
                    if (pf.base_dts == 0) {
                        au = 0;
                        gm = GridMatch::Unique;
                    } else {
                        gm = lc_grid_index_from_tick(pf.base_dts, sample_rate, timescale, &au);
                    }
                    if (gm == GridMatch::Unique) {
                        if (work_ops > 0 && work_over(pf.samples.size() + 16)) return yield_pending();
                        ReadResult vr = check_sample_grid(pf.samples, au, "AAC sample grid mismatch");
                        if (vr != ReadResult::Ready) { abort_pending(); return -1; }
                        pf.grid_info = kGridValidBit | (static_cast<uint32_t>(au) & kGridIndexMask);
                    } else if (gm == GridMatch::None) {
                        fail(ReadResult::Invalid, "AAC timestamp outside LC grid");
                        abort_pending();
                        return -1;
                    }
                }
                pf.grid_done = true;
            }
            pf.completed = FragSlot{};
            pf.completed.grid_info = pf.grid_info;
            pf.completed.moof_offset = pf.moof_off;
            pf.completed.byte_size = pf.after_pos - pf.moof_off;
            pf.completed.dts_begin = pf.base_dts;
            pf.completed.dts_end = pf.build_dts;
            pf.completed.sample_count = pf.samples.size();
            pf.completed.samples_loaded = true;
            pf.completed.samples = std::move(pf.samples);
            pf.charged_samples_bytes = samples_bytes(pf.completed.samples);
            pf.completed_ready = true;
            pf.phase = 6;
            need = Need{};
            if (out_slot) *out_slot = &pf.completed;
            return 1;
        }
        abort_pending();
        return -1;
    }

    ReadResult commit_pending_boxes() {
        PendingFragmentParse& pf = pending_frag;
        if (!pf.active || !pf.completed_ready) return ReadResult::Invalid;
        if (!pf.charge_new_boxes || pf.boxes_committed) return ReadResult::Ready;
        if (!pf.box_moof_done) {
            if (!can_work(1)) return ReadResult::Yield;
            work_tick();
            ReadResult br = pf.sequential_boxes ? count_top_seq(pf.moof_off) : count_top_box(pf.moof_off);
            if (br != ReadResult::Ready) return br;
            pf.box_moof_done = true;
        }
        while (pf.box_commit_i < pf.following_box_offsets.size()) {
            if (!can_work(1)) return ReadResult::Yield;
            work_tick();
            const int64_t off = pf.following_box_offsets[pf.box_commit_i];
            ReadResult br = pf.sequential_boxes ? count_top_seq(off) : count_top_box(off);
            if (br != ReadResult::Ready) return br;
            ++pf.box_commit_i;
        }
        if (pf.local_boxes > kMaxBoxes || boxes_seen > kMaxBoxes - pf.local_boxes) {
            return fail(ReadResult::Invalid, "box cap");
        }
        boxes_seen += pf.local_boxes;
        boxes_charged_count = boxes_seen;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        g_test_box_count.store(boxes_seen, std::memory_order_relaxed);
#endif
        pf.boxes_committed = true;
        return ReadResult::Ready;
    }

    ReadResult make_room_for(int64_t bytes, size_t keep_idx) {
        const int64_t budget = index_budget_bytes();
        if (bytes < 0 || bytes > budget) return ReadResult::Unsupported;
        const int64_t keep_moof = keep_idx < frags.size() ? frags[keep_idx].moof_offset : -1;
        return evict_to_target(budget - bytes, keep_moof);
    }

    ReadResult insert_pending_slot(size_t* inserted_idx) {
        PendingFragmentParse& pf = pending_frag;
        if (!pf.active || !pf.completed_ready || pf.completed.samples_loaded != true) {
            return fail(ReadResult::Invalid, "fragment pending insert");
        }
        FragSlot& slot = pf.completed;
        if (slot.sample_count > static_cast<uint64_t>(kMaxAuEntries) ||
            frag_sample_total > kMaxAuEntries - static_cast<int64_t>(slot.sample_count)) {
            clear_pending_frag();
            return fail(ReadResult::Unsupported, "AU cap");
        }
        {
            const size_t existing = find_slot_by_offset(slot.moof_offset);
            if (existing < frags.size()) {
                if (frags[existing].dts_begin != slot.dts_begin || frags[existing].dts_end != slot.dts_end ||
                    frags[existing].sample_count != slot.sample_count ||
                    frags[existing].byte_size != slot.byte_size) {
                    clear_pending_frag();
                    return fail(ReadResult::Invalid, "conflicting fragment evidence");
                }
                if (!slot_grid_valid(frags[existing]) && slot_grid_valid(slot)) {
                    frags[existing].grid_info = slot.grid_info;
                }
                if (inserted_idx) *inserted_idx = existing;
                clear_pending_frag();
                return ReadResult::Ready;
            }
        }
        const int64_t ins_dts = slot.dts_begin;
        const int64_t ins_moof = slot.moof_offset;
        const size_t pos = static_cast<size_t>(
            std::lower_bound(frags.begin(), frags.end(), std::pair<int64_t, int64_t>{ins_dts, ins_moof},
                             [](const FragSlot& fs, const std::pair<int64_t, int64_t>& key) {
                                 if (fs.dts_begin != key.first) return fs.dts_begin < key.first;
                                 return fs.moof_offset < key.second;
                             }) -
            frags.begin());
        if (pos > 0 && frags[pos - 1].sample_count > 0 && slot.sample_count > 0 &&
            frags[pos - 1].dts_end > slot.dts_begin) {
            clear_pending_frag();
            return fail(ReadResult::Invalid, "fragment timeline overlap");
        }
        if (pos < frags.size() && frags[pos].sample_count > 0 && slot.sample_count > 0 &&
            slot.dts_end > frags[pos].dts_begin) {
            clear_pending_frag();
            return fail(ReadResult::Invalid, "fragment timeline overlap");
        }
        const size_t old_cap = frags.capacity();
        size_t new_cap = old_cap;
        if (frags.size() + 1 > old_cap) new_cap = std::max<size_t>(frags.size() + 1, old_cap ? old_cap * 2 : 1);
        const int64_t delta_slot = static_cast<int64_t>((new_cap - old_cap) * sizeof(FragSlot));
        if (delta_slot < 0) {
            clear_pending_frag();
            return fail(ReadResult::Unsupported, "index budget");
        }
        ReadResult mr = make_room_for(delta_slot, SIZE_MAX);
        if (mr == ReadResult::Unsupported) {
            clear_pending_frag();
            return fail(ReadResult::Unsupported, "index budget");
        }
        if (mr != ReadResult::Ready) return mr;
        ReadResult br = commit_pending_boxes();
        if (br != ReadResult::Ready) {
            if (br == ReadResult::Yield) return br;
            clear_pending_frag();
            return br == ReadResult::Invalid ? br : fail(ReadResult::Unsupported, "box cap");
        }
        mr = make_room_for(delta_slot, SIZE_MAX);
        if (mr == ReadResult::Unsupported) {
            clear_pending_frag();
            return fail(ReadResult::Unsupported, "index budget");
        }
        if (mr != ReadResult::Ready) return mr;
        if (new_cap > old_cap) frags.reserve(new_cap);
        const int64_t actual_delta = static_cast<int64_t>((frags.capacity() - old_cap) * sizeof(FragSlot));
        if (retained_index_bytes + actual_delta > index_budget_bytes()) {
            clear_pending_frag();
            return fail(ReadResult::Unsupported, "index budget");
        }
        pf.charged_samples_bytes = 0;  // sample charge transfers to the inserted slot
        frags.insert(frags.begin() + static_cast<ptrdiff_t>(pos), std::move(pf.completed));
        if (frags_sorted_by_offset) {
            if ((pos > 0 && frags[pos - 1].moof_offset >= frags[pos].moof_offset) ||
                (pos + 1 < frags.size() && frags[pos].moof_offset >= frags[pos + 1].moof_offset)) {
                frags_sorted_by_offset = false;
            }
        }
        retained_index_bytes += actual_delta;
        FragSlot& ns = frags[pos];
        frag_sample_total += static_cast<int64_t>(ns.sample_count);
        ns.last_use = ++lru_clock;
        if (inserted_idx) *inserted_idx = pos;
        ++frags_epoch;
        // Release remaining pending metadata charges; the sample charge is now owned by the slot above.
        clear_pending_frag();
        return ReadResult::Ready;
    }

    ReadResult check_sample_grid(const std::vector<PackedAu>& samples, int64_t first_au, const char* msg) {
        if (samples.empty()) return ReadResult::Ready;
        if (first_au < 0 || static_cast<uint64_t>(first_au) + samples.size() > static_cast<uint64_t>(kMaxAuEntries)) {
            return fail(ReadResult::Invalid, msg);
        }
        work_add(samples.size());
        for (size_t i = 0; i < samples.size(); ++i) {
            int64_t t0 = 0, t1 = 0;
            if (!lc_grid_tick_for_au(first_au + static_cast<int64_t>(i), sample_rate, timescale, &t0) ||
                !lc_grid_tick_for_au(first_au + static_cast<int64_t>(i) + 1, sample_rate, timescale, &t1)) {
                return fail(ReadResult::Invalid, msg);
            }
            const PackedAu& p = samples[i];
            if (!grid_tick_close(p.dts, t0) ||
                !grid_tick_close(p.dts + static_cast<int64_t>(p.duration), t1)) {
                return fail(ReadResult::Invalid, msg);
            }
        }
        return ReadResult::Ready;
    }

    ReadResult assign_slot_grid(const ByteStore& store, size_t idx, int64_t proposed_au, Need& need,
                                bool have_proposed) {
        FragSlot& slot = frags[idx];
        if (slot.sample_count == 0) return ReadResult::Ready;
        if (slot_grid_valid(slot)) {
            if (have_proposed && slot_grid_au(slot) != proposed_au) {
                return fail(ReadResult::Invalid, "conflicting AAC grid evidence");
            }
            if (!slot.samples_loaded) {
                ReadResult lr = load_slot_samples(store, idx, need);
                if (lr != ReadResult::Ready) return lr;
            }
            // Grid was already validated when parsed/loaded; do not re-scan every sample (M2).
            return ReadResult::Ready;
        }
        if (!slot.samples_loaded) {
            ReadResult lr = load_slot_samples(store, idx, need);
            if (lr != ReadResult::Ready) return lr;
        }
        int64_t au = -1;
        if (have_proposed) {
            au = proposed_au;
        } else if (slot.dts_begin == 0) {
            au = 0;
        } else {
            GridMatch gm = lc_grid_index_from_tick(slot.dts_begin, sample_rate, timescale, &au);
            if (gm == GridMatch::None) return fail(ReadResult::Invalid, "AAC timestamp outside grid");
            if (gm == GridMatch::Ambiguous) return ReadResult::NeedBytes;  // caller must walk the chain
        }
        if (work_ops > 0 && work_over(slot.samples.size() + 16)) return yield_now();
        ReadResult vr = check_sample_grid(slot.samples, au, "AAC sample grid mismatch");
        if (vr != ReadResult::Ready) return vr;
        set_slot_grid(slot, au);
        return ReadResult::Ready;
    }

    ReadResult load_slot_samples(const ByteStore& store, size_t idx, Need& need) {
        if (idx >= frags.size()) return ReadResult::End;
        const int64_t target_moof = frags[idx].moof_offset;
        if (frags[idx].samples_loaded) {
            frags[idx].last_use = ++lru_clock;
            return ReadResult::Ready;
        }
        const int64_t reload_dts = frags[idx].dts_begin;
        FragSlot* parsed = nullptr;
        // A fragment that omits tfdt relies on its contiguous predecessor; its stored dts_begin is that
        // proven continuation, so evicted sample-detail reloads must pass it as the expected base (H-D).
        int r = parse_fragment_at(store, target_moof, reload_dts, true, &parsed, need, false, false, false);
        if (r == 0) return ReadResult::NeedBytes;
        if (r == -1) return fail(ReadResult::Invalid, "fragment structure");
        if (r == -2) return fail(ReadResult::Unsupported, "unsupported fragment");
        if (r == -3) return fail(ReadResult::Invalid, "fragment tfdt missing");
        if (r == -4) return yield_now();
        idx = find_slot_by_offset(target_moof);
        if (idx >= frags.size()) {
            clear_pending_frag();
            return fail(ReadResult::Invalid, "fragment slot missing");
        }
        FragSlot& slot = frags[idx];
        if (!pending_frag.active || !pending_frag.completed_ready || parsed != &pending_frag.completed) {
            clear_pending_frag();
            return fail(ReadResult::Invalid, "fragment reload state");
        }
        if (parsed->dts_begin != slot.dts_begin || parsed->dts_end != slot.dts_end ||
            parsed->sample_count != slot.sample_count || parsed->byte_size != slot.byte_size) {
            clear_pending_frag();
            return fail(ReadResult::Invalid, "fragment changed on reload");
        }
        if (slot_grid_valid(slot)) {
            if (work_ops > 0 && work_over(parsed->samples.size() + 16)) return yield_now();
            ReadResult vr = check_sample_grid(parsed->samples, slot_grid_au(slot), "AAC sample grid mismatch");
            if (vr != ReadResult::Ready) {
                clear_pending_frag();
                return vr;
            }
            parsed->grid_info = slot.grid_info;
        }
        // Pending sample capacity was already reserved and charged against the shared budget; transfer
        // ownership to the slot without charging a second time.
        slot.samples = std::move(pending_frag.completed.samples);
        pending_frag.charged_samples_bytes = 0;
        slot.samples_loaded = true;
        slot.last_use = ++lru_clock;
        ++frags_epoch;
        clear_pending_frag();
        return ReadResult::Ready;
    }

    // Top-level linear box walk: skips metadata/residual boxes until the next moof. Returns 1 moof found,
    // 0 need bytes, 2 eof, -1 invalid/box-cap. Top-level boxes are charged once per logical extent.
    int find_next_moof_box(const ByteStore& store, int64_t& pos, int64_t* moof_off, Need& need) {
        const int64_t L = store.length();
        while (pos < L) {
            if (work_ops >= call_limit()) return -3;  // CPU-only continuation; caller saves pos
            Box b;
            int bh = read_box_header(store, pos, b, need);
            if (bh == 0) {
                if (need.valid()) set_pin(pos, std::min<int64_t>(L, std::max<int64_t>(pos + 16, need.to)));
                return 0;
            }
            if (bh == 2) return 2;
            if (bh != 1) return -1;
            work_tick();
            ReadResult bc = count_top_seq(b.off);
            if (bc == ReadResult::Yield) return -3;
            if (bc != ReadResult::Ready) {
                fail(ReadResult::Invalid, "box cap");
                return -1;
            }
            if (b.type == FCC_moof) {
                *moof_off = b.off;
                return 1;
            }
            if (b.off + b.size <= b.off) return -1;
            pos = b.off + b.size;
            if (b.to_eof) return 2;
        }
        return 2;
    }

    // Authoritative file-order step: applies the first-fragment/continuity/grid rules once per slot and
    // advances the resumable linear scan cursor only after success (R1-R3, R9-R10).
    ReadResult linear_apply_slot(const ByteStore& store, size_t idx, Need& need) {
        FragSlot& fs = frags[idx];
        if (fs.sample_count == 0) {
            linear_scan_pos = fs.moof_offset + fs.byte_size;
            return ReadResult::Ready;
        }
        if (linear_have_expected && first_nonempty_proven && fs.moof_offset == first_nonempty_moof &&
            fs.sample_count > 0 && fs.dts_end == linear_expected_end) {
            // This first nonempty slot was already proven by a hint/prefix walk; reuse it instead of
            // applying the "next fragment after expected end" continuity check to it.
            if (!slot_grid_valid(fs)) {
                ReadResult ar = assign_slot_grid(store, idx, first_grid_au, need, true);
                if (ar != ReadResult::Ready) return ar;
            }
            linear_scan_pos = fs.moof_offset + fs.byte_size;
            return ReadResult::Ready;
        }
        if (!linear_have_expected) {
            if (fs.dts_begin != 0) {
                if (!(have_edit_trim && trim_origin_ticks >= fs.dts_begin)) {
                    return fail(ReadResult::Invalid, "nonzero first fragment tfdt without matching edit");
                }
            }
            int64_t au = -1;
            if (slot_grid_valid(fs)) {
                au = slot_grid_au(fs);
            } else if (fs.dts_begin == 0) {
                au = 0;
            } else {
                GridMatch gm = lc_grid_index_from_tick(fs.dts_begin, sample_rate, timescale, &au);
                if (gm == GridMatch::None) return fail(ReadResult::Invalid, "AAC timestamp outside LC grid");
                if (gm == GridMatch::Ambiguous) return fail(ReadResult::Unsupported, "ambiguous AAC grid base");
            }
            ReadResult ar = assign_slot_grid(store, idx, au, need, true);
            if (ar != ReadResult::Ready) return ar;
            first_nonempty_moof = fs.moof_offset;
            first_nonempty_proven = true;
            first_grid_au = au;
            note_first_recorded(fs.dts_begin, au);
            linear_next_au = au + static_cast<int64_t>(fs.sample_count);
            linear_expected_end = fs.dts_end;
            linear_have_expected = true;
        } else {
            if (fs.dts_begin != linear_expected_end) return fail(ReadResult::Invalid, "fragment timeline gap");
            const int64_t au = linear_next_au;
            ReadResult ar = assign_slot_grid(store, idx, au, need, true);
            if (ar != ReadResult::Ready) return ar;
            linear_next_au = au + static_cast<int64_t>(fs.sample_count);
            linear_expected_end = fs.dts_end;
        }
        linear_scan_pos = fs.moof_offset + fs.byte_size;
        return ReadResult::Ready;
    }

    // Resumable linear discovery from fragments_area_start. Returns Ready with new slot, End at EOF, or
    // NeedBytes/Invalid/Unsupported. Persists linear_scan_pos across sparse fills and proves the first
    // non-empty fragment once (R3).
    ReadResult linear_discover_next(const ByteStore& store, Need& need, size_t* slot_idx) {
        if (!linear_scan_started) {
            linear_scan_started = true;
            linear_scan_pos = fragments_area_start;
            linear_expected_end = 0;
            linear_have_expected = false;
            linear_next_au = 0;
        }
        if (linear_scan_done) {
            frag_eof = true;
            return ReadResult::End;
        }
        const int64_t L = store.length();
        while (linear_scan_pos < L) {
            if (work_ops >= call_limit()) return yield_now();
            Box b;
            int bh = read_box_header(store, linear_scan_pos, b, need);
            if (bh == 0) {
                if (need.valid()) {
                    set_pin(linear_scan_pos, std::min<int64_t>(L, std::max<int64_t>(linear_scan_pos + 16, need.to)));
                }
                return ReadResult::NeedBytes;
            }
            if (bh == 2) break;
            if (bh != 1) return fail(ReadResult::Invalid, "top level box");
            ReadResult bc = count_top_seq(b.off);
            if (bc == ReadResult::Yield) return yield_now();
            if (bc != ReadResult::Ready) return fail(ReadResult::Invalid, "box cap");
            if (!can_work(1)) return yield_now();
            work_tick();
            if (b.type == FCC_moof) {
                size_t existing = find_slot_by_offset(b.off);
                if (existing < frags.size()) {
                    ReadResult ar = linear_apply_slot(store, existing, need);
                    if (ar != ReadResult::Ready) return ar;
                    if (slot_idx) *slot_idx = existing;
                    return ReadResult::Ready;
                }
                FragSlot* slotp = nullptr;
                int r = parse_fragment_at(store, b.off, linear_expected_end, linear_have_expected, &slotp, need,
                                          true, true, true);
                if (r == 0) return ReadResult::NeedBytes;
                if (r == -1) return failed ? fail_result : fail(ReadResult::Invalid, "fragment structure");
                if (r == -2) return fail(ReadResult::Unsupported, "unsupported fragment");
                if (r == -3) return fail(ReadResult::Invalid, "fragment tfdt missing");
                if (r == -4) return yield_now();
                size_t idx = 0;
                ReadResult ir = insert_pending_slot(&idx);
                if (ir != ReadResult::Ready) return ir;
                // Note: insert may reallocate frags; linear_apply_slot takes fresh idx.
                ReadResult ar = linear_apply_slot(store, idx, need);
                if (ar != ReadResult::Ready) return ar;
                if (slot_idx) *slot_idx = idx;
                return ReadResult::Ready;
            }
            if (b.off + b.size <= b.off) return fail(ReadResult::Invalid, "box overflow");
            linear_scan_pos = b.off + b.size;
            if (b.to_eof) break;
        }
        linear_scan_done = true;
        frag_eof = true;
        return ReadResult::End;
    }

    // Ensures the stable LC source-grid position of `idx` is proven before exposing its AUs. Timestamp
    // precision is used when unambiguous; otherwise an authoritative bounded header walk establishes the
    // AU count relative to the base (R9).
    ReadResult ensure_slot_grid(const ByteStore& store, size_t idx, Need& need) {
        if (idx >= frags.size()) return fail(ReadResult::Invalid, "slot out of range");
        FragSlot& fs = frags[idx];
        if (fs.sample_count == 0) return ReadResult::Ready;
        if (slot_grid_valid(fs)) {
            if (!fs.samples_loaded) {
                ReadResult lr = load_slot_samples(store, idx, need);
                if (lr != ReadResult::Ready) return lr;
            }
            return ReadResult::Ready;
        }
        if (!fs.samples_loaded) {
            ReadResult lr = load_slot_samples(store, idx, need);
            if (lr != ReadResult::Ready) return lr;
        }
        int64_t au = -1;
        GridMatch gm = GridMatch::Ambiguous;
        if (fs.dts_begin == 0) {
            au = 0;
            gm = GridMatch::Unique;
        } else {
            gm = lc_grid_index_from_tick(fs.dts_begin, sample_rate, timescale, &au);
        }
        if (gm == GridMatch::Unique) return assign_slot_grid(store, idx, au, need, true);
        if (gm == GridMatch::None) return fail(ReadResult::Invalid, "AAC timestamp outside LC grid");
        // Timestamp precision cannot prove the integral AU count: walk from the authoritative head.
        const int64_t target_off = fs.moof_offset;
        for (int iter = 0; iter < kMaxAuEntries + 16; ++iter) {
            size_t ti = find_slot_by_offset(target_off);
            if (ti < frags.size() && slot_grid_valid(frags[ti])) {
                if (!frags[ti].samples_loaded) {
                    ReadResult lr = load_slot_samples(store, ti, need);
                    if (lr != ReadResult::Ready) return lr;
                }
                return ReadResult::Ready;
            }
            size_t got = 0;
            ReadResult lr = linear_discover_next(store, need, &got);
            if (lr == ReadResult::NeedBytes || lr == ReadResult::Yield) return lr;
            if (lr == ReadResult::Invalid || lr == ReadResult::Unsupported) return lr;
            if (lr == ReadResult::End) break;
            if (!can_work(1)) return yield_now();
            work_tick();
        }
        size_t ti = find_slot_by_offset(target_off);
        if (ti < frags.size() && slot_grid_valid(frags[ti])) {
            if (!frags[ti].samples_loaded) {
                ReadResult lr = load_slot_samples(store, ti, need);
                if (lr != ReadResult::Ready) return lr;
            }
            return ReadResult::Ready;
        }
        return fail(ReadResult::Invalid, "AAC grid not provable");
    }

    enum class PrefixOutcome { Ok, NeedBytes, Invalid, Yield };
    struct FailSnapshot {
        bool failed = false;
        ReadResult fail_result = ReadResult::Invalid;
        std::string error;
    };
    FailSnapshot save_fail() const { return FailSnapshot{failed, fail_result, error}; }
    void restore_fail(const FailSnapshot& s) {
        failed = s.failed;
        fail_result = s.fail_result;
        error = s.error;
    }

    // H1: resumable physical top-level boundary proof. Walks top-level box headers from
    // fragments_area_start to `target` (skipping box payloads without requesting them), charging boxes
    // and work. Until the first nonempty fragment is proven, every physical moof on the way is parsed and
    // validated with the first-fragment rules; the first nonempty slot is inserted so later walks reuse it.
    PrefixOutcome verify_physical_prefix(const ByteStore& store, int64_t target, Need& need) {
        if (target < fragments_area_start) return PrefixOutcome::Invalid;
        const int64_t L = store.length();
        if (!prefix_started) {
            prefix_started = true;
            prefix_scan_pos = fragments_area_start;
        }
        bool forward = (target >= prefix_scan_pos);
        int64_t pos = forward ? prefix_scan_pos : fragments_area_start;
        if (pos < fragments_area_start) pos = fragments_area_start;
        size_t guard = 0;
        while (pos < target) {
            if (++guard > static_cast<size_t>(kMaxBoxes)) return PrefixOutcome::Invalid;
            if (work_ops >= call_limit()) {
                prefix_scan_pos = pos;
                return PrefixOutcome::Yield;
            }
            Box b;
            int bh = read_box_header(store, pos, b, need);
            if (bh == 0) {
                if (need.valid()) set_pin(pos, std::min<int64_t>(L, std::max<int64_t>(pos + 16, need.to)));
                prefix_scan_pos = pos;
                return PrefixOutcome::NeedBytes;
            }
            if (bh != 1) return PrefixOutcome::Invalid;
            if (b.off + b.size <= b.off || b.size < b.hdr || b.off + b.size > L) return PrefixOutcome::Invalid;
            if (b.off < target && b.off + b.size > target) {
                return PrefixOutcome::Invalid;  // target lies inside a top-level box (e.g. a free box)
            }
            work_tick();
            ReadResult bc = count_top_seq(b.off);
            if (bc == ReadResult::Yield) {
                prefix_scan_pos = pos;
                return PrefixOutcome::Yield;
            }
            if (bc != ReadResult::Ready) return PrefixOutcome::Invalid;
            if (b.type == FCC_moof && !first_nonempty_proven) {
                const FailSnapshot fs = save_fail();
                FragSlot* slotp = nullptr;
                int pr = parse_fragment_at(store, b.off, 0, false, &slotp, need, true, true, true);
                if (pr == 0) {
                    restore_fail(fs);
                    prefix_scan_pos = b.off;
                    return PrefixOutcome::NeedBytes;
                }
                if (pr == -4) {
                    restore_fail(fs);
                    prefix_scan_pos = b.off;
                    return PrefixOutcome::Yield;
                }
                if (pr != 1) {
                    restore_fail(fs);
                    return PrefixOutcome::Invalid;
                }
                FragSlot& slot = *slotp;
                int64_t au = -1;
                FirstCheck fc = check_first_candidate(slot, &au);
                if (fc == FirstCheck::Yield) {
                    restore_fail(fs);
                    prefix_scan_pos = b.off;
                    return PrefixOutcome::Yield;
                }
                if (fc != FirstCheck::Ok) {
                    restore_fail(fs);
                    clear_pending_frag();
                    return PrefixOutcome::Invalid;
                }
                if (slot.sample_count > 0) {
                    const int64_t byte_size = slot.byte_size;
                    const int64_t dts_begin = slot.dts_begin;
                    const int64_t dts_end = slot.dts_end;
                    const uint64_t sample_count = slot.sample_count;
                    size_t idx = 0;
                    ReadResult ir = insert_pending_slot(&idx);
                    if (ir != ReadResult::Ready) {
                        restore_fail(fs);
                        if (ir == ReadResult::Yield) {
                            prefix_scan_pos = b.off;
                            return PrefixOutcome::Yield;
                        }
                        return PrefixOutcome::Invalid;
                    }
                    first_nonempty_moof = b.off;
                    first_nonempty_proven = true;
                    first_grid_au = au;
                    note_first_recorded(dts_begin, au);
                    linear_next_au = au + static_cast<int64_t>(sample_count);
                    linear_expected_end = dts_end;
                    linear_have_expected = true;
                    pos = b.off + byte_size;
                } else {
                    // H4/M2: retain the empty fragment slot (and its one-time nested box accounting) so a
                    // subsequent authoritative validate_all reuses it instead of reparsing and double-charging.
                    const int64_t byte_size = slot.byte_size;
                    size_t idx = 0;
                    ReadResult ir = insert_pending_slot(&idx);
                    if (ir != ReadResult::Ready) {
                        restore_fail(fs);
                        if (ir == ReadResult::Yield) {
                            prefix_scan_pos = b.off;
                            return PrefixOutcome::Yield;
                        }
                        return PrefixOutcome::Invalid;
                    }
                    pos = b.off + byte_size;
                }
                prefix_scan_pos = pos;
                if (pos > target) return PrefixOutcome::Invalid;
                continue;
            }
            pos = b.off + b.size;
            prefix_scan_pos = pos;
        }
        if (pos != target) return PrefixOutcome::Invalid;
        prefix_scan_pos = target;
        return PrefixOutcome::Ok;
    }

    // Optional resumable sidx hint attempt for `tick`; verifies the target is a real physical top-level
    // fragment boundary (H1), proves the first physical nonempty fragment before exposing hinted AUs, and
    // parses candidate moofs inside referenced byte spans. Hints are only a locate shortcut; any
    // contradiction is resolved by physical-order validation (R2/R7/R9).
    ReadResult hint_locate_tick(const ByteStore& store, int64_t tick, size_t* slot_idx, int64_t* sample_idx,
                                bool* hint_used, Need& need) {
        *hint_used = false;
        if (!sidx_usable || sidx_hints.empty()) return ReadResult::End;
        const int64_t L = store.length();
        auto clear_hint = [&](size_t h) { map_erase(hint_scan_pos, static_cast<int64_t>(h)); };
        auto save_hint = [&](size_t h, int64_t p) -> ReadResult {
            return map_put(hint_scan_pos, static_cast<int64_t>(h), p);
        };
        size_t start_hint = sidx_hints.size();
        for (size_t i = 0; i < sidx_hints.size(); ++i) {
            const SidxHint& h = sidx_hints[i];
            int64_t end = 0;
            if (add_overflow(h.time_start, h.time_duration, &end)) continue;
            if (tick >= h.time_start && tick < end) {
                start_hint = i;
                break;
            }
            if (start_hint == sidx_hints.size() && end > tick) start_hint = i;
        }
        if (start_hint == sidx_hints.size()) start_hint = sidx_hints.size() - 1;
        int hops = 0;
        for (size_t h = start_hint; h < sidx_hints.size() && hops < 8; ++h, ++hops) {
            const SidxHint hint = sidx_hints[h];
            int64_t end_off = 0;
            if (hint.offset < 0 || hint.size <= 0 || hint.size > kMaxResourceBytes ||
                add_overflow(hint.offset, hint.size, &end_off) || end_off > L) {
                disable_sidx_hints();
                return ReadResult::End;
            }
            PrefixOutcome po = verify_physical_prefix(store, hint.offset, need);
            if (po == PrefixOutcome::NeedBytes) return ReadResult::NeedBytes;
            if (po == PrefixOutcome::Yield) return yield_now();
            if (po == PrefixOutcome::Invalid) {
                disable_sidx_hints();
                return ReadResult::End;
            }
            int64_t pos = hint.offset;
            auto saved = hint_scan_pos.find(static_cast<int64_t>(h));
            if (saved != hint_scan_pos.end() && saved->second >= hint.offset && saved->second < end_off) {
                pos = saved->second;
            }
            int local_guard = 0;
            while (pos < end_off && local_guard++ < 512) {
                if (work_ops >= call_limit()) {
                    { ReadResult sr = save_hint(h, pos); if (sr == ReadResult::Yield) return yield_now(); if (sr != ReadResult::Ready) { disable_sidx_hints(); return ReadResult::End; } }
                    return yield_now();
                }
                const bool first_box = (pos == hint.offset);
                Box b;
                int bh = read_box_header(store, pos, b, need);
                if (bh == 0) {
                    if (need.valid()) {
                        set_pin(pos, std::min<int64_t>(L, std::max<int64_t>(pos + 16, need.to)));
                    }
                    { ReadResult sr = save_hint(h, pos); if (sr == ReadResult::Yield) return yield_now(); if (sr != ReadResult::Ready) { disable_sidx_hints(); return ReadResult::End; } }
                    return ReadResult::NeedBytes;
                }
                if (bh == 2) break;
                if (bh != 1) { disable_sidx_hints(); return ReadResult::End; }
                if (b.off + b.size <= b.off || b.off + b.size > end_off) {
                    disable_sidx_hints();
                    return ReadResult::End;  // hint does not cover the complete referenced extent
                }
                if (first_box && b.type != FCC_moof) {
                    disable_sidx_hints();
                    return ReadResult::End;
                }
                work_tick();
                {
                    ReadResult bc = count_top_seq(b.off);
                    if (bc == ReadResult::Yield) return yield_now();
                    if (bc != ReadResult::Ready) { disable_sidx_hints(); return ReadResult::End; }
                }
                if (b.type == FCC_moof) {
                    size_t existing = find_slot_by_offset(b.off);
                    size_t idx = existing;
                    if (existing == frags.size()) {
                        const FailSnapshot fs = save_fail();
                        FragSlot* slotp = nullptr;
                        int r = parse_fragment_at(store, b.off, 0, false, &slotp, need, true, true, true);
                        if (r == 0) {
                            restore_fail(fs);
                            { ReadResult sr = save_hint(h, b.off); if (sr == ReadResult::Yield) return yield_now(); if (sr != ReadResult::Ready) { disable_sidx_hints(); return ReadResult::End; } }
                            return ReadResult::NeedBytes;
                        }
                        if (r == -4) {
                            restore_fail(fs);
                            { ReadResult sr = save_hint(h, b.off); if (sr == ReadResult::Yield) return yield_now(); if (sr != ReadResult::Ready) { disable_sidx_hints(); return ReadResult::End; } }
                            return yield_now();
                        }
                        if (r != 1) {
                            // Unusable hint evidence must not latch a failed index; fall back to linear.
                            restore_fail(fs);
                            disable_sidx_hints();
                            return ReadResult::End;
                        }
                        FragSlot& slot = *slotp;
                        bool first_candidate = false;
                        int64_t first_au = -1;
                        int64_t first_dts_begin = 0;
                        int64_t first_dts_end = 0;
                        uint64_t first_count = 0;
                        if (!first_nonempty_proven && slot.sample_count > 0) {
                            FirstCheck fc = check_first_candidate(slot, &first_au);
                            if (fc == FirstCheck::Yield) {
                                restore_fail(fs);
                                { ReadResult sr = save_hint(h, b.off); if (sr == ReadResult::Yield) return yield_now(); if (sr != ReadResult::Ready) { disable_sidx_hints(); return ReadResult::End; } }
                                return yield_now();
                            }
                            if (fc != FirstCheck::Ok) {
                                restore_fail(fs);
                                clear_pending_frag();
                                disable_sidx_hints();
                                return ReadResult::End;
                            }
                            first_candidate = true;
                            first_dts_begin = slot.dts_begin;
                            first_dts_end = slot.dts_end;
                            first_count = slot.sample_count;
                        }
                        ReadResult ir = insert_pending_slot(&idx);
                        if (ir != ReadResult::Ready) {
                            restore_fail(fs);
                            if (ir == ReadResult::Yield) return yield_now();
                            disable_sidx_hints();
                            return ReadResult::End;
                        }
                        if (first_candidate) {
                            first_nonempty_moof = b.off;
                            first_nonempty_proven = true;
                            first_grid_au = first_au;
                            note_first_recorded(first_dts_begin, first_au);
                            linear_next_au = first_au + static_cast<int64_t>(first_count);
                            linear_expected_end = first_dts_end;
                            linear_have_expected = true;
                        }
                        *hint_used = true;
                    }
                    ReadResult lr = load_slot_samples(store, idx, need);
                    if (lr == ReadResult::NeedBytes || lr == ReadResult::Yield) {
                        { ReadResult sr = save_hint(h, b.off); if (sr == ReadResult::Yield) return yield_now(); if (sr != ReadResult::Ready) { disable_sidx_hints(); return ReadResult::End; } }
                        return lr;
                    }
                    if (lr != ReadResult::Ready) {
                        disable_sidx_hints();
                        return ReadResult::End;
                    }
                    if (!first_nonempty_proven && frags[idx].sample_count > 0) {
                        const FailSnapshot fs = save_fail();
                        int64_t au = -1;
                        FirstCheck fc = check_first_candidate(frags[idx], &au);
                        if (fc == FirstCheck::Yield) {
                            restore_fail(fs);
                            { ReadResult sr = save_hint(h, b.off); if (sr == ReadResult::Yield) return yield_now(); if (sr != ReadResult::Ready) { disable_sidx_hints(); return ReadResult::End; } }
                            return yield_now();
                        }
                        if (fc != FirstCheck::Ok) {
                            restore_fail(fs);
                            disable_sidx_hints();
                            return ReadResult::End;
                        }
                        first_nonempty_moof = b.off;
                        first_nonempty_proven = true;
                        first_grid_au = au;
                        note_first_recorded(frags[idx].dts_begin, au);
                        linear_next_au = au + static_cast<int64_t>(frags[idx].sample_count);
                        linear_expected_end = frags[idx].dts_end;
                        linear_have_expected = true;
                    }
                    const FragSlot& fs = frags[idx];
                    if (fs.moof_offset + fs.byte_size > end_off) {
                        disable_sidx_hints();
                        return ReadResult::End;
                    }
                    if (fs.sample_count > 0 && tick >= fs.dts_begin && tick < fs.dts_end) {
                        const auto& smp = fs.samples;
                        size_t lo = 0, hi = smp.size();
                        while (lo < hi) {
                            size_t mid = lo + (hi - lo) / 2;
                            if (smp[mid].dts <= tick) lo = mid + 1;
                            else hi = mid;
                        }
                        if (lo == 0) return ReadResult::End;
                        clear_hint(h);
                        *slot_idx = idx;
                        *sample_idx = static_cast<int64_t>(lo - 1);
                        return ReadResult::Ready;
                    }
                    if (fs.sample_count > 0 && fs.dts_begin > tick) {
                        clear_hint(h);
                        return ReadResult::End;
                    }
                    int64_t next_pos = fs.moof_offset + fs.byte_size;
                    if (next_pos <= pos) {
                        disable_sidx_hints();
                        return ReadResult::End;
                    }
                    pos = next_pos;
                    { ReadResult sr = save_hint(h, pos); if (sr == ReadResult::Yield) return yield_now(); if (sr != ReadResult::Ready) { disable_sidx_hints(); return ReadResult::End; } }
                    continue;
                }
                if (b.to_eof) break;
                pos = b.off + b.size;
                { ReadResult sr = save_hint(h, pos); if (sr == ReadResult::Yield) return yield_now(); if (sr != ReadResult::Ready) { disable_sidx_hints(); return ReadResult::End; } }
            }
            clear_hint(h);
        }
        return ReadResult::End;  // fall back to linear discovery
    }

    // Finds the slot + sample containing tick without touching the decode cursor.
    ReadResult locate_tick_internal(const ByteStore& store, int64_t tick, size_t* slot_idx, int64_t* sample_idx,
                                    Need& need) {
        if (failed) return fail_result;
        if (!header_done) {
            ReadResult r = parse(store, need);
            if (r != ReadResult::Ready) return r;
        }
        if (tick < 0) tick = 0;
        if (!fragmented) {
            if (!prog_ready || total_samples == 0) return fail(ReadResult::Invalid, "no samples");
            const size_t lo = prog_upper_bound_dts(tick);
            *slot_idx = 0;
            *sample_idx = lo == 0 ? 0 : static_cast<int64_t>(lo - 1);
            return ReadResult::Ready;
        }
        // 1. Known parsed fragment spans (binary search by dts_begin).
        auto find_known = [&](int64_t t, size_t* out_slot) -> bool {
            size_t lo = 0, hi = frags.size();
            while (lo < hi) {
                size_t mid = lo + (hi - lo) / 2;
                if (frags[mid].dts_begin <= t) lo = mid + 1;
                else hi = mid;
            }
            if (lo == 0) return false;
            for (size_t i = lo; i > 0; --i) {
                const FragSlot& fs = frags[i - 1];
                if (fs.sample_count == 0) continue;
                if (t >= fs.dts_begin && t < fs.dts_end) {
                    *out_slot = i - 1;
                    return true;
                }
                break;
            }
            return false;
        };
        auto resolve_known = [&](size_t idx, int64_t t, int64_t* out_sample, Need& n) -> ReadResult {
            ReadResult lr = load_slot_samples(store, idx, n);
            if (lr != ReadResult::Ready) return lr;
            const auto& smp = frags[idx].samples;
            size_t lo = 0, hi = smp.size();
            while (lo < hi) {
                size_t mid = lo + (hi - lo) / 2;
                if (smp[mid].dts <= t) lo = mid + 1;
                else hi = mid;
            }
            *out_sample = lo == 0 ? 0 : static_cast<int64_t>(lo - 1);
            return ReadResult::Ready;
        };
        auto find_first_idx = [&]() -> size_t {
            if (!first_nonempty_proven) return frags.size();
            return find_slot_by_offset(first_nonempty_moof);
        };
        auto handle_before_first = [&](size_t fi) -> ReadResult {
            if (fi >= frags.size() || frags[fi].sample_count == 0) return fail(ReadResult::Invalid, "no samples");
            if (!(have_edit_trim && trim_origin_ticks >= frags[fi].dts_begin)) {
                return fail(ReadResult::Invalid, "target before first fragment");
            }
            ReadResult gr = ensure_slot_grid(store, fi, need);
            if (gr != ReadResult::Ready) return gr;
            size_t fi2 = find_slot_by_offset(frags[fi].moof_offset);
            if (fi2 >= frags.size()) return fail(ReadResult::Invalid, "first slot missing");
            ReadResult lr = load_slot_samples(store, fi2, need);
            if (lr != ReadResult::Ready) return lr;
            *slot_idx = fi2;
            *sample_idx = 0;
            return ReadResult::Ready;
        };
        size_t known_slot = 0;
        if (find_known(tick, &known_slot)) {
            *slot_idx = known_slot;
            return resolve_known(known_slot, tick, sample_idx, need);
        }
        // R1: once the first non-empty fragment is proven from the authoritative head, resolve
        // before-first/clamped preroll targets against it BEFORE advancing any discovery cursor.
        if (first_nonempty_proven) {
            const size_t fi = find_first_idx();
            if (fi < frags.size() && frags[fi].sample_count > 0 && tick < frags[fi].dts_begin) {
                return handle_before_first(fi);
            }
        }
        // 2. sidx hints are tried first when available (initial/forward/backward), even before any
        // fragment is cached. Fall back to bounded linear discovery when a hint cannot resolve the target.
        if (sidx_usable) {
            bool hint_used = false;
            ReadResult hr = hint_locate_tick(store, tick, slot_idx, sample_idx, &hint_used, need);
            if (hr == ReadResult::NeedBytes || hr == ReadResult::Yield) return hr;
            if (hr == ReadResult::Ready) return ReadResult::Ready;
            if (failed) return fail_result;
            if (hr == ReadResult::Invalid || hr == ReadResult::Unsupported) return hr;
        }
        // 3. Bounded linear discovery from fragments_area_start (resumable across sparse fills).
        for (;;) {
            size_t idx = 0;
            ReadResult lr = linear_discover_next(store, need, &idx);
            if (lr == ReadResult::NeedBytes || lr == ReadResult::Yield) return lr;
            if (lr == ReadResult::Invalid || lr == ReadResult::Unsupported) return lr;
            if (lr == ReadResult::End) break;
            const FragSlot& fs = frags[idx];
            if (fs.sample_count == 0) continue;
            if (tick >= fs.dts_begin && tick < fs.dts_end) {
                *slot_idx = idx;
                return resolve_known(idx, tick, sample_idx, need);
            }
            if (tick < fs.dts_begin) {
                if (first_nonempty_proven && fs.moof_offset == first_nonempty_moof) {
                    return handle_before_first(idx);
                }
                return fail(ReadResult::Invalid, "target before first fragment");
            }
            if (find_known(tick, &known_slot)) {
                *slot_idx = known_slot;
                return resolve_known(known_slot, tick, sample_idx, need);
            }
            if (!can_work(1)) return yield_now();
            work_tick();
        }
        // EOF: re-check known spans; clamp before-first only to the FIRST non-empty fragment when the edit
        // trim covers it, and beyond-last only to the LAST fragment when tick >= its end (H-B).
        if (find_known(tick, &known_slot)) {
            *slot_idx = known_slot;
            return resolve_known(known_slot, tick, sample_idx, need);
        }
        if (frags.empty()) return fail(ReadResult::Invalid, "no fragments");
        size_t first = frags.size(), last = frags.size();
        for (size_t i = 0; i < frags.size(); ++i) {
            if (frags[i].sample_count > 0) {
                if (first == frags.size()) first = i;
                last = i;
            }
        }
        if (first == frags.size()) return fail(ReadResult::Invalid, "no samples");
        if (tick < frags[first].dts_begin) return handle_before_first(first);
        if (tick >= frags[last].dts_end) {
            const int64_t last_off = frags[last].moof_offset;
            ReadResult gr = ensure_slot_grid(store, last, need);
            if (gr != ReadResult::Ready) return gr;
            size_t li = find_slot_by_offset(last_off);
            if (li >= frags.size()) return fail(ReadResult::Invalid, "last slot missing");
            *slot_idx = li;
            return resolve_known(li, tick, sample_idx, need);
        }
        return fail(ReadResult::Invalid, "target outside fragment media");
    }

    ReadResult locate_internal(const ByteStore& store, int64_t tick, AccessUnit& au, Need& need, bool set_cursor) {
        size_t slot = 0;
        int64_t sample = 0;
        ReadResult r = locate_tick_internal(store, tick, &slot, &sample, need);
        if (r != ReadResult::Ready) return r;
        if (!fragmented) {
            PackedAu p;
            if (!prog_sample_at(static_cast<size_t>(sample), &p)) {
                return fail(ReadResult::Invalid, "progressive sample lookup");
            }
            cursor = static_cast<int64_t>(sample);
            au.offset = p.offset;
            au.dts = p.dts;
            au.duration = p.duration;
            au.size = p.size;
            located_ordinal = static_cast<int64_t>(sample);
            located_src_pos = static_cast<int64_t>(sample) * 1024;
            return ReadResult::Ready;
        }
        if (slot >= frags.size()) return fail(ReadResult::Invalid, "slot out of range");
        if (sample < 0 || static_cast<uint64_t>(sample) >= frags[slot].sample_count) {
            return fail(ReadResult::Invalid, "sample out of range");
        }
        const int64_t target_moof = frags[slot].moof_offset;
        ReadResult gr = ensure_slot_grid(store, slot, need);
        if (gr != ReadResult::Ready) return gr;
        slot = find_slot_by_offset(target_moof);
        if (slot >= frags.size() || sample < 0 ||
            static_cast<uint64_t>(sample) >= frags[slot].sample_count) {
            return fail(ReadResult::Invalid, "slot changed");
        }
        const PackedAu& p = frags[slot].samples[static_cast<size_t>(sample)];
        au.offset = p.offset;
        au.dts = p.dts;
        au.duration = p.duration;
        au.size = p.size;
        if (set_cursor) {
            cursor_valid = true;
            cursor_moof = frags[slot].moof_offset;
            cursor_sample = sample;
        }
        const int64_t au_index = slot_grid_au(frags[slot]) + sample;
        located_ordinal = au_index;
        located_src_pos = au_index * 1024;
        clear_pin();
        return ReadResult::Ready;
    }

    ReadResult locate_tick_public(const ByteStore& store, int64_t tick, AccessUnit& au, Need& need) {
        return locate_internal(store, tick, au, need, true);
    }

    // Discovers the next non-empty slot after `cur_idx` in physical file order. Empty fragments are
    // skipped while preserving the last non-empty end; cached slots are only reused through proven
    // physical edges verified by walking intervening top-level boxes (R2/R7).
    ReadResult successor_slot(const ByteStore& store, size_t cur_idx, size_t* out_idx, Need& need) {
        if (cur_idx >= frags.size()) return ReadResult::End;
        const int64_t cur_moof = frags[cur_idx].moof_offset;
        const int64_t cur_byte_size = frags[cur_idx].byte_size;
        auto put_checked = [&](std::map<int64_t, int64_t>& m, int64_t k, int64_t v) -> ReadResult {
            ReadResult r = map_put(m, k, v);
            if (r == ReadResult::Yield) return ReadResult::Yield;
            if (r != ReadResult::Ready) return fail(ReadResult::Unsupported, "index budget");
            return ReadResult::Ready;
        };
        int64_t expected_end = 0;
        int64_t expected_au = -1;
        bool have_expected = false;
        bool have_au = false;
        if (frags[cur_idx].sample_count > 0) {
            expected_end = frags[cur_idx].dts_end;
            have_expected = true;
            if (!slot_grid_valid(frags[cur_idx])) {
                ReadResult gr = ensure_slot_grid(store, cur_idx, need);
                if (gr != ReadResult::Ready) return gr;
                cur_idx = find_slot_by_offset(cur_moof);
                if (cur_idx >= frags.size()) return fail(ReadResult::Invalid, "cursor slot missing");
            }
            if (slot_grid_valid(frags[cur_idx])) {
                expected_au = slot_grid_au(frags[cur_idx]) + static_cast<int64_t>(frags[cur_idx].sample_count);
                have_au = true;
            }
        }
        if (have_expected) {
            auto it = proven_next.find(cur_moof);
            if (it != proven_next.end()) {
                if (it->second < 0) return ReadResult::End;
                size_t ni = find_slot_by_offset(it->second);
                if (ni < frags.size() && frags[ni].sample_count > 0) {
                    if (frags[ni].dts_begin != expected_end) {
                        return fail(ReadResult::Invalid, "fragment timeline gap");
                    }
                    if (have_au) {
                        ReadResult gr = assign_slot_grid(store, ni, expected_au, need, true);
                        if (gr != ReadResult::Ready) return gr;
                    }
                    *out_idx = ni;
                    return ReadResult::Ready;
                }
            }
        }
        const int64_t L = store.length();
        const int64_t start = cur_moof + cur_byte_size;
        if (start <= cur_moof || start > L) return ReadResult::End;
        if (start == L) {
            if (have_expected) {
                ReadResult mr = put_checked(proven_next, cur_moof, -1);
                if (mr != ReadResult::Ready) return mr;
            }
            return ReadResult::End;
        }
        int64_t pos = start;
        auto saved = succ_scan_pos.find(cur_moof);
        if (saved != succ_scan_pos.end() && saved->second >= start && saved->second <= L) pos = saved->second;
        int guard = 0;
        while (pos < L) {
            if (++guard > kMaxBoxes) return fail(ReadResult::Invalid, "box cap");
            int64_t moof_off = -1;
            int r = find_next_moof_box(store, pos, &moof_off, need);
            if (r == -3) {
                ReadResult mr = put_checked(succ_scan_pos, cur_moof, pos);
                if (mr != ReadResult::Ready) return mr;
                return yield_now();
            }
            if (r == 0) {
                ReadResult mr = put_checked(succ_scan_pos, cur_moof, pos);
                if (mr != ReadResult::Ready) return mr;
                return ReadResult::NeedBytes;
            }
            if (r == 2) {
                map_erase(succ_scan_pos, cur_moof);
                if (have_expected) {
                    ReadResult mr = put_checked(proven_next, cur_moof, -1);
                    if (mr != ReadResult::Ready) return mr;
                }
                return ReadResult::End;
            }
            if (r == -1) return failed ? fail_result : fail(ReadResult::Invalid, "top level box");
            size_t existing = find_slot_by_offset(moof_off);
            size_t idx = existing;
            if (existing == frags.size()) {
                FragSlot* slotp = nullptr;
                int pr = parse_fragment_at(store, moof_off, expected_end, have_expected, &slotp, need, true, true,
                                           true);
                if (pr == 0) {
                    ReadResult mr = put_checked(succ_scan_pos, cur_moof, moof_off);
                    if (mr != ReadResult::Ready) return mr;
                    return ReadResult::NeedBytes;
                }
                if (pr == -1) return failed ? fail_result : fail(ReadResult::Invalid, "fragment structure");
                if (pr == -2) return failed ? fail_result : fail(ReadResult::Unsupported, "unsupported fragment");
                if (pr == -3) return fail(ReadResult::Invalid, "fragment tfdt missing");
                if (pr == -4) return yield_now();
                ReadResult mr = put_checked(succ_scan_pos, cur_moof, moof_off);
                if (mr != ReadResult::Ready) return mr;
                ReadResult ir = insert_pending_slot(&idx);
                if (ir != ReadResult::Ready) return ir;
            }
            const FragSlot& fs = frags[idx];
            if (fs.sample_count == 0) {
                // Preserve the last non-empty end across empty fragments.
                const int64_t nxt = fs.moof_offset + fs.byte_size;
                if (nxt <= pos) return fail(ReadResult::Invalid, "fragment extent");
                pos = nxt;
                ReadResult mr = put_checked(succ_scan_pos, cur_moof, pos);
                if (mr != ReadResult::Ready) return mr;
                continue;
            }
            if (have_expected) {
                if (fs.dts_begin != expected_end) return fail(ReadResult::Invalid, "fragment timeline gap");
            } else {
                if (fs.dts_begin != 0) {
                    if (!(have_edit_trim && trim_origin_ticks >= fs.dts_begin)) {
                        return fail(ReadResult::Invalid, "nonzero first fragment tfdt without matching edit");
                    }
                }
            }
            bool proposed = false;
            int64_t proposed_au = -1;
            if (have_au) {
                proposed = true;
                proposed_au = expected_au;
            } else if (!have_expected) {
                if (fs.dts_begin == 0) {
                    proposed = true;
                    proposed_au = 0;
                } else {
                    GridMatch gm = lc_grid_index_from_tick(fs.dts_begin, sample_rate, timescale, &proposed_au);
                    if (gm == GridMatch::None) return fail(ReadResult::Invalid, "AAC timestamp outside LC grid");
                    if (gm == GridMatch::Unique) proposed = true;
                }
            }
            if (proposed) {
                ReadResult gr = assign_slot_grid(store, idx, proposed_au, need, true);
                if (gr != ReadResult::Ready) return gr;
            } else {
                ReadResult gr = ensure_slot_grid(store, idx, need);
                if (gr == ReadResult::NeedBytes) {
                    ReadResult mr = put_checked(succ_scan_pos, cur_moof, moof_off);
                    if (mr != ReadResult::Ready) return mr;
                    return ReadResult::NeedBytes;
                }
                if (gr != ReadResult::Ready) return gr;
                idx = find_slot_by_offset(moof_off);
                if (idx >= frags.size()) return fail(ReadResult::Invalid, "successor slot missing");
            }
            const int64_t next_moof = frags[idx].moof_offset;
            if (have_expected) {
                ReadResult mr = put_checked(proven_next, cur_moof, next_moof);
                if (mr != ReadResult::Ready) return mr;
            }
            map_erase(succ_scan_pos, cur_moof);
            *out_idx = idx;
            return ReadResult::Ready;
        }
        // EOF exactly at L.
        map_erase(succ_scan_pos, cur_moof);
        if (have_expected) {
            ReadResult mr = put_checked(proven_next, cur_moof, -1);
            if (mr != ReadResult::Ready) return mr;
        }
        return ReadResult::End;
    }
    // Compact progressive lookup helpers (H-E). sample_sizes is retained only when not constant; chunk
    // offsets stay retained to represent sparse chunk layout without 8 B/AU everywhere.
    bool prog_prefix_bytes(size_t idx, uint64_t* out) const {
        if (!out || idx > total_samples) return false;
        if (constant_sample_size) {
            *out = static_cast<uint64_t>(idx) * static_cast<uint64_t>(const_sample_size);
            return true;
        }
        const size_t cp = idx / kProgCheckpoint;
        if (cp >= prog_size_cp.size() || sample_sizes.size() < total_samples) return false;
        uint64_t s = prog_size_cp[cp];
        for (size_t i = cp * kProgCheckpoint; i < idx; ++i) s += sample_sizes[i];
        *out = s;
        return true;
    }

    bool prog_offset_at(size_t idx, int64_t* offset) const {
        if (!prog_ready || !offset || idx >= total_samples || prog_stsc_start.empty()) return false;
        auto it = std::upper_bound(prog_stsc_start.begin(), prog_stsc_start.end(), static_cast<uint32_t>(idx));
        if (it == prog_stsc_start.begin()) return false;
        const size_t ri = static_cast<size_t>((it - prog_stsc_start.begin()) - 1);
        const uint32_t run_start = prog_stsc_start[ri];
        const uint32_t spc = prog_stsc_spc[ri];
        const uint32_t first_chunk = prog_stsc_first_chunk[ri];
        if (spc == 0 || first_chunk == 0 || idx < run_start) return false;
        const uint32_t delta = static_cast<uint32_t>(idx) - run_start;
        const uint32_t chunk_in_run = delta / spc;
        const int64_t ci = static_cast<int64_t>(first_chunk - 1) + static_cast<int64_t>(chunk_in_run);
        if (ci < 0 || ci >= static_cast<int64_t>(chunk_offsets.size())) return false;
        const uint32_t chunk_start = run_start + chunk_in_run * spc;
        uint64_t p_idx = 0, p_chunk = 0;
        if (!prog_prefix_bytes(idx, &p_idx) || !prog_prefix_bytes(chunk_start, &p_chunk) || p_idx < p_chunk) {
            return false;
        }
        const int64_t base = chunk_offsets[static_cast<size_t>(ci)];
        const int64_t add = static_cast<int64_t>(p_idx - p_chunk);
        if (base < 0 || add < 0 || base > INT64_MAX - add) return false;
        *offset = base + add;
        return true;
    }

    bool prog_dts_dur(size_t idx, int64_t* dts, uint32_t* dur) const {
        if (!prog_ready || idx >= total_samples || prog_stts_start.empty()) return false;
        auto it = std::upper_bound(prog_stts_start.begin(), prog_stts_start.end(), static_cast<uint32_t>(idx));
        if (it == prog_stts_start.begin()) return false;
        const size_t ri = static_cast<size_t>((it - prog_stts_start.begin()) - 1);
        const uint32_t start = prog_stts_start[ri];
        const uint32_t delta = prog_stts_delta[ri];
        if (idx < start || delta == 0) return false;
        const int64_t add = static_cast<int64_t>(idx - start) * static_cast<int64_t>(delta);
        if (prog_stts_dts[ri] > INT64_MAX - add) return false;
        if (dts) *dts = prog_stts_dts[ri] + add;
        if (dur) *dur = delta;
        return true;
    }

    bool prog_sample_at(size_t idx, PackedAu* out) const {
        if (!out || idx >= total_samples) return false;
        int64_t off = 0, dts = 0;
        uint32_t dur = 0;
        if (!prog_offset_at(idx, &off) || !prog_dts_dur(idx, &dts, &dur)) return false;
        const uint32_t sz = constant_sample_size ? const_sample_size
                                                 : (idx < sample_sizes.size() ? sample_sizes[idx] : 0);
        if (sz == 0 || sz > kMaxAuBytes) return false;
        out->offset = off;
        out->dts = dts;
        out->duration = dur;
        out->size = sz;
        return true;
    }

    // Number of progressive samples with dts <= tick (upper_bound index).
    size_t prog_upper_bound_dts(int64_t tick) const {
        if (!prog_ready || total_samples == 0 || prog_stts_dts.empty()) return 0;
        if (tick < 0) tick = 0;
        auto it = std::upper_bound(prog_stts_dts.begin(), prog_stts_dts.end(), tick);
        if (it == prog_stts_dts.begin()) return 0;
        const size_t ri = static_cast<size_t>((it - prog_stts_dts.begin()) - 1);
        if (ri >= prog_stts_start.size() || ri >= prog_stts_delta.size()) return total_samples;
        const int64_t base = prog_stts_dts[ri];
        const uint32_t delta = prog_stts_delta[ri];
        if (delta == 0 || tick < base) return 0;
        const uint64_t in_run = static_cast<uint64_t>(tick - base) / delta + 1;
        const uint64_t idx = static_cast<uint64_t>(prog_stts_start[ri]) + in_run;
        return static_cast<size_t>(std::min<uint64_t>(idx, total_samples));
    }

    // ---- progressive map ----
    ReadResult build_progressive_map(const ByteStore& store, Need& need) {
        (void)store;
        (void)need;
        if (!prog_build_started) {
            prog_ready = false;
            prog_size_cp.clear();
            prog_stts_start.clear();
            prog_stts_delta.clear();
            prog_stts_dts.clear();
            prog_stsc_first_chunk.clear();
            prog_stsc_spc.clear();
            prog_stsc_start.clear();
            if (!constant_sample_size && sample_sizes.size() != total_samples) {
                return fail(ReadResult::Invalid, "sample tables");
            }
            if (constant_sample_size && (const_sample_size == 0 || const_sample_size > kMaxAuBytes)) {
                return fail(ReadResult::Invalid, "constant sample size");
            }
            if (stts.empty() || stsc.empty() || chunk_offsets.empty()) {
                return fail(ReadResult::Invalid, "sample tables");
            }
            const int64_t chunks = static_cast<int64_t>(chunk_offsets.size());
            if (chunks <= 0 || chunks > kMaxAuEntries) return fail(ReadResult::Invalid, "chunk count");
            if (stts.size() > static_cast<size_t>(kMaxBoxes) || stsc.size() > static_cast<size_t>(kMaxBoxes)) {
                return fail(ReadResult::Unsupported, "sample run cap");
            }
            const size_t cp_count =
                static_cast<size_t>((static_cast<int64_t>(total_samples) + static_cast<int64_t>(kProgCheckpoint) - 1) /
                                    static_cast<int64_t>(kProgCheckpoint)) +
                1;
            prog_stts_start.reserve(stts.size());
            prog_stts_delta.reserve(stts.size());
            prog_stts_dts.reserve(stts.size());
            prog_stsc_first_chunk.reserve(stsc.size());
            prog_stsc_spc.reserve(stsc.size());
            prog_stsc_start.reserve(stsc.size());
            prog_size_cp.assign(cp_count, 0);
            const int64_t retained = static_cast<int64_t>(
                chunk_offsets.capacity() * sizeof(int64_t) +
                (constant_sample_size ? 0 : sample_sizes.capacity() * sizeof(uint32_t)) +
                prog_size_cp.capacity() * sizeof(uint64_t) +
                prog_stts_start.capacity() * sizeof(uint32_t) + prog_stts_delta.capacity() * sizeof(uint32_t) +
                prog_stts_dts.capacity() * sizeof(int64_t) + prog_stsc_first_chunk.capacity() * sizeof(uint32_t) +
                prog_stsc_spc.capacity() * sizeof(uint32_t) + prog_stsc_start.capacity() * sizeof(uint32_t));
            if (!charge_budget(retained)) return fail(ReadResult::Unsupported, "index budget");
            prog_build_started = true;
            prog_phase = 1;
            prog_stts_build_i = 0;
            prog_stts_start_acc = 0;
            prog_stts_dts_acc = 0;
            prog_c = 0;
            prog_run_index = 0;
            prog_stts_i = 0;
            prog_stts_left = stts.empty() ? 0 : stts[0].count;
            prog_dts = 0;
            prog_off = 0;
            prog_j = 0;
            prog_chunk_spc = 0;
            prog_in_chunk = false;
            prog_au_index = 0;
            prog_mdat_cursor = 0;
            prog_prev_chunk_end = -1;
            prog_recorded_run = SIZE_MAX;
            prog_cum_bytes = 0;
            prog_chunks = static_cast<size_t>(chunks);
        }
        if (prog_phase == 1) {
            if (work_ops >= call_limit()) return yield_now();
            while (prog_stts_build_i < stts.size()) {
                if (work_ops >= call_limit()) return yield_now();
                const auto& r = stts[prog_stts_build_i];
                if (r.count == 0 || r.delta == 0 || prog_stts_start_acc > kMaxAuEntries ||
                    r.count > static_cast<uint64_t>(kMaxAuEntries) - prog_stts_start_acc) {
                    return fail(ReadResult::Invalid, "stts run");
                }
                int64_t part = 0;
                if (mul_overflow(static_cast<int64_t>(r.count), static_cast<int64_t>(r.delta), &part) ||
                    add_overflow(prog_stts_dts_acc, part, &prog_stts_dts_acc)) {
                    return fail(ReadResult::Invalid, "stts duration overflow");
                }
                prog_stts_start.push_back(static_cast<uint32_t>(prog_stts_start_acc));
                prog_stts_delta.push_back(r.delta);
                prog_stts_dts.push_back(prog_stts_dts_acc - part);
                prog_stts_start_acc += r.count;
                ++prog_stts_build_i;
                work_tick();
            }
            if (prog_stts_start_acc != total_samples) return fail(ReadResult::Invalid, "stts sample count");
            prog_phase = 2;
        }
        while (prog_c < prog_chunks) {
            if (work_ops >= call_limit()) return yield_now();
            if (!prog_in_chunk) {
                work_tick();
                const uint32_t chunk_no = static_cast<uint32_t>(prog_c + 1);
                while (prog_run_index + 1 < stsc.size() &&
                       static_cast<uint32_t>(stsc[prog_run_index + 1].first_chunk) <= chunk_no) {
                    ++prog_run_index;
                }
                if (chunk_no < stsc[prog_run_index].first_chunk) return fail(ReadResult::Invalid, "stsc coverage");
                const uint32_t spc = stsc[prog_run_index].samples_per_chunk;
                if (spc == 0) return fail(ReadResult::Invalid, "stsc samples per chunk");
                if (prog_recorded_run != prog_run_index) {
                    if (prog_au_index > 0xFFFFFFFFull) return fail(ReadResult::Unsupported, "stsc indices");
                    prog_stsc_first_chunk.push_back(stsc[prog_run_index].first_chunk);
                    prog_stsc_spc.push_back(spc);
                    prog_stsc_start.push_back(static_cast<uint32_t>(prog_au_index));
                    prog_recorded_run = prog_run_index;
                }
                if (total_samples - prog_au_index < spc) return fail(ReadResult::Invalid, "stsc sample overflow");
                const int64_t off = chunk_offsets[prog_c];
                if (off < 0) return fail(ReadResult::Invalid, "chunk offset");
                if (prog_c > 0) {
                    if (off <= chunk_offsets[prog_c - 1]) return fail(ReadResult::Invalid, "non-monotonic chunks");
                    if (off < prog_prev_chunk_end) return fail(ReadResult::Invalid, "overlapping chunks");
                }
                prog_off = off;
                prog_chunk_spc = spc;
                prog_j = 0;
                prog_in_chunk = true;
            }
            while (prog_j < prog_chunk_spc) {
                if (work_ops >= call_limit()) return yield_now();
                const uint32_t sz = constant_sample_size ? const_sample_size : sample_sizes[prog_au_index];
                if (sz == 0 || sz > kMaxAuBytes) return fail(ReadResult::Invalid, "au size");
                int64_t end = 0;
                if (add_overflow(prog_off, static_cast<int64_t>(sz), &end)) {
                    return fail(ReadResult::Invalid, "au extent overflow");
                }
                // Monotonic mdat cursor (no restart from the first mdat for every AU).
                while (prog_mdat_cursor < mdats.size() && end > mdats[prog_mdat_cursor].second) ++prog_mdat_cursor;
                if (prog_mdat_cursor >= mdats.size() || prog_off < mdats[prog_mdat_cursor].first ||
                    end > mdats[prog_mdat_cursor].second) {
                    return fail(ReadResult::Invalid, "au outside mdat");
                }
                while (prog_stts_left == 0) {
                    if (++prog_stts_i >= stts.size()) return fail(ReadResult::Invalid, "stts underrun");
                    prog_stts_left = stts[prog_stts_i].count;
                }
                const uint32_t delta = stts[prog_stts_i].delta;
                if (delta == 0) return fail(ReadResult::Invalid, "stts delta");
                if (prog_dts > max_duration_ticks(timescale) ||
                    static_cast<int64_t>(delta) > max_duration_ticks(timescale) - prog_dts) {
                    return fail(ReadResult::Unsupported, "duration cap");
                }
                // R10: every progressive LC AU start and end must match the stable 1024-sample grid
                // (rounded timescale allowance); inconsistent stts maps are rejected before ready.
                int64_t g0 = 0, g1 = 0;
                if (!lc_grid_tick_for_au(static_cast<int64_t>(prog_au_index), sample_rate, timescale, &g0) ||
                    !lc_grid_tick_for_au(static_cast<int64_t>(prog_au_index) + 1, sample_rate, timescale, &g1) ||
                    !grid_tick_close(prog_dts, g0) || !grid_tick_close(prog_dts + static_cast<int64_t>(delta), g1)) {
                    return fail(ReadResult::Invalid, "AAC sample grid mismatch");
                }
                prog_cum_bytes += sz;
                if ((prog_au_index + 1) % kProgCheckpoint == 0) {
                    prog_size_cp[(prog_au_index + 1) / kProgCheckpoint] = prog_cum_bytes;
                }
                prog_off = end;
                prog_dts += static_cast<int64_t>(delta);
                --prog_stts_left;
                ++prog_au_index;
                ++prog_j;
                if (prog_au_index > static_cast<size_t>(kMaxAuEntries)) return fail(ReadResult::Unsupported, "au cap");
                work_tick();
            }
            prog_prev_chunk_end = prog_off;
            ++prog_c;
            prog_in_chunk = false;
        }
        if (prog_au_index != total_samples) return fail(ReadResult::Invalid, "chunk sample total mismatch");
        // Reject trailing/unused stsc runs after the last chunk.
        if (prog_run_index + 1 < stsc.size()) return fail(ReadResult::Invalid, "unused stsc run");
        if (prog_stts_i + 1 < stts.size() || prog_stts_left != 0) return fail(ReadResult::Invalid, "stts leftover");
        if (prog_dts != info.total_duration_ticks) return fail(ReadResult::Invalid, "stts total mismatch");
        if (constant_sample_size) std::vector<uint32_t>().swap(sample_sizes);
        // Free temporary parser tables; retained compact state stays within the shared budget.
        std::vector<SttsRun>().swap(stts);
        std::vector<StscRun>().swap(stsc);
        std::vector<std::pair<int64_t, int64_t>>().swap(mdats);
        prog_build_started = false;
        prog_phase = 0;
        prog_ready = true;
        cursor = -1;
        return ReadResult::Ready;
    }

    void finalize_fragmented_header() {
        if (!trim_duration_known && info.presentation_end_ticks == 0 && info.total_duration_ticks > 0) {
            info.presentation_end_ticks = info.total_duration_ticks;
        }
        refresh_frames48();
    }

    ReadResult parse(const ByteStore& store, Need& need) {
        if (failed) return fail_result;
        if (header_done) return ReadResult::Ready;
        if (store.length() <= 0 || store.length() > kMaxResourceBytes) return fail(ReadResult::Invalid, "resource size");
        if (sniff_state == Sniff::Unknown) {
            int sn = sniff(store, need);
            if (sn < 0) {
                if (need.valid()) set_pin(0, std::min<int64_t>(store.length(), std::max<int64_t>(16, need.to)));
                return ReadResult::NeedBytes;
            }
            if (sn == 0) return fail(ReadResult::Unsupported, "not ISO-BMFF");
            sniff_state = Sniff::Iso;
            scan_pos = 0;
            sidx_file_len_hint = store.length();
        }
        const int64_t L = store.length();
        while (true) {
            if (work_ops >= call_limit()) {
                need = Need{};
                return yield_now();
            }
            if (have_moov && fragmented) {
                if (scan_pos >= L) {
                    header_done = true;
                    frag_eof = true;
                    linear_scan_done = true;
                    linear_scan_pos = L;
                    fragments_area_start = fragments_area_start > 0 ? fragments_area_start : scan_pos;
                    info.fragmented = true;
                    if (sidx_usable && !have_first_physical_moof) disable_sidx_hints();
                    std::vector<std::pair<int64_t, int64_t>>().swap(mdats);  // pre-moof mdats not needed
                    finalize_fragmented_header();
                    clear_pin();
                    return ReadResult::Ready;
                }
                Box b;
                int bh = read_box_header(store, scan_pos, b, need);
                if (bh == 0) {
                    if (need.valid()) {
                        set_pin(scan_pos, std::min<int64_t>(L, std::max<int64_t>(scan_pos + 16, need.to)));
                    }
                    return ReadResult::NeedBytes;
                }
                if (bh == 2) {
                    scan_pos = L;
                    continue;
                }
                if (bh != 1) return fail(ReadResult::Invalid, "top level box");
                {
                    ReadResult bc = count_top_seq(b.off);
                    if (bc == ReadResult::Yield) return yield_now();
                    if (bc != ReadResult::Ready) return fail(ReadResult::Invalid, "box cap");
                }
                if (b.type == FCC_sidx) {
                    if (b.size > kMaxSidxBytes) {
                        disable_sidx_hints();
                        scan_pos = b.off + b.size;
                        if (b.to_eof) scan_pos = L;
                        continue;
                    }
                    set_pin(b.off, b.off + b.size);
                    std::vector<uint8_t> buf;
                    Fetch f = read_box_bytes(store, b, need, buf, kMaxSidxBytes);
                    if (f == Fetch::Need) return ReadResult::NeedBytes;
                    if (f == Fetch::Bad) {
                        disable_sidx_hints();
                        scan_pos = b.off + b.size;
                        if (b.to_eof) scan_pos = L;
                        continue;
                    }
                    if (!parse_sidx(buf.data() + b.hdr, static_cast<size_t>(b.size - b.hdr), b.off + b.size)) {
                        // CPU-only continuation across successive index boxes: scan_pos stays on this box.
                        need = Need{};
                        return yield_now();
                    }
                    scan_pos = b.off + b.size;
                    continue;
                }
                if (b.type == FCC_styp || b.type == FCC_free || b.type == FCC_skip || b.type == FCC_wide ||
                    b.type == FCC_uuid) {
                    scan_pos = b.off + b.size;
                    if (b.to_eof) scan_pos = L;
                    continue;
                }
                if (b.type == FCC_moof) {
                    if (!have_first_physical_moof) {
                        have_first_physical_moof = true;
                        first_physical_moof = b.off;
                    }
                    header_done = true;
                    info.fragmented = true;
                    // H1: a hint list must be anchored at the first physical top-level moof. A reference
                    // inside a skipped free/skip box or before the physical fragment area is unusable.
                    if (sidx_usable) {
                        if (sidx_hints.empty() || sidx_hints.front().offset != first_physical_moof) {
                            disable_sidx_hints();
                        }
                    }
                    std::vector<std::pair<int64_t, int64_t>>().swap(mdats);  // pre-moof mdats not needed
                    finalize_fragmented_header();
                    clear_pin();
                    return ReadResult::Ready;
                }
                if (b.type == FCC_mdat) {
                    mdats.push_back({b.off + b.hdr, b.off + b.size});
                    scan_pos = b.off + b.size;
                    if (b.to_eof) scan_pos = L;
                    continue;
                }
                scan_pos = b.off + b.size;
                if (b.to_eof) scan_pos = L;
                continue;
            }
            if (scan_pos >= L) {
                if (!have_moov) return fail(ReadResult::Invalid, "missing moov");
                if (!moov_parsed) return fail(ReadResult::Invalid, "moov not parsed");
                if (!fragmented) {
                    ReadResult rr = build_progressive_map(store, need);
                    if (rr != ReadResult::Ready) return rr;
                }
                header_done = true;
                clear_pin();
                return ReadResult::Ready;
            }
            Box b;
            int bh = read_box_header(store, scan_pos, b, need);
            if (bh == 0) {
                if (need.valid()) {
                    set_pin(scan_pos, std::min<int64_t>(L, std::max<int64_t>(scan_pos + 16, need.to)));
                }
                return ReadResult::NeedBytes;
            }
            if (bh == 2) {
                scan_pos = L;
                continue;
            }
            if (bh != 1) return fail(ReadResult::Invalid, "top level box");
            {
                ReadResult bc = count_top_seq(b.off);
                if (bc == ReadResult::Yield) return yield_now();
                if (bc != ReadResult::Ready) return fail(ReadResult::Invalid, "box cap");
            }
            if (b.off == 0) {
                if (b.type != FCC_ftyp && b.type != FCC_free && b.type != FCC_skip && b.type != FCC_styp &&
                    b.type != FCC_sidx) {
                    return fail(ReadResult::Invalid, "first box not ftyp");
                }
            }
            if (b.type == FCC_ftyp) {
                if (have_ftyp) return fail(ReadResult::Invalid, "duplicate ftyp");
                if (b.size > kMaxFtypBytes || b.size < b.hdr + 8) return fail(ReadResult::Invalid, "ftyp size");
                set_pin(b.off, b.off + b.size);
                std::vector<uint8_t> fb;
                Fetch f = read_box_bytes(store, b, need, fb, kMaxFtypBytes);
                if (f == Fetch::Need) return ReadResult::NeedBytes;
                if (f == Fetch::Bad) return fail(ReadResult::Invalid, "ftyp bytes");
                if ((b.size - b.hdr - 8) % 4 != 0) return fail(ReadResult::Invalid, "ftyp brands");
                bool brand_ok = true;
                for (int64_t i = b.hdr; i < b.hdr + 4; ++i) {
                    const uint8_t c = fb[static_cast<size_t>(i)];
                    if (c < 0x20 || c > 0x7E) brand_ok = false;
                }
                if (!brand_ok) return fail(ReadResult::Invalid, "ftyp brand");
                have_ftyp = true;
                scan_pos = b.off + b.size;
                if (b.to_eof) scan_pos = L;
                continue;
            }
            if (b.type == FCC_moov) {
                if (have_moov) return fail(ReadResult::Invalid, "duplicate moov");
                if (b.size > kMaxMoovBytes) return fail(ReadResult::Unsupported, "moov too large");
                set_pin(b.off, b.off + b.size);
                std::vector<uint8_t> buf;
                Fetch f = read_box_bytes(store, b, need, buf, kMaxMoovBytes);
                if (f == Fetch::Need) return ReadResult::NeedBytes;
                if (f == Fetch::Bad) return fail(ReadResult::Invalid, "moov bytes");
                moov_off = b.off;
                moov_size = b.size;
                parse_moov(buf.data() + b.hdr, static_cast<size_t>(b.size - b.hdr), b.off + b.hdr);
                if (failed) return fail_result;
                if (!have_ftyp) return fail(ReadResult::Invalid, "missing ftyp before moov");
                have_moov = true;
                scan_pos = b.off + b.size;
                if (fragmented) {
                    fragments_area_start = scan_pos;
                    linear_scan_started = false;
                    validate_started = false;
                    first_nonempty_proven = false;
                    first_nonempty_moof = -1;
                    prefix_started = false;
                    prefix_scan_pos = -1;
                    validated_sample_total = -1;
                    fm = FirstMissingState{};
                }
                continue;
            }
            if (b.type == FCC_mdat) {
                mdats.push_back({b.off + b.hdr, b.off + b.size});
                scan_pos = b.off + b.size;
                if (b.to_eof) scan_pos = L;
                continue;
            }
            if (!have_moov && !have_ftyp && (b.type == FCC_free || b.type == FCC_skip || b.type == FCC_styp ||
                                             b.type == FCC_sidx)) {
                scan_pos = b.off + b.size;
                if (b.to_eof) scan_pos = L;
                continue;
            }
            scan_pos = b.off + b.size;
            if (b.to_eof) scan_pos = L;
        }
    }

    ReadResult locate(const ByteStore& store, int64_t frame48, AccessUnit& au, Need& need) {
        if (failed) return fail_result;
        if (!header_done) {
            ReadResult r = parse(store, need);
            if (r != ReadResult::Ready) return r;
        }
        if (frame48 < 0) frame48 = 0;
        int64_t media_ticks = 0;
        if (!mp4_frames48_to_ticks(frame48, timescale, &media_ticks)) {
            return fail(ReadResult::Invalid, "tick overflow");
        }
        int64_t t = 0;
        if (add_overflow(trim_origin_ticks, media_ticks, &t)) return fail(ReadResult::Invalid, "tick overflow");
        if (trim_duration_known) {
            int64_t max_t = 0;
            if (add_overflow(trim_origin_ticks, trim_duration_ticks, &max_t)) {
                return fail(ReadResult::Invalid, "trim overflow");
            }
            if (t > max_t) t = max_t;
        }
        return locate_internal(store, t, au, need, true);
    }

    ReadResult locate_media_tick(const ByteStore& store, int64_t media_tick, AccessUnit& au, Need& need) {
        if (failed) return fail_result;
        if (media_tick < 0) media_tick = 0;
        return locate_internal(store, media_tick, au, need, true);
    }

    ReadResult next(const ByteStore& store, AccessUnit& au, Need& need) {
        if (failed) return fail_result;
        if (!header_done) {
            ReadResult r = parse(store, need);
            if (r != ReadResult::Ready) return r;
        }
        if (!fragmented) {
            if (!prog_ready || total_samples == 0) return ReadResult::End;
            int64_t ni = cursor + 1;
            if (cursor < 0) ni = 0;
            if (ni < 0 || ni >= static_cast<int64_t>(total_samples)) {
                cursor = static_cast<int64_t>(total_samples) - 1;
                return ReadResult::End;
            }
            PackedAu p;
            if (!prog_sample_at(static_cast<size_t>(ni), &p)) {
                return fail(ReadResult::Invalid, "progressive sample lookup");
            }
            cursor = ni;
            au.offset = p.offset;
            au.dts = p.dts;
            au.duration = p.duration;
            au.size = p.size;
            located_ordinal = ni;
            located_src_pos = ni * 1024;
            return ReadResult::Ready;
        }
        size_t slot_idx = frags.size();
        if (!cursor_valid) {
            // R3: the cursor may only start at the first non-empty fragment once an authoritative walk
            // proved it from the head. Never pick an arbitrary cached/hinted later slot.
            while (!first_nonempty_proven) {
                size_t si = 0;
                ReadResult r = linear_discover_next(store, need, &si);
                if (r == ReadResult::NeedBytes) return r;
                if (r == ReadResult::End) {
                    end_reached = true;
                    frag_eof = true;
                    return ReadResult::End;
                }
                if (r != ReadResult::Ready) return r;
                if (!can_work(1)) return yield_now();
                work_tick();
            }
            const size_t fi = find_slot_by_offset(first_nonempty_moof);
            if (fi >= frags.size() || frags[fi].sample_count == 0) {
                return fail(ReadResult::Invalid, "first nonempty slot missing");
            }
            cursor_valid = true;
            cursor_moof = first_nonempty_moof;
            cursor_sample = -1;
        }
        slot_idx = find_slot_by_offset(cursor_moof);
        if (slot_idx == frags.size()) return fail(ReadResult::Invalid, "cursor slot missing");
        for (;;) {
            if (slot_idx >= frags.size()) return ReadResult::End;
            const int64_t slot_moof = frags[slot_idx].moof_offset;
            const int64_t next_sample = cursor_sample + 1;
            const bool exhausted =
                next_sample >= 0 && static_cast<uint64_t>(next_sample) >= frags[slot_idx].sample_count;
            if (!exhausted) {
                ReadResult gr = ensure_slot_grid(store, slot_idx, need);
                if (gr == ReadResult::NeedBytes) return gr;
                if (gr != ReadResult::Ready) return gr;
                slot_idx = find_slot_by_offset(slot_moof);
                if (slot_idx >= frags.size()) return fail(ReadResult::Invalid, "cursor slot missing");
                ReadResult lr = load_slot_samples(store, slot_idx, need);
                if (lr == ReadResult::NeedBytes) return lr;
                if (lr != ReadResult::Ready) return lr;
                const int64_t ns = cursor_sample + 1;
                if (ns >= 0 && static_cast<uint64_t>(ns) < frags[slot_idx].sample_count) {
                    cursor_sample = ns;
                    if (!slot_grid_valid(frags[slot_idx])) return fail(ReadResult::Invalid, "slot grid missing");
                    const PackedAu& p = frags[slot_idx].samples[static_cast<size_t>(ns)];
                    au.offset = p.offset;
                    au.dts = p.dts;
                    au.duration = p.duration;
                    au.size = p.size;
                    const int64_t au_index = slot_grid_au(frags[slot_idx]) + ns;
                    located_ordinal = au_index;
                    located_src_pos = au_index * 1024;
                    clear_pin();
                    return ReadResult::Ready;
                }
            }
            // Exhausted predecessor: advance using retained metadata only (no detail reload that could clear
            // a suspended successor parse's pending state).
            size_t next_slot = frags.size();
            ReadResult sr = successor_slot(store, slot_idx, &next_slot, need);
            if (sr == ReadResult::NeedBytes) return sr;
            if (sr == ReadResult::End) {
                end_reached = true;
                frag_eof = true;
                clear_pin();
                return ReadResult::End;
            }
            if (sr != ReadResult::Ready) return sr;
            if (next_slot >= frags.size() || next_slot == slot_idx) {
                end_reached = true;
                frag_eof = true;
                clear_pin();
                return ReadResult::End;
            }
            slot_idx = next_slot;
            cursor_moof = frags[slot_idx].moof_offset;
            cursor_sample = -1;
            if (frags[slot_idx].sample_count == 0) continue;
        }
    }

    ReadResult validate_all(const ByteStore& store, Need& need) {
        if (failed) return fail_result;
        if (!header_done) {
            ReadResult r = parse(store, need);
            if (r != ReadResult::Ready) return r;
        }
        if (!fragmented) {
            if (!prog_ready || total_samples == 0) return fail(ReadResult::Invalid, "no samples");
            if (!total_proven || !presentation_exact) return fail(ReadResult::Invalid, "incomplete progressive map");
            validated_all = true;
            return ReadResult::Ready;
        }
        if (!validate_started) {
            validate_started = true;
            validate_scan_pos = fragments_area_start;
            validate_any = false;
            validate_prev_end = 0;
            validate_next_au = 0;
            validate_sample_total = 0;
            validate_done = false;
        }
        const int64_t L = store.length();
        while (!validate_done) {
            if (validate_scan_pos >= L) {
                validate_done = true;
                break;
            }
            if (work_ops >= call_limit()) return yield_now();
            Box b;
            int bh = read_box_header(store, validate_scan_pos, b, need);
            if (bh == 0) {
                if (need.valid()) {
                    set_pin(validate_scan_pos,
                            std::min<int64_t>(L, std::max<int64_t>(validate_scan_pos + 16, need.to)));
                }
                return ReadResult::NeedBytes;
            }
            if (bh == 2) { validate_done = true; break; }
            if (bh != 1) return fail(ReadResult::Invalid, "top level box");
            {
                ReadResult bc = count_top_seq(b.off);
                if (bc == ReadResult::Yield) return yield_now();
                if (bc != ReadResult::Ready) return fail(ReadResult::Invalid, "box cap");
            }
            work_tick();
            if (b.type == FCC_moof) {
                const int64_t slot_moof = b.off;
                size_t existing = find_slot_by_offset(b.off);
                size_t idx = existing;
                if (existing == frags.size()) {
                    FragSlot* slotp = nullptr;
                    int pr = parse_fragment_at(store, b.off, validate_prev_end, validate_any, &slotp, need,
                                               true, true, true);
                    if (pr == 0) return ReadResult::NeedBytes;
                    if (pr == -1) return failed ? fail_result : fail(ReadResult::Invalid, "fragment structure");
                    if (pr == -2) return failed ? fail_result : fail(ReadResult::Unsupported, "unsupported fragment");
                    if (pr == -3) return fail(ReadResult::Invalid, "fragment tfdt missing");
                    if (pr == -4) return yield_now();
                    ReadResult ir = insert_pending_slot(&idx);
                    if (ir != ReadResult::Ready) return ir;
                }
                idx = find_slot_by_offset(slot_moof);
                if (idx >= frags.size()) return fail(ReadResult::Invalid, "validate slot missing");
                if (frags[idx].sample_count > 0) {
                    int64_t au = -1;
                    if (validate_any) {
                        if (frags[idx].dts_begin != validate_prev_end) {
                            return fail(ReadResult::Invalid, "fragment timeline gap");
                        }
                        au = validate_next_au;
                    } else {
                        if (frags[idx].dts_begin != 0) {
                            if (!(have_edit_trim && trim_origin_ticks >= frags[idx].dts_begin)) {
                                return fail(ReadResult::Invalid, "nonzero first fragment tfdt without matching edit");
                            }
                        }
                        if (frags[idx].dts_begin == 0) {
                            au = 0;
                        } else {
                            GridMatch gm =
                                lc_grid_index_from_tick(frags[idx].dts_begin, sample_rate, timescale, &au);
                            if (gm == GridMatch::None) return fail(ReadResult::Invalid, "AAC timestamp outside LC grid");
                            if (gm == GridMatch::Ambiguous) {
                                return fail(ReadResult::Unsupported, "ambiguous AAC grid base");
                            }
                        }
                    }
                    ReadResult gr = assign_slot_grid(store, idx, au, need, true);
                    if (gr != ReadResult::Ready) return gr;
                    idx = find_slot_by_offset(slot_moof);
                    if (idx >= frags.size()) return fail(ReadResult::Invalid, "validate slot missing");
                    if (!validate_any) {
                        first_nonempty_moof = slot_moof;
                        first_nonempty_proven = true;
                        first_grid_au = au;
                        note_first_recorded(frags[idx].dts_begin, au);
                    }
                    validate_any = true;
                    validate_prev_end = frags[idx].dts_end;
                    validate_next_au = au + static_cast<int64_t>(frags[idx].sample_count);
                    if (static_cast<int64_t>(frags[idx].sample_count) > kMaxAuEntries - validate_sample_total) {
                        return fail(ReadResult::Unsupported, "AU cap");
                    }
                    validate_sample_total += static_cast<int64_t>(frags[idx].sample_count);
                }
                validate_scan_pos = frags[idx].moof_offset + frags[idx].byte_size;
                continue;
            }
            if (b.off + b.size <= b.off) return fail(ReadResult::Invalid, "box overflow");
            validate_scan_pos = b.off + b.size;
            if (b.to_eof) validate_done = true;
        }
        if (!validate_any) return fail(ReadResult::Invalid, "no samples");
        const int64_t total_end = validate_prev_end;
        if (total_end <= 0 || total_end > max_duration_ticks(timescale)) {
            return fail(ReadResult::Invalid, "fragment duration");
        }
        total_proven = true;
        info.total_duration_ticks = total_end;
        if (validate_sample_total <= 0 || validate_sample_total > kMaxAuEntries ||
            validate_sample_total > INT64_MAX / 1024) {
            return fail(ReadResult::Invalid, "fragment sample total");
        }
        total_src_frames = validate_sample_total * 1024;
        validated_sample_total = validate_sample_total;
        if (have_edit_trim) {
            if (trim_origin_ticks >= total_end) return fail(ReadResult::Invalid, "trim beyond media");
            int64_t pend = 0;
            if (add_overflow(trim_origin_ticks, trim_duration_ticks, &pend) || pend > total_end) {
                return fail(ReadResult::Invalid, "edit exceeds media");
            }
            info.presentation_end_ticks = pend;
            trim_applied = true;
            trim_duration_proven = true;
            presentation_frames_exact_src = -1;
        } else if (have_itun_candidate) {
            // H6/R11: prove delay + original + padding against the exact integral AU source-frame count
            // before committing the optional trim.
            int64_t run = 0, sum = 0;
            if (add_overflow(itun_delay_samples, itun_original_samples, &run) ||
                add_overflow(run, itun_padding_samples, &sum) || sum != total_src_frames) {
                return fail(ReadResult::Invalid, "iTunSMPB inconsistent media length");
            }
            int64_t pend = 0;
            if (trim_origin_ticks > total_end + kGridToleranceTicks ||
                add_overflow(trim_origin_ticks, trim_duration_ticks, &pend) ||
                pend > total_end + kGridToleranceTicks) {
                return fail(ReadResult::Invalid, "iTunSMPB exceeds media");
            }
            if (pend > total_end) pend = total_end;
            info.presentation_end_ticks = pend;
            trim_applied = true;
            trim_duration_proven = true;
            presentation_frames_exact_src = itun_original_samples;
            trim_origin_src_frames = itun_delay_samples;
        } else {
            info.presentation_end_ticks = total_end;
            trim_applied = false;
            presentation_frames_exact_src = total_src_frames;
        }
        presentation_exact = true;
        refresh_frames48();
        {
            ReadResult cr = check_presentation_bounds();
            if (cr != ReadResult::Ready) return cr;
        }
        validated_all = true;
        frag_eof = true;
        clear_pin();
        return ReadResult::Ready;
    }
    ReadResult first_missing(const ByteStore& store, int64_t from_frame, int64_t to_frame, int64_t* miss_from,
                             int64_t* miss_to, Need& need) {
        *miss_from = -1;
        *miss_to = -1;
        if (failed) return fail_result;
        if (!header_done) {
            ReadResult r = parse(store, need);
            if (r != ReadResult::Ready) return r;
        }
        if (from_frame < 0) from_frame = 0;
        if (to_frame < from_frame) to_frame = from_frame;
        if (fm.active && (fm.from_frame != from_frame || fm.to_frame != to_frame || fm.fragmented != fragmented)) {
            fm = FirstMissingState{};
        }
        if (!fm.active) {
            int64_t t0 = 0, t1 = 0;
            if (!mp4_frames48_to_ticks(from_frame, timescale, &t0) ||
                !mp4_frames48_to_ticks(to_frame, timescale, &t1)) {
                return fail(ReadResult::Invalid, "tick overflow");
            }
            // R13: frame 0 starts at the SAME bounded media preroll as decode, not at tick 0 (which would
            // fetch an entire discarded prefix for a long-origin edit). locate/map then clamp to the first
            // real AU if the edit covers it. Pre-trim AUs inside this preroll stay included (M-G).
            if (from_frame == 0) {
                int64_t preroll_ticks = 0;
                if (!convert_ticks(4 * 1024 + 128, static_cast<uint32_t>(sample_rate), timescale,
                                   &preroll_ticks)) {
                    preroll_ticks = 0;
                }
                t0 = trim_origin_ticks > preroll_ticks ? trim_origin_ticks - preroll_ticks : 0;
            } else if (add_overflow(trim_origin_ticks, t0, &t0)) {
                return fail(ReadResult::Invalid, "tick overflow");
            }
            if (add_overflow(trim_origin_ticks, t1, &t1)) {
                return fail(ReadResult::Invalid, "tick overflow");
            }
            if (trim_duration_known) {
                int64_t max_t = 0;
                if (add_overflow(trim_origin_ticks, trim_duration_ticks, &max_t)) {
                    return fail(ReadResult::Invalid, "trim overflow");
                }
                if (t0 > max_t) t0 = max_t;
                // Do not clamp t1 to the edit boundary: the track preload deliberately extends the request
                // by bounded decoder/filter lookahead beyond the presentation end (H10) so decode does not
                // stall waiting for trailing AUs that were never prefetched.
            }
            fm.active = true;
            fm.from_frame = from_frame;
            fm.to_frame = to_frame;
            fm.t0 = t0;
            fm.t1 = t1;
            fm.fragmented = fragmented;
        }
        const int64_t t0 = fm.t0;
        const int64_t t1 = fm.t1;
        auto finish_no_miss = [&]() -> ReadResult {
            fm = FirstMissingState{};
            clear_pin();
            return ReadResult::Ready;
        };
        if (!fragmented) {
            if (!prog_ready || total_samples == 0) return finish_no_miss();
            if (!fm.prog_started) {
                const size_t lo = prog_upper_bound_dts(t0);
                fm.prog_i = lo == 0 ? 0 : lo - 1;
                fm.prog_started = true;
            }
            while (fm.prog_i < total_samples) {
                if (work_ops >= call_limit()) return yield_now();
                const size_t i = fm.prog_i;
                PackedAu au;
                if (!prog_sample_at(i, &au)) return fail(ReadResult::Invalid, "progressive sample lookup");
                if (au.dts > t1) return finish_no_miss();
                if (au.dts + static_cast<int64_t>(au.duration) <= t0) {
                    ++fm.prog_i;
                    work_tick();
                    continue;
                }
                if (!store.has(au.offset, au.offset + static_cast<int64_t>(au.size))) {
                    if (work_ops > 0 && work_over(4120)) return yield_now();
                    *miss_from = au.offset;
                    int64_t run_end = au.offset + static_cast<int64_t>(au.size);
                    // Coalesce following contiguous missing AUs inside the window (bounded).
                    for (size_t j = i + 1; j < total_samples && j - i < 4096; ++j) {
                        work_tick();
                        PackedAu nx;
                        if (!prog_sample_at(j, &nx)) break;
                        if (nx.dts > t1) break;
                        if (nx.offset != run_end) break;
                        if (store.has(nx.offset, nx.offset + static_cast<int64_t>(nx.size))) break;
                        run_end = nx.offset + static_cast<int64_t>(nx.size);
                    }
                    *miss_to = run_end;
                    fm = FirstMissingState{};
                    clear_pin();
                    return ReadResult::Ready;
                }
                ++fm.prog_i;
                work_tick();
            }
            return finish_no_miss();
        }
        // Fragmented: locate starting slot/sample without cursor, then walk successors.
        if (!fm.frag_started) {
            size_t slot = 0;
            int64_t sample = 0;
            ReadResult r = locate_tick_internal(store, t0, &slot, &sample, need);
            if (r == ReadResult::NeedBytes) return r;
            if (r == ReadResult::Yield) return r;
            if (r == ReadResult::Invalid || r == ReadResult::Unsupported) return r;
            if (r != ReadResult::Ready) return r;
            if (slot >= frags.size()) return finish_no_miss();
            fm.slot_moof = frags[slot].moof_offset;
            fm.sample = sample;
            fm.frag_started = true;
            fm.guard = 0;
        }
        for (;;) {
            if (fm.guard > kMaxBoxes) break;
            if (work_ops >= call_limit()) return yield_now();
            size_t slot = find_slot_by_offset(fm.slot_moof);
            if (slot >= frags.size()) return fail(ReadResult::Invalid, "missing slot");
            const bool need_detail =
                fm.sample >= 0 && static_cast<uint64_t>(fm.sample) < frags[slot].sample_count;
            if (need_detail) {
                ReadResult gr = ensure_slot_grid(store, slot, need);
                if (gr == ReadResult::NeedBytes) return gr;
                if (gr == ReadResult::Yield) return gr;
                if (gr != ReadResult::Ready) return gr;
                slot = find_slot_by_offset(fm.slot_moof);
                if (slot >= frags.size()) return fail(ReadResult::Invalid, "missing slot");
                ReadResult lr = load_slot_samples(store, slot, need);
                if (lr == ReadResult::NeedBytes) return lr;
                if (lr == ReadResult::Yield) return lr;
                if (lr != ReadResult::Ready) return lr;
                const auto& smp = frags[slot].samples;
                while (fm.sample >= 0 && static_cast<size_t>(fm.sample) < smp.size()) {
                    if (work_ops >= call_limit()) return yield_now();
                    const PackedAu& au = smp[static_cast<size_t>(fm.sample)];
                    if (au.dts > t1) return finish_no_miss();
                    if (au.dts + static_cast<int64_t>(au.duration) <= t0) {
                        ++fm.sample;
                        work_tick();
                        continue;
                    }
                    if (!store.has(au.offset, au.offset + static_cast<int64_t>(au.size))) {
                        if (work_ops > 0 && work_over(4120)) return yield_now();
                        *miss_from = au.offset;
                        int64_t run_end = au.offset + static_cast<int64_t>(au.size);
                        int64_t j = fm.sample + 1;
                        int frames_scanned = 0;
                        for (; j >= 0 && static_cast<size_t>(j) < smp.size() && frames_scanned < 4096;
                             ++j, ++frames_scanned) {
                            work_tick();
                            const PackedAu& nx = smp[static_cast<size_t>(j)];
                            if (nx.dts > t1) break;
                            if (nx.offset != run_end) break;
                            if (store.has(nx.offset, nx.offset + static_cast<int64_t>(nx.size))) break;
                            run_end = nx.offset + static_cast<int64_t>(nx.size);
                        }
                        *miss_to = run_end;
                        fm = FirstMissingState{};
                        clear_pin();
                        return ReadResult::Ready;
                    }
                    ++fm.sample;
                    work_tick();
                }
            }
            // Move to successor slot for the rest of the window (exhausted predecessor metadata only).
            size_t next = frags.size();
            ReadResult sr = successor_slot(store, slot, &next, need);
            if (sr == ReadResult::End) return finish_no_miss();
            if (sr == ReadResult::Yield) return sr;
            if (sr != ReadResult::Ready) return sr;
            if (next >= frags.size()) return finish_no_miss();
            fm.slot_moof = frags[next].moof_offset;
            fm.sample = 0;
            ++fm.guard;
            if (frags[next].sample_count == 0) continue;
            if (frags[next].dts_begin > t1) return finish_no_miss();
        }
        return finish_no_miss();
    }

    bool au_byte_span(const ByteStore& store, int64_t from_frame, int64_t to_frame, int64_t* start_byte,
                      int64_t* end_byte) {
        if (!start_byte || !end_byte || failed || !header_done) return false;
        if (from_frame < 0) from_frame = 0;
        if (to_frame < from_frame) to_frame = from_frame;
        int64_t t0 = 0, t1 = 0;
        if (!mp4_frames48_to_ticks(from_frame, timescale, &t0) ||
            !mp4_frames48_to_ticks(to_frame, timescale, &t1)) {
            return false;
        }
        if (from_frame == 0) {
            int64_t preroll_ticks = 0;
            if (!convert_ticks(4 * 1024 + 128, static_cast<uint32_t>(sample_rate), timescale, &preroll_ticks)) {
                preroll_ticks = 0;
            }
            t0 = trim_origin_ticks > preroll_ticks ? trim_origin_ticks - preroll_ticks : 0;
        } else if (add_overflow(trim_origin_ticks, t0, &t0)) {
            return false;
        }
        if (add_overflow(trim_origin_ticks, t1, &t1)) return false;
        int64_t lo = INT64_MAX, hi = -1;
        if (!fragmented) {
            if (!prog_ready || total_samples == 0) return false;
            const size_t l = prog_upper_bound_dts(t0);
            const size_t idx = l == 0 ? 0 : l - 1;
            const size_t end_idx = prog_upper_bound_dts(t1);
            if (end_idx <= idx || idx >= total_samples) return false;
            PackedAu first, last;
            if (!prog_sample_at(idx, &first) || !prog_sample_at(end_idx - 1, &last)) return false;
            lo = first.offset;
            hi = last.offset + static_cast<int64_t>(last.size);
        } else {
            // Read-only span from already parsed metadata; never parse, mutate or fail the index.
            for (const auto& fs : frags) {
                if (fs.sample_count == 0) continue;
                if (fs.dts_end <= t0) continue;
                if (fs.dts_begin > t1) break;
                if (fs.samples_loaded) {
                    for (const auto& au : fs.samples) {
                        if (au.dts > t1) break;
                        if (au.dts + static_cast<int64_t>(au.duration) <= t0) continue;
                        lo = std::min(lo, au.offset);
                        hi = std::max(hi, au.offset + static_cast<int64_t>(au.size));
                    }
                } else {
                    lo = std::min(lo, fs.moof_offset);
                    hi = std::max(hi, fs.moof_offset + fs.byte_size);
                }
            }
        }
        if (hi <= lo) return false;
        *start_byte = lo;
        *end_byte = hi;
        (void)store;
        return true;
    }

    ReadResult reconcile_fragmented_eof(int64_t total_end, int64_t* frames48, int64_t* end_ticks) {
        if (frames48) *frames48 = 0;
        if (end_ticks) *end_ticks = 0;
        if (failed) return fail_result;
        if (!fragmented) return fail(ReadResult::Invalid, "not fragmented");
        if (total_end <= 0 || total_end > max_duration_ticks(timescale)) {
            return fail(ReadResult::Invalid, "fragment duration");
        }
        total_proven = true;
        info.total_duration_ticks = total_end;
        int64_t total_au_count = 0;
        if (validate_done && validated_sample_total >= 0) {
            total_au_count = validated_sample_total;
        } else {
            for (const auto& fslot : frags) {
                if (fslot.sample_count > static_cast<uint64_t>(kMaxAuEntries - total_au_count)) {
                    return fail(ReadResult::Invalid, "fragment sample total");
                }
                total_au_count += static_cast<int64_t>(fslot.sample_count);
            }
        }
        if (total_au_count <= 0 || total_au_count > kMaxAuEntries || total_au_count > INT64_MAX / 1024) {
            return fail(ReadResult::Invalid, "fragment sample total");
        }
        total_src_frames = total_au_count * 1024;
        if (have_edit_trim) {
            if (trim_origin_ticks >= total_end) return fail(ReadResult::Invalid, "trim beyond media");
            int64_t pend = 0;
            if (add_overflow(trim_origin_ticks, trim_duration_ticks, &pend) || pend > total_end) {
                return fail(ReadResult::Invalid, "edit exceeds media");
            }
            info.presentation_end_ticks = pend;
            trim_applied = true;
            trim_duration_proven = true;
            presentation_frames_exact_src = -1;
        } else if (have_itun_candidate) {
            int64_t run = 0, sum = 0;
            if (add_overflow(itun_delay_samples, itun_original_samples, &run) ||
                add_overflow(run, itun_padding_samples, &sum) || sum != total_src_frames) {
                return fail(ReadResult::Invalid, "iTunSMPB inconsistent media length");
            }
            int64_t pend = 0;
            if (trim_origin_ticks > total_end + kGridToleranceTicks ||
                add_overflow(trim_origin_ticks, trim_duration_ticks, &pend) ||
                pend > total_end + kGridToleranceTicks) {
                return fail(ReadResult::Invalid, "iTunSMPB exceeds media");
            }
            if (pend > total_end) pend = total_end;
            info.presentation_end_ticks = pend;
            trim_applied = true;
            trim_duration_proven = true;
            presentation_frames_exact_src = itun_original_samples;
            trim_origin_src_frames = itun_delay_samples;
        } else {
            info.presentation_end_ticks = total_end;
            trim_applied = false;
            presentation_frames_exact_src = total_src_frames;
        }
        presentation_exact = true;
        refresh_frames48();
        {
            ReadResult cr = check_presentation_bounds();
            if (cr != ReadResult::Ready) return cr;
        }
        if (frames48) *frames48 = info.presentation_frames48;
        if (end_ticks) *end_ticks = info.presentation_end_ticks;
        return ReadResult::Ready;
    }
};

// ============================================================================================
// Public API
// ============================================================================================

Mp4Index::Mp4Index() : impl_(new Impl()) {}
Mp4Index::~Mp4Index() = default;

int Mp4Index::sniff(const ByteStore& store, Need& need) {
    const int64_t L = store.length();
    if (L < 8) {
        const int64_t want = std::min<int64_t>(8, L);
        if (want <= 0) return 0;
        auto g = store.first_gap(0, want);
        if (g.first < g.second) {
            need.from = g.first;
            need.to = g.second;
            return -1;
        }
        return 0;
    }
    auto g = store.first_gap(0, 8);
    if (g.first < g.second) {
        need.from = g.first;
        need.to = g.second;
        return -1;
    }
    uint8_t h[16];
    if (!store.read(0, h, 8)) return 0;
    if (h[0] == 0x1A && h[1] == 0x45 && h[2] == 0xDF && h[3] == 0xA3) return 0;  // EBML, not ISO
    const uint32_t size32 = be32(h);
    const uint32_t type = be32(h + 4);
    auto allowed_type = [](uint32_t t) {
        return t == FCC_ftyp || t == FCC_free || t == FCC_skip || t == FCC_styp || t == FCC_sidx;
    };
    if (!allowed_type(type)) return 0;
    int64_t hdr = 8;
    int64_t size = size32;
    if (size32 == 1) {
        g = store.first_gap(8, 16);
        if (g.first < g.second) {
            need.from = g.first;
            need.to = g.second;
            return -1;
        }
        if (!store.read(8, h + 8, 8)) return 0;
        const uint64_t large = be64(h + 8);
        if (large > static_cast<uint64_t>(L)) return 0;
        size = static_cast<int64_t>(large);
        hdr = 16;
    } else if (size32 == 0) {
        size = L;
    }
    if (size < hdr || size > L) return 0;
    return 1;
}

ReadResult Mp4Index::parse(const ByteStore& store, Need& need) {
    Impl::CallScope scope(impl_.get());
    need = Need{};
    ReadResult r = impl_->parse(store, need);
    if (r == ReadResult::Yield) need = Need{};
    return r;
}
ReadResult Mp4Index::locate(const ByteStore& store, int64_t frame48, AccessUnit& au, Need& need) {
    Impl::CallScope scope(impl_.get());
    need = Need{};
    ReadResult r = impl_->locate(store, frame48, au, need);
    if (r == ReadResult::Yield) need = Need{};
    return r;
}
ReadResult Mp4Index::locate_media_tick(const ByteStore& store, int64_t media_tick, AccessUnit& au, Need& need) {
    Impl::CallScope scope(impl_.get());
    need = Need{};
    ReadResult r = impl_->locate_media_tick(store, media_tick, au, need);
    if (r == ReadResult::Yield) need = Need{};
    return r;
}
ReadResult Mp4Index::next(const ByteStore& store, AccessUnit& au, Need& need) {
    Impl::CallScope scope(impl_.get());
    need = Need{};
    ReadResult r = impl_->next(store, au, need);
    if (r == ReadResult::Yield) need = Need{};
    return r;
}
ReadResult Mp4Index::validate_all(const ByteStore& store, Need& need) {
    Impl::CallScope scope(impl_.get());
    need = Need{};
    ReadResult r = impl_->validate_all(store, need);
    if (r == ReadResult::Yield) need = Need{};
    return r;
}
ReadResult Mp4Index::first_missing(const ByteStore& store, int64_t from_frame48, int64_t to_frame48,
                                   int64_t* miss_from, int64_t* miss_to, Need& need) {
    Impl::CallScope scope(impl_.get());
    need = Need{};
    ReadResult r = impl_->first_missing(store, from_frame48, to_frame48, miss_from, miss_to, need);
    if (r == ReadResult::Yield) need = Need{};
    return r;
}
bool Mp4Index::au_byte_span(const ByteStore& store, int64_t from_frame48, int64_t to_frame48, int64_t* start_byte,
                            int64_t* end_byte) {
    return impl_->au_byte_span(store, from_frame48, to_frame48, start_byte, end_byte);
}
bool Mp4Index::ready() const { return impl_->header_done; }
const Mp4Info& Mp4Index::info() const { return impl_->info; }
const std::string& Mp4Index::last_error() const { return impl_->error; }
bool Mp4Index::presentation_length_exact() const { return impl_->presentation_exact; }
bool Mp4Index::has_edit_trim() const { return impl_->have_edit_trim; }
int64_t Mp4Index::trim_origin_ticks() const { return impl_->trim_origin_ticks; }
int64_t Mp4Index::trim_origin_source_frames() const { return impl_->trim_origin_src_frames; }
int64_t Mp4Index::deferred_itun_frames48() const {
    if (!impl_->fragmented || impl_->have_edit_trim || !impl_->have_itun_candidate || impl_->trim_applied ||
        impl_->sample_rate <= 0 || impl_->itun_original_samples <= 0) {
        return -1;
    }
    int64_t frames = 0;
    if (!mp4_ticks_to_frames48(impl_->itun_original_samples, static_cast<uint32_t>(impl_->sample_rate), &frames)) {
        return -1;
    }
    return frames;
}
int64_t Mp4Index::last_au_ordinal() const { return impl_->located_ordinal; }
int64_t Mp4Index::last_au_source_pos() const { return impl_->located_src_pos; }
bool Mp4Index::active_pin(int64_t* from, int64_t* to) const {
    if (impl_->pin_to <= impl_->pin_from) return false;
    if (from) *from = impl_->pin_from;
    if (to) *to = impl_->pin_to;
    return true;
}
ReadResult Mp4Index::reconcile_fragmented_eof(int64_t total_end_ticks, int64_t* out_frames48,
                                              int64_t* out_end_ticks) {
    Impl::CallScope scope(impl_.get());
    return impl_->reconcile_fragmented_eof(total_end_ticks, out_frames48, out_end_ticks);
}
bool Mp4Index::has_deferred_itun_trim() const {
    return impl_->fragmented && !impl_->have_edit_trim && impl_->have_itun_candidate && !impl_->trim_applied;
}
int64_t Mp4Index::fragmented_total_end_ticks() const {
    int64_t end = -1;
    for (const auto& f : impl_->frags) {
        if (f.sample_count > 0 && f.dts_end > end) end = f.dts_end;
    }
    return end;
}
int64_t Mp4Index::media_frames48() const { return impl_->frames48_exact; }
int64_t Mp4Index::total_frames48() const { return impl_->info.lead_silence_frames48 + impl_->frames48_exact; }
int64_t Mp4Index::au_count() const {
    if (!impl_->fragmented) {
        return impl_->prog_ready ? static_cast<int64_t>(impl_->total_samples) : 0;
    }
    int64_t n = 0;
    for (const auto& f : impl_->frags) n += static_cast<int64_t>(f.sample_count);
    return n;
}
bool Mp4Index::eof() const {
    if (!impl_->fragmented) return true;
    return impl_->validate_done || impl_->linear_scan_done || impl_->frag_eof || impl_->end_reached;
}
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
int64_t Mp4Index::retained_index_bytes_for_test() const { return impl_->retained_index_bytes; }
#endif

}  // namespace xc
