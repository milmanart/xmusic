#include "mp4_demux.h"

#include <algorithm>
#include <atomic>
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
constexpr int64_t kMaxDurationTicks = 24ll * 3600 * 1000000;  // 24 h at any sane timescale (bounded per track)
constexpr int64_t kMaxSampleRate = 192000;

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
        out->type = type;
        out->off = base + static_cast<int64_t>(pos);
        out->hdr = static_cast<int64_t>(hdr);
        out->payload_off = out->off + out->hdr;
        out->size = static_cast<int64_t>(size);
        pos += static_cast<size_t>(size);
        return true;
    }
};

// ---- AAC-LC AudioSpecificConfig parsing ----
struct AscReader {
    const uint8_t* p;
    size_t nbits;
    size_t bit = 0;
    uint32_t get(int bits) {
        uint32_t v = 0;
        for (int i = 0; i < bits; ++i) {
            if (bit >= nbits) return v << (bits - 1 - i);
            uint8_t b = p[bit >> 3];
            v = (v << 1) | ((b >> (7 - (bit & 7))) & 1);
            ++bit;
        }
        return v;
    }
    size_t remaining() const { return bit < nbits ? nbits - bit : 0; }
};

int aac_rate_from_index(int idx) {
    static const int rates[16] = {96000, 88200, 64000, 48000, 44100, 32000, 24000, 22050,
                                  16000, 12000, 11025, 8000, 7350, 0, 0, 0};
    return (idx >= 0 && idx < 16) ? rates[idx] : 0;
}

// Parses ASC. Supports AAC-LC only (object type 2); reports Unsupported for HE/PS/other profiles.
ReadResult parse_asc(const uint8_t* asc, uint32_t len, int* rate, int* channels, int* object_type,
                     std::string* err) {
    if (len < 2 || len > kMaxAscBytes) { *err = "ASC length"; return ReadResult::Invalid; }
    AscReader r{asc, static_cast<size_t>(len) * 8, 0};
    uint32_t aot = r.get(5);
    if (aot == 31) { *err = "ASC extended object type"; return ReadResult::Unsupported; }
    int sfi = static_cast<int>(r.get(4));
    int sr = 0;
    if (sfi == 15) sr = static_cast<int>(r.get(24));
    else sr = aac_rate_from_index(sfi);
    int chcfg = static_cast<int>(r.get(4));
    if (aot != 2) {
        // 5 = SBR, 29 = PS, anything else: unsupported in 3a (HE stays disabled until an HE fixture passes).
        *err = "AAC profile not supported";
        return ReadResult::Unsupported;
    }
    if (sr < 8000 || sr > 48000) {
        // The Windows AAC decoder supports 8..48 kHz; keep the supported core rates.
        *err = "ASC sample rate";
        return ReadResult::Unsupported;
    }
    int chans = 0;
    if (chcfg == 1) chans = 1;
    else if (chcfg == 2) chans = 2;
    else { *err = "ASC channel configuration"; return ReadResult::Unsupported; }
    // GASpecificConfig
    uint32_t frame_len_flag = r.get(1);
    uint32_t depends = r.get(1);
    if (depends) r.get(14);
    uint32_t ext = r.get(1);
    if (ext) {
        // extensionAudioObjectType / SBR present: fail closed.
        *err = "AAC extension flag";
        return ReadResult::Unsupported;
    }
    if (frame_len_flag != 0) { *err = "960-frame AAC"; return ReadResult::Unsupported; }
    // Explicit backward-compatible SBR signaling (syncExtensionType 0x2b7) => HE, unsupported.
    if (r.remaining() >= 16) {
        uint32_t sync = r.get(11);
        if (sync == 0x2B7) {
            uint32_t ext_aot = r.get(5);
            if (ext_aot == 5) { *err = "HE-AAC signaled"; return ReadResult::Unsupported; }
        }
    }
    *rate = sr;
    *channels = chans;
    *object_type = 2;
    return ReadResult::Ready;
}

}  // namespace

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
    int64_t lead_silence_movie_ticks = 0;

    // top-level scan state
    int64_t scan_pos = 0;
    int64_t boxes_seen = 0;
    bool have_ftyp = false;
    bool have_moov = false;
    int64_t moov_off = -1, moov_size = 0;
    std::vector<std::pair<int64_t, int64_t>> mdats;  // payload ranges
    bool moov_parsed = false;
    bool fragmented = false;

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

    // progressive map
    std::vector<AccessUnit> aus;
    int64_t cursor = -1;  // last located/returned index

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

    // fragmented state
    struct FragSlot {
        int64_t moof_offset = 0;
        int64_t byte_size = 0;       // moof + following mdats (sidx referenced_size when from sidx)
        int64_t sidx_time_start = 0; // ticks (media timescale) hint
        int64_t sidx_time_duration = 0;
        bool from_sidx = false;
        bool parsed = false;
        bool parsing = false;
        std::vector<AccessUnit> samples;
        int64_t dts_begin = 0;
        int64_t dts_end = 0;
    };
    std::vector<FragSlot> frags;
    struct SidxRef { int64_t offset = 0; int64_t size = 0; int64_t time = 0; int64_t duration = 0; };
    bool sidx_present = false;
    bool sidx_usable = false;
    int64_t sidx_box_end = 0;
    uint32_t sidx_timescale = 0;
    int64_t sidx_earliest = 0;
    int64_t sidx_first_offset = 0;
    std::vector<SidxRef> sidx_refs;
    int64_t frag_scan_pos = 0;  // top-level scan position for sequential discovery
    bool frag_eof = false;
    bool frag_any_parsed = false;
    int64_t frag_expected_dts = -1;  // expected next fragment base dts
    int64_t frag_max_end_dts = 0;
    int64_t frag_sample_total = 0;
    bool frag_timeline_started = false;
    int frag_cursor = -1;      // slot index
    int sample_cursor = -1;    // sample index; -1 = pending parse/first
    bool end_reached = false;
    bool validated_all = false;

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
        ChildIter it{data, len, 0, payload_off, false};
        RawBox b;
        bool seen_mvhd = false;
        while (it.next(&b)) {
            if (boxes_seen++ > kMaxBoxes) { fail(ReadResult::Invalid, "box cap"); return; }
            if (b.type == fourcc("mvhd")) {
                Slice s{data + (b.payload_off - payload_off), static_cast<size_t>(b.size - b.hdr), 0, true};
                uint8_t ver = s.u8();
                s.skip(3);
                if (ver == 1) {
                    s.skip(8 + 8);
                    movie_timescale = s.u32();
                    movie_duration = static_cast<int64_t>(s.u64());
                } else if (ver == 0) {
                    s.skip(4 + 4);
                    movie_timescale = s.u32();
                    movie_duration = static_cast<int64_t>(s.u32());
                } else { fail(ReadResult::Invalid, "mvhd version"); return; }
                if (!s.ok || movie_timescale == 0) { fail(ReadResult::Invalid, "mvhd"); return; }
                have_movie_timescale = true;
                seen_mvhd = true;
            } else if (b.type == fourcc("trak")) {
                parse_trak(data + (b.payload_off - payload_off), static_cast<size_t>(b.size - b.hdr), payload_off + (b.payload_off - payload_off));
                if (failed) return;
            } else if (b.type == fourcc("mvex")) {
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
        } else {
            if (total_samples == 0) {
                fail(ReadResult::Invalid, "empty sample table");
                return;
            }
        }
        // Edit list / iTunSMPB resolution.
        if (elst_unsupported) { fail(ReadResult::Unsupported, "unsupported edit list"); return; }
        if (elst_entries > 2) { fail(ReadResult::Unsupported, "too many edits"); return; }
        if (have_elst && elst_media_time >= 0) {
            have_edit_trim = true;
            trim_origin_ticks = elst_media_time;
            if (movie_timescale == 0) { fail(ReadResult::Invalid, "edit timescale"); return; }
            // media edit duration is in movie timescale -> convert to media ticks (nearest).
            int64_t seg = elst_segment_duration;
            int64_t q = seg / movie_timescale;
            int64_t r = seg % movie_timescale;
            int64_t dq = 0;
            if (mul_overflow(q, timescale, &dq)) { fail(ReadResult::Invalid, "edit duration overflow"); return; }
            int64_t dr = 0;
            if (mul_overflow(r, timescale, &dr)) { fail(ReadResult::Invalid, "edit duration overflow"); return; }
            int64_t dur = dq + (dr + movie_timescale / 2) / movie_timescale;
            if (dur <= 0) { fail(ReadResult::Invalid, "edit duration"); return; }
            trim_duration_ticks = dur;
            trim_duration_known = true;
            if (elst_has_empty) {
                int64_t lq = elst_empty_duration / movie_timescale;
                int64_t lr = elst_empty_duration % movie_timescale;
                int64_t lq48 = 0, lr48 = 0;
                if (mul_overflow(lq, 48000, &lq48) || mul_overflow(lr, 48000, &lr48)) {
                    fail(ReadResult::Invalid, "empty edit overflow");
                    return;
                }
                info.lead_silence_frames48 = lq48 + (lr48 + movie_timescale / 2) / movie_timescale;
                if (info.lead_silence_frames48 > 24ll * 3600 * 48000) {
                    fail(ReadResult::Invalid, "empty edit too long");
                    return;
                }
            }
            have_trim = true;
        } else if (have_itun) {
            // iTunSMPB only when no usable edit exists.
            if (itun_delay > 1000000 || itun_padding > 1000000 || itun_original == 0) {
                fail(ReadResult::Invalid, "iTunSMPB values");
                return;
            }
            uint64_t origin = itun_delay * static_cast<uint64_t>(timescale) / static_cast<uint64_t>(sample_rate);
            uint64_t dur = itun_original * static_cast<uint64_t>(timescale) / static_cast<uint64_t>(sample_rate);
            if (origin > static_cast<uint64_t>(INT64_MAX) || dur == 0) { fail(ReadResult::Invalid, "iTunSMPB"); return; }
            trim_origin_ticks = static_cast<int64_t>(origin);
            trim_duration_ticks = static_cast<int64_t>(dur);
            trim_duration_known = true;
            have_trim = true;
            have_itun_trim = true;
        } else {
            // No trim: presentation starts at media 0 and runs to the end of media.
            have_trim = false;
            trim_origin_ticks = 0;
            trim_duration_known = false;
        }
        info.trim_start_ticks = trim_origin_ticks;
        if (fragmented) {
            // Provisional total duration from mehd/mvhd/sidx; refined when fragments are parsed.
            int64_t total = 0;
            if (have_mehd && movie_timescale) {
                int64_t q = mehd_duration / movie_timescale;
                int64_t r = mehd_duration % movie_timescale;
                total = q * timescale + (r * timescale + movie_timescale / 2) / movie_timescale;
            } else if (movie_duration > 0 && movie_timescale) {
                int64_t q = movie_duration / movie_timescale;
                int64_t r = movie_duration % movie_timescale;
                // movie duration may include leading empty delay (presentation timeline)
                total = q * timescale + (r * timescale + movie_timescale / 2) / movie_timescale;
            }
            if (total > 0) {
                info.total_duration_ticks = total;
                if (trim_duration_known) {
                    info.presentation_end_ticks = trim_origin_ticks + trim_duration_ticks;
                } else {
                    info.presentation_end_ticks = total;
                }
            } else if (trim_duration_known) {
                info.presentation_end_ticks = trim_origin_ticks + trim_duration_ticks;
            } else {
                info.presentation_end_ticks = 0;
            }
        } else {
            // Progressive: total known from stts sum.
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
            if (static_cast<int64_t>(total) > kMaxDurationTicks * static_cast<int64_t>(timescale) / 1000000) {
                fail(ReadResult::Unsupported, "duration cap");
                return;
            }
            info.total_duration_ticks = total;
            if (trim_duration_known) {
                if (trim_origin_ticks >= total) { fail(ReadResult::Invalid, "trim beyond media"); return; }
                int64_t pend = 0;
                if (add_overflow(trim_origin_ticks, trim_duration_ticks, &pend)) {
                    fail(ReadResult::Invalid, "trim overflow");
                    return;
                }
                if (pend > total) pend = total;
                info.presentation_end_ticks = pend;
            } else {
                info.presentation_end_ticks = total;
            }
        }
        refresh_frames48();
        moov_parsed = true;
    }

    void refresh_frames48() {
        if (info.presentation_end_ticks > info.trim_start_ticks) {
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

    void parse_trak(const uint8_t* data, size_t len, int64_t base) {
        ChildIter it{data, len, 0, base, false};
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
        uint32_t edts_media_time = 0;
        bool have_edts = false;
        const uint8_t* edts_data = nullptr;
        size_t edts_len = 0;
        int64_t edts_base = 0;
        while (it.next(&b)) {
            if (b.type == fourcc("tkhd")) {
                Slice s{data + (b.payload_off - base), static_cast<size_t>(b.size - b.hdr), 0, true};
                uint8_t ver = s.u8();
                s.skip(3);
                if (ver == 1) s.skip(8 + 8);
                else s.skip(4 + 4);
                tk_id = s.u32();
                s.skip(4);  // reserved
                if (ver == 1) s.skip(8); else s.skip(4);  // duration
                s.skip(8 + 2 + 2 + 2 + 2 + 36);  // reserved, layer, altgroup, volume, matrix
                uint32_t w = s.u32();
                uint32_t h = s.u32();
                if (!s.ok || tk_id == 0) { fail(ReadResult::Invalid, "tkhd"); return; }
                // A video track has nonzero width/height; we reject video tracks.
                if (w != 0 || h != 0) {
                    // Some audio tracks carry 0; nonzero indicates video/display dimensions.
                }
                have_tkhd = true;
            } else if (b.type == fourcc("edts")) {
                edts_data = data + (b.payload_off - base);
                edts_len = static_cast<size_t>(b.size - b.hdr);
                edts_base = b.payload_off;
                have_edts = true;
            } else if (b.type == fourcc("mdia")) {
                mdia_data = data + (b.payload_off - base);
                mdia_len = static_cast<size_t>(b.size - b.hdr);
                mdia_base = b.payload_off;
            }
        }
        if (it.bad || !have_tkhd) { fail(ReadResult::Invalid, "trak"); return; }
        if (!mdia_data) { fail(ReadResult::Invalid, "missing mdia"); return; }
        // Parse mdia: mdhd, hdlr, minf/stbl
        ChildIter mi{mdia_data, mdia_len, 0, mdia_base, false};
        RawBox mb;
        const uint8_t* minf_data = nullptr;
        size_t minf_len = 0;
        int64_t minf_base = 0;
        while (mi.next(&mb)) {
            if (mb.type == fourcc("mdhd")) {
                Slice s{mdia_data + (mb.payload_off - mdia_base), static_cast<size_t>(mb.size - mb.hdr), 0, true};
                uint8_t ver = s.u8();
                s.skip(3);
                if (ver == 1) s.skip(8 + 8);
                else s.skip(4 + 4);
                md_timescale = s.u32();
                if (ver == 1) s.skip(8); else s.skip(4);
                s.skip(2 + 2);
                if (!s.ok || md_timescale == 0 || md_timescale > 0x7FFFFFFFu) {
                    fail(ReadResult::Invalid, "mdhd");
                    return;
                }
                have_mdhd = true;
            } else if (mb.type == fourcc("hdlr")) {
                Slice s{mdia_data + (mb.payload_off - mdia_base), static_cast<size_t>(mb.size - mb.hdr), 0, true};
                s.skip(4 + 4);  // version/flags, pre_defined
                uint32_t ht = s.u32();
                if (!s.ok) { fail(ReadResult::Invalid, "hdlr"); return; }
                has_hdlr = true;
                is_audio = (ht == fourcc("soun"));
            } else if (mb.type == fourcc("minf")) {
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
        bool dref_ok = true;
        ChildIter ni{minf_data, minf_len, 0, minf_base, false};
        RawBox nb;
        while (ni.next(&nb)) {
            if (nb.type == fourcc("dinf")) {
                // check dref self-contained entries
                ChildIter di{minf_data + (nb.payload_off - minf_base), static_cast<size_t>(nb.size - nb.hdr), 0, nb.payload_off, false};
                RawBox db;
                while (di.next(&db)) {
                    if (db.type != fourcc("dref")) continue;
                    Slice s{minf_data + (db.payload_off - minf_base), static_cast<size_t>(db.size - db.hdr), 0, true};
                    s.skip(4);
                    uint32_t n = s.u32();
                    if (!s.ok || n == 0 || n > 8) { dref_ok = false; break; }
                    for (uint32_t i = 0; i < n; ++i) {
                        uint32_t sz = s.u32();
                        uint32_t ty = s.u32();
                        if (!s.ok || sz < 12) { dref_ok = false; break; }
                        uint32_t flags = s.u32() & 0x00FFFFFFu;
                        if ((flags & 1u) == 0) { dref_ok = false; break; }  // external data reference
                        (void)ty;
                        if (sz > 12) s.skip(sz - 12);
                    }
                }
                if (di.bad) dref_ok = false;
            } else if (nb.type == fourcc("stbl")) {
                stbl_data = minf_data + (nb.payload_off - minf_base);
                stbl_len = static_cast<size_t>(nb.size - nb.hdr);
                stbl_base = nb.payload_off;
            }
        }
        if (ni.bad || !dref_ok) { fail(ReadResult::Unsupported, "external data reference"); return; }
        if (!stbl_data) { fail(ReadResult::Invalid, "missing stbl"); return; }
        // edit list
        if (have_edts) {
            ChildIter ei{edts_data, edts_len, 0, edts_base, false};
            RawBox eb;
            while (ei.next(&eb)) {
                if (eb.type != fourcc("elst")) continue;
                Slice s{edts_data + (eb.payload_off - edts_base), static_cast<size_t>(eb.size - eb.hdr), 0, true};
                uint8_t ver = s.u8();
                s.skip(3);
                uint32_t n = s.u32();
                if (!s.ok || n > 8) { fail(ReadResult::Unsupported, "elst count"); return; }
                elst_entries = static_cast<int>(n);
                for (uint32_t i = 0; i < n; ++i) {
                    int64_t dur = 0, mt = 0;
                    if (ver == 1) {
                        dur = static_cast<int64_t>(s.u64());
                        mt = static_cast<int64_t>(s.u64());
                    } else if (ver == 0) {
                        dur = static_cast<int64_t>(s.u32());
                        mt = static_cast<int32_t>(s.u32());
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
            }
        }
        // stbl children
        uint32_t chunk_count_stco = 0;
        ChildIter si{stbl_data, stbl_len, 0, stbl_base, false};
        RawBox sb;
        bool seen_stsd = false, seen_stts = false, seen_stsc = false, seen_stsz = false, seen_stco = false;
        while (si.next(&sb)) {
            const uint8_t* payload = stbl_data + (sb.payload_off - stbl_base);
            size_t plen = static_cast<size_t>(sb.size - sb.hdr);
            Slice s{payload, plen, 0, true};
            if (sb.type == fourcc("stsd")) {
                seen_stsd = true;
                s.skip(4);
                uint32_t entries = s.u32();
                if (!s.ok || entries != 1) { fail(ReadResult::Unsupported, "stsd entries"); return; }
                uint32_t esz = s.u32();
                uint32_t ety = s.u32();
                if (!s.ok || esz < 36 || esz > plen - 8) { fail(ReadResult::Invalid, "stsd entry"); return; }
                if (ety != fourcc("mp4a")) {
                    if (ety == fourcc("enca") || ety == fourcc("encv") || ety == fourcc("drms")) {
                        fail(ReadResult::Unsupported, "encrypted audio entry");
                    } else {
                        fail(ReadResult::Unsupported, "unsupported sample entry");
                    }
                    return;
                }
                size_t entry_end = 8 + esz;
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
                size_t child_off = 44;
                bool have_esds = false;
                if (entry_end > 44 && entry_end <= plen) {
                    ChildIter ci{payload + child_off, entry_end - child_off, 0, sb.payload_off + static_cast<int64_t>(child_off), false};
                    RawBox cb;
                    while (ci.next(&cb)) {
                        if (cb.type != fourcc("esds")) continue;
                        have_esds = true;
                        ReadResult rr = parse_esds(payload + (cb.payload_off - sb.payload_off),
                                                   static_cast<size_t>(cb.size - cb.hdr));
                        if (rr != ReadResult::Ready) return;
                    }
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
                seen_stts = true;
                s.skip(4);
                uint32_t entries = s.u32();
                if (!s.ok || entries > kMaxBoxes) { fail(ReadResult::Invalid, "stts entries"); return; }
                if (static_cast<uint64_t>(entries) * 8 > s.n - s.pos) { fail(ReadResult::Invalid, "stts truncated"); return; }
                uint64_t total = 0;
                for (uint32_t i = 0; i < entries; ++i) {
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
                total_samples = static_cast<uint32_t>(total);
            } else if (sb.type == fourcc("stsc")) {
                seen_stsc = true;
                s.skip(4);
                uint32_t entries = s.u32();
                if (!s.ok || entries > kMaxBoxes) { fail(ReadResult::Invalid, "stsc entries"); return; }
                if (static_cast<uint64_t>(entries) * 12 > s.n - s.pos) { fail(ReadResult::Invalid, "stsc truncated"); return; }
                uint32_t prev = 0;
                for (uint32_t i = 0; i < entries; ++i) {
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
            } else if (sb.type == fourcc("stsz")) {
                seen_stsz = true;
                s.skip(4);
                uint32_t fixed = s.u32();
                uint32_t count = s.u32();
                if (!s.ok || count > kMaxAuEntries) { fail(ReadResult::Invalid, "stsz count"); return; }
                if (stsz_count_seen && stsz_count_seen != count) { fail(ReadResult::Invalid, "stsz conflict"); return; }
                stsz_count_seen = count;
                if (fixed != 0) {
                    if (count > 0 && fixed > kMaxAuBytes) { fail(ReadResult::Invalid, "stsz fixed size"); return; }
                    if (count > 0) {
                        constant_sample_size = true;
                        const_sample_size = fixed;
                    }
                } else {
                    if (static_cast<uint64_t>(count) * 4 > s.n - s.pos) { fail(ReadResult::Invalid, "stsz truncated"); return; }
                    sample_sizes.reserve(count);
                    for (uint32_t i = 0; i < count; ++i) {
                        uint32_t sz = s.u32();
                        if (!s.ok || sz == 0 || sz > kMaxAuBytes) { fail(ReadResult::Invalid, "stsz entry"); return; }
                        sample_sizes.push_back(sz);
                    }
                }
                // stash count temporarily in total_samples if stts absent yet? Validate after parse.
                stsz_total_seen = count;
            } else if (sb.type == fourcc("stco") || sb.type == fourcc("co64")) {
                seen_stco = true;
                bool is64 = (sb.type == fourcc("co64"));
                s.skip(4);
                uint32_t entries = s.u32();
                if (!s.ok || entries > kMaxAuEntries) { fail(ReadResult::Invalid, "stco entries"); return; }
                size_t need_bytes = static_cast<size_t>(entries) * (is64 ? 8 : 4);
                if (need_bytes > s.n - s.pos) { fail(ReadResult::Invalid, "stco truncated"); return; }
                chunk_offsets.reserve(entries);
                for (uint32_t i = 0; i < entries; ++i) {
                    int64_t off = is64 ? static_cast<int64_t>(s.u64()) : static_cast<int64_t>(s.u32());
                    if (!s.ok || off < 0) { fail(ReadResult::Invalid, "chunk offset"); return; }
                    chunk_offsets.push_back(off);
                }
                chunk_count_stco = entries;
            } else if (sb.type == fourcc("ctts")) {
                have_ctts = true;
                s.skip(4);
                uint32_t entries = s.u32();
                if (!s.ok || entries > kMaxBoxes) { fail(ReadResult::Invalid, "ctts"); return; }
                if (static_cast<uint64_t>(entries) * 8 > s.n - s.pos) { fail(ReadResult::Invalid, "ctts truncated"); return; }
                for (uint32_t i = 0; i < entries; ++i) {
                    s.u32();
                    uint32_t off = s.u32();
                    if (off != 0) ctts_nonzero = true;
                }
            }
        }
        if (si.bad) { fail(ReadResult::Invalid, "stbl child boxes"); return; }
        if (!seen_stsd) { fail(ReadResult::Invalid, "missing stsd"); return; }
        if (have_ctts && ctts_nonzero) { fail(ReadResult::Unsupported, "composition offsets"); return; }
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
        uint8_t ver = s.u8();
        s.skip(3);
        if (!s.ok || ver != 0) return fail(ReadResult::Invalid, "esds version");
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
        size_t es_start = s.pos;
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
        // SLConfigDescriptor optional: consume remaining ES descriptors.
        if (s.pos < es_end) {
            if (read_desc(&tag, &dlen) && tag == 0x06) {
                // ok
            }
        }
        return ReadResult::Ready;
    }

    void parse_mvex(const uint8_t* data, size_t len) {
        mvex_seen = true;
        ChildIter it{data, len, 0, 0, false};
        RawBox b;
        while (it.next(&b)) {
            if (b.type == fourcc("trex")) {
                Slice s{data + b.payload_off, static_cast<size_t>(b.size - b.hdr), 0, true};
                s.skip(4);
                Trex t;
                t.track_id = s.u32();
                t.desc = s.u32();
                t.dur = s.u32();
                t.size = s.u32();
                t.flags = s.u32();
                if (!s.ok || t.track_id == 0 || t.track_id > 0xFFFF) { fail(ReadResult::Invalid, "trex"); return; }
                if (t.desc == 0) t.desc = 1;
                trex.push_back(t);
            } else if (b.type == fourcc("mehd")) {
                Slice s{data + b.payload_off, static_cast<size_t>(b.size - b.hdr), 0, true};
                uint8_t ver = s.u8();
                s.skip(3);
                if (ver == 1) mehd_duration = static_cast<int64_t>(s.u64());
                else mehd_duration = static_cast<int64_t>(s.u32());
                if (!s.ok) { fail(ReadResult::Invalid, "mehd"); return; }
                have_mehd = true;
            }
        }
        if (it.bad) { fail(ReadResult::Invalid, "mvex"); return; }
    }

    void parse_udta(const uint8_t* data, size_t len) {
        ChildIter it{data, len, 0, 0, false};
        RawBox b;
        while (it.next(&b)) {
            if (b.type == fourcc("meta")) {
                parse_meta(data + b.payload_off, static_cast<size_t>(b.size - b.hdr));
            }
        }
    }

    void parse_meta(const uint8_t* data, size_t len) {
        if (len < 4) return;
        ChildIter it{data + 4, len - 4, 0, 0, false};
        RawBox b;
        while (it.next(&b)) {
            if (b.type == fourcc("ilst")) parse_ilst(data + 4 + b.payload_off, static_cast<size_t>(b.size - b.hdr));
        }
    }

    void parse_ilst(const uint8_t* data, size_t len) {
        ChildIter it{data, len, 0, 0, false};
        RawBox b;
        while (it.next(&b)) {
            if (b.type != fourcc("----")) continue;
            ChildIter ci{data + b.payload_off, static_cast<size_t>(b.size - b.hdr), 0, 0, false};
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

    // Parses a flat sidx box payload. Returns ready/invalid (sets sidx_usable).
    ReadResult parse_sidx(const uint8_t* p, size_t n, int64_t box_end) {
        Slice s{p, n, 0, true};
        uint8_t ver = s.u8();
        s.skip(3);
        uint32_t ref_id = s.u32();
        (void)ref_id;
        uint32_t ts = s.u32();
        int64_t ept = 0, first_off = 0;
        if (ver == 1) {
            ept = static_cast<int64_t>(s.u64());
            first_off = static_cast<int64_t>(s.u64());
        } else if (ver == 0) {
            ept = static_cast<int64_t>(s.u32());
            first_off = static_cast<int64_t>(s.u32());
        } else {
            sidx_usable = false;
            return ReadResult::Ready;
        }
        s.u16();  // reserved
        uint32_t refs = s.u16();
        if (!s.ok || refs == 0 || refs > 65535 || ts == 0 || ts > 1000000000u) {
            sidx_usable = false;
            return ReadResult::Ready;
        }
        if (static_cast<uint64_t>(refs) * 12 > s.n - s.pos) {
            sidx_usable = false;
            return ReadResult::Ready;
        }
        std::vector<SidxRef> out;
        out.reserve(refs);
        int64_t cursor = box_end + first_off;
        int64_t t = ept;
        bool ok = true;
        for (uint32_t i = 0; i < refs; ++i) {
            uint32_t a = s.u32();
            uint32_t dur = s.u32();
            s.u32();
            if (!s.ok) { ok = false; break; }
            bool type_hier = (a >> 31) != 0;
            uint32_t rsize = a & 0x7FFFFFFFu;
            if (type_hier || rsize == 0 || dur == 0) { ok = false; break; }
            if (cursor < 0 || rsize > kMaxResourceBytes || cursor > std::numeric_limits<int64_t>::max() - rsize) {
                ok = false;
                break;
            }
            if (t < 0 || t > std::numeric_limits<int64_t>::max() - dur) { ok = false; break; }
            out.push_back({cursor, static_cast<int64_t>(rsize), t, static_cast<int64_t>(dur)});
            cursor += rsize;
            t += dur;
        }
        if (!ok || out.empty() || cursor > sidx_file_len_hint) {
            sidx_usable = false;
            return ReadResult::Ready;
        }
        sidx_usable = true;
        sidx_timescale = ts;
        sidx_earliest = ept;
        sidx_first_offset = first_off;
        sidx_refs = std::move(out);
        sidx_present = true;
        sidx_box_end = box_end;
        info.have_sidx = true;
        // Create fragment slots from refs.
        frags.clear();
        for (const auto& r : sidx_refs) {
            FragSlot slot;
            slot.moof_offset = r.offset;
            slot.byte_size = r.size;
            slot.from_sidx = true;
            int64_t start_ticks = 0, dur_ticks = 0;
            if (ts == timescale) {
                start_ticks = r.time;
                dur_ticks = r.duration;
            } else {
                // convert sidx ticks to media ticks with checked 64-bit quotient/remainder
                int64_t q = r.time / ts, rem = r.time % ts;
                start_ticks = q * static_cast<int64_t>(timescale) +
                              (rem * static_cast<int64_t>(timescale) + ts / 2) / ts;
                int64_t qd = r.duration / ts, rd = r.duration % ts;
                dur_ticks = qd * static_cast<int64_t>(timescale) +
                            (rd * static_cast<int64_t>(timescale) + ts / 2) / ts;
            }
            slot.sidx_time_start = start_ticks;
            slot.sidx_time_duration = dur_ticks;
            frags.push_back(std::move(slot));
        }
        // Provisional total duration from sidx when no mehd/mvhd.
        if (sidx_usable && trim_duration_known == false && info.presentation_end_ticks == 0) {
            int64_t t = 0;
            for (const auto& r : sidx_refs) {
                int64_t qd = r.duration / ts, rd = r.duration % ts;
                int64_t d = qd * static_cast<int64_t>(timescale) +
                            (rd * static_cast<int64_t>(timescale) + ts / 2) / ts;
                t += d;
            }
            int64_t end = sidx_earliest == 0 ? t : 0;
            // Use raw total as provisional only when earliest is zero.
            if (sidx_earliest == 0 && t > 0) {
                info.total_duration_ticks = t;
                info.presentation_end_ticks = t;
                refresh_frames48();
            }
        }
        return ReadResult::Ready;
    }

    int64_t sidx_file_len_hint = 0;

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

    // Parses a moof box at `moof_off`. `slot_end_bound` bounds trailing boxes for sidx slots.
    // expected_base is used when tfdt is absent (sequential no-sidx discovery).
    // Returns 1 ok, 0 need bytes, -1 invalid, -2 unsupported.
    int parse_fragment_at(const ByteStore& store, int64_t moof_off, int64_t slot_end_bound, int64_t expected_base,
                          FragSlot& out, Need& need) {
        const int64_t L = store.length();
        Box moof_box;
        int bh = read_box_header(store, moof_off, moof_box, need);
        if (bh == 0) return 0;
        if (bh != 1) return -1;
        if (moof_box.type != FCC_moof) return -1;
        if (moof_box.size > kMaxMoofBytes) return -2;
        Fetch f = fetch(store, moof_off, moof_off + moof_box.size, need);
        if (f == Fetch::Need) return 0;
        if (f == Fetch::Bad) return -1;
        std::vector<uint8_t> moof_bytes(static_cast<size_t>(moof_box.size));
        if (!store.read(moof_off, moof_bytes.data(), moof_bytes.size())) return -1;
        // Collect trailing mdat boxes after moof (headers only).
        struct MdatRange { int64_t a, b; };
        std::vector<MdatRange> local_mdats;
        int64_t pos = moof_off + moof_box.size;
        int64_t after_pos = pos;
        int64_t hard_end = L;
        if (slot_end_bound > moof_off && slot_end_bound <= L) hard_end = slot_end_bound;
        int guard = 0;
        while (pos < hard_end) {
            if (++guard > 64) break;
            Box nb;
            int nh = read_box_header(store, pos, nb, need);
            if (nh == 0) return 0;
            if (nh == 2) break;
            if (nh != 1) return -1;
            if (nb.type != FCC_mdat) break;
            local_mdats.push_back({nb.off + nb.hdr, nb.off + nb.size});
            pos = nb.off + nb.size;
            after_pos = pos;
        }
        // Parse moof payload: moof -> traf children.
        auto abs_ptr = [&](int64_t abs_off) -> const uint8_t* {
            return moof_bytes.data() + static_cast<size_t>(abs_off - moof_off);
        };
        const int64_t payload_abs = moof_off + moof_box.hdr;
        const size_t payload_len = static_cast<size_t>(moof_box.size - moof_box.hdr);
        ChildIter mi{moof_bytes.data() + moof_box.hdr, payload_len, 0, payload_abs, false};
        RawBox traf;
        bool got_traf = false;
        uint32_t def_dur = trk_defaults.dur;
        uint32_t def_size = trk_defaults.size;
        int64_t base_off = -1;
        bool base_present = false;
        bool dur_is_empty = false;
        bool have_tfdt = false;
        int64_t tfdt_val = 0;
        struct TrunInfo {
            const uint8_t* p = nullptr;
            size_t n = 0;
        };
        std::vector<TrunInfo> truns;
        while (mi.next(&traf)) {
            if (traf.type != fourcc("traf")) continue;
            // First check tfhd track_ID of this traf.
            uint32_t traf_track = 0;
            bool have_tfhd = false;
            {
                ChildIter ci{abs_ptr(traf.payload_off), static_cast<size_t>(traf.size - traf.hdr), 0,
                             traf.payload_off, false};
                RawBox cb;
                while (ci.next(&cb)) {
                    if (cb.type != fourcc("tfhd")) continue;
                    Slice s{abs_ptr(cb.payload_off), static_cast<size_t>(cb.size - cb.hdr), 0, true};
                    s.skip(4);  // version + flags
                    traf_track = s.u32();
                    if (!s.ok || traf_track == 0) return -1;
                    have_tfhd = true;
                    break;
                }
                if (ci.bad) return -1;
            }
            if (!have_tfhd) return -1;
            if (traf_track != track_id) return -2;  // fragment for another track: audio-only files only
            // Parse tfhd, tfdt, trun(s) for our traf.
            ChildIter ci{abs_ptr(traf.payload_off), static_cast<size_t>(traf.size - traf.hdr), 0,
                         traf.payload_off, false};
            RawBox cb;
            bool seen_tfhd = false;
            while (ci.next(&cb)) {
                const uint8_t* pp = abs_ptr(cb.payload_off);
                size_t plen = static_cast<size_t>(cb.size - cb.hdr);
                if (cb.type == fourcc("tfhd")) {
                    if (seen_tfhd) return -1;
                    seen_tfhd = true;
                    Slice s{pp, plen, 0, true};
                    s.skip(1);
                    uint32_t flags = (static_cast<uint32_t>(s.u8()) << 16) |
                                     (static_cast<uint32_t>(s.u8()) << 8) | s.u8();
                    uint32_t tid = s.u32();
                    if (!s.ok || tid != track_id) return -1;
                    if (flags & 0x000001) { base_off = static_cast<int64_t>(s.u64()); base_present = true; }
                    if (flags & 0x000002) {
                        uint32_t sdi = s.u32();
                        if (sdi != 1) return -2;
                    }
                    if (flags & 0x000008) def_dur = s.u32();
                    if (flags & 0x000010) def_size = s.u32();
                    if (flags & 0x000020) s.u32();
                    if (flags & 0x010000) dur_is_empty = true;
                    if (flags & 0x020000) { /* default-base-is-moof: base = moof_off */ }
                    if (!s.ok) return -1;
                } else if (cb.type == fourcc("tfdt")) {
                    if (have_tfdt) return -1;
                    Slice s{pp, plen, 0, true};
                    uint8_t ver = s.u8();
                    s.skip(3);
                    if (ver == 1) tfdt_val = static_cast<int64_t>(s.u64());
                    else if (ver == 0) tfdt_val = static_cast<int64_t>(s.u32());
                    else return -1;
                    if (!s.ok || tfdt_val < 0) return -1;
                    have_tfdt = true;
                } else if (cb.type == fourcc("trun")) {
                    TrunInfo ti;
                    ti.p = pp;
                    ti.n = plen;
                    truns.push_back(ti);
                }
            }
            if (ci.bad) return -1;
            got_traf = true;
            break;
        }
        if (mi.bad) return -1;
        if (!got_traf) return -1;
        int64_t base_dts = have_tfdt ? tfdt_val : std::max<int64_t>(0, expected_base);
        const int64_t max_ticks = 24ll * 3600 * static_cast<int64_t>(timescale);
        if (base_dts < 0 || base_dts > max_ticks) return -2;
        int64_t base_for_offsets = base_present ? base_off : moof_off;
        if (base_for_offsets < 0 || base_for_offsets > L) return -1;
        // Implicit contiguous runs: an explicit base_data_offset points at the first sample; with
        // default-base-is-moof the first sample of a single-track fragment starts at the mdat payload.
        int64_t next_data_pos = base_present ? base_off
                                             : (local_mdats.empty() ? moof_off + moof_box.size : local_mdats[0].a);
        int64_t dts = base_dts;
        int64_t total_samples_out = 0;
        std::vector<AccessUnit> samples;
        for (const auto& ti : truns) {
            Slice s{ti.p, ti.n, 0, true};
            const uint8_t ver_trun = s.u8();
            const uint32_t flags = (static_cast<uint32_t>(s.u8()) << 16) |
                                   (static_cast<uint32_t>(s.u8()) << 8) | s.u8();
            const uint32_t count = s.u32();
            if (!s.ok || count > kMaxAuEntries || count == 0) return -1;
            bool has_off = (flags & 0x000001) != 0;
            bool has_first_flags = (flags & 0x000004) != 0;
            bool has_dur = (flags & 0x000100) != 0;
            bool has_size = (flags & 0x000200) != 0;
            bool has_flags = (flags & 0x000400) != 0;
            bool has_cto = (flags & 0x000800) != 0;
            int64_t data_offset = 0;
            if (has_off) { data_offset = be_signed(s.p + s.pos, 4); s.skip(4); }
            if (has_first_flags) { s.u32(); }
            if (!s.ok) return -1;
            int64_t run_pos = has_off ? (base_for_offsets + data_offset) : next_data_pos;
            if (run_pos < 0 || run_pos > L) return -1;
            for (uint32_t i = 0; i < count; ++i) {
                uint32_t sdur = def_dur;
                uint32_t ssize = def_size;
                if (has_dur) sdur = s.u32();
                if (has_size) ssize = s.u32();
                if (has_flags) s.u32();
                if (has_cto) {
                    int64_t cto = (ver_trun == 1) ? be_signed(s.p + s.pos, 4) : static_cast<int64_t>(be32(s.p + s.pos));
                    s.skip(4);
                    if (cto != 0) return -2;
                }
                if (!s.ok) return -1;
                if (sdur == 0 || ssize == 0 || ssize > kMaxAuBytes) return -1;
                if (dts < 0 || static_cast<int64_t>(sdur) > max_ticks ||
                    dts > max_ticks - static_cast<int64_t>(sdur)) {
                    return -2;
                }
                int64_t off = run_pos;
                int64_t end = 0;
                if (add_overflow(off, ssize, &end)) return -1;
                if (off < 0 || end > L) return -1;
                bool in_mdat = false;
                for (const auto& m : local_mdats) {
                    if (off >= m.a && end <= m.b) { in_mdat = true; break; }
                }
                if (!in_mdat) return -1;
                AccessUnit au;
                au.offset = off;
                au.dts = dts;
                au.duration = static_cast<int64_t>(sdur);
                au.size = ssize;
                samples.push_back(au);
                run_pos = end;
                dts += sdur;
                if (++total_samples_out > kMaxAuEntries) return -1;
            }
            next_data_pos = run_pos;
        }
        if (total_samples_out == 0 && !dur_is_empty) return -1;
        out.moof_offset = moof_off;
        out.byte_size = after_pos - moof_off;
        out.parsed = true;
        out.samples = std::move(samples);
        out.dts_begin = base_dts;
        out.dts_end = dts;
        return 1;
    }

    ReadResult check_frag_continuity(size_t idx) {
        const FragSlot& s = frags[idx];
        if (s.samples.empty()) return ReadResult::Ready;
        if (idx > 0 && frags[idx - 1].parsed && !frags[idx - 1].samples.empty()) {
            if (s.dts_begin != frags[idx - 1].dts_end) return fail(ReadResult::Invalid, "fragment timeline gap");
        }
        if (idx + 1 < frags.size() && frags[idx + 1].parsed && !frags[idx + 1].samples.empty()) {
            if (frags[idx + 1].dts_begin != s.dts_end) return fail(ReadResult::Invalid, "fragment timeline gap");
        }
        return ReadResult::Ready;
    }

    // Ensure slot at index is parsed (fragment headers); returns ReadResult Ready/NeedBytes/...
    ReadResult ensure_slot(const ByteStore& store, size_t idx, Need& need) {
        if (idx >= frags.size()) return ReadResult::End;
        FragSlot& slot = frags[idx];
        if (slot.parsed) return ReadResult::Ready;
        FragSlot tmp;
        int64_t expected_base = 0;
        if (slot.from_sidx) expected_base = slot.sidx_time_start;
        else if (idx > 0 && frags[idx - 1].parsed) expected_base = frags[idx - 1].dts_end;
        int r = parse_fragment_at(store, slot.moof_offset, slot.from_sidx ? slot.moof_offset + slot.byte_size : -1,
                                  expected_base, tmp, need);
        if (r == 0) return ReadResult::NeedBytes;
        if (r == -1) return fail(ReadResult::Invalid, "fragment structure");
        if (r == -2) return fail(ReadResult::Unsupported, "unsupported fragment");
        tmp.from_sidx = slot.from_sidx;
        tmp.moof_offset = slot.moof_offset;
        if (slot.from_sidx) tmp.byte_size = slot.byte_size;
        tmp.sidx_time_start = slot.sidx_time_start;
        tmp.sidx_time_duration = slot.sidx_time_duration;
        frag_sample_total += static_cast<int64_t>(tmp.samples.size());
        if (frag_sample_total > kMaxAuEntries) return fail(ReadResult::Unsupported, "AU cap");
        slot = std::move(tmp);
        return check_frag_continuity(idx);
    }

    // Discover the next fragment sequentially (no sidx). Appends placeholder when moof found then parses it.
    ReadResult discover_next_fragment(const ByteStore& store, Need& need) {
        const int64_t L = store.length();
        while (!frag_eof) {
            if (frag_scan_pos >= L) { frag_eof = true; break; }
            Box b;
            int bh = read_box_header(store, frag_scan_pos, b, need);
            if (bh == 0) return ReadResult::NeedBytes;
            if (bh == 2) { frag_eof = true; break; }
            if (bh != 1) return fail(ReadResult::Invalid, "top level box");
            if (++boxes_seen > kMaxBoxes) return fail(ReadResult::Invalid, "box cap");
            if (b.type == FCC_moof) {
                FragSlot slot;
                slot.moof_offset = b.off;
                slot.from_sidx = false;
                int64_t expected_base = 0;
                for (size_t i = frags.size(); i > 0; --i) {
                    if (frags[i - 1].parsed) { expected_base = frags[i - 1].dts_end; break; }
                }
                int r = parse_fragment_at(store, b.off, -1, expected_base, slot, need);
                if (r == 0) return ReadResult::NeedBytes;
                if (r == -1) return fail(ReadResult::Invalid, "fragment structure");
                if (r == -2) return fail(ReadResult::Unsupported, "unsupported fragment");
                frag_sample_total += static_cast<int64_t>(slot.samples.size());
                if (frag_sample_total > kMaxAuEntries) return fail(ReadResult::Unsupported, "AU cap");
                frag_scan_pos = slot.moof_offset + slot.byte_size;
                frags.push_back(std::move(slot));
                return check_frag_continuity(frags.size() - 1);
            }
            // skip non-fragment boxes by header size (mdat payload never read)
            if (b.off + b.size <= b.off) return fail(ReadResult::Invalid, "box overflow");
            frag_scan_pos = b.off + b.size;
            if (b.to_eof) { frag_eof = true; break; }
        }
        return ReadResult::End;
    }

    ReadResult parse(const ByteStore& store, Need& need) {
        if (failed) return fail_result;
        if (header_done) return ReadResult::Ready;
        if (store.length() <= 0 || store.length() > kMaxResourceBytes) return fail(ReadResult::Invalid, "resource size");
        if (sniff_state == Sniff::Unknown) {
            int sn = sniff(store, need);
            if (sn < 0) return ReadResult::NeedBytes;
            if (sn == 0) return fail(ReadResult::Unsupported, "not ISO-BMFF");
            sniff_state = Sniff::Iso;
            scan_pos = 0;
            sidx_file_len_hint = store.length();
        }
        const int64_t L = store.length();
        while (true) {
            if (have_moov && fragmented) {
                // After moov we look for sidx and the first moof, stopping at the first moof.
                if (scan_pos >= L) {
                    header_done = true;
                    frag_eof = true;
                    frag_scan_pos = scan_pos;
                    info.fragmented = true;
                    return ReadResult::Ready;
                }
                Box b;
                int bh = read_box_header(store, scan_pos, b, need);
                if (bh == 0) return ReadResult::NeedBytes;
                if (bh == 2) {
                    header_done = true;
                    frag_eof = true;
                    frag_scan_pos = L;
                    info.fragmented = true;
                    return ReadResult::Ready;
                }
                if (bh != 1) return fail(ReadResult::Invalid, "top level box");
                if (++boxes_seen > kMaxBoxes) return fail(ReadResult::Invalid, "box cap");
                if (b.type == FCC_sidx) {
                    if (b.size > kMaxSidxBytes) return fail(ReadResult::Unsupported, "sidx size");
                    std::vector<uint8_t> buf;
                    Fetch f = read_box_bytes(store, b, need, buf, kMaxSidxBytes);
                    if (f == Fetch::Need) return ReadResult::NeedBytes;
                    if (f == Fetch::Bad) return fail(ReadResult::Invalid, "sidx bytes");
                    ReadResult rr = parse_sidx(buf.data() + b.hdr, static_cast<size_t>(b.size - b.hdr), b.off + b.size);
                    if (rr != ReadResult::Ready) return rr;
                    scan_pos = b.off + b.size;
                    continue;
                }
                if (b.type == FCC_styp || b.type == FCC_free || b.type == FCC_skip || b.type == FCC_wide ||
                    b.type == FCC_uuid) {
                    scan_pos = b.off + b.size;
                    if (b.to_eof) { scan_pos = L; }
                    continue;
                }
                if (b.type == FCC_moof) {
                    // Stop header parse at first moof; fragment scan starts here.
                    frag_scan_pos = b.off;
                    header_done = true;
                    info.fragmented = true;
                    finalize_fragmented_header();
                    return ReadResult::Ready;
                }
                if (b.type == FCC_mdat) {
                    mdats.push_back({b.off + b.hdr, b.off + b.size});
                    scan_pos = b.off + b.size;
                    if (b.to_eof) { scan_pos = L; }
                    continue;
                }
                // Unknown/trailing boxes: skip; if this is mfra etc, eventually EOF.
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
                return ReadResult::Ready;
            }
            Box b;
            int bh = read_box_header(store, scan_pos, b, need);
            if (bh == 0) return ReadResult::NeedBytes;
            if (bh == 2) {
                scan_pos = L;
                continue;
            }
            if (bh != 1) return fail(ReadResult::Invalid, "top level box");
            if (++boxes_seen > kMaxBoxes) return fail(ReadResult::Invalid, "box cap");
            if (b.off == 0) {
                if (b.type != FCC_ftyp && b.type != FCC_free && b.type != FCC_skip && b.type != FCC_styp &&
                    b.type != FCC_sidx) {
                    return fail(ReadResult::Invalid, "first box not ftyp");
                }
            }
            if (b.type == FCC_ftyp) {
                if (have_ftyp) return fail(ReadResult::Invalid, "duplicate ftyp");
                if (b.size > kMaxFtypBytes || b.size < 16) return fail(ReadResult::Invalid, "ftyp size");
                std::vector<uint8_t> fb;
                Fetch f = read_box_bytes(store, b, need, fb, kMaxFtypBytes);
                if (f == Fetch::Need) return ReadResult::NeedBytes;
                if (f == Fetch::Bad) return fail(ReadResult::Invalid, "ftyp bytes");
                // validate major brand is 4 printable non-NUL ASCII chars and compatible list length
                if ((b.size - b.hdr - 8) % 4 != 0) return fail(ReadResult::Invalid, "ftyp brands");
                bool brand_ok = true;
                for (size_t i = b.hdr; i < b.hdr + 4; ++i) {
                    uint8_t c = fb[i];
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
                continue;
            }
            if (b.type == FCC_mdat) {
                mdats.push_back({b.off + b.hdr, b.off + b.size});
                scan_pos = b.off + b.size;
                if (b.to_eof) scan_pos = L;
                continue;
            }
            if (b.type == FCC_sidx && have_moov && fragmented) {
                // handled in fragmented branch above (we only get here if moov later? handle anyway)
                scan_pos = b.off + b.size;
                continue;
            }
            if (!have_moov && b.type == FCC_sidx && fragmented) {
                scan_pos = b.off + b.size;
                continue;
            }
            if (!have_moov && !have_ftyp && (b.type == FCC_free || b.type == FCC_skip || b.type == FCC_styp)) {
                scan_pos = b.off + b.size;
                continue;
            }
            // Unknown box: skip by size.
            scan_pos = b.off + b.size;
            if (b.to_eof) scan_pos = L;
        }
    }

    void finalize_fragmented_header() {
        // If no explicit trim and total is unknown, leave presentation_end_ticks from moov/mehd/sidx.
        if (!trim_duration_known && info.presentation_end_ticks == 0 && info.total_duration_ticks > 0) {
            info.presentation_end_ticks = info.total_duration_ticks;
        }
        refresh_frames48();
    }

    ReadResult build_progressive_map(const ByteStore& store, Need& need) {
        if (constant_sample_size) {
            sample_sizes.assign(total_samples, const_sample_size);
        }
        if (sample_sizes.size() != total_samples || stts.empty() || stsc.empty() || chunk_offsets.empty()) {
            return fail(ReadResult::Invalid, "sample tables");
        }
        // validate chunk offsets monotonic, sample sizes
        int64_t chunks = static_cast<int64_t>(chunk_offsets.size());
        if (chunks <= 0 || chunks > kMaxAuEntries) return fail(ReadResult::Invalid, "chunk count");
        // Precompute chunk sample counts from stsc.
        size_t au_index = 0;
        size_t run_index = 0;
        // stts run cursor
        size_t stts_i = 0;
        uint64_t stts_left = stts[0].count;
        int64_t dts = 0;
        aus.clear();
        aus.reserve(total_samples);
        int64_t prev_chunk_end = -1;
        for (int64_t c = 0; c < chunks; ++c) {
            uint32_t chunk_no = static_cast<uint32_t>(c + 1);
            while (run_index + 1 < stsc.size() && static_cast<uint32_t>(stsc[run_index + 1].first_chunk) <= chunk_no) {
                ++run_index;
            }
            if (chunk_no < stsc[run_index].first_chunk) return fail(ReadResult::Invalid, "stsc coverage");
            uint32_t spc = stsc[run_index].samples_per_chunk;
            // validate samples remaining
            if (total_samples - au_index < spc) return fail(ReadResult::Invalid, "stsc sample overflow");
            int64_t off = chunk_offsets[static_cast<size_t>(c)];
            if (off < 0) return fail(ReadResult::Invalid, "chunk offset");
            if (c > 0) {
                // monotonic chunk offsets
                if (off <= chunk_offsets[static_cast<size_t>(c - 1)]) {
                    return fail(ReadResult::Invalid, "non-monotonic chunks");
                }
                if (off < prev_chunk_end) return fail(ReadResult::Invalid, "overlapping chunks");
            }
            for (uint32_t j = 0; j < spc; ++j) {
                uint32_t sz = sample_sizes[au_index];
                if (sz == 0 || sz > kMaxAuBytes) return fail(ReadResult::Invalid, "au size");
                int64_t end = 0;
                if (add_overflow(off, sz, &end)) return fail(ReadResult::Invalid, "au extent overflow");
                bool in_mdat = false;
                for (const auto& m : mdats) {
                    if (off >= m.first && end <= m.second) { in_mdat = true; break; }
                }
                if (!in_mdat) return fail(ReadResult::Invalid, "au outside mdat");
                // stts run
                while (stts_left == 0) {
                    if (++stts_i >= stts.size()) return fail(ReadResult::Invalid, "stts underrun");
                    stts_left = stts[stts_i].count;
                }
                uint32_t delta = stts[stts_i].delta;
                if (delta == 0) return fail(ReadResult::Invalid, "stts delta");
                if (dts > kMaxDurationTicks) return fail(ReadResult::Unsupported, "duration cap");
                AccessUnit au;
                au.offset = off;
                au.dts = dts;
                au.duration = static_cast<int64_t>(delta);
                au.size = sz;
                aus.push_back(au);
                off = end;
                dts += delta;
                --stts_left;
                ++au_index;
                if (aus.size() > static_cast<size_t>(kMaxAuEntries)) return fail(ReadResult::Unsupported, "au cap");
            }
            prev_chunk_end = off;
        }
        if (au_index != total_samples) return fail(ReadResult::Invalid, "chunk sample total mismatch");
        // consume remaining stts counts: any leftover means the stts total differs from stsz.
        if (stts_i + 1 < stts.size() || stts_left != 0) return fail(ReadResult::Invalid, "stts leftover");
        // revalidate info duration vs stts total (dts)
        if (info.total_duration_ticks == 0) {
            info.total_duration_ticks = dts;
            if (!trim_duration_known) info.presentation_end_ticks = dts;
            else {
                int64_t pend = trim_origin_ticks + trim_duration_ticks;
                if (pend > dts) pend = dts;
                info.presentation_end_ticks = pend;
            }
            refresh_frames48();
        }
        if (info.total_duration_ticks > dts) {
            return fail(ReadResult::Invalid, "stts total mismatch");
        }
        cursor = -1;
        (void)store;
        (void)need;
        return ReadResult::Ready;
    }

    bool find_slot_by_tick(const ByteStore& store, int64_t t, size_t* slot_idx, Need& need, ReadResult* rr) {
        // sidx mode: use hint spans.
        if (!frags.empty() && frags[0].from_sidx) {
            size_t best = 0;
            bool found = false;
            for (size_t i = 0; i < frags.size(); ++i) {
                int64_t a = frags[i].sidx_time_start;
                int64_t b = a + frags[i].sidx_time_duration;
                if (t >= a && t < b) { best = i; found = true; break; }
            }
            if (!found) {
                // clamp to nearest slot by time
                if (t < frags.front().sidx_time_start) best = 0;
                else best = frags.size() - 1;
            }
            // Parse candidate and walk if actual dts doesn't contain target.
            size_t idx = best;
            int guard = 0;
            while (idx < frags.size() && guard++ < 64) {
                ReadResult r = ensure_slot(store, idx, need);
                if (r == ReadResult::NeedBytes) { *rr = r; return true; }
                if (r != ReadResult::Ready) { *rr = r; return true; }
                const FragSlot& s = frags[idx];
                if (s.samples.empty()) {
                    if (idx + 1 < frags.size()) { ++idx; continue; }
                    *rr = ReadResult::Invalid; return true;
                }
                if (t < s.dts_begin && idx > 0) {
                    // try previous slot
                    ReadResult pr = ensure_slot(store, idx - 1, need);
                    if (pr == ReadResult::NeedBytes) { *rr = pr; return true; }
                    if (pr != ReadResult::Ready) { *rr = pr; return true; }
                    --idx;
                    continue;
                }
                if (t >= s.dts_end && idx + 1 < frags.size()) { ++idx; continue; }
                *slot_idx = idx;
                *rr = ReadResult::Ready;
                return true;
            }
            // If beyond last, clamp last
            if (idx >= frags.size() && !frags.empty()) idx = frags.size() - 1;
            ReadResult r = ensure_slot(store, idx, need);
            if (r != ReadResult::Ready) { *rr = r; return true; }
            *slot_idx = idx;
            *rr = ReadResult::Ready;
            return true;
        }
        // No sidx: sequentially discover fragments until target found or EOF.
        while (true) {
            if (frags.empty()) {
                ReadResult d = discover_next_fragment(store, need);
                if (d == ReadResult::NeedBytes) { *rr = d; return true; }
                if (d == ReadResult::End) { *rr = ReadResult::End; return true; }
                if (d != ReadResult::Ready) { *rr = d; return true; }
            }
            // Last fragment once parsed tells whether target is within.
            size_t last = frags.size() - 1;
            ReadResult r = ensure_slot(store, last, need);
            if (r == ReadResult::NeedBytes) { *rr = r; return true; }
            if (r != ReadResult::Ready) { *rr = r; return true; }
            const FragSlot& s = frags[last];
            if (s.samples.empty()) {
                if (frag_eof) { *rr = ReadResult::End; return true; }
                ReadResult d = discover_next_fragment(store, need);
                if (d == ReadResult::NeedBytes) { *rr = d; return true; }
                if (d == ReadResult::End) { *slot_idx = last; *rr = ReadResult::Ready; return true; }
                if (d != ReadResult::Ready) { *rr = d; return true; }
                continue;
            }
            if (t < s.dts_end) {
                if (s.samples.empty()) { *rr = ReadResult::Invalid; return true; }
                *slot_idx = last;
                *rr = ReadResult::Ready;
                return true;
            }
            if (frag_eof) {
                *slot_idx = last;
                *rr = ReadResult::Ready;
                return true;
            }
            ReadResult d = discover_next_fragment(store, need);
            if (d == ReadResult::NeedBytes) { *rr = d; return true; }
            if (d == ReadResult::End) {
                *slot_idx = last;
                *rr = ReadResult::Ready;
                return true;
            }
            if (d != ReadResult::Ready) { *rr = d; return true; }
        }
    }

    static size_t lower_bound_au(const std::vector<AccessUnit>& v, int64_t t) {
        // Greatest index with dts <= t (clamped to 0).
        size_t lo = 0, hi = v.size();
        while (lo < hi) {
            size_t mid = lo + (hi - lo) / 2;
            if (v[mid].dts <= t) lo = mid + 1;
            else hi = mid;
        }
        if (lo == 0) return 0;
        return lo - 1;
    }

    ReadResult locate(const ByteStore& store, int64_t frame48, AccessUnit& au, Need& need) {
        if (failed) return fail_result;
        if (!header_done) {
            ReadResult r = parse(store, need);
            if (r != ReadResult::Ready) return r;
        }
        if (frame48 < 0) frame48 = 0;
        const int64_t ts = static_cast<int64_t>(timescale);
        int64_t media_ticks = 0;
        if (!mp4_frames48_to_ticks(frame48, timescale, &media_ticks)) return fail(ReadResult::Invalid, "tick overflow");
        int64_t t = trim_origin_ticks + media_ticks;
        if (trim_duration_known) {
            int64_t max_t = trim_origin_ticks + trim_duration_ticks;
            if (t > max_t) t = max_t;
        }
        if (!fragmented) {
            if (aus.empty()) return fail(ReadResult::Invalid, "no samples");
            size_t idx = lower_bound_au(aus, t);
            cursor = static_cast<int64_t>(idx);
            au = aus[idx];
            return ReadResult::Ready;
        }
        size_t slot_idx = 0;
        ReadResult pr = ReadResult::Invalid;
        if (!find_slot_by_tick(store, t, &slot_idx, need, &pr)) return pr;
        ReadResult found = pr;
        if (found != ReadResult::Ready) {
            if (found == ReadResult::End) {
                // no fragments at all
                return fail(ReadResult::Invalid, "no fragments");
            }
            return found == ReadResult::NeedBytes ? found : fail(found, "fragment map");
        }
        FragSlot& slot = frags[slot_idx];
        if (slot.samples.empty()) return fail(ReadResult::Invalid, "empty fragment");
        size_t idx = lower_bound_au(slot.samples, t);
        frag_cursor = static_cast<int>(slot_idx);
        sample_cursor = static_cast<int>(idx);
        au = slot.samples[idx];
        return ReadResult::Ready;
    }

    ReadResult next(const ByteStore& store, AccessUnit& au, Need& need) {
        if (failed) return fail_result;
        if (!header_done) {
            ReadResult r = parse(store, need);
            if (r != ReadResult::Ready) return r;
        }
        if (!fragmented) {
            if (aus.empty()) return ReadResult::End;
            int64_t ni = cursor + 1;
            if (cursor < 0) ni = 0;
            if (ni < 0 || ni >= static_cast<int64_t>(aus.size())) {
                cursor = static_cast<int64_t>(aus.size()) - 1;
                return ReadResult::End;
            }
            cursor = ni;
            au = aus[static_cast<size_t>(ni)];
            return ReadResult::Ready;
        }
        if (frags.empty()) {
            // Try discover first fragment.
            ReadResult d = discover_next_fragment(store, need);
            if (d != ReadResult::Ready) return d;
        }
        if (frag_cursor < 0) {
            frag_cursor = 0;
            sample_cursor = -1;
        }
        // Advance to next sample.
        while (true) {
            if (frag_cursor >= static_cast<int>(frags.size())) {
                if (frag_eof) return ReadResult::End;
                if (frags.empty() || !frags[0].from_sidx) {
                    ReadResult d = discover_next_fragment(store, need);
                    if (d == ReadResult::NeedBytes) return d;
                    if (d == ReadResult::End) return ReadResult::End;
                    if (d != ReadResult::Ready) return fail(d, "fragment discovery");
                    frag_cursor = static_cast<int>(frags.size()) - 1;
                    sample_cursor = -1;
                } else {
                    return ReadResult::End;
                }
            }
            int next_sample = sample_cursor + 1;
            if (sample_cursor < -1) next_sample = 0;
            // Ensure current slot parsed.
            FragSlot& slot = frags[static_cast<size_t>(frag_cursor)];
            if (!slot.parsed) {
                ReadResult r = ensure_slot(store, static_cast<size_t>(frag_cursor), need);
                if (r != ReadResult::Ready) return r;
            }
            const FragSlot& cs = frags[static_cast<size_t>(frag_cursor)];
            if (next_sample < static_cast<int>(cs.samples.size())) {
                sample_cursor = next_sample;
                au = cs.samples[static_cast<size_t>(next_sample)];
                return ReadResult::Ready;
            }
            // Move to next fragment slot.
            if (frags[0].from_sidx) {
                if (frag_cursor + 1 >= static_cast<int>(frags.size())) {
                    sample_cursor = static_cast<int>(cs.samples.size()) - 1;
                    return ReadResult::End;
                }
                frag_cursor += 1;
                sample_cursor = -1;
            } else {
                if (frag_eof) return ReadResult::End;
                ReadResult d = discover_next_fragment(store, need);
                if (d == ReadResult::NeedBytes) return d;
                if (d == ReadResult::End) return ReadResult::End;
                if (d != ReadResult::Ready) return fail(d, "fragment discovery");
                frag_cursor = static_cast<int>(frags.size()) - 1;
                sample_cursor = -1;
            }
        }
    }

    ReadResult validate_all(const ByteStore& store, Need& need) {
        if (failed) return fail_result;
        if (!header_done) {
            ReadResult r = parse(store, need);
            if (r != ReadResult::Ready) return r;
        }
        if (!fragmented) {
            if (aus.empty()) return fail(ReadResult::Invalid, "no samples");
            validated_all = true;
            return ReadResult::Ready;
        }
        if (frags.empty() || !frags[0].from_sidx) {
            // Discover all remaining fragments.
            while (!frag_eof) {
                ReadResult d = discover_next_fragment(store, need);
                if (d == ReadResult::NeedBytes) return d;
                if (d == ReadResult::End) break;
                if (d != ReadResult::Ready) return d;
            }
        } else {
            for (size_t i = 0; i < frags.size(); ++i) {
                ReadResult r = ensure_slot(store, i, need);
                if (r != ReadResult::Ready) return r;
            }
        }
        if (frags.empty()) return fail(ReadResult::Invalid, "no fragments");
        int64_t total_end = 0;
        bool any = false;
        int64_t prev_end = 0;
        for (auto& s : frags) {
            if (!s.parsed) continue;
            if (!s.samples.empty()) {
                if (any && s.dts_begin != prev_end) return fail(ReadResult::Invalid, "fragment timeline gap");
                any = true;
                prev_end = s.dts_end;
                if (s.dts_end > total_end) total_end = s.dts_end;
            }
        }
        if (!any) return fail(ReadResult::Invalid, "no samples");
        info.total_duration_ticks = total_end;
        if (trim_duration_known) {
            if (trim_origin_ticks >= total_end) return fail(ReadResult::Invalid, "trim beyond fragments");
            int64_t pend = trim_origin_ticks + trim_duration_ticks;
            if (pend > total_end) pend = total_end;
            info.presentation_end_ticks = pend;
        } else {
            info.presentation_end_ticks = total_end;
        }
        refresh_frames48();
        validated_all = true;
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
        int64_t t0 = 0, t1 = 0;
        if (!mp4_frames48_to_ticks(from_frame, timescale, &t0) ||
            !mp4_frames48_to_ticks(to_frame, timescale, &t1)) {
            return fail(ReadResult::Invalid, "tick overflow");
        }
        t0 += trim_origin_ticks;
        t1 += trim_origin_ticks;
        if (trim_duration_known) {
            const int64_t max_t = trim_origin_ticks + trim_duration_ticks;
            if (t0 > max_t) t0 = max_t;
            if (t1 > max_t) t1 = max_t;
        }
        if (!fragmented) {
            if (aus.empty()) return ReadResult::End;
            size_t idx = lower_bound_au(aus, t0);
            for (size_t i = idx; i < aus.size(); ++i) {
                const AccessUnit& au = aus[i];
                if (au.dts > t1) break;
                if (!store.has(au.offset, au.offset + au.size)) {
                    *miss_from = au.offset;
                    *miss_to = au.offset + au.size;
                    return ReadResult::Ready;
                }
            }
            return ReadResult::Ready;
        }
        // Fragmented: ensure fragment headers overlapping the window and check the AU byte ranges.
        if (frags.empty() || !frags[0].from_sidx) {
            // Sequential discovery is required to know fragment times.
            size_t guard = 0;
            for (;;) {
                if (frags.empty()) {
                    ReadResult d = discover_next_fragment(store, need);
                    if (d == ReadResult::NeedBytes) return d;
                    if (d == ReadResult::End) return ReadResult::End;
                    if (d != ReadResult::Ready) return d;
                }
                size_t last = frags.size() - 1;
                ReadResult r = ensure_slot(store, last, need);
                if (r != ReadResult::Ready) return r;
                const FragSlot& s = frags[last];
                if (frag_eof || s.dts_end > t1 || ++guard > 100000) break;
                ReadResult d = discover_next_fragment(store, need);
                if (d == ReadResult::NeedBytes) return d;
                if (d == ReadResult::End) break;
                if (d != ReadResult::Ready) return d;
                if (guard > 100000) return fail(ReadResult::Unsupported, "fragment scan cap");
            }
        }
        // Determine slot range from sidx hints (if present) or actual parsed times.
        size_t start_slot = 0;
        if (!frags.empty() && frags[0].from_sidx) {
            start_slot = frags.size();
            for (size_t i = 0; i < frags.size(); ++i) {
                const FragSlot& s = frags[i];
                const int64_t a = s.sidx_time_start;
                const int64_t b = a + s.sidx_time_duration;
                if (b > t0 && a <= t1) {
                    if (start_slot == frags.size()) start_slot = i;
                }
            }
            if (start_slot == frags.size()) {
                // Window outside sidx spans: clamp to nearest end.
                if (frags.back().sidx_time_start > t1) start_slot = 0;
                else return ReadResult::Ready;
            }
        }
        for (size_t i = start_slot; i < frags.size(); ++i) {
            if (!frags[i].from_sidx && frags[i].parsed && frags[i].dts_begin > t1) break;
            ReadResult r = ensure_slot(store, i, need);
            if (r == ReadResult::NeedBytes) return r;
            if (r != ReadResult::Ready) return r;
            const FragSlot& s = frags[i];
            if (frags[0].from_sidx && !s.from_sidx) break;
            if (frags[0].from_sidx && s.sidx_time_start > t1 && s.sidx_time_duration > 0) break;
            for (const AccessUnit& au : s.samples) {
                if (au.dts + au.duration <= t0) continue;
                if (au.dts > t1) break;
                if (!store.has(au.offset, au.offset + au.size)) {
                    *miss_from = au.offset;
                    *miss_to = au.offset + au.size;
                    return ReadResult::Ready;
                }
            }
        }
        return ReadResult::Ready;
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
        t0 += trim_origin_ticks;
        t1 += trim_origin_ticks;
        int64_t lo = INT64_MAX, hi = -1;
        if (!fragmented) {
            if (aus.empty()) return false;
            size_t idx = lower_bound_au(aus, t0);
            for (size_t i = idx; i < aus.size(); ++i) {
                const AccessUnit& au = aus[i];
                if (au.dts > t1) break;
                lo = std::min(lo, au.offset);
                hi = std::max(hi, au.offset + static_cast<int64_t>(au.size));
            }
        } else {
            for (size_t i = 0; i < frags.size(); ++i) {
                if (!frags[i].parsed) {
                    Need tmp;
                    if (ensure_slot(store, i, tmp) != ReadResult::Ready) continue;
                }
                const FragSlot& s = frags[i];
                if (s.samples.empty()) continue;
                if (s.dts_end <= t0) continue;
                if (s.dts_begin > t1) break;
                for (const AccessUnit& au : s.samples) {
                    if (au.dts > t1) break;
                    if (au.dts + au.duration <= t0) continue;
                    lo = std::min(lo, au.offset);
                    hi = std::max(hi, au.offset + static_cast<int64_t>(au.size));
                }
            }
        }
        if (hi <= lo) return false;
        *start_byte = lo;
        *end_byte = hi;
        return true;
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
        // Need the first 8 bytes (or the whole tiny file). A partial EBML magic waits for 4 bytes first.
        int64_t want = std::min<int64_t>(8, L);
        if (want <= 0) return 0;
        auto g = store.first_gap(0, want);
        if (g.first < g.second) {
            need.from = g.first;
            need.to = g.second;
            return -1;
        }
        // Whole file present but shorter than 8 bytes: cannot be ISO box or EBML; check EBML prefix anyway.
        uint8_t b[8] = {0};
        if (!store.read(0, b, static_cast<size_t>(L))) return 0;
        if (L >= 4 && b[0] == 0x1A && b[1] == 0x45 && b[2] == 0xDF && b[3] == 0xA3) return 0;
        return 0;
    }
    // Check first bytes present (only 8 needed for the header; 16 if largesize).
    auto g = store.first_gap(0, 8);
    if (g.first < g.second) {
        need.from = g.first;
        need.to = g.second;
        return -1;
    }
    uint8_t h[16];
    if (!store.read(0, h, 8)) return 0;
    if (h[0] == 0x1A && h[1] == 0x45 && h[2] == 0xDF && h[3] == 0xA3) return 0;  // EBML, not ISO
    uint32_t size32 = be32(h);
    uint32_t type = be32(h + 4);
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
        uint64_t large = be64(h + 8);
        if (large > static_cast<uint64_t>(L)) return 0;
        size = static_cast<int64_t>(large);
        hdr = 16;
    } else if (size32 == 0) {
        size = L;
    }
    if (size < hdr || size > L) return 0;
    return 1;
}

ReadResult Mp4Index::parse(const ByteStore& store, Need& need) { return impl_->parse(store, need); }
ReadResult Mp4Index::locate(const ByteStore& store, int64_t frame48, AccessUnit& au, Need& need) {
    return impl_->locate(store, frame48, au, need);
}
ReadResult Mp4Index::next(const ByteStore& store, AccessUnit& au, Need& need) {
    return impl_->next(store, au, need);
}
ReadResult Mp4Index::seek_cursor(const ByteStore& store, int64_t frame48, Need& need) {
    AccessUnit au;
    return impl_->locate(store, frame48, au, need);
}
ReadResult Mp4Index::validate_all(const ByteStore& store, Need& need) { return impl_->validate_all(store, need); }
ReadResult Mp4Index::first_missing(const ByteStore& store, int64_t from_frame48, int64_t to_frame48,
                                   int64_t* miss_from, int64_t* miss_to, Need& need) {
    return impl_->first_missing(store, from_frame48, to_frame48, miss_from, miss_to, need);
}
bool Mp4Index::au_byte_span(const ByteStore& store, int64_t from_frame48, int64_t to_frame48, int64_t* start_byte,
                            int64_t* end_byte) {
    return impl_->au_byte_span(store, from_frame48, to_frame48, start_byte, end_byte);
}
bool Mp4Index::ready() const { return impl_->header_done; }
const Mp4Info& Mp4Index::info() const { return impl_->info; }
const std::string& Mp4Index::last_error() const { return impl_->error; }
int64_t Mp4Index::media_frames48() const { return impl_->frames48_exact; }
int64_t Mp4Index::total_frames48() const { return impl_->info.lead_silence_frames48 + impl_->frames48_exact; }
int64_t Mp4Index::au_count() const {
    if (!impl_->fragmented) return static_cast<int64_t>(impl_->aus.size());
    int64_t n = 0;
    for (const auto& f : impl_->frags) {
        if (f.parsed) n += static_cast<int64_t>(f.samples.size());
        else if (f.from_sidx) n += 0;  // unknown until parsed
    }
    return n;
}
bool Mp4Index::eof() const { return impl_->fragmented ? impl_->frag_eof : true; }

}  // namespace xc
