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
    if (n == 0) return 0;
    int64_t v = static_cast<int8_t>(p[0]);
    for (size_t i = 1; i < n && i < 8; ++i) v = (v << 8) | p[i];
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

void parse_info(const uint8_t* b, size_t n, WebmHeader* h) {
    for_children(b, n, [&](uint32_t id, const uint8_t* p, size_t s) {
        if (id == ebml::kTimecodeScale) h->timecode_scale = ebml::read_uint(p, s);
        else if (id == ebml::kDuration) h->duration_units = ebml::read_float(p, s);
        return true;
    });
    if (h->timecode_scale == 0) h->timecode_scale = 1000000;
    h->have_info = true;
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

void parse_seekhead(const uint8_t* b, size_t n, WebmHeader* h) {
    for_children(b, n, [&](uint32_t id, const uint8_t* p, size_t s) {
        if (id != ebml::kSeek) return true;
        uint32_t sid = 0;
        uint64_t pos = 0;
        bool have_pos = false;
        for_children(p, s, [&](uint32_t cid, const uint8_t* q, size_t qs) {
            if (cid == ebml::kSeekID) sid = static_cast<uint32_t>(ebml::read_uint(q, qs));
            else if (cid == ebml::kSeekPosition) { pos = ebml::read_uint(q, qs); have_pos = true; }
            return true;
        });
        if (sid == ebml::kCues && have_pos) h->cues_pos = h->segment_data + static_cast<int64_t>(pos);
        return true;
    });
}

void parse_cues(const uint8_t* b, size_t n, WebmHeader* h) {
    std::vector<Cluster> cl;
    for_children(b, n, [&](uint32_t id, const uint8_t* p, size_t s) {
        if (id != ebml::kCuePoint) return true;
        uint64_t t = 0;
        int64_t pos = -1;
        for_children(p, s, [&](uint32_t cid, const uint8_t* q, size_t qs) {
            if (cid == ebml::kCueTime) t = ebml::read_uint(q, qs);
            else if (cid == ebml::kCueTrackPositions) {
                for_children(q, qs, [&](uint32_t tid, const uint8_t* r, size_t rs) {
                    if (tid == ebml::kCueClusterPosition && pos < 0) pos = static_cast<int64_t>(ebml::read_uint(r, rs));
                    return true;
                });
            }
            return true;
        });
        if (pos >= 0) {
            Cluster c;
            c.offset = h->segment_data + pos;
            c.time_ms = h->ms_from_units(static_cast<int64_t>(t));
            cl.push_back(c);
        }
        return true;
    });
    std::sort(cl.begin(), cl.end(), [](const Cluster& a, const Cluster& b) { return a.offset < b.offset; });
    cl.erase(std::unique(cl.begin(), cl.end(), [](const Cluster& a, const Cluster& b) { return a.offset == b.offset; }),
             cl.end());
    h->clusters = std::move(cl);
    h->have_cues = !h->clusters.empty();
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
            if (eh.id == ebml::kSeekHead) parse_seekhead(body.data(), body.size(), &h);
            else if (eh.id == ebml::kInfo) parse_info(body.data(), body.size(), &h);
            else if (eh.id == ebml::kTracks) {
                if (!parse_tracks(body.data(), body.size(), &h, error)) return ParseResult::Error;
            } else parse_cues(body.data(), body.size(), &h);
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
    if (!h.have_cues && h.cues_pos > h.first_cluster) {
        r = header_at(h.cues_pos, &eh);
        if (r == 0) return ParseResult::NeedBytes;
        if (r > 0 && eh.id == ebml::kCues) {
            r = load_body(h.cues_pos, eh);
            if (r == 0) return ParseResult::NeedBytes;
            if (r > 0) parse_cues(body.data(), body.size(), &h);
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

namespace {

// RFC 9559 block lacing: 0 = none, 1 = Xiph, 2 = fixed-size, 3 = EBML-sized. The returned frames point
// into `d`; any truncated header, invalid size/total or malformed delta rejects the whole block.
constexpr size_t kMaxLaceFrameBytes = 1u << 20;
constexpr size_t kMaxLacePayloadBytes = 16u * 1024u * 1024u;

bool parse_block_frames(const uint8_t* d, size_t dn, int lacing,
                        std::vector<std::pair<const uint8_t*, size_t>>* frames) {
    frames->clear();
    if (lacing == 0) {
        if (dn == 0) return false;
        frames->push_back({d, dn});
        return true;
    }
    if (dn < 1) return false;  // missing frame count byte
    const size_t count = static_cast<size_t>(d[0]) + 1;
    size_t p = 1;
    if (p >= dn) return false;  // no payload bytes after the lacing header start
    std::vector<size_t> sizes;
    sizes.reserve(count);
    if (lacing == 1) {  // Xiph lacing
        size_t used = 0;
        for (size_t i = 0; i + 1 < count; ++i) {
            size_t s = 0;
            bool done = false;
            while (p < dn) {
                const uint8_t v = d[p++];
                if (v > kMaxLaceFrameBytes - s) return false;
                s += v;
                if (v != 255) {
                    done = true;
                    break;
                }
            }
            if (!done || s == 0) return false;
            if (used > kMaxLacePayloadBytes - s) return false;
            used += s;
            sizes.push_back(s);
        }
        const size_t rem = dn - p;
        if (used >= rem) return false;
        const size_t last = rem - used;
        if (last > kMaxLaceFrameBytes) return false;
        sizes.push_back(last);
    } else if (lacing == 2) {  // fixed-size lacing
        const size_t total = dn - p;
        if (total == 0 || total % count != 0) return false;
        const size_t each = total / count;
        if (each == 0 || each > kMaxLaceFrameBytes) return false;
        sizes.assign(count, each);
    } else if (lacing == 3) {  // EBML lacing
        size_t used = 0;
        int64_t prev = 0;
        for (size_t i = 0; i + 1 < count; ++i) {
            if (p >= dn) return false;
            const uint8_t first = d[p];
            if (first == 0) return false;
            int l = 1;
            uint8_t mask = 0x80;
            while (l <= 8 && (first & mask) == 0) {
                mask = static_cast<uint8_t>(mask >> 1);
                ++l;
            }
            if (l > 8 || static_cast<size_t>(l) > dn - p) return false;
            uint64_t raw = static_cast<uint64_t>(first & static_cast<uint8_t>(mask - 1));
            for (int k = 1; k < l; ++k) raw = (raw << 8) | d[p + static_cast<size_t>(k)];
            p += static_cast<size_t>(l);
            if (raw == ((uint64_t(1) << (7 * l)) - 1)) return false;  // unknown/reserved vint
            int64_t sz = 0;
            if (i == 0) {
                if (raw == 0 || raw > static_cast<uint64_t>(INT64_MAX)) return false;
                sz = static_cast<int64_t>(raw);
            } else {
                const int64_t bias = (int64_t(1) << (7 * l - 1)) - 1;
                if (raw > static_cast<uint64_t>(INT64_MAX)) return false;
                const int64_t delta = static_cast<int64_t>(raw) - bias;
                if ((delta > 0 && prev > INT64_MAX - delta) ||
                    (delta < 0 && prev < INT64_MIN - delta)) {
                    return false;
                }
                sz = prev + delta;
            }
            if (sz <= 0 || sz > static_cast<int64_t>(kMaxLaceFrameBytes)) return false;
            prev = sz;
            if (used > kMaxLacePayloadBytes - static_cast<size_t>(sz)) return false;
            used += static_cast<size_t>(sz);
            sizes.push_back(static_cast<size_t>(sz));
        }
        const size_t rem = dn - p;
        if (used >= rem) return false;
        const size_t last = rem - used;
        if (last > kMaxLaceFrameBytes) return false;
        sizes.push_back(last);
    } else {
        return false;
    }
    size_t off = p;
    for (size_t s : sizes) {
        if (s == 0 || s > dn - off) return false;
        frames->push_back({d + off, s});
        off += s;
    }
    return !frames->empty();
}

}  // namespace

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
    std::vector<OpusPacket> packets;
    int64_t prev_end = INT64_MIN;
    const long double samples_per_unit = static_cast<long double>(h.timecode_scale) * 48000.0L / 1.0e9L;

    auto add_block = [&](const uint8_t* b, size_t bn, int64_t discard_ns) -> bool {
        if (bn < 4) return false;
        int tl = 0;
        for (int i = 0; i < 8; ++i) {
            if (b[0] & (0x80 >> i)) { tl = i + 1; break; }
        }
        if (tl == 0 || bn < static_cast<size_t>(tl) + 3) return false;
        uint64_t track = b[0] & (0xFF >> tl);
        for (int i = 1; i < tl; ++i) track = (track << 8) | b[i];
        if (track != h.track_number) return true;  // another track's block is not an audio error
        int16_t rel = static_cast<int16_t>((b[tl] << 8) | b[tl + 1]);
        uint8_t flags = b[tl + 2];
        const uint8_t* d = b + tl + 3;
        size_t dn = bn - static_cast<size_t>(tl) - 3;
        int lacing = (flags >> 1) & 3;

        std::vector<std::pair<const uint8_t*, size_t>> frames;
        if (!parse_block_frames(d, dn, lacing, &frames)) return false;

        int64_t units = (cluster_tc < 0 ? 0 : cluster_tc) + rel;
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
            start += pk.frames;
            packets.push_back(pk);
        }
        if (discard_ns > 0 && !packets.empty()) {
            int64_t trim = static_cast<int64_t>(std::llround(discard_ns * 48000.0L / 1.0e9L));
            packets.back().trim_end = static_cast<int32_t>(std::min<int64_t>(trim, packets.back().frames));
        }
        prev_end = start;
        return true;
    };

    bool blocks_ok = true;
    const bool children_ok = for_children(pay, pay_n, [&](uint32_t id, const uint8_t* p, size_t s) -> bool {
        if (id == ebml::kTimecode) {
            cluster_tc = static_cast<int64_t>(ebml::read_uint(p, s));
        } else if (id == ebml::kSimpleBlock) {
            if (!add_block(p, s, 0)) {
                blocks_ok = false;
                return false;
            }
        } else if (id == ebml::kBlockGroup) {
            const uint8_t* blk = nullptr;
            size_t blk_n = 0;
            int64_t discard = 0;
            bool saw_block = false;
            bool inner_ok = true;
            const bool inner_children = for_children(p, s, [&](uint32_t cid, const uint8_t* q, size_t qs) -> bool {
                if (cid == ebml::kBlock) {
                    if (saw_block) {
                        inner_ok = false;
                        return false;
                    }
                    blk = q;
                    blk_n = qs;
                    saw_block = true;
                } else if (cid == ebml::kDiscardPadding) {
                    discard = ebml::read_sint(q, qs);
                }
                return true;
            });
            if (!inner_children || !inner_ok || !saw_block || !add_block(blk, blk_n, discard)) {
                blocks_ok = false;
                return false;
            }
        }
        return true;
    });
    if (!children_ok || !blocks_ok) {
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
