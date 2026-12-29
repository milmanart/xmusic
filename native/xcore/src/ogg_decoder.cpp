#include "ogg_decoder.h"

#include <algorithm>
#include <climits>
#include <cmath>
#include <cstring>
#include <vector>

#include "opus.h"

namespace xc {

namespace {
constexpr size_t kMaxHeaderPacket = 8u << 20;
constexpr size_t kMaxAudioPacket = 1u << 20;
constexpr size_t kMaxOggPages = 500000;
constexpr int64_t kMaxFrames24h = 24ll * 3600 * 48000;
constexpr int64_t kAnchorSpacing = 24000;  // <= 0.5 s sparse seek anchors (bounded preroll work)
constexpr size_t kMaxAnchors = 300000;
// Admission/work ceilings for zero-segment granule -1 pages (they advance neither samples nor packets) and for
// one OggPacketReader::next() call (which must not scan an unbounded page/byte run before returning).
constexpr int64_t kMaxEmptyPageRun = 64;
constexpr int64_t kMaxEmptyPagesTotal = 1024;
constexpr int kMaxNextPages = 8192;
constexpr int64_t kMaxNextBytes = 4ll << 20;

inline uint32_t rd32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}
inline uint64_t rd64(const uint8_t* p) {
    return static_cast<uint64_t>(rd32(p)) | (static_cast<uint64_t>(rd32(p + 4)) << 32);
}

// Immutable table initialized once before main (namespace-scope const), so concurrent first probes/prepares
// only ever read it: no lazy initialization race.
struct OggCrcTable {
    uint32_t v[256];
    OggCrcTable() {
        for (uint32_t i = 0; i < 256; ++i) {
            uint32_t r = i << 24;
            for (int b = 0; b < 8; ++b) r = (r & 0x80000000u) ? ((r << 1) ^ 0x04C11DB7u) : (r << 1);
            v[i] = r;
        }
    }
};
const OggCrcTable kOggCrcTable;

inline int64_t floor_frames48(int64_t src, int rate) {
    if (src < 0 || rate <= 0) return 0;
    const int64_t q = src / rate;
    const int64_t r = src % rate;
    return q * 48000 + (r * 48000) / rate;
}

bool parse_opus_head(const std::vector<uint8_t>& p, OggOpusInfo* info) {
    if (p.size() != 19) return false;
    if (std::memcmp(p.data(), "OpusHead", 8) != 0) return false;
    if (p[8] != 1) return false;
    const int ch = p[9];
    if (ch != 1 && ch != 2) return false;
    if (p[18] != 0) return false;  // mapping family 0
    info->channels = ch;
    info->pre_skip = static_cast<int>(p[10] | (p[11] << 8));
    info->output_gain_q8 = static_cast<int16_t>(static_cast<uint16_t>(p[16] | (p[17] << 8)));
    return true;
}

bool validate_opus_tags(const std::vector<uint8_t>& p) {
    if (p.size() < 16 || p.size() > (4u << 20)) return false;
    if (std::memcmp(p.data(), "OpusTags", 8) != 0) return false;
    size_t off = 8;
    if (p.size() - off < 4) return false;
    const uint32_t vlen = rd32(p.data() + off);
    off += 4;
    if (vlen > p.size() - off) return false;
    off += vlen;
    if (p.size() - off < 4) return false;
    const uint32_t count = rd32(p.data() + off);
    off += 4;
    if (count > 100000) return false;
    for (uint32_t i = 0; i < count; ++i) {
        if (p.size() - off < 4) return false;
        const uint32_t clen = rd32(p.data() + off);
        off += 4;
        if (clen > p.size() - off) return false;
        off += clen;
    }
    return true;  // trailing padding bytes allowed within the 4 MiB bound
}

// Bounded Vorbis setup-header walker (Vorbis I spec): validates structural bounds, tables and the mandatory
// framing bit that stb_vorbis's release path does not read. No allocation proportional to attacker sizes.
class VorbisBitReader {
public:
    VorbisBitReader(const uint8_t* data, size_t bytes) : data_(data), total_bits_(bytes * 8) {}
    bool get(int n, uint32_t* out) {
        if (n < 0 || n > 32 || !out) {
            ok_ = false;
            return false;
        }
        if (n == 0) {
            *out = 0;
            return true;
        }
        if (pos_ > total_bits_ || static_cast<size_t>(n) > total_bits_ - pos_) {
            ok_ = false;
            return false;
        }
        uint32_t v = 0;
        for (int i = 0; i < n; ++i) {
            const size_t bp = pos_ + static_cast<size_t>(i);
            v |= static_cast<uint32_t>((data_[bp >> 3] >> (bp & 7)) & 1u) << i;
        }
        pos_ += static_cast<size_t>(n);
        *out = v;
        return true;
    }
    uint32_t getu(int n) {
        uint32_t v = 0;
        if (!get(n, &v)) return 0;
        return v;
    }
    bool ok() const { return ok_; }
    size_t pos() const { return pos_; }
    size_t total_bits() const { return total_bits_; }

private:
    const uint8_t* data_;
    size_t total_bits_ = 0;
    size_t pos_ = 0;
    bool ok_ = true;
};

int vorbis_ilog(int n) {
    if (n <= 0) return 0;
    int ret = 0;
    while (n > 0) {
        ++ret;
        n >>= 1;
    }
    return ret;
}

int vorbis_lookup1_values(int entries, int dim) {
    if (entries <= 0 || dim <= 0) return -1;
    const double entriesd = static_cast<double>(entries);
    int r = static_cast<int>(std::floor(std::exp(std::log(entriesd) / static_cast<double>(dim))));
    if (std::floor(std::pow(static_cast<double>(r + 1), dim)) <= entriesd) ++r;
    if (std::pow(static_cast<double>(r + 1), dim) <= entriesd) return -1;
    if (std::floor(std::pow(static_cast<double>(r), dim)) > entriesd) return -1;
    return r;
}

LocalStatus validate_vorbis_setup(const std::vector<uint8_t>& setup, int channels, int blocksize_1) {
    if (setup.size() < 7 || setup.size() > (16u << 20)) return LocalStatus::Invalid;
    if (setup[0] != 5 || std::memcmp(setup.data() + 1, "vorbis", 6) != 0) return LocalStatus::Invalid;
    VorbisBitReader br(setup.data() + 7, setup.size() - 7);
    constexpr int kMaxCodebooks = 256;
    constexpr int64_t kMaxTotalEntries = 4LL << 20;
    constexpr int64_t kMaxLookupValues = 4LL << 20;
    int64_t total_entries = 0;
    const int codebook_count = static_cast<int>(br.getu(8)) + 1;
    if (!br.ok() || codebook_count > kMaxCodebooks) return LocalStatus::Invalid;
    for (int i = 0; i < codebook_count; ++i) {
        const uint32_t sync = br.getu(24);
        if (!br.ok() || sync != 0x564342u) return LocalStatus::Invalid;  // "VCB"
        const int dimensions = static_cast<int>(br.getu(16));
        const int entries = static_cast<int>(br.getu(24));
        if (!br.ok()) return LocalStatus::Invalid;
        if (dimensions == 0 && entries != 0) return LocalStatus::Invalid;
        if (entries > (1 << 20) || total_entries + entries > kMaxTotalEntries) return LocalStatus::Invalid;
        total_entries += entries;
        const int ordered = static_cast<int>(br.getu(1));
        int sparse = 0;
        if (!ordered) sparse = static_cast<int>(br.getu(1));
        if (!br.ok()) return LocalStatus::Invalid;
        int64_t total = 0;
        if (ordered) {
            int current_entry = 0;
            int current_length = static_cast<int>(br.getu(5)) + 1;
            int guard = 0;
            while (current_entry < entries) {
                if (++guard > 64 || current_length > 32) return LocalStatus::Invalid;
                const int limit = entries - current_entry;
                const int n = static_cast<int>(br.getu(vorbis_ilog(limit)));
                if (!br.ok() || current_entry + n > entries) return LocalStatus::Invalid;
                current_entry += n;
                ++current_length;
            }
        } else {
            for (int j = 0; j < entries; ++j) {
                const int present = sparse ? static_cast<int>(br.getu(1)) : 1;
                if (!br.ok()) return LocalStatus::Invalid;
                if (present) {
                    br.getu(5);  // length - 1 (1..32 bits)
                    if (!br.ok()) return LocalStatus::Invalid;
                    ++total;
                }
            }
        }
        const int lookup_type = static_cast<int>(br.getu(4));
        if (!br.ok() || lookup_type > 2) return LocalStatus::Invalid;
        if (lookup_type > 0) {
            br.getu(32);  // minimum_value
            br.getu(32);  // delta_value
            const int value_bits = static_cast<int>(br.getu(4)) + 1;
            br.getu(1);  // sequence_p
            if (!br.ok()) return LocalStatus::Invalid;
            int64_t lookup_values = 0;
            if (lookup_type == 1) {
                const int nv = vorbis_lookup1_values(entries, dimensions);
                if (nv < 0) return LocalStatus::Invalid;
                lookup_values = nv;
            } else {
                if (dimensions > 0 && entries > (1 << 24) / dimensions) return LocalStatus::Invalid;
                lookup_values = static_cast<int64_t>(entries) * dimensions;
            }
            if (lookup_values <= 0 || lookup_values > kMaxLookupValues) return LocalStatus::Invalid;
            for (int64_t j = 0; j < lookup_values; ++j) {
                br.getu(value_bits);
                if (!br.ok()) return LocalStatus::Invalid;
            }
        }
    }
    const int tdt_count = static_cast<int>(br.getu(6)) + 1;
    for (int i = 0; i < tdt_count; ++i) {
        if (br.getu(16) != 0) return LocalStatus::Invalid;
    }
    const int floor_count = static_cast<int>(br.getu(6)) + 1;
    if (!br.ok()) return LocalStatus::Invalid;
    for (int i = 0; i < floor_count; ++i) {
        const int ftype = static_cast<int>(br.getu(16));
        if (!br.ok() || ftype > 1) return LocalStatus::Invalid;
        if (ftype == 0) return LocalStatus::Unsupported;  // stb_vorbis doesn't support floor0
        const int partitions = static_cast<int>(br.getu(5));
        int max_class = -1;
        std::vector<int> class_list(static_cast<size_t>(partitions));
        for (int j = 0; j < partitions; ++j) {
            class_list[static_cast<size_t>(j)] = static_cast<int>(br.getu(4));
            if (class_list[static_cast<size_t>(j)] > max_class) max_class = class_list[static_cast<size_t>(j)];
        }
        if (!br.ok() || partitions > 31 || max_class > 15) return LocalStatus::Invalid;
        std::vector<int> class_dim(static_cast<size_t>(std::max(0, max_class + 1)), 0);
        for (int j = 0; j <= max_class; ++j) {
            const int dims = static_cast<int>(br.getu(3)) + 1;
            const int subclasses = static_cast<int>(br.getu(2));
            class_dim[static_cast<size_t>(j)] = dims;
            if (!br.ok()) return LocalStatus::Invalid;
            if (subclasses > 0) {
                const int master = static_cast<int>(br.getu(8));
                if (master >= codebook_count) return LocalStatus::Invalid;
            }
            const int nbooks = 1 << subclasses;
            for (int k = 0; k < nbooks; ++k) {
                const int book = static_cast<int>(br.getu(8)) - 1;
                if (!br.ok() || book >= codebook_count) return LocalStatus::Invalid;
            }
        }
        const int multiplier = static_cast<int>(br.getu(2)) + 1;
        const int rangebits = static_cast<int>(br.getu(4));
        if (!br.ok() || multiplier < 1 || multiplier > 4 || rangebits > 15) return LocalStatus::Invalid;
        std::vector<int> xlist;
        xlist.reserve(256);
        xlist.push_back(0);
        xlist.push_back(1 << rangebits);
        for (int j = 0; j < partitions; ++j) {
            const int cls = class_list[static_cast<size_t>(j)];
            if (cls > max_class) return LocalStatus::Invalid;
            for (int k = 0; k < class_dim[static_cast<size_t>(cls)]; ++k) {
                const int x = static_cast<int>(br.getu(rangebits));
                if (!br.ok()) return LocalStatus::Invalid;
                if (xlist.size() >= 250) return LocalStatus::Invalid;
                xlist.push_back(x);
            }
        }
        std::sort(xlist.begin(), xlist.end());
        for (size_t j = 0; j + 1 < xlist.size(); ++j) {
            if (xlist[j] == xlist[j + 1]) return LocalStatus::Invalid;
        }
    }
    const int residue_count = static_cast<int>(br.getu(6)) + 1;
    if (!br.ok()) return LocalStatus::Invalid;
    const int max_vector = blocksize_1 * channels;
    for (int i = 0; i < residue_count; ++i) {
        const int rtype = static_cast<int>(br.getu(16));
        const int begin = static_cast<int>(br.getu(24));
        const int end = static_cast<int>(br.getu(24));
        const int part_size = static_cast<int>(br.getu(24)) + 1;
        if (!br.ok() || rtype > 2 || end < begin || end > max_vector || part_size > max_vector) {
            return LocalStatus::Invalid;
        }
        const int classifications = static_cast<int>(br.getu(6)) + 1;
        const int classbook = static_cast<int>(br.getu(8));
        if (!br.ok() || classbook >= codebook_count) return LocalStatus::Invalid;
        std::vector<int> cascade(static_cast<size_t>(classifications), 0);
        for (int j = 0; j < classifications; ++j) {
            const int low = static_cast<int>(br.getu(3));
            const int high_flag = static_cast<int>(br.getu(1));
            int high = 0;
            if (high_flag) high = static_cast<int>(br.getu(5));
            if (!br.ok()) return LocalStatus::Invalid;
            cascade[static_cast<size_t>(j)] = high * 8 + low;
        }
        for (int j = 0; j < classifications; ++j) {
            for (int k = 0; k < 8; ++k) {
                if (cascade[static_cast<size_t>(j)] & (1 << k)) {
                    const int book = static_cast<int>(br.getu(8));
                    if (!br.ok() || book >= codebook_count) return LocalStatus::Invalid;
                }
            }
        }
    }
    const int mapping_count = static_cast<int>(br.getu(6)) + 1;
    if (!br.ok()) return LocalStatus::Invalid;
    for (int i = 0; i < mapping_count; ++i) {
        if (br.getu(16) != 0) return LocalStatus::Invalid;
        int submaps = 1;
        if (br.getu(1)) submaps = static_cast<int>(br.getu(4)) + 1;
        int coupling_steps = 0;
        if (br.getu(1)) {
            coupling_steps = static_cast<int>(br.getu(8)) + 1;
            if (coupling_steps > channels) return LocalStatus::Invalid;
        }
        if (!br.ok()) return LocalStatus::Invalid;
        for (int k = 0; k < coupling_steps; ++k) {
            const int mag = static_cast<int>(br.getu(vorbis_ilog(channels - 1)));
            const int ang = static_cast<int>(br.getu(vorbis_ilog(channels - 1)));
            if (!br.ok() || mag >= channels || ang >= channels || mag == ang) return LocalStatus::Invalid;
        }
        if (br.getu(2) != 0) return LocalStatus::Invalid;
        if (submaps > 1) {
            for (int j = 0; j < channels; ++j) {
                if (static_cast<int>(br.getu(4)) >= submaps) return LocalStatus::Invalid;
            }
        }
        for (int j = 0; j < submaps; ++j) {
            br.getu(8);
            const int fl = static_cast<int>(br.getu(8));
            const int res = static_cast<int>(br.getu(8));
            if (!br.ok() || fl >= floor_count || res >= residue_count) return LocalStatus::Invalid;
        }
    }
    const int mode_count = static_cast<int>(br.getu(6)) + 1;
    if (!br.ok()) return LocalStatus::Invalid;
    for (int i = 0; i < mode_count; ++i) {
        br.getu(1);
        if (br.getu(16) != 0) return LocalStatus::Invalid;
        if (br.getu(16) != 0) return LocalStatus::Invalid;
        if (static_cast<int>(br.getu(8)) >= mapping_count) return LocalStatus::Invalid;
        if (!br.ok()) return LocalStatus::Invalid;
    }
    // Mandatory framing bit: the setup packet ends with a 1 bit. Trailing bits in the packet after the
    // framing bit are padding and are ignored by the Vorbis I specification.
    if (br.getu(1) != 1 || !br.ok()) return LocalStatus::Invalid;
    return LocalStatus::Ok;
}

struct RawPage {
    int64_t offset = 0;
    int flags = 0;
    int64_t granule = -1;
    uint32_t serial = 0;
    uint32_t seq = 0;
    uint32_t nsegs = 0;
    uint32_t body_len = 0;
    int64_t body_offset = 0;
    int64_t page_size = 0;
    std::vector<uint8_t> buf;  // complete page bytes (header+lacing+body)
};

// Reads and validates one Ogg page header/lacing/bounds into page->buf. Does not validate CRC (caller decides).
LocalStatus read_raw_page(LocalReader& reader, int64_t file_size, int64_t pos, RawPage* page, bool check_crc,
                          int64_t* out_next) {
    if (file_size - pos < 27) return LocalStatus::Invalid;
    uint8_t hdr[27];
    if (!reader.read_at(pos, hdr, 27)) return LocalStatus::Io;
    if (std::memcmp(hdr, "OggS", 4) != 0 || hdr[4] != 0) return LocalStatus::Invalid;
    const int flags = hdr[5];
    if ((flags & 0xF8) != 0) return LocalStatus::Invalid;
    const uint64_t g64 = rd64(hdr + 6);
    int64_t granule = -1;
    if (g64 != 0xFFFFFFFFFFFFFFFFull) {
        if (g64 > static_cast<uint64_t>(INT64_MAX)) return LocalStatus::Invalid;
        granule = static_cast<int64_t>(g64);
    }
    const uint32_t serial = rd32(hdr + 14);
    const uint32_t seq = rd32(hdr + 18);
    const uint32_t stored_crc = rd32(hdr + 22);
    const uint32_t nsegs = hdr[26];
    uint8_t lacing[255];
    if (nsegs > 0 && !reader.read_at(pos + 27, lacing, nsegs)) return LocalStatus::Io;
    size_t body_len = 0;
    for (uint32_t i = 0; i < nsegs; ++i) body_len += lacing[i];
    const int64_t page_size = 27 + static_cast<int64_t>(nsegs) + static_cast<int64_t>(body_len);
    if (page_size > file_size - pos) return LocalStatus::Invalid;
    if (page_size > (1ll << 20)) return LocalStatus::Invalid;
    page->buf.resize(static_cast<size_t>(page_size));
    if (!reader.read_at(pos, page->buf.data(), page->buf.size())) return LocalStatus::Io;
    if (check_crc) {
        page->buf[22] = page->buf[23] = page->buf[24] = page->buf[25] = 0;
        if (ogg_crc32(page->buf.data(), page->buf.size()) != stored_crc) return LocalStatus::Invalid;
    }
    page->offset = pos;
    page->flags = flags;
    page->granule = granule;
    page->serial = serial;
    page->seq = seq;
    page->nsegs = nsegs;
    page->body_len = static_cast<uint32_t>(body_len);
    page->body_offset = pos + 27 + static_cast<int64_t>(nsegs);
    page->page_size = page_size;
    if (out_next) *out_next = pos + page_size;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    local_test_ogg_page_loaded();
#endif
    return LocalStatus::Ok;
}

}  // namespace

size_t OggStream::index_bytes() const {
    size_t n = anchors.capacity() * sizeof(OggSeekAnchor);
    n += headers.capacity() * sizeof(std::vector<uint8_t>);
    for (const auto& h : headers) n += h.capacity();
    return n;
}

uint32_t ogg_crc32(const uint8_t* data, size_t len) {
    const uint32_t* table = kOggCrcTable.v;
    uint32_t crc = 0;
    for (size_t i = 0; i < len; ++i) crc = (crc << 8) ^ table[((crc >> 24) ^ data[i]) & 0xFFu];
    return crc;
}

LocalStatus ogg_peek_first_packet(LocalReader& reader, std::vector<uint8_t>* first_packet) {
    if (!first_packet) return LocalStatus::Invalid;
    first_packet->clear();
    if (!reader.is_open() || reader.size() < 27) return LocalStatus::Invalid;
    RawPage page;
    int64_t next = 0;
    const LocalStatus st = read_raw_page(reader, reader.size(), 0, &page, true, &next);
    if (st != LocalStatus::Ok) return st;
    if ((page.flags & 0x02) == 0 || (page.flags & 0x01) != 0) return LocalStatus::Invalid;  // BOS, not continued
    if (page.seq != 0 || page.nsegs == 0) return LocalStatus::Invalid;
    const uint8_t* lacing = page.buf.data() + 27;
    const uint8_t* body = page.buf.data() + 27 + page.nsegs;
    size_t pkt_len = 0;
    size_t pkt_segs = 0;
    for (uint32_t i = 0; i < page.nsegs; ++i) {
        pkt_len += lacing[i];
        ++pkt_segs;
        if (lacing[i] < 255) break;
    }
    if (pkt_segs == 0 || lacing[pkt_segs - 1] == 255) return LocalStatus::Invalid;  // header must finish on page 0
    if (pkt_len == 0 || pkt_len > 4096) return LocalStatus::Invalid;
    first_packet->assign(body, body + pkt_len);
    return LocalStatus::Ok;
}

LocalStatus ogg_parse_stream(LocalReader& reader, int header_packet_limit, OggStream* out) {
    if (!out || !reader.is_open()) return LocalStatus::Invalid;
    const int64_t size = reader.size();
    if (size < 27) return LocalStatus::Invalid;
    if (header_packet_limit < 0) header_packet_limit = 0;
    if (header_packet_limit > 8) header_packet_limit = 8;

    OggStream s;
    int64_t pos = 0;
    uint32_t expected_seq = 0;
    bool have_first = false;
    bool seen_eos = false;
    int64_t completed = 0;
    bool packet_open = false;
    std::vector<uint8_t> cur_packet;
    size_t cur_packet_size = 0;
    int64_t prev_granule = 0;
    int64_t page_count = 0;
    int64_t empty_run = 0;
    int64_t empty_total = 0;
    RawPage page;

    while (pos < size) {
        if (seen_eos) return LocalStatus::Invalid;
        if (++page_count > static_cast<int64_t>(kMaxOggPages)) return LocalStatus::Invalid;
        int64_t next = 0;
        const LocalStatus pst = read_raw_page(reader, size, pos, &page, true, &next);
        if (pst != LocalStatus::Ok) return pst;
        if (page.nsegs == 0) {
            if (++empty_run > kMaxEmptyPageRun || ++empty_total > kMaxEmptyPagesTotal) return LocalStatus::Invalid;
        } else {
            empty_run = 0;
        }
        if (!have_first) {
            if ((page.flags & 0x02) == 0) return LocalStatus::Invalid;
            if (page.seq != 0) return LocalStatus::Invalid;
            s.serial = page.serial;
            have_first = true;
        } else {
            if ((page.flags & 0x02) != 0) return LocalStatus::Invalid;  // no second/chained BOS
            if (page.serial != s.serial) return LocalStatus::Invalid;   // multiplexed/chained rejected
            if (page.seq != expected_seq) return LocalStatus::Invalid;  // sequence continuity
        }
        expected_seq = page.seq + 1;
        const bool continued = (page.flags & 0x01) != 0;
        if (continued != packet_open) return LocalStatus::Invalid;

        const int64_t completed_before = completed;
        int64_t packet_idx = completed;
        const uint8_t* lacing = page.buf.data() + 27;
        const uint8_t* body = page.buf.data() + 27 + page.nsegs;
        size_t body_index = 0;
        int64_t completed_on_page = 0;
        bool open_at_end = false;
        for (uint32_t i = 0; i < page.nsegs; ++i) {
            const uint8_t l = lacing[i];
            const bool is_header = packet_idx < header_packet_limit;
            const size_t limit = is_header ? kMaxHeaderPacket : kMaxAudioPacket;
            if (cur_packet_size + l > limit) return LocalStatus::Invalid;
            if (is_header && l > 0) {
                cur_packet.insert(cur_packet.end(), body + body_index, body + body_index + l);
            }
            cur_packet_size += l;
            body_index += l;
            if (l < 255) {
                if (is_header) {
                    s.headers.push_back(std::move(cur_packet));
                    cur_packet.clear();
                } else if (!cur_packet.empty()) {
                    cur_packet.clear();
                }
                completed++;
                completed_on_page++;
                packet_idx = completed;
                cur_packet_size = 0;
                open_at_end = false;
            } else {
                open_at_end = true;
            }
        }
        packet_open = open_at_end;
        if (!packet_open) {
            cur_packet.clear();
            cur_packet_size = 0;
        }
        if (page_count == 1) {
            s.first_page_completed = completed_on_page;
            s.first_page_granule = page.granule;
            s.first_page_body_len = page.body_len;
            s.first_page_seg_count = static_cast<uint16_t>(page.nsegs);
            // ID header page must complete exactly one packet with granule 0.
            if (completed_on_page != 1 || page.granule != 0) return LocalStatus::Invalid;
        }
        if (completed_on_page == 0) {
            if (page.granule != -1) return LocalStatus::Invalid;
        } else {
            if (page.granule == -1) return LocalStatus::Invalid;
            const int64_t last_idx = completed_before + completed_on_page - 1;
            if (last_idx < header_packet_limit) {
                // Header-only page: granule must be zero (RFC 7845 4; Vorbis header pages).
                if (page.granule != 0) return LocalStatus::Invalid;
            } else {
                if (page.granule < prev_granule) return LocalStatus::Invalid;
                prev_granule = page.granule;
            }
        }
        if ((page.flags & 0x04) != 0) seen_eos = true;
        pos = next;
    }
    if (pos != size || !have_first || !seen_eos) return LocalStatus::Invalid;
    if (packet_open) return LocalStatus::Invalid;
    s.final_granule = prev_granule;
    s.packet_count = completed;
    if (s.headers.empty()) return LocalStatus::Invalid;
    *out = std::move(s);
    return LocalStatus::Ok;
}

OggPacketReader::OggPacketReader(LocalReader& reader, int64_t file_size)
    : reader_(reader), file_size_(file_size) {}

bool OggPacketReader::load_page(int64_t page_offset) {
    if (page_offset < 0 || page_offset >= file_size_) {
        eof_ = true;
        return false;
    }
    uint8_t hdr[27];
    if (!reader_.read_at(page_offset, hdr, 27)) {
        failed_ = true;
        io_failed_ = true;
        return false;
    }
    if (std::memcmp(hdr, "OggS", 4) != 0 || hdr[4] != 0) {
        failed_ = true;
        return false;
    }
    flags_ = hdr[5];
    const uint32_t nsegs = hdr[26];
    lacing_.resize(nsegs);
    if (nsegs > 0 && !reader_.read_at(page_offset + 27, lacing_.data(), nsegs)) {
        failed_ = true;
        io_failed_ = true;
        return false;
    }
    size_t body_len = 0;
    for (uint32_t i = 0; i < nsegs; ++i) body_len += lacing_[i];
    page_offset_ = page_offset;
    seg_count_ = static_cast<uint16_t>(nsegs);
    body_offset_ = page_offset + 27 + static_cast<int64_t>(nsegs);
    body_len_ = static_cast<uint32_t>(body_len);
    page_end_ = body_offset_ + static_cast<int64_t>(body_len_);
    if (page_end_ > file_size_) {
        failed_ = true;
        return false;
    }
    ++pages_in_call_;
    bytes_in_call_ += page_end_ - page_offset;
    if (pages_in_call_ > kMaxNextPages || bytes_in_call_ > kMaxNextBytes) {
        failed_ = true;
        return false;
    }
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    local_test_ogg_page_loaded();
#endif
    return true;
}

bool OggPacketReader::reset_anchor(const OggSeekAnchor& a) {
    if (a.page_offset < 0 || a.page_offset >= file_size_ || a.segment_offset < 0 || a.body_offset < 0 ||
        a.page_end > file_size_ || a.page_end <= a.body_offset || a.segment_offset > a.body_offset ||
        a.segment_offset + static_cast<int64_t>(a.segment_count) > a.body_offset) {
        failed_ = true;
        return false;
    }
    lacing_.resize(a.segment_count);
    if (a.segment_count > 0 &&
        !reader_.read_at(a.segment_offset, lacing_.data(), a.segment_count)) {
        failed_ = true;
        io_failed_ = true;
        return false;
    }
    page_offset_ = a.page_offset;
    seg_count_ = a.segment_count;
    body_offset_ = a.body_offset;
    body_len_ = static_cast<uint32_t>(a.page_end - a.body_offset);
    page_end_ = a.page_end;
    flags_ = 0;  // an anchor is a fresh packet start (page start or mid-page after a completed packet)
    seg_ = 0;
    body_pos_ = 0;
    packet_index_ = a.packet_index;
    last_index_ = -1;
    eof_ = false;
    failed_ = false;
    io_failed_ = false;
    pages_in_call_ = 0;
    bytes_in_call_ = 0;
    return true;
}

bool OggPacketReader::reset_page(int64_t page_offset, int64_t first_packet_index) {
    page_offset_ = page_offset;
    seg_ = 0;
    body_pos_ = 0;
    packet_index_ = first_packet_index;
    last_index_ = -1;
    eof_ = false;
    failed_ = false;
    io_failed_ = false;
    pages_in_call_ = 0;
    bytes_in_call_ = 0;
    if (!load_page(page_offset)) return false;
    if ((flags_ & 0x01) != 0) {
        failed_ = true;
        return false;
    }
    return true;
}

bool OggPacketReader::next(std::vector<uint8_t>* out, size_t max_size, bool* io_error) {
    if (io_error) *io_error = false;
    if (!out) return false;
    out->clear();
    last_index_ = -1;
    if (failed_) {
        if (io_error) *io_error = io_failed_;
        return false;
    }
    if (eof_) return false;
    pages_in_call_ = 0;
    bytes_in_call_ = 0;
    size_t packet_size = 0;
    for (;;) {
        if (eof_) return false;
        if (seg_ >= seg_count_) {
            const int64_t next_off = page_end_;
            if (next_off >= file_size_) {
                if (packet_size == 0) {
                    eof_ = true;
                    return false;
                }
                failed_ = true;
                return false;
            }
            const bool continuing = packet_size > 0;
            if (!load_page(next_off)) {
                if (io_error && io_failed_) *io_error = true;
                return false;
            }
            if (((flags_ & 0x01) != 0) != continuing) {
                failed_ = true;
                return false;
            }
            seg_ = 0;
            body_pos_ = 0;
            continue;
        }
        const uint8_t l = lacing_[seg_];
        if (packet_size + l > max_size) {
            failed_ = true;
            return false;
        }
        if (l > 0) {
            if (static_cast<int64_t>(body_pos_) + l > static_cast<int64_t>(body_len_)) {
                failed_ = true;
                return false;
            }
            out->resize(packet_size + l);
            if (!reader_.read_at(body_offset_ + static_cast<int64_t>(body_pos_), out->data() + packet_size, l)) {
                failed_ = true;
                io_failed_ = true;
                if (io_error) *io_error = true;
                return false;
            }
            packet_size += l;
        }
        body_pos_ += l;
        seg_++;
        if (l < 255) {
            last_index_ = packet_index_;
            packet_index_++;
            return true;
        }
    }
}

LocalStatus ogg_validate_opus(LocalReader& reader, OggStream& stream, OggOpusInfo* out) {
    if (!out) return LocalStatus::Invalid;
    if (stream.headers.size() < 2) return LocalStatus::Invalid;
    OggOpusInfo info;
    if (!parse_opus_head(stream.headers[0], &info)) return LocalStatus::Unsupported;
    if (!validate_opus_tags(stream.headers[1])) return LocalStatus::Invalid;
    // RFC 7845: OpusHead must be alone on the BOS page (19 bytes, one segment).
    if (stream.first_page_completed != 1 || stream.first_page_body_len != 19 ||
        stream.first_page_seg_count != 1 || stream.first_page_granule != 0) {
        return LocalStatus::Invalid;
    }

    const int64_t file_size = reader.size();
    int64_t pos = 0;
    uint32_t expected_seq = 0;
    bool first_page = true;
    bool seen_eos = false;
    int64_t completed = 0;
    int64_t cumulative = 0;
    int64_t origin = -1;
    int64_t final_granule = -1;
    int64_t prev_audio_granule_norm = 0;
    bool packet_open = false;
    std::vector<uint8_t> cur_packet;
    size_t cur_header_size = 0;
    bool saw_audio = false;
    bool tags_seen = false;
    int64_t first_audio_start = 0;
    bool first_audio_set = false;
    int64_t last_dur = 0;
    int64_t empty_run = 0;
    int64_t empty_total = 0;
    RawPage page;
    stream.anchors.clear();
    try {
        stream.anchors.reserve(64);
    } catch (...) {
        return LocalStatus::Runtime;
    }

    while (pos < file_size) {
        if (seen_eos) return LocalStatus::Invalid;
        int64_t next = 0;
        const LocalStatus pst = read_raw_page(reader, file_size, pos, &page, false, &next);
        if (pst != LocalStatus::Ok) return pst;
        if (page.nsegs == 0) {
            if (++empty_run > kMaxEmptyPageRun || ++empty_total > kMaxEmptyPagesTotal) return LocalStatus::Invalid;
        } else {
            empty_run = 0;
        }
        if (first_page) {
            if ((page.flags & 0x02) == 0 || page.seq != 0) return LocalStatus::Invalid;
            first_page = false;
        } else {
            if ((page.flags & 0x02) != 0 || page.serial != stream.serial || page.seq != expected_seq) {
                return LocalStatus::Invalid;
            }
        }
        expected_seq = page.seq + 1;
        const bool continued = (page.flags & 0x01) != 0;
        if (continued != packet_open) return LocalStatus::Invalid;
        const bool eos = (page.flags & 0x04) != 0;
        const int64_t completed_before = completed;
        const int64_t cumulative_before = cumulative;
        int64_t packet_idx = completed;
        const uint8_t* lacing = page.buf.data() + 27;
        const uint8_t* body = page.buf.data() + 27 + page.nsegs;
        size_t body_index = 0;
        int64_t completed_on_page = 0;
        bool page_has_audio = false;
        int64_t page_last_dur = 0;
        bool open_at_end = false;

        // Sparse seek anchors: a page start that begins a fresh audio packet (non-continued page), or any
        // fresh packet start inside a continued page after the continued packet completes. Anchors carry the
        // actual lacing/body offsets of that packet so seeking never replays from page zero or backs up over
        // all continued pages.
        auto add_anchor = [&](int64_t page_offset, int64_t segment_offset, int64_t body_offset, int64_t page_end,
                              uint16_t segment_count, int64_t sample, int64_t packet_index) -> bool {
            if (!stream.anchors.empty() && sample - stream.anchors.back().sample < kAnchorSpacing) return true;
            if (stream.anchors.size() >= kMaxAnchors) return false;
            OggSeekAnchor a;
            a.page_offset = page_offset;
            a.segment_offset = segment_offset;
            a.body_offset = body_offset;
            a.page_end = page_end;
            a.segment_count = segment_count;
            a.sample = sample;
            a.packet_index = packet_index;
            stream.anchors.push_back(a);
            return true;
        };
        if (!continued && completed_before >= 2 && page.nsegs > 0) {
            if (!add_anchor(page.offset, page.offset + 27, page.body_offset, page.offset + page.page_size,
                            static_cast<uint16_t>(page.nsegs), cumulative_before, completed_before)) {
                return LocalStatus::Invalid;
            }
        }

        for (uint32_t i = 0; i < page.nsegs; ++i) {
            const uint8_t l = lacing[i];
            const bool is_header = packet_idx < 2;
            if (is_header) {
                cur_header_size += l;
                if (cur_header_size > kMaxHeaderPacket) return LocalStatus::Invalid;
            } else {
                if (cur_packet.size() + l > kMaxAudioPacket) return LocalStatus::Invalid;
                if (l > 0) cur_packet.insert(cur_packet.end(), body + body_index, body + body_index + l);
            }
            body_index += l;
            if (l < 255) {
                if (packet_idx == 1) {
                    // RFC 7845: OpusTags must finish the page on which it completes; no audio may share it.
                    if (i + 1 != page.nsegs || completed_before != 1) return LocalStatus::Invalid;
                    tags_seen = true;
                } else if (packet_idx >= 2) {
                    if (cur_packet.empty() || cur_packet.size() > kMaxAudioPacket) return LocalStatus::Invalid;
                    unsigned char toc = 0;
                    const unsigned char* frames[48] = {};
                    opus_int16 sizes[48] = {};
                    int payload_offset = 0;
                    // opus_packet_parse returns the positive frame count on success, negative on error.
                    const int parsed_frames = opus_packet_parse(cur_packet.data(),
                                                                static_cast<opus_int32>(cur_packet.size()), &toc,
                                                                frames, sizes, &payload_offset);
                    if (parsed_frames <= 0) return LocalStatus::Invalid;
                    const int ns = opus_packet_get_nb_samples(cur_packet.data(),
                                                              static_cast<opus_int32>(cur_packet.size()), 48000);
                    if (ns <= 0 || ns > 5760) return LocalStatus::Invalid;
                    if (!first_audio_set) {
                        first_audio_set = true;
                        first_audio_start = cumulative;
                    }
                    saw_audio = true;
                    page_has_audio = true;
                    cumulative += ns;
                    page_last_dur = ns;
                    last_dur = ns;
                    cur_packet.clear();
                    // The next segment (if any) begins a new packet; record a sparse anchor at its exact
                    // segment/body offsets even when this page itself is a continued page.
                    if (i + 1 < page.nsegs) {
                        if (!add_anchor(page.offset, page.offset + 27 + static_cast<int64_t>(i + 1),
                                        page.body_offset + static_cast<int64_t>(body_index),
                                        page.offset + page.page_size,
                                        static_cast<uint16_t>(page.nsegs - (i + 1)), cumulative, completed + 1)) {
                            return LocalStatus::Invalid;
                        }
                    }
                } else if (packet_idx == 0) {
                    // OpusHead already validated; must be page 0 alone (first_page_completed == 1).
                }
                if (is_header) cur_header_size = 0;
                completed++;
                completed_on_page++;
                packet_idx = completed;
                open_at_end = false;
            } else {
                open_at_end = true;
            }
        }
        packet_open = open_at_end;

        if (completed_on_page == 0) {
            if (page.granule != -1) return LocalStatus::Invalid;
            if (eos) return LocalStatus::Invalid;
        } else if (!page_has_audio) {
            if (completed_before + completed_on_page > 2) return LocalStatus::Invalid;
            if (page.granule != 0) return LocalStatus::Invalid;
        } else {
            if (completed_before < 2) return LocalStatus::Invalid;
            bool origin_derived_here = false;
            if (origin < 0) {
                origin_derived_here = true;
                if (eos) {
                    // RFC 7845 4.5: single EOS audio page: use origin 0 when granule < decoded samples,
                    // otherwise work backwards from the positive granule offset. Must still exceed pre-skip.
                    if (page.granule < info.pre_skip) return LocalStatus::Invalid;
                    origin = page.granule >= cumulative ? page.granule - cumulative : 0;
                } else {
                    if (page.granule < cumulative) return LocalStatus::Invalid;
                    origin = page.granule - cumulative;
                }
                if (origin < 0) return LocalStatus::Invalid;
            }
            // Compare the already normalized granule against cumulative (both non-negative <= INT64_MAX, so
            // the subtraction cannot overflow); origin + cumulative would overflow for crafted extreme origins.
            const int64_t norm = page.granule - origin;
            if (!eos) {
                if (norm != cumulative) return LocalStatus::Invalid;
            } else {
                if (norm < 0 || norm > cumulative) return LocalStatus::Invalid;
                if (!origin_derived_here) {
                    if (norm < prev_audio_granule_norm) return LocalStatus::Invalid;
                    const int64_t trim = cumulative - norm;
                    if (trim > page_last_dur) return LocalStatus::Invalid;
                }
            }
            if (eos) {
                final_granule = page.granule;
            }
            prev_audio_granule_norm = norm;
        }
        if (eos) seen_eos = true;
        pos = next;
    }
    if (pos != file_size || !seen_eos || packet_open || !seen_eos) return LocalStatus::Invalid;
    if (!saw_audio || !tags_seen || origin < 0 || final_granule < 0) return LocalStatus::Invalid;
    const int64_t norm_final = final_granule - origin;
    if (norm_final <= info.pre_skip) return LocalStatus::Invalid;
    const int64_t length = norm_final - info.pre_skip;
    if (length <= 0 || length > kMaxFrames24h) return LocalStatus::Invalid;
    if (stream.anchors.empty() || stream.anchors.front().sample != 0) return LocalStatus::Invalid;
    (void)last_dur;
    info.final_granule = final_granule;
    info.granule_origin = origin;
    info.normalized_final_granule = norm_final;
    info.length_frames48 = length;
    info.total_decoded_samples = cumulative;
    info.first_audio_start_sample = first_audio_start;
    *out = info;
    return LocalStatus::Ok;
}

LocalStatus ogg_validate_vorbis(const OggStream& stream, OggVorbisInfo* out) {
    if (!out) return LocalStatus::Invalid;
    if (stream.headers.size() < 3) return LocalStatus::Invalid;
    if (stream.first_page_completed != 1 || stream.first_page_body_len != 30 ||
        stream.first_page_seg_count != 1 || stream.first_page_granule != 0) {
        return LocalStatus::Invalid;
    }
    const std::vector<uint8_t>& id = stream.headers[0];
    if (id.size() != 30 || id[0] != 1 || std::memcmp(id.data() + 1, "vorbis", 6) != 0) return LocalStatus::Invalid;
    if (rd32(id.data() + 7) != 0) return LocalStatus::Invalid;  // version 0
    const int ch = id[11];
    if (ch != 1 && ch != 2) return LocalStatus::Unsupported;
    const int rate = static_cast<int>(rd32(id.data() + 12));
    if (rate < 8000 || rate > 192000) return LocalStatus::Unsupported;
    const uint8_t bs = id[28];
    const int log0 = bs & 15;
    const int log1 = (bs >> 4) & 15;
    if (log0 < 8 || log0 > 13 || log1 < 8 || log1 > 13 || log0 > log1) return LocalStatus::Invalid;
    if ((id[29] & 1) == 0) return LocalStatus::Invalid;  // framing bit

    // Comment header structure (bounded).
    const std::vector<uint8_t>& cm = stream.headers[1];
    if (cm.size() < 16 || cm.size() > (4u << 20)) return LocalStatus::Invalid;
    if (cm[0] != 3 || std::memcmp(cm.data() + 1, "vorbis", 6) != 0) return LocalStatus::Invalid;
    {
        size_t off = 7;
        if (cm.size() - off < 4) return LocalStatus::Invalid;
        const uint32_t vlen = rd32(cm.data() + off);
        off += 4;
        if (vlen > cm.size() - off) return LocalStatus::Invalid;
        off += vlen;
        if (cm.size() - off < 4) return LocalStatus::Invalid;
        const uint32_t count = rd32(cm.data() + off);
        off += 4;
        if (count > 100000) return LocalStatus::Invalid;
        for (uint32_t i = 0; i < count; ++i) {
            if (cm.size() - off < 4) return LocalStatus::Invalid;
            const uint32_t clen = rd32(cm.data() + off);
            off += 4;
            if (clen > cm.size() - off) return LocalStatus::Invalid;
            off += clen;
        }
        if (cm.size() - off < 1) return LocalStatus::Invalid;
        if ((cm[off] & 1) == 0) return LocalStatus::Invalid;
    }

    const std::vector<uint8_t>& setup = stream.headers[2];
    if (setup.size() < 7 || setup.size() > (16u << 20)) return LocalStatus::Invalid;
    if (setup[0] != 5 || std::memcmp(setup.data() + 1, "vorbis", 6) != 0) return LocalStatus::Invalid;
    {
        const LocalStatus sst = validate_vorbis_setup(setup, ch, 1 << log1);
        if (sst != LocalStatus::Ok) return sst;
    }

    if (stream.packet_count < 4) return LocalStatus::Invalid;
    const int64_t final_granule = stream.final_granule;
    if (final_granule <= 0) return LocalStatus::Invalid;
    if (final_granule > 24ll * 3600 * static_cast<int64_t>(rate)) return LocalStatus::Invalid;
    const int64_t frames48 = floor_frames48(final_granule, rate);
    if (frames48 <= 0 || frames48 > kMaxFrames24h) return LocalStatus::Invalid;
    OggVorbisInfo info;
    info.channels = ch;
    info.sample_rate = rate;
    info.blocksize_0 = 1 << log0;
    info.blocksize_1 = 1 << log1;
    info.final_granule = final_granule;
    info.length_frames48 = frames48;
    *out = info;
    return LocalStatus::Ok;
}

}  // namespace xc
