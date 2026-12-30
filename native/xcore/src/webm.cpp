#include "webm.h"

#include <algorithm>
#include <cmath>
#include <cstring>

#include "bytestore.h"
#include "opus.h"

namespace xc {
namespace ebml {

static int vint_len(uint8_t first) {
    for (int i = 0; i < 8; ++i) {
        if (first & (0x80 >> i)) return i + 1;
    }
    return 0;
}

bool read_header(const uint8_t* buf, size_t n, Header* out, bool* invalid) {
    *invalid = false;
    if (n < 1) return false;
    int il = vint_len(buf[0]);
    if (il == 0 || il > 4) {
        *invalid = true;
        return false;
    }
    if (n < static_cast<size_t>(il) + 1) return false;
    uint32_t id = 0;
    for (int i = 0; i < il; ++i) id = (id << 8) | buf[i];
    int sl = vint_len(buf[il]);
    if (sl == 0) {
        *invalid = true;
        return false;
    }
    if (n < static_cast<size_t>(il + sl)) return false;
    uint64_t size = buf[il] & (0xFF >> sl);
    bool all_ones = size == static_cast<uint64_t>(0xFF >> sl);
    for (int i = 1; i < sl; ++i) {
        size = (size << 8) | buf[il + i];
        if (buf[il + i] != 0xFF) all_ones = false;
    }
    out->id = id;
    out->size = all_ones ? kUnknownSize : size;
    out->len = il + sl;
    return true;
}

uint64_t read_uint(const uint8_t* p, size_t n) {
    uint64_t v = 0;
    for (size_t i = 0; i < n && i < 8; ++i) v = (v << 8) | p[i];
    return v;
}

int64_t read_sint(const uint8_t* p, size_t n) {
    if (n == 0 || !p) return 0;
    uint64_t u = 0;
    const size_t k = n < 8 ? n : 8;
    for (size_t i = 0; i < k; ++i) u = (u << 8) | p[i];
    if (k < 8) {
        const uint64_t sign = uint64_t(1) << (8 * k - 1);
        if (u & sign) u |= ~((uint64_t(1) << (8 * k)) - 1);
    }
    int64_t v = 0;
    std::memcpy(&v, &u, sizeof(v));
    return v;
}

double read_float(const uint8_t* p, size_t n) {
    if (n == 4) {
        uint32_t u = static_cast<uint32_t>(read_uint(p, 4));
        float f;
        std::memcpy(&f, &u, 4);
        return f;
    }
    if (n == 8) {
        uint64_t u = read_uint(p, 8);
        double d;
        std::memcpy(&d, &u, 8);
        return d;
    }
    return 0;
}

}  // namespace ebml

namespace {

constexpr int64_t kMaxTimelineMs = 24ll * 3600 * 1000;
constexpr uint64_t kMaxTimelineNs = static_cast<uint64_t>(kMaxTimelineMs) * 1000000ULL;

bool timeline_ms_from_units(uint64_t units, uint64_t scale, int64_t* out) {
    if (!out || scale == 0 || scale > kMaxTimelineNs) return false;
    const long double ms = static_cast<long double>(units) * static_cast<long double>(scale) / 1.0e6L;
    if (!std::isfinite(static_cast<double>(ms)) || ms < 0.0L ||
        ms > static_cast<long double>(kMaxTimelineMs)) {
        return false;
    }
    *out = static_cast<int64_t>(ms);
    return true;
}

// Iterates child elements of a payload buffer. fn(id, payload, size) returns false to stop.
template <typename Fn>
bool for_children(const uint8_t* buf, size_t n, Fn fn, size_t* guard = nullptr, size_t max_guard = SIZE_MAX) {
    size_t p = 0;
    bool seen_crc = false;
    while (p < n) {
        if (guard && ++(*guard) > max_guard) return false;
        ebml::Header eh;
        bool invalid = false;
        if (!ebml::read_header(buf + p, n - p, &eh, &invalid)) return !invalid && p == n;
        if (eh.size == ebml::kUnknownSize || p + eh.len + eh.size > n) return false;
        // RFC 8794 section 11.3.1: CRC-32 must be the first child of its parent and appear only once.
        if (eh.id == ebml::kCRC32) {
            if (eh.size != 4 || p != 0 || seen_crc) return false;
            seen_crc = true;
        }
        if (!fn(eh.id, buf + p + eh.len, static_cast<size_t>(eh.size), eh.len)) return true;
        p += eh.len + static_cast<size_t>(eh.size);
    }
    return true;
}

bool parse_info(const uint8_t* b, size_t n, WebmHeader* h) {
    bool ok = true;
    uint64_t scale = 1000000;
    double duration = 0.0;
    bool have_duration = false;
    if (!for_children(b, n, [&](uint32_t id, const uint8_t* p, size_t s, int) {
            if (id == ebml::kTimecodeScale) {
                if (s == 0 || s > 8) { ok = false; return false; }
                scale = ebml::read_uint(p, s);
                if (scale == 0) scale = 1000000;
                if (scale > kMaxTimelineNs) { ok = false; return false; }
            } else if (id == ebml::kDuration) {
                if (s != 4 && s != 8) { ok = false; return false; }
                duration = ebml::read_float(p, s);
                if (!std::isfinite(duration) || duration < 0.0) { ok = false; return false; }
                have_duration = true;
            }
            return true;
        }) ||
        !ok) {
        return false;
    }
    if (have_duration) {
        const long double ms = static_cast<long double>(duration) * static_cast<long double>(scale) / 1.0e6L;
        if (!std::isfinite(static_cast<double>(ms)) || ms < 0.0L ||
            ms > static_cast<long double>(kMaxTimelineMs)) {
            return false;
        }
    }
    h->timecode_scale = scale;
    h->duration_units = duration;
    h->have_info = true;
    return true;
}

bool parse_tracks(const uint8_t* b, size_t n, WebmHeader* h, std::string* err) {
    bool found = false;
    bool ok = true;
    const bool outer_ok = for_children(b, n, [&](uint32_t id, const uint8_t* p, size_t s, int) {
        if (id != ebml::kTrackEntry) return true;
        uint64_t number = 0, type = 0, delay = 0;
        std::string codec;
        const uint8_t* priv = nullptr;
        size_t priv_n = 0;
        // L1: validate every TrackEntry structurally (including late/invalid CRC-32 placement in
        // subsequent entries), while retaining the first selected Opus audio track.
        const bool entry_ok = for_children(p, s, [&](uint32_t cid, const uint8_t* q, size_t qs, int) {
            if (cid == ebml::kTrackNumber) number = ebml::read_uint(q, qs);
            else if (cid == ebml::kTrackType) type = ebml::read_uint(q, qs);
            else if (cid == ebml::kCodecID) codec.assign(reinterpret_cast<const char*>(q), qs);
            else if (cid == ebml::kCodecPrivate) { priv = q; priv_n = qs; }
            else if (cid == ebml::kCodecDelay) delay = ebml::read_uint(q, qs);
            return true;
        });
        if (!entry_ok) {
            ok = false;
            *err = "invalid TrackEntry";
            return false;
        }
        if (found) return true;
        while (!codec.empty() && codec.back() == '\0') codec.pop_back();
        if (type != 2) return true;
        if (codec != "A_OPUS") {
            *err = "unsupported codec " + codec;
            return true;
        }
        if (!priv || priv_n < 19 || std::memcmp(priv, "OpusHead", 8) != 0) {
            *err = "missing OpusHead";
            return true;
        }
        int channels = priv[9];
        int pre_skip = priv[10] | (priv[11] << 8);
        int mapping = priv[18];
        if (channels < 1 || channels > 2 || mapping != 0) {
            *err = "unsupported Opus channel layout";
            return true;
        }
        h->track_number = number;
        h->channels = channels;
        h->pre_skip = pre_skip;
        h->codec_delay_ns = static_cast<int64_t>(delay);
        found = true;
        err->clear();
        return true;
    });
    if (!outer_ok || !ok) {
        h->have_tracks = false;
        if (err->empty()) *err = "invalid Tracks";
        return false;
    }
    h->have_tracks = found;
    if (!found && err->empty()) *err = "no audio track";
    return found;
}

bool parse_seekhead(const uint8_t* b, size_t n, WebmHeader* h) {
    bool ok = true;
    if (!for_children(b, n, [&](uint32_t id, const uint8_t* p, size_t s, int) {
            if (id != ebml::kSeek) return true;
            uint32_t sid = 0;
            uint64_t pos = 0;
            bool have_id = false, have_pos = false;
            if (!for_children(p, s, [&](uint32_t cid, const uint8_t* q, size_t qs, int) {
                    if (cid == ebml::kSeekID) {
                        if (have_id || qs < 1 || qs > 4) { ok = false; return false; }
                        sid = static_cast<uint32_t>(ebml::read_uint(q, qs));
                        have_id = true;
                    } else if (cid == ebml::kSeekPosition) {
                        if (have_pos || qs < 1 || qs > 8) { ok = false; return false; }
                        pos = ebml::read_uint(q, qs);
                        have_pos = true;
                    }
                    return true;
                }) ||
                !ok) {
                ok = false;
                return false;
            }
            if (have_id && sid == ebml::kCues && have_pos) {
                if (h->cues_pos >= 0 || pos > static_cast<uint64_t>(INT64_MAX) ||
                    h->segment_data < 0 || pos > static_cast<uint64_t>(INT64_MAX - h->segment_data)) {
                    ok = false;
                    return false;
                }
                h->cues_pos = h->segment_data + static_cast<int64_t>(pos);
            }
            return true;
        }) ||
        !ok) {
        return false;
    }
    return true;
}

bool parse_cues(const uint8_t* b, size_t n, WebmHeader* h) {
    std::vector<Cluster> cl;
    bool ok = true;
    size_t budget_entries = 0;
    int64_t budget_bytes = 0;
    auto charge = [&](int64_t bytes) -> bool {
        if (bytes < 0 || budget_entries >= kWebmMaxCueEntries ||
            budget_bytes > kWebmMaxCueMetadataBytes - bytes) {
            return false;
        }
        ++budget_entries;
        budget_bytes += bytes;
        return true;
    };
    size_t direct_children = 0;
    if (!for_children(b, n, [&](uint32_t id, const uint8_t* p, size_t s, int hl) {
            if (!webm_cue_direct_child_charge(&direct_children)) {
                ok = false;
                return false;
            }
            if (id != ebml::kCuePoint) return true;
            int64_t cb = 0;
            if (!webm_cue_element_bytes(hl, s, &cb) || !charge(cb)) {
                ok = false;
                return false;
            }
            int64_t t_units = 0;
            int64_t pos = -1;
            int cue_times = 0;
            int track_positions = 0;
            int positions = 0;
            bool point_ok = true;
            size_t q_guard = 0;
            if (!for_children(p, s, [&](uint32_t cid, const uint8_t* q, size_t qs, int chl) {
                    if (cid == ebml::kCueTime) {
                        if (++cue_times > 1 || qs < 1 || qs > 8) { point_ok = false; return false; }
                        int64_t ch = 0;
                        if (!webm_cue_element_bytes(chl, qs, &ch) || !charge(ch)) {
                            point_ok = false;
                            return false;
                        }
                        const uint64_t t = ebml::read_uint(q, qs);
                        if (t > static_cast<uint64_t>(INT64_MAX)) { point_ok = false; return false; }
                        t_units = static_cast<int64_t>(t);
                    } else if (cid == ebml::kCueTrackPositions) {
                        if (++track_positions > 1) { point_ok = false; return false; }
                        int64_t ch = 0;
                        if (!webm_cue_element_bytes(chl, qs, &ch) || !charge(ch)) {
                            point_ok = false;
                            return false;
                        }
                        size_t r_guard = 0;
                        if (!for_children(q, qs, [&](uint32_t tid, const uint8_t* r, size_t rs, int rhl) {
                                if (tid == ebml::kCueClusterPosition) {
                                    if (++positions > 1 || rs < 1 || rs > 8) {
                                        point_ok = false;
                                        return false;
                                    }
                                    int64_t rh = 0;
                                    if (!webm_cue_element_bytes(rhl, rs, &rh) || !charge(rh)) {
                                        point_ok = false;
                                        return false;
                                    }
                                    const uint64_t v = ebml::read_uint(r, rs);
                                    const uint64_t seg_len =
                                        h->segment_end >= h->segment_data
                                            ? static_cast<uint64_t>(h->segment_end - h->segment_data)
                                            : 0;
                                    if (v > static_cast<uint64_t>(INT64_MAX) || seg_len == 0 || v >= seg_len) {
                                        point_ok = false;
                                        return false;
                                    }
                                    pos = static_cast<int64_t>(v);
                                }
                                return true;
                            }, &r_guard, kWebmMaxCueEntries) ||
                            !point_ok) {
                            point_ok = false;
                            return false;
                        }
                    }
                    return true;
                }, &q_guard, kWebmMaxCueEntries) ||
                !point_ok) {
                ok = false;
                return false;
            }
            // H10/M8: every CuePoint must carry exactly one CueTime and one unambiguous cluster position.
            if (track_positions != 1 || positions != 1 || pos < 0 || cue_times != 1) {
                ok = false;
                return false;
            }
            Cluster c;
            c.offset = h->segment_data + pos;
            c.cue_time_units = static_cast<uint64_t>(t_units);
            c.cue_has_time = true;
            cl.push_back(c);
            return true;
        }) ||
        !ok) {
        return false;
    }
    if (cl.empty()) return false;
    std::sort(cl.begin(), cl.end(), [](const Cluster& a, const Cluster& b) { return a.offset < b.offset; });
    for (size_t i = 0; i < cl.size(); ++i) {
        if (i > 0) {
            if (cl[i].offset == cl[i - 1].offset) return false;  // duplicate/ambiguous cluster position
            if (cl[i].cue_time_units <= cl[i - 1].cue_time_units) return false;  // non-monotonic CueTime
        }
    }
    h->clusters = std::move(cl);
    h->have_cues = !h->clusters.empty();
    return true;
}
}  // namespace

bool webm_units_to_ms(uint64_t units, uint64_t scale, int64_t* out_ms) {
    return timeline_ms_from_units(units, scale, out_ms);
}

namespace {

class StoreScanIo : public WebmScanIo {
public:
    StoreScanIo(const ByteStore& store, int64_t limit, int64_t* need_from, int64_t* need_to)
        : store_(store),
          limit_(limit < 0 || limit > store.length() ? store.length() : limit),
          need_from_(need_from),
          need_to_(need_to) {}
    int64_t size() const override { return limit_; }
    int header(int64_t pos, ebml::Header* eh, int64_t* end_off) override {
        // M1/H1: header lookahead is bounded by the containing Segment and requests only the exact
        // variable-length ID+size bytes needed for this header, never a 64 KiB expansion, trailing
        // payload bytes, or bytes outside the scan limit.
        const int64_t L = limit_;
        if (pos < 0 || pos >= L || !eh) return -1;
        if (!store_.has(pos, pos + 1)) {
            set_need(pos, pos + 1);
            return 0;
        }
        uint8_t first = 0;
        if (!store_.read(pos, &first, 1)) return -1;
        const int il = ebml::vint_len(first);
        if (il <= 0 || il > 4) return -1;
        if (pos + il >= L) return -1;
        if (!store_.has(pos + il, pos + il + 1)) {
            set_need(pos + il, pos + il + 1);
            return 0;
        }
        uint8_t sfirst = 0;
        if (!store_.read(pos + il, &sfirst, 1)) return -1;
        const int sl = ebml::vint_len(sfirst);
        if (sl <= 0) return -1;
        const int64_t hlen = static_cast<int64_t>(il + sl);
        if (hlen > 12 || pos > L - hlen) return -1;
        if (!store_.has(pos, pos + hlen)) {
            set_need(pos, pos + hlen);
            return 0;
        }
        uint8_t hb[12];
        if (!store_.read(pos, hb, static_cast<size_t>(hlen))) return -1;
        bool invalid = false;
        if (!ebml::read_header(hb, static_cast<size_t>(hlen), eh, &invalid) || invalid || eh->id == 0 ||
            eh->len <= 0) {
            return -1;
        }
        if (eh->size == ebml::kUnknownSize) {
            *end_off = -1;
            return 1;
        }
        if (eh->size > static_cast<uint64_t>(INT64_MAX)) return -1;
        if (static_cast<int64_t>(eh->len) > L - pos) return -1;
        const int64_t payload = pos + static_cast<int64_t>(eh->len);
        const int64_t body = static_cast<int64_t>(eh->size);
        if (body > L - payload) return -1;
        *end_off = payload + body;
        return 1;
    }
    int read(int64_t pos, uint8_t* dst, size_t n) override {
        const int64_t L = limit_;
        if (n == 0) return 1;
        if (pos < 0 || pos > L || static_cast<int64_t>(n) > L - pos) return -1;
        if (!store_.has(pos, pos + static_cast<int64_t>(n))) {
            set_need(pos, pos + static_cast<int64_t>(n));
            return 0;
        }
        if (!store_.read(pos, dst, n)) return -1;
        return 1;
    }
private:
    void set_need(int64_t pos, int64_t want_end) {
        if (!need_from_ || !need_to_) return;
        const int64_t L = limit_;
        if (pos < 0) pos = 0;
        if (pos >= L) {
            *need_from_ = *need_to_ = 0;
            return;
        }
        const int64_t end = std::min<int64_t>(L, std::max<int64_t>(pos + 1, want_end));
        int64_t a = pos;
        auto g = store_.first_gap(pos, end);
        if (g.first < g.second) a = g.first;
        *need_from_ = a;
        *need_to_ = end;
    }
    const ByteStore& store_;
    const int64_t limit_;
    int64_t* need_from_;
    int64_t* need_to_;
};

}  // namespace

WebmScanResult webm_find_next_cluster(WebmScanIo& io, int64_t from, int64_t limit, int* guard, int max_guard,
                                      int64_t* found) {
    if (!found || !guard || from < 0) return WebmScanResult::Invalid;
    *found = -1;
    const int64_t L = io.size();
    if (L < 0) return WebmScanResult::Invalid;
    if (limit > L) limit = L;
    int64_t pos = from;
    while (pos < limit) {
        if (*guard >= max_guard) return WebmScanResult::Invalid;
        ++*guard;
        ebml::Header eh{};
        int64_t end = 0;
        const int hr = io.header(pos, &eh, &end);
        if (hr == 0) return WebmScanResult::NeedBytes;
        if (hr < 0 || eh.id == 0 || eh.len <= 0) return WebmScanResult::Invalid;
        // RFC 8794 section 11.3.1: Segment-level CRC-32 can only be the unique first child of Segment.
        // This scanner only runs at or after the first Cluster, so any 0xBF here is misplaced.
        if (eh.id == ebml::kCRC32) return WebmScanResult::Invalid;
        if (eh.id == ebml::kCluster) {
            *found = pos;
            return WebmScanResult::Ok;
        }
        if (eh.size == ebml::kUnknownSize || end <= pos || end > limit) return WebmScanResult::Invalid;
        pos = end;
    }
    return WebmScanResult::Ok;
}

WebmScanResult webm_cluster_geometry(WebmScanIo& io, int64_t cluster_off, int64_t limit, int* guard, int max_guard,
                                     WebmClusterGeometry* out) {
    if (!out || !guard || cluster_off < 0) return WebmScanResult::Invalid;
    *out = WebmClusterGeometry{};
    const int64_t L = io.size();
    if (L < 0) return WebmScanResult::Invalid;
    if (limit > L) limit = L;
    if (cluster_off >= limit) return WebmScanResult::Invalid;
    if (*guard >= max_guard) return WebmScanResult::Invalid;
    ++*guard;
    ebml::Header ch{};
    int64_t end = 0;
    const int hr = io.header(cluster_off, &ch, &end);
    if (hr == 0) return WebmScanResult::NeedBytes;
    if (hr < 0 || ch.id != ebml::kCluster || ch.len <= 0) return WebmScanResult::Invalid;
    const int64_t payload = cluster_off + static_cast<int64_t>(ch.len);
    if (payload > limit) return WebmScanResult::Invalid;
    out->offset = cluster_off;
    out->unknown_size = ch.size == ebml::kUnknownSize;
    auto read_timecode = [&](int64_t payload_off, uint64_t size, int64_t* units) -> int {
        if (size < 1 || size > 8 || payload_off < 0 || payload_off > L - static_cast<int64_t>(size)) return -1;
        uint8_t b[8];
        const int rr = io.read(payload_off, b, static_cast<size_t>(size));
        if (rr == 0) return 0;
        if (rr < 0) return -1;
        const uint64_t v = ebml::read_uint(b, static_cast<size_t>(size));
        if (v > static_cast<uint64_t>(INT64_MAX)) return -1;
        *units = static_cast<int64_t>(v);
        return 1;
    };
    if (ch.size != ebml::kUnknownSize) {
        if (end <= cluster_off || end > limit) return WebmScanResult::Invalid;
        out->end = end;
        int64_t p = payload;
        while (p < end) {
            if (*guard >= max_guard) return WebmScanResult::Invalid;
            ++*guard;
            ebml::Header eh{};
            int64_t eend = 0;
            const int r = io.header(p, &eh, &eend);
            if (r == 0) return WebmScanResult::NeedBytes;
            if (r < 0 || eh.id == 0 || eh.len <= 0 || eh.size == ebml::kUnknownSize || eend <= p || eend > end) {
                return WebmScanResult::Invalid;
            }
            if (eh.id == ebml::kTimecode) {
                if (out->have_time) return WebmScanResult::Invalid;
                int64_t units = 0;
                const int tr = read_timecode(p + static_cast<int64_t>(eh.len), eh.size, &units);
                if (tr == 0) return WebmScanResult::NeedBytes;
                if (tr < 0) return WebmScanResult::Invalid;
                out->time_units = units;
                out->have_time = true;
                return WebmScanResult::Ok;  // Timecode found: bounded early exit (typically the first child)
            }
            p = eend;
        }
        return WebmScanResult::Ok;  // absent Timecode defaults to 0
    }
    // Unknown-size cluster: its boundary is the next top-level Cluster (or the segment end). Walk
    // structurally by declared child sizes; record the Timecode child if encountered.
    int64_t p = payload;
    while (p < limit) {
        if (*guard >= max_guard) return WebmScanResult::Invalid;
        ++*guard;
        ebml::Header eh{};
        int64_t eend = 0;
        const int r = io.header(p, &eh, &eend);
        if (r == 0) return WebmScanResult::NeedBytes;
        if (r < 0 || eh.id == 0 || eh.len <= 0) return WebmScanResult::Invalid;
        if (eh.id == ebml::kCluster) {
            out->end = p;
            return WebmScanResult::Ok;
        }
        if (eh.size == ebml::kUnknownSize || eend <= p || eend > limit) return WebmScanResult::Invalid;
        if (eh.id == ebml::kTimecode) {
            if (out->have_time) return WebmScanResult::Invalid;
            int64_t units = 0;
            const int tr = read_timecode(p + static_cast<int64_t>(eh.len), eh.size, &units);
            if (tr == 0) return WebmScanResult::NeedBytes;
            if (tr < 0) return WebmScanResult::Invalid;
            out->time_units = units;
            out->have_time = true;
        }
        p = eend;
    }
    out->end = limit;
    return WebmScanResult::Ok;
}

WebmScanResult webm_store_find_next_cluster(const ByteStore& store, int64_t from, int64_t limit, int64_t* found,
                                            int64_t* need_from, int64_t* need_to) {
    int64_t nf = 0, nt = 0;
    StoreScanIo io(store, limit, &nf, &nt);
    int guard = 0;
    WebmScanResult r = webm_find_next_cluster(io, from, limit, &guard, 200000, found);
    if (r == WebmScanResult::NeedBytes) {
        if (need_from) *need_from = nf;
        if (need_to) *need_to = nt;
    }
    return r;
}

WebmScanResult webm_store_cluster_geometry(const ByteStore& store, int64_t cluster_off, int64_t limit,
                                           WebmClusterGeometry* out, int64_t* need_from, int64_t* need_to) {
    int64_t nf = 0, nt = 0;
    StoreScanIo io(store, limit, &nf, &nt);
    int guard = 0;
    WebmScanResult r = webm_cluster_geometry(io, cluster_off, limit, &guard, 200000, out);
    if (r == WebmScanResult::NeedBytes) {
        if (need_from) *need_from = nf;
        if (need_to) *need_to = nt;
    }
    return r;
}

WebmCueValidation webm_store_validate_cues(const ByteStore& store, WebmHeader* h, WebmCueValidationState* state,
                                           int64_t* need_from, int64_t* need_to) {
    if (!h || !state) return WebmCueValidation::Invalid;
    if (!state->started) {
        state->started = true;
        state->pos = h->first_cluster;
        state->idx = 0;
    }
    int64_t pos = state->pos;
    size_t idx = state->idx;
    while (pos < h->segment_end) {
        int64_t found = -1, nf = 0, nt = 0;
        WebmScanResult sr =
            webm_store_find_next_cluster(store, pos, h->segment_end, &found, &nf, &nt);
        if (sr == WebmScanResult::NeedBytes) {
            state->pos = pos;
            state->idx = idx;
            if (need_from) *need_from = nf;
            if (need_to) *need_to = nt;
            return WebmCueValidation::Incomplete;
        }
        if (sr != WebmScanResult::Ok) return WebmCueValidation::Invalid;
        if (found < 0) break;
        if (found >= h->segment_end) return WebmCueValidation::Invalid;
        WebmClusterGeometry geo;
        int64_t gnf = 0, gnt = 0;
        sr = webm_store_cluster_geometry(store, found, h->segment_end, &geo, &gnf, &gnt);
        if (sr == WebmScanResult::NeedBytes) {
            state->pos = pos;
            state->idx = idx;
            if (need_from) *need_from = gnf;
            if (need_to) *need_to = gnt;
            return WebmCueValidation::Incomplete;
        }
        if (sr != WebmScanResult::Ok || geo.end <= found || geo.end > h->segment_end) {
            return WebmCueValidation::Invalid;
        }
        int64_t cms = 0;
        if (!webm_units_to_ms(geo.have_time ? static_cast<uint64_t>(geo.time_units) : 0, h->timecode_scale,
                              &cms)) {
            return WebmCueValidation::Invalid;
        }
        if (idx >= h->clusters.size() || h->clusters[idx].offset != found || h->clusters[idx].time_ms != cms) {
            return WebmCueValidation::Invalid;
        }
        h->clusters[idx].end = geo.end;
        ++idx;
        pos = geo.end;
        state->pos = pos;
        state->idx = idx;
    }
    if (idx != h->clusters.size()) return WebmCueValidation::Invalid;
    h->cues_physical_validated = true;
    return WebmCueValidation::Valid;
}

ParseResult parse_header(const ByteStore& store, WebmHeader* out, int64_t* need_from, int64_t* need_to,
                         std::string* error) {
    WebmHeader h;
    const int64_t L = store.length();
    uint8_t hb[12];
    std::vector<uint8_t> body;

    // Reads an element header at pos within [0, limit): 1 = ok, 0 = bytes missing, -1 = invalid.
    auto header_at = [&](int64_t pos, ebml::Header* eh, int64_t limit) -> int {
        if (pos < 0 || pos >= limit) return -1;
        size_t n = static_cast<size_t>(std::min<int64_t>(sizeof(hb), limit - pos));
        if (!store.read(pos, hb, n)) {
            *need_from = pos;
            // Request only the exact element-header bytes needed here; a generic 64 KiB chunk can cross
            // an in-window cluster boundary for compact clusters (H1).
            *need_to = std::min(limit, pos + static_cast<int64_t>(n));
            return 0;
        }
        bool invalid = false;
        if (!ebml::read_header(hb, n, eh, &invalid)) return -1;
        return 1;
    };
    // Loads the payload of the element at pos into `body` within [0, limit).
    auto load_body = [&](int64_t pos, const ebml::Header& eh, int64_t limit) -> int {
        int64_t a = pos + eh.len;
        int64_t b = a + static_cast<int64_t>(eh.size);
        if (eh.size == ebml::kUnknownSize || b > limit) return -1;
        body.resize(static_cast<size_t>(b - a));
        if (!store.read(a, body.data(), body.size())) {
            *need_from = pos;
            // M1: never expand a header-body request past the declared element end (a 64 KiB chunk
            // heuristic could cross into clusters beyond a small preload window).
            *need_to = std::min(limit, b);
            return 0;
        }
        return 1;
    };

    ebml::Header eh;
    int r = header_at(0, &eh, L);
    if (r <= 0) return r == 0 ? ParseResult::NeedBytes : (*error = "not EBML", ParseResult::Error);
    if (eh.id != ebml::kEBML || eh.size == ebml::kUnknownSize) {
        *error = "not EBML";
        return ParseResult::Error;
    }
    int64_t pos = eh.len + static_cast<int64_t>(eh.size);
    r = header_at(pos, &eh, L);
    if (r <= 0) return r == 0 ? ParseResult::NeedBytes : (*error = "no Segment", ParseResult::Error);
    if (eh.id != ebml::kSegment) {
        *error = "no Segment";
        return ParseResult::Error;
    }
    h.segment_data = pos + eh.len;
    h.segment_end = eh.size == ebml::kUnknownSize ? L : std::min(L, h.segment_data + static_cast<int64_t>(eh.size));
    pos = h.segment_data;
    int cues_elements = 0;
    bool segment_seen_crc = false;

    while (pos < h.segment_end) {
        r = header_at(pos, &eh, h.segment_end);
        if (r == 0) return ParseResult::NeedBytes;
        if (r < 0) {
            *error = "bad element";
            return ParseResult::Error;
        }
        if (eh.id == ebml::kCRC32) {
            // RFC 8794 section 11.3.1: Segment CRC-32 must be the unique first child with 4 payload bytes.
            if (eh.size != 4 || pos != h.segment_data || segment_seen_crc) {
                *error = "invalid Segment CRC-32";
                return ParseResult::Error;
            }
            segment_seen_crc = true;
            pos += eh.len + static_cast<int64_t>(eh.size);
            continue;
        }
        if (eh.id == ebml::kCluster) {
            h.first_cluster = pos;
            break;
        }
        if (eh.size == ebml::kUnknownSize) {
            *error = "unknown-size element in header";
            return ParseResult::Error;
        }
        if (eh.id == ebml::kCues && static_cast<int64_t>(eh.size) > kWebmMaxCuesBytes) {
            *error = "Cues too large";
            return ParseResult::Error;
        }
        if (eh.id == ebml::kSeekHead || eh.id == ebml::kInfo || eh.id == ebml::kTracks || eh.id == ebml::kCues) {
            r = load_body(pos, eh, h.segment_end);
            if (r == 0) return ParseResult::NeedBytes;
            if (r < 0) {
                *error = "truncated header element";
                return ParseResult::Error;
            }
            if (eh.id == ebml::kSeekHead) {
                if (!parse_seekhead(body.data(), body.size(), &h)) {
                    *error = "invalid/competing SeekHead";
                    return ParseResult::Error;
                }
            } else if (eh.id == ebml::kInfo) {
                if (!parse_info(body.data(), body.size(), &h)) {
                    *error = "invalid Info";
                    return ParseResult::Error;
                }
            } else if (eh.id == ebml::kTracks) {
                if (!parse_tracks(body.data(), body.size(), &h, error)) return ParseResult::Error;
            } else {
                if (++cues_elements > 1) {
                    *error = "competing Cues";
                    return ParseResult::Error;
                }
                if (static_cast<int64_t>(eh.size) > kWebmMaxCuesBytes) {
                    *error = "Cues too large";
                    return ParseResult::Error;
                }
                if (!parse_cues(body.data(), body.size(), &h)) {
                    *error = "invalid/ambiguous Cues";
                    return ParseResult::Error;
                }
            }
        }
        pos += eh.len + static_cast<int64_t>(eh.size);
    }

    if (!h.have_tracks) {
        if (error->empty()) *error = "no Tracks before the first Cluster";
        return ParseResult::Error;
    }
    if (h.first_cluster == 0) {
        *error = "no Cluster";
        return ParseResult::Error;
    }
    // Cues after the clusters (not YouTube's layout, but legal): fetch them from the SeekHead position.
    if (!h.have_cues && h.cues_pos >= 0) {
        if (h.cues_pos <= h.first_cluster || h.cues_pos >= h.segment_end) {
            *error = "SeekHead Cues target is not a post-cluster Cues element";
            return ParseResult::Error;
        }
        r = header_at(h.cues_pos, &eh, h.segment_end);
        if (r == 0) return ParseResult::NeedBytes;
        if (r < 0 || eh.id != ebml::kCues || eh.size == ebml::kUnknownSize ||
            static_cast<int64_t>(eh.size) > kWebmMaxCuesBytes) {
            *error = "SeekHead Cues target is not Cues";
            return ParseResult::Error;
        }
        r = load_body(h.cues_pos, eh, h.segment_end);
        if (r == 0) return ParseResult::NeedBytes;
        if (r < 0) {
            *error = "truncated Cues";
            return ParseResult::Error;
        }
        if (!parse_cues(body.data(), body.size(), &h)) {
            *error = "invalid/ambiguous Cues";
            return ParseResult::Error;
        }
    }
    if (h.have_cues) {
        // H10/M8: resolve effective cue timestamps with the final Info.TimecodeScale, require strict
        // physical order, and prove the cue index matches every physical cluster (including unknown-size
        // cluster boundaries) and its actual Timecode before accepting the file.
        int64_t prev_ms = -1;
        for (auto& c : h.clusters) {
            if (!c.cue_has_time) {
                *error = "Cues missing CueTime";
                return ParseResult::Error;
            }
            int64_t ms = 0;
            if (!webm_units_to_ms(c.cue_time_units, h.timecode_scale, &ms)) {
                *error = "CueTime out of timeline";
                return ParseResult::Error;
            }
            if (prev_ms >= 0 && ms <= prev_ms) {
                *error = "Cues non-monotonic CueTime";
                return ParseResult::Error;
            }
            c.time_ms = ms;
            prev_ms = ms;
        }
        // Validate cue/physical relationship when the bytes are available; sparse streaming defers
        // remaining checks to Track::validate_webm_cues_locked as clusters arrive.
        WebmCueValidationState vstate;
        WebmCueValidation vr = webm_store_validate_cues(store, &h, &vstate, need_from, need_to);
        if (vr == WebmCueValidation::Invalid) {
            *error = "Cues disagree with physical Clusters";
            return ParseResult::Error;
        }
    }
    if (!h.have_cues) {
        // No index: clusters are discovered structurally one after another as bytes arrive.
        Cluster c;
        c.offset = h.first_cluster;
        c.time_ms = 0;
        h.clusters.push_back(c);
    }
    *out = std::move(h);
    return ParseResult::Done;
}

bool cluster_end_from_store(const ByteStore& store, const WebmHeader& h, Cluster* c) {
    uint8_t hb[12];
    size_t n = static_cast<size_t>(std::min<int64_t>(sizeof(hb), store.length() - c->offset));
    if (n == 0 || !store.read(c->offset, hb, n)) return false;
    ebml::Header eh;
    bool invalid = false;
    if (!ebml::read_header(hb, n, &eh, &invalid) || eh.id != ebml::kCluster) {
        // Corrupt index entry: treat as an empty cluster that ends right here.
        c->end = c->offset;
        return true;
    }
    if (eh.size == ebml::kUnknownSize) return false;  // caller falls back to the next cluster's offset
    c->end = std::min(h.segment_end, c->offset + eh.len + static_cast<int64_t>(eh.size));
    return true;
}

bool parse_cluster(const uint8_t* buf, size_t n, const WebmHeader& h, Cluster* c) {
    if (!buf || !c) return false;
    c->pres_has_audible = false;
    c->pres_first_audible_start = 0;
    c->pres_trim_shift = 0;
    ebml::Header eh;
    bool invalid = false;
    if (!ebml::read_header(buf, n, &eh, &invalid) || eh.id != ebml::kCluster || eh.len <= 0) {
        c->packets.clear();
        c->parsed = true;
        return false;
    }
    size_t pay_end = n;
    if (eh.size != ebml::kUnknownSize) {
        if (eh.size > static_cast<uint64_t>(n - static_cast<size_t>(eh.len))) {
            c->packets.clear();
            c->parsed = true;
            return false;
        }
        pay_end = static_cast<size_t>(eh.len) + static_cast<size_t>(eh.size);
    }
    if (pay_end < static_cast<size_t>(eh.len)) {
        c->packets.clear();
        c->parsed = true;
        return false;
    }
    const uint8_t* pay = buf + eh.len;
    size_t pay_n = pay_end - static_cast<size_t>(eh.len);

    int64_t cluster_tc = -1;
    bool bad_cluster = false;
    std::vector<OpusPacket> packets;
    int64_t packet_meta_bytes = 0;
    int64_t payload_total_cluster = 0;
    int64_t prev_end = INT64_MIN;
    const long double samples_per_unit = static_cast<long double>(h.timecode_scale) * 48000.0L / 1.0e9L;
    const long double frames_limit = static_cast<long double>(WebmHeader::kMaxTimelineMs) * 48.0L;
    const int64_t discard_limit = WebmHeader::kMaxTimelineMs * 1000000LL;
    if (!(samples_per_unit > 0.0L) || !std::isfinite(static_cast<double>(samples_per_unit)) ||
        h.timecode_scale == 0 ||
        h.timecode_scale > static_cast<uint64_t>(discard_limit)) {
        bad_cluster = true;
    }

    auto add_block = [&](const uint8_t* b, size_t bn, int64_t discard_ns) -> bool {
        auto reject = [&]() -> bool {
            bad_cluster = true;
            return false;
        };
        if (bad_cluster) return false;
        if (!b || bn < 1) return reject();
        int tl = 0;
        for (int i = 0; i < 8; ++i) {
            if (b[0] & (0x80 >> i)) { tl = i + 1; break; }
        }
        if (tl == 0 || tl > 8 || bn < static_cast<size_t>(tl)) return reject();
        uint64_t track = b[0] & (0xFF >> tl);
        for (int i = 1; i < tl; ++i) track = (track << 8) | b[i];
        if (track != h.track_number) return true;  // another-track block is ignored
        if (bn < static_cast<size_t>(tl) + 3) return reject();
        // M8: bound signed DiscardPadding before scaling/rounding; malformed values reject the cluster.
        if (discard_ns < -discard_limit || discard_ns > discard_limit) return reject();
        int16_t rel = static_cast<int16_t>((b[tl] << 8) | b[tl + 1]);
        uint8_t flags = b[tl + 2];
        const uint8_t* d = b + tl + 3;
        size_t dn = bn - static_cast<size_t>(tl) - 3;
        int lacing = (flags >> 1) & 3;

        size_t frame_count = 1;
        size_t fsz[256] = {};
        size_t data_off = 0;
        if (lacing == 0) {
            if (dn == 0) return reject();
            fsz[0] = dn;
            frame_count = 1;
            data_off = 0;
        } else {
            if (dn < 1) return reject();
            int count = d[0] + 1;
            // M9: lacing with a declared frame count of 1 is malformed/ambiguous; exact RFC 9559
            // lacing flags are 1=Xiph, 2=fixed-size, 3=EBML-sized.
            if (count < 2 || count > 256) return reject();
            frame_count = static_cast<size_t>(count);
            size_t p = 1;
            uint64_t used = 0;
            if (lacing == 1) {  // Xiph
                for (size_t i = 0; i + 1 < frame_count; ++i) {
                    uint64_t s = 0;
                    bool done = false;
                    while (p < dn) {
                        uint8_t v = d[p++];
                        if (s > kWebmMaxLacedFrameBytes || v > kWebmMaxLacedFrameBytes - s) return reject();
                        s += v;
                        if (v != 255) {
                            done = true;
                            break;
                        }
                    }
                    if (!done || s == 0) return reject();
                    fsz[i] = static_cast<size_t>(s);
                    used += s;
                    if (used > static_cast<uint64_t>(kWebmMaxLacedPayloadBytes) ||
                        used > static_cast<uint64_t>(dn)) {
                        return reject();
                    }
                }
                const size_t rem_payload = dn - p;
                if (used >= rem_payload) return reject();
                fsz[frame_count - 1] = rem_payload - static_cast<size_t>(used);
                data_off = p;
            } else if (lacing == 2) {  // fixed-size (RFC 9559)
                const size_t payload = dn - 1;
                if (payload % frame_count != 0) return reject();
                const size_t each = payload / frame_count;
                if (each == 0 || each > kWebmMaxLacedFrameBytes) return reject();
                if (payload > static_cast<size_t>(kWebmMaxLacedPayloadBytes)) return reject();
                for (size_t i = 0; i < frame_count; ++i) fsz[i] = each;
                data_off = 1;
            } else {  // EBML (RFC 9559 flag 3)
                auto vint = [&](bool is_signed, int64_t* v) -> bool {
                    if (p >= dn) return false;
                    int l = 0;
                    for (int i = 0; i < 8; ++i) {
                        if (d[p] & (0x80 >> i)) { l = i + 1; break; }
                    }
                    if (l == 0 || l > 8 || p + static_cast<size_t>(l) > dn) return false;
                    uint64_t u = d[p] & (0xFF >> l);
                    for (int i = 1; i < l; ++i) u = (u << 8) | d[p + i];
                    p += static_cast<size_t>(l);
                    if (u > static_cast<uint64_t>(INT64_MAX)) return false;
                    *v = is_signed ? static_cast<int64_t>(u) - ((int64_t(1) << (7 * l - 1)) - 1)
                                   : static_cast<int64_t>(u);
                    return true;
                };
                int64_t s = 0;
                if (!vint(false, &s) || s <= 0 || s > static_cast<int64_t>(kWebmMaxLacedFrameBytes)) {
                    return reject();
                }
                fsz[0] = static_cast<size_t>(s);
                used = static_cast<uint64_t>(s);
                if (used > static_cast<uint64_t>(kWebmMaxLacedPayloadBytes)) return reject();
                for (size_t i = 1; i + 1 < frame_count; ++i) {
                    int64_t diff = 0;
                    if (!vint(true, &diff)) return reject();
                    if ((diff > 0 && s > INT64_MAX - diff) || (diff < 0 && s < INT64_MIN - diff)) return reject();
                    s += diff;
                    if (s <= 0 || s > static_cast<int64_t>(kWebmMaxLacedFrameBytes)) return reject();
                    fsz[i] = static_cast<size_t>(s);
                    used += static_cast<uint64_t>(s);
                    if (used > static_cast<uint64_t>(kWebmMaxLacedPayloadBytes)) return reject();
                }
                const size_t rem_payload = dn - p;
                if (used >= rem_payload) return reject();
                fsz[frame_count - 1] = rem_payload - static_cast<size_t>(used);
                data_off = p;
            }
        }
        // Validate every frame and the complete payload (including the final frame) before any insertion.
        int64_t total_payload = 0;
        for (size_t i = 0; i < frame_count; ++i) {
            if (fsz[i] == 0 || fsz[i] > kWebmMaxLacedFrameBytes) return reject();
            if (total_payload > kWebmMaxLacedPayloadBytes - static_cast<int64_t>(fsz[i])) return reject();
            total_payload += static_cast<int64_t>(fsz[i]);
        }
        if (data_off + static_cast<size_t>(total_payload) != dn) return reject();
        if (packets.size() > kWebmMaxClusterPackets ||
            frame_count > kWebmMaxClusterPackets - packets.size()) {
            return reject();
        }
        if (frame_count > SIZE_MAX / sizeof(OpusPacket)) return reject();
        const int64_t add_meta = static_cast<int64_t>(frame_count * sizeof(OpusPacket));
        if (add_meta < 0 || packet_meta_bytes > kWebmMaxPacketMetaBytes - add_meta) return reject();
        if (payload_total_cluster > kWebmMaxLacedPayloadBytes - total_payload) return reject();

        const int64_t base_tc = cluster_tc < 0 ? 0 : cluster_tc;
        const int64_t rel64 = static_cast<int64_t>(rel);
        if ((rel64 > 0 && base_tc > INT64_MAX - rel64) ||
            (rel64 < 0 && base_tc < INT64_MIN - rel64)) {
            return reject();
        }
        const int64_t units = base_tc + rel64;
        const long double raw_start = static_cast<long double>(units) * samples_per_unit;
        if (!std::isfinite(static_cast<double>(raw_start)) || raw_start < -frames_limit ||
            raw_start > frames_limit * 2.0L) {
            return reject();
        }
        // Validate every Opus packet duration; reject invalid TOCs instead of falling back to 960.
        int frame_nb[256] = {};
        size_t rel_off = data_off;
        for (size_t i = 0; i < frame_count; ++i) {
            const uint8_t* fp = d + rel_off;
            const int nb =
                opus_packet_get_nb_samples(fp, static_cast<opus_int32>(fsz[i]), 48000);
            if (nb <= 0 || nb > 5760) return reject();
            frame_nb[i] = nb;
            rel_off += fsz[i];
        }
        int64_t start = sample_start(units, samples_per_unit, h.pre_skip, frame_nb[0]);
        if (start < -static_cast<int64_t>(frames_limit) ||
            start > static_cast<int64_t>(frames_limit) * 2) {
            return reject();
        }
        if (prev_end != INT64_MIN && std::llabs(start - prev_end) <= 48) start = prev_end;  // sample continuity
        OpusPacket tmp[256];
        rel_off = data_off;
        for (size_t i = 0; i < frame_count; ++i) {
            const uint8_t* fp = d + rel_off;
            OpusPacket pk;
            pk.offset = c->offset + (fp - buf);
            pk.size = static_cast<uint32_t>(fsz[i]);
            pk.start = start;
            pk.frames = frame_nb[i];
            pk.trim_end = 0;
            if (start > INT64_MAX - pk.frames || start < INT64_MIN + pk.frames) return reject();
            start += pk.frames;
            if (start > static_cast<int64_t>(frames_limit) * 3) return reject();
            tmp[i] = pk;
            rel_off += fsz[i];
        }
        if (discard_ns > 0) {
            if (!webm_distribute_discard_padding(tmp, frame_count, discard_ns)) return reject();
        }
        for (size_t i = 0; i < frame_count; ++i) packets.push_back(tmp[i]);
        packet_meta_bytes += add_meta;
        payload_total_cluster += total_payload;
        prev_end = start;
        return true;
    };

    bool children_ok = for_children(pay, pay_n, [&](uint32_t id, const uint8_t* p, size_t s, int) -> bool {
        if (bad_cluster) return false;
        if (id == ebml::kTimecode) {
            if (cluster_tc >= 0 || s < 1 || s > 8) {
                bad_cluster = true;
                return false;
            }
            const uint64_t raw = ebml::read_uint(p, s);
            int64_t ms = 0;
            if (raw > static_cast<uint64_t>(INT64_MAX) ||
                !timeline_ms_from_units(raw, h.timecode_scale, &ms)) {
                bad_cluster = true;
                return false;
            }
            cluster_tc = static_cast<int64_t>(raw);
            return true;
        }
        if (id == ebml::kSimpleBlock) {
            return add_block(p, s, 0);
        }
        if (id == ebml::kBlockGroup) {
            const uint8_t* blk = nullptr;
            size_t blk_n = 0;
            int64_t discard = 0;
            bool group_bad = false;
            const bool group_ok = for_children(p, s, [&](uint32_t cid, const uint8_t* q, size_t qs, int) -> bool {
                if (cid == ebml::kBlock) {
                    if (blk) { group_bad = true; return false; }
                    blk = q;
                    blk_n = qs;
                } else if (cid == ebml::kDiscardPadding) {
                    if (qs < 1 || qs > 8) { group_bad = true; return false; }
                    discard = ebml::read_sint(q, qs);
                    if (discard < -discard_limit || discard > discard_limit) {
                        group_bad = true;
                        return false;
                    }
                } else if (cid == 0x9B || cid == 0xFB) {  // BlockDuration / ReferenceBlock (signed)
                    if (qs < 1 || qs > 8) { group_bad = true; return false; }
                } else if (cid == ebml::kVoid) {
                    // Global EBML metadata (Void) is structurally validated by for_children.
                } else if (cid == ebml::kCRC32) {
                    if (qs != 4) { group_bad = true; return false; }
                } else {
                    group_bad = true;
                    return false;
                }
                return true;
            });
            if (!group_ok || group_bad || !blk) {
                bad_cluster = true;
                return false;
            }
            return add_block(blk, blk_n, discard);
        }
        return true;
    });
    if (!children_ok || bad_cluster) {
        c->packets.clear();
        c->parsed = true;
        return false;
    }
    if (cluster_tc >= 0) c->time_ms = h.ms_from_units(cluster_tc);
    c->packets = std::move(packets);
    for (const auto& pk : c->packets) {
        if (!webm_packet_audible(pk)) continue;
        if (!c->pres_has_audible) {
            c->pres_has_audible = true;
            c->pres_first_audible_start = pk.start;
        }
        c->pres_trim_shift += webm_packet_presentation_trim_shift(pk);
    }
    if (c->end == 0) c->end = c->offset + static_cast<int64_t>(pay_end);
    c->parsed = true;
    return true;
}
}  // namespace xc
