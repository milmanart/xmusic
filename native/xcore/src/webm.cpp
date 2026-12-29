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

constexpr int64_t kNeedChunk = 64 * 1024;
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
bool for_children(const uint8_t* buf, size_t n, Fn fn) {
    size_t p = 0;
    while (p < n) {
        ebml::Header eh;
        bool invalid = false;
        if (!ebml::read_header(buf + p, n - p, &eh, &invalid)) return !invalid && p == n;
        if (eh.size == ebml::kUnknownSize || p + eh.len + eh.size > n) return false;
        if (!fn(eh.id, buf + p + eh.len, static_cast<size_t>(eh.size))) return true;
        p += eh.len + static_cast<size_t>(eh.size);
    }
    return true;
}

bool parse_info(const uint8_t* b, size_t n, WebmHeader* h) {
    bool ok = true;
    uint64_t scale = 1000000;
    double duration = 0.0;
    bool have_duration = false;
    if (!for_children(b, n, [&](uint32_t id, const uint8_t* p, size_t s) {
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
    for_children(b, n, [&](uint32_t id, const uint8_t* p, size_t s) {
        if (id != ebml::kTrackEntry || found) return true;
        uint64_t number = 0, type = 0, delay = 0;
        std::string codec;
        const uint8_t* priv = nullptr;
        size_t priv_n = 0;
        for_children(p, s, [&](uint32_t cid, const uint8_t* q, size_t qs) {
            if (cid == ebml::kTrackNumber) number = ebml::read_uint(q, qs);
            else if (cid == ebml::kTrackType) type = ebml::read_uint(q, qs);
            else if (cid == ebml::kCodecID) codec.assign(reinterpret_cast<const char*>(q), qs);
            else if (cid == ebml::kCodecPrivate) { priv = q; priv_n = qs; }
            else if (cid == ebml::kCodecDelay) delay = ebml::read_uint(q, qs);
            return true;
        });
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
    h->have_tracks = found;
    if (!found && err->empty()) *err = "no audio track";
    return found;
}

bool parse_seekhead(const uint8_t* b, size_t n, WebmHeader* h) {
    bool ok = true;
    if (!for_children(b, n, [&](uint32_t id, const uint8_t* p, size_t s) {
            if (id != ebml::kSeek) return true;
            uint32_t sid = 0;
            uint64_t pos = 0;
            bool have_id = false, have_pos = false;
            if (!for_children(p, s, [&](uint32_t cid, const uint8_t* q, size_t qs) {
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
    if (!for_children(b, n, [&](uint32_t id, const uint8_t* p, size_t s) {
            if (id != ebml::kCuePoint) return true;
            int64_t t_ms = 0;
            int64_t pos = -1;
            int cue_times = 0;
            int track_positions = 0;
            int positions = 0;
            bool point_ok = true;
            if (!for_children(p, s, [&](uint32_t cid, const uint8_t* q, size_t qs) {
                    if (cid == ebml::kCueTime) {
                        if (++cue_times > 1 || qs < 1 || qs > 8) { point_ok = false; return false; }
                        const uint64_t t = ebml::read_uint(q, qs);
                        if (t > static_cast<uint64_t>(INT64_MAX) ||
                            !timeline_ms_from_units(t, h->timecode_scale, &t_ms)) {
                            point_ok = false;
                            return false;
                        }
                    } else if (cid == ebml::kCueTrackPositions) {
                        if (++track_positions > 1) { point_ok = false; return false; }
                        if (!for_children(q, qs, [&](uint32_t tid, const uint8_t* r, size_t rs) {
                                if (tid == ebml::kCueClusterPosition) {
                                    if (++positions > 1 || rs < 1 || rs > 8) {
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
                            }) ||
                            !point_ok) {
                            point_ok = false;
                            return false;
                        }
                    }
                    return true;
                }) ||
                !point_ok) {
                ok = false;
                return false;
            }
            if (track_positions != 1 || positions != 1 || pos < 0) {
                ok = false;
                return false;
            }
            Cluster c;
            c.offset = h->segment_data + pos;
            c.time_ms = t_ms;
            cl.push_back(c);
            return true;
        }) ||
        !ok) {
        return false;
    }
    if (cl.empty()) return false;
    std::sort(cl.begin(), cl.end(), [](const Cluster& a, const Cluster& b) { return a.offset < b.offset; });
    if (std::adjacent_find(cl.begin(), cl.end(),
                           [](const Cluster& a, const Cluster& b) { return a.offset == b.offset; }) != cl.end()) {
        return false;  // duplicate/ambiguous cluster position
    }
    h->clusters = std::move(cl);
    h->have_cues = !h->clusters.empty();
    return true;
}

}  // namespace

ParseResult parse_header(const ByteStore& store, WebmHeader* out, int64_t* need_from, int64_t* need_to,
                         std::string* error) {
    WebmHeader h;
    const int64_t L = store.length();
    uint8_t hb[12];
    std::vector<uint8_t> body;

    // Reads an element header at pos: 1 = ok, 0 = bytes missing, -1 = invalid.
    auto header_at = [&](int64_t pos, ebml::Header* eh) -> int {
        if (pos >= L) return -1;
        size_t n = static_cast<size_t>(std::min<int64_t>(sizeof(hb), L - pos));
        if (!store.read(pos, hb, n)) {
            *need_from = pos;
            *need_to = std::min(L, pos + kNeedChunk);
            return 0;
        }
        bool invalid = false;
        if (!ebml::read_header(hb, n, eh, &invalid)) return -1;
        return 1;
    };
    // Loads the payload of the element at pos into `body`.
    auto load_body = [&](int64_t pos, const ebml::Header& eh) -> int {
        int64_t a = pos + eh.len;
        int64_t b = a + static_cast<int64_t>(eh.size);
        if (eh.size == ebml::kUnknownSize || b > L) return -1;
        body.resize(static_cast<size_t>(b - a));
        if (!store.read(a, body.data(), body.size())) {
            *need_from = pos;
            *need_to = std::min(L, std::max(b, pos + kNeedChunk));
            return 0;
        }
        return 1;
    };

    ebml::Header eh;
    int r = header_at(0, &eh);
    if (r <= 0) return r == 0 ? ParseResult::NeedBytes : (*error = "not EBML", ParseResult::Error);
    if (eh.id != ebml::kEBML || eh.size == ebml::kUnknownSize) {
        *error = "not EBML";
        return ParseResult::Error;
    }
    int64_t pos = eh.len + static_cast<int64_t>(eh.size);
    r = header_at(pos, &eh);
    if (r <= 0) return r == 0 ? ParseResult::NeedBytes : (*error = "no Segment", ParseResult::Error);
    if (eh.id != ebml::kSegment) {
        *error = "no Segment";
        return ParseResult::Error;
    }
    h.segment_data = pos + eh.len;
    h.segment_end = eh.size == ebml::kUnknownSize ? L : std::min(L, h.segment_data + static_cast<int64_t>(eh.size));
    pos = h.segment_data;
    int cues_elements = 0;

    while (pos < h.segment_end) {
        r = header_at(pos, &eh);
        if (r == 0) return ParseResult::NeedBytes;
        if (r < 0) {
            *error = "bad element";
            return ParseResult::Error;
        }
        if (eh.id == ebml::kCluster) {
            h.first_cluster = pos;
            break;
        }
        if (eh.size == ebml::kUnknownSize) {
            *error = "unknown-size element in header";
            return ParseResult::Error;
        }
        if (eh.id == ebml::kSeekHead || eh.id == ebml::kInfo || eh.id == ebml::kTracks || eh.id == ebml::kCues) {
            r = load_body(pos, eh);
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
        r = header_at(h.cues_pos, &eh);
        if (r == 0) return ParseResult::NeedBytes;
        if (r < 0 || eh.id != ebml::kCues || eh.size == ebml::kUnknownSize) {
            *error = "SeekHead Cues target is not Cues";
            return ParseResult::Error;
        }
        r = load_body(h.cues_pos, eh);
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
    if (!h.have_cues) {
        // No index: clusters are discovered one after another as bytes arrive.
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
    ebml::Header eh;
    bool invalid = false;
    if (!ebml::read_header(buf, n, &eh, &invalid) || eh.id != ebml::kCluster) {
        c->parsed = true;
        return false;
    }
    size_t pay_end = eh.size == ebml::kUnknownSize ? n : std::min(n, static_cast<size_t>(eh.len + eh.size));
    const uint8_t* pay = buf + eh.len;
    size_t pay_n = pay_end - static_cast<size_t>(eh.len);

    int64_t cluster_tc = -1;
    bool bad_cluster = false;
    std::vector<OpusPacket> packets;
    int64_t prev_end = INT64_MIN;
    const long double samples_per_unit = static_cast<long double>(h.timecode_scale) * 48000.0L / 1.0e9L;
    const long double frames_limit = static_cast<long double>(WebmHeader::kMaxTimelineMs) * 48.0L;
    const int64_t discard_limit = WebmHeader::kMaxTimelineMs * 1000000LL;
    if (!(samples_per_unit > 0.0L) || !std::isfinite(static_cast<double>(samples_per_unit)) ||
        h.timecode_scale == 0 ||
        h.timecode_scale > static_cast<uint64_t>(discard_limit)) {
        bad_cluster = true;
    }

    auto add_block = [&](const uint8_t* b, size_t bn, int64_t discard_ns) {
        if (bad_cluster || bn < 4) return;
        // M8: bound signed DiscardPadding before scaling/rounding; malformed values skip the block.
        if (discard_ns < -discard_limit || discard_ns > discard_limit) return;
        int tl = 0;
        for (int i = 0; i < 8; ++i) {
            if (b[0] & (0x80 >> i)) { tl = i + 1; break; }
        }
        if (tl == 0 || bn < static_cast<size_t>(tl) + 3) return;
        uint64_t track = b[0] & (0xFF >> tl);
        for (int i = 1; i < tl; ++i) track = (track << 8) | b[i];
        if (track != h.track_number) return;
        int16_t rel = static_cast<int16_t>((b[tl] << 8) | b[tl + 1]);
        uint8_t flags = b[tl + 2];
        const uint8_t* d = b + tl + 3;
        size_t dn = bn - static_cast<size_t>(tl) - 3;
        int lacing = (flags >> 1) & 3;

        std::vector<std::pair<const uint8_t*, size_t>> frames;
        if (lacing == 0) {
            frames.push_back({d, dn});
        } else {
            if (dn < 1) return;
            int count = d[0] + 1;
            // M9: lacing with a declared frame count of 1 is malformed/ambiguous; exact RFC 9559
            // lacing flags are 1=Xiph, 2=fixed-size, 3=EBML-sized.
            if (count < 2) return;
            size_t p = 1;
            std::vector<size_t> sizes;
            if (lacing == 1) {  // Xiph
                for (int i = 0; i < count - 1; ++i) {
                    size_t s = 0;
                    bool done = false;
                    while (p < dn) {
                        uint8_t v = d[p++];
                        s += v;
                        if (s > 1048576) return;
                        if (v != 255) {
                            done = true;
                            break;
                        }
                    }
                    if (!done || s == 0) return;
                    sizes.push_back(s);
                }
            } else if (lacing == 2) {  // fixed-size (RFC 9559)
                const size_t payload = dn - 1;
                if (payload % static_cast<size_t>(count) != 0) return;
                const size_t each = payload / static_cast<size_t>(count);
                if (each == 0 || each > 1048576) return;
                for (int i = 0; i < count - 1; ++i) sizes.push_back(each);
            } else {  // EBML (RFC 9559 flag 3)
                auto vint = [&](bool is_signed, int64_t* v) -> bool {
                    if (p >= dn) return false;
                    int l = 0;
                    for (int i = 0; i < 8; ++i) {
                        if (d[p] & (0x80 >> i)) { l = i + 1; break; }
                    }
                    if (l == 0 || l > 8 || p + l > dn) return false;
                    uint64_t u = d[p] & (0xFF >> l);
                    for (int i = 1; i < l; ++i) u = (u << 8) | d[p + i];
                    p += l;
                    if (u > static_cast<uint64_t>(INT64_MAX)) return false;
                    *v = is_signed ? static_cast<int64_t>(u) - ((int64_t(1) << (7 * l - 1)) - 1)
                                   : static_cast<int64_t>(u);
                    return true;
                };
                int64_t s = 0;
                if (!vint(false, &s) || s <= 0 || s > 1048576) return;
                sizes.push_back(static_cast<size_t>(s));
                for (int i = 1; i < count - 1; ++i) {
                    int64_t diff = 0;
                    if (!vint(true, &diff)) return;
                    if ((diff > 0 && s > INT64_MAX - diff) || (diff < 0 && s < INT64_MIN - diff)) return;
                    s += diff;
                    if (s <= 0 || s > 1048576) return;
                    sizes.push_back(static_cast<size_t>(s));
                }
            }
            size_t used = 0;
            for (size_t s : sizes) {
                if (s == 0 || s > 1048576) return;
                used += s;
                if (used > 16u * 1024u * 1024u) return;
            }
            if (p + used >= dn) return;  // final laced frame must be nonempty
            for (size_t s : sizes) {
                frames.push_back({d + p, s});
                p += s;
            }
            frames.push_back({d + p, dn - p});
        }

        const int64_t base_tc = cluster_tc < 0 ? 0 : cluster_tc;
        if (base_tc > INT64_MAX - static_cast<int64_t>(rel)) return;
        const int64_t units = base_tc + static_cast<int64_t>(rel);
        const long double raw_start = static_cast<long double>(units) * samples_per_unit;
        if (!std::isfinite(static_cast<double>(raw_start)) || raw_start < -frames_limit ||
            raw_start > frames_limit * 2.0L) {
            return;  // M8: reject timestamp outside supported timeline before sample-grid conversion
        }
        // The grid is the first packet's real Opus frame length, not a hardcoded 20 ms: 10/5/2.5 ms streams
        // exist in the wild (Neon, 30.11.2026). For YouTube Music it is 960 samples (20 ms).
        int64_t first_frame = 960;
        if (!frames.empty()) {
            int nb = opus_packet_get_nb_samples(frames[0].first, static_cast<opus_int32>(frames[0].second), 48000);
            if (nb > 0) first_frame = nb;
        }
        int64_t start = sample_start(units, samples_per_unit, h.pre_skip, first_frame);
        if (prev_end != INT64_MIN && std::llabs(start - prev_end) <= 48) start = prev_end;  // keep sample continuity
        for (size_t i = 0; i < frames.size(); ++i) {
            OpusPacket pk;
            pk.offset = c->offset + (frames[i].first - buf);
            pk.size = static_cast<uint32_t>(frames[i].second);
            int nb = pk.size ? opus_packet_get_nb_samples(frames[i].first, static_cast<opus_int32>(pk.size), 48000) : 0;
            pk.frames = nb > 0 ? nb : 960;
            pk.start = start;
            if (start > INT64_MAX - pk.frames || start < INT64_MIN + pk.frames) return;
            start += pk.frames;
            packets.push_back(pk);
        }
        if (discard_ns > 0 && !packets.empty()) {
            const long double tf = static_cast<long double>(discard_ns) * 48000.0L / 1.0e9L;
            if (!std::isfinite(static_cast<double>(tf)) || tf < 0.0L) return;
            int64_t trim = static_cast<int64_t>(std::llround(std::min<long double>(tf, 5760.0L)));
            packets.back().trim_end = static_cast<int32_t>(std::min<int64_t>(trim, packets.back().frames));
        }
        prev_end = start;
    };

    for_children(pay, pay_n, [&](uint32_t id, const uint8_t* p, size_t s) {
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
        } else if (id == ebml::kSimpleBlock) {
            add_block(p, s, 0);
        } else if (id == ebml::kBlockGroup) {
            const uint8_t* blk = nullptr;
            size_t blk_n = 0;
            int64_t discard = 0;
            for_children(p, s, [&](uint32_t cid, const uint8_t* q, size_t qs) {
                if (cid == ebml::kBlock) { blk = q; blk_n = qs; }
                else if (cid == ebml::kDiscardPadding) {
                    if (qs >= 1 && qs <= 8) discard = ebml::read_sint(q, qs);
                }
                return true;
            });
            if (blk) add_block(blk, blk_n, discard);
        }
        return true;
    });

    if (bad_cluster) {
        c->packets.clear();
        c->parsed = true;
        return false;
    }
    if (cluster_tc >= 0) c->time_ms = h.ms_from_units(cluster_tc);
    c->packets = std::move(packets);
    if (c->end == 0) c->end = c->offset + static_cast<int64_t>(pay_end);
    c->parsed = true;
    return true;
}

}  // namespace xc
