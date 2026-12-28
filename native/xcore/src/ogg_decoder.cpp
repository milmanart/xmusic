#include "ogg_decoder.h"

#include <algorithm>
#include <climits>
#include <cstring>

#include "opus.h"

namespace xc {

namespace {
constexpr size_t kMaxHeaderPacket = 8u << 20;
constexpr size_t kMaxAudioPacket = 1u << 20;
constexpr size_t kMaxOggPages = 500000;
constexpr int64_t kMaxFrames24h = 24ll * 3600 * 48000;

inline uint32_t rd32(const uint8_t* p) {
    return static_cast<uint32_t>(p[0]) | (static_cast<uint32_t>(p[1]) << 8) |
           (static_cast<uint32_t>(p[2]) << 16) | (static_cast<uint32_t>(p[3]) << 24);
}
inline uint64_t rd64(const uint8_t* p) {
    return static_cast<uint64_t>(rd32(p)) | (static_cast<uint64_t>(rd32(p + 4)) << 32);
}

uint32_t* crc_table() {
    static uint32_t table[256];
    static bool init = false;
    if (!init) {
        for (uint32_t i = 0; i < 256; ++i) {
            uint32_t r = i << 24;
            for (int b = 0; b < 8; ++b) r = (r & 0x80000000u) ? ((r << 1) ^ 0x04C11DB7u) : (r << 1);
            table[i] = r;
        }
        init = true;
    }
    return table;
}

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

}  // namespace

uint32_t ogg_crc32(const uint8_t* data, size_t len) {
    const uint32_t* table = crc_table();
    uint32_t crc = 0;
    for (size_t i = 0; i < len; ++i) crc = (crc << 8) ^ table[((crc >> 24) ^ data[i]) & 0xFFu];
    return crc;
}

LocalStatus ogg_parse_stream(LocalReader& reader, int header_packet_limit, OggStream* out) {
    if (!out || !reader.is_open()) return LocalStatus::Invalid;
    const int64_t size = reader.size();
    if (size < 27) return LocalStatus::Invalid;
    if (header_packet_limit < 0) header_packet_limit = 0;
    if (header_packet_limit > 8) header_packet_limit = 8;

    OggStream s;
    std::vector<uint8_t> page_buf;
    int64_t pos = 0;
    uint32_t expected_seq = 0;
    bool have_first = false;
    bool seen_eos = false;
    int64_t completed = 0;
    bool packet_open = false;
    std::vector<uint8_t> cur_packet;
    size_t cur_packet_size = 0;
    int64_t prev_granule = 0;

    while (pos < size) {
        if (seen_eos) return LocalStatus::Invalid;
        if (size - pos < 27) return LocalStatus::Invalid;
        uint8_t hdr[27];
        if (!reader.read_at(pos, hdr, 27)) return LocalStatus::Io;
        if (std::memcmp(hdr, "OggS", 4) != 0) return LocalStatus::Invalid;
        if (hdr[4] != 0) return LocalStatus::Invalid;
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
        if (s.pages.size() >= kMaxOggPages) return LocalStatus::Invalid;

        uint8_t lacing[255];
        if (nsegs > 0 && !reader.read_at(pos + 27, lacing, nsegs)) return LocalStatus::Io;
        size_t body_len = 0;
        for (uint32_t i = 0; i < nsegs; ++i) body_len += lacing[i];
        const int64_t page_size = 27 + static_cast<int64_t>(nsegs) + static_cast<int64_t>(body_len);
        if (page_size > size - pos) return LocalStatus::Invalid;
        if (page_size > (1ll << 20)) return LocalStatus::Invalid;  // max real Ogg page is < 66 KiB
        page_buf.resize(static_cast<size_t>(page_size));
        if (!reader.read_at(pos, page_buf.data(), page_buf.size())) return LocalStatus::Io;
        // CRC over the whole page with the CRC field zeroed.
        page_buf[22] = page_buf[23] = page_buf[24] = page_buf[25] = 0;
        if (ogg_crc32(page_buf.data(), page_buf.size()) != stored_crc) return LocalStatus::Invalid;
        // Re-read header fields from the authenticated copy.
        const int flags2 = page_buf[5];
        if (flags2 != flags) return LocalStatus::Invalid;

        if (!have_first) {
            if ((flags & 0x02) == 0) return LocalStatus::Invalid;  // BOS required on first page
            if (seq != 0) return LocalStatus::Invalid;             // single stream starts at page 0
            s.serial = serial;
            have_first = true;
        } else {
            if ((flags & 0x02) != 0) return LocalStatus::Invalid;  // no second/chained BOS
            if (serial != s.serial) return LocalStatus::Invalid;   // multiplexed/chained rejected
            if (seq != expected_seq) return LocalStatus::Invalid;  // sequence continuity
        }
        expected_seq = seq + 1;
        const bool continued = (flags & 0x01) != 0;
        if (continued != packet_open) return LocalStatus::Invalid;  // continuation flag must match lacing

        OggPageInfo pi;
        pi.offset = pos;
        pi.body_offset = pos + 27 + static_cast<int64_t>(nsegs);
        pi.body_len = static_cast<uint32_t>(body_len);
        pi.seg_count = static_cast<uint16_t>(nsegs);
        pi.flags = static_cast<uint16_t>(flags);
        pi.seq = seq;
        pi.granule = granule;
        pi.completed_before = completed;
        pi.continued = continued;
        pi.bos = (flags & 0x02) != 0;
        pi.eos = (flags & 0x04) != 0;

        int64_t packet_idx = completed;
        size_t body_index = 0;
        int64_t completed_on_page = 0;
        bool open_at_end = false;
        const uint8_t* page_body = page_buf.data() + 27 + nsegs;
        for (uint32_t i = 0; i < nsegs; ++i) {
            const uint8_t l = lacing[i];
            const size_t is_header = packet_idx < header_packet_limit;
            const size_t limit = is_header ? kMaxHeaderPacket : kMaxAudioPacket;
            if (cur_packet_size + l > limit) return LocalStatus::Invalid;
            if (is_header && l > 0) {
                cur_packet.insert(cur_packet.end(), page_body + body_index, page_body + body_index + l);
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

        // Generic granule sanity: no completed packet -> -1; otherwise present and monotonic.
        if (completed_on_page == 0) {
            if (granule != -1) return LocalStatus::Invalid;
        } else {
            if (granule == -1) return LocalStatus::Invalid;
            if (granule < prev_granule) return LocalStatus::Invalid;
            prev_granule = granule;
        }
        pi.completed_on_page = completed_on_page;
        if ((flags & 0x04) != 0) seen_eos = true;
        s.pages.push_back(pi);
        pos += page_size;
    }
    if (pos != size || !have_first || !seen_eos) return LocalStatus::Invalid;
    if (packet_open) return LocalStatus::Invalid;  // unterminated packet at EOS
    if (s.pages.empty()) return LocalStatus::Invalid;
    if (s.pages.back().granule == -1) return LocalStatus::Invalid;
    s.final_granule = s.pages.back().granule;
    s.packet_count = completed;
    *out = std::move(s);
    return LocalStatus::Ok;
}

OggPacketReader::OggPacketReader(LocalReader& reader, const OggStream& stream)
    : reader_(reader), stream_(stream) {}

bool OggPacketReader::load_page_lacing(size_t page_index) {
    const auto& p = stream_.pages[page_index];
    lacing_.resize(p.seg_count);
    if (p.seg_count == 0) return true;
    if (!reader_.read_at(p.offset + 27, lacing_.data(), p.seg_count)) {
        failed_ = true;
        return false;
    }
    return true;
}

bool OggPacketReader::reset(size_t page_index) {
    if (page_index >= stream_.pages.size()) return false;
    if (stream_.pages[page_index].continued) return false;
    page_ = page_index;
    seg_ = 0;
    body_pos_ = 0;
    packet_index_ = stream_.pages[page_index].completed_before;
    last_index_ = -1;
    eof_ = false;
    failed_ = false;
    if (!load_page_lacing(page_)) {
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
        if (io_error) *io_error = true;
        return false;
    }
    if (eof_) return false;
    size_t packet_size = 0;
    for (;;) {
        if (page_ >= stream_.pages.size()) {
            eof_ = true;
            return false;
        }
        const OggPageInfo& p = stream_.pages[page_];
        if (seg_ >= p.seg_count) {
            const size_t next_page = page_ + 1;
            if (next_page >= stream_.pages.size()) {
                if (packet_size == 0) {
                    eof_ = true;
                    return false;
                }
                failed_ = true;
                return false;
            }
            if (packet_size == 0) {
                if (stream_.pages[next_page].continued) {
                    failed_ = true;
                    return false;
                }
                page_ = next_page;
                seg_ = 0;
                body_pos_ = 0;
                packet_index_ = stream_.pages[page_].completed_before;
            } else {
                if (!stream_.pages[next_page].continued) {
                    failed_ = true;
                    return false;
                }
                page_ = next_page;
                seg_ = 0;
                body_pos_ = 0;
            }
            if (!load_page_lacing(page_)) {
                if (io_error) *io_error = true;
                return false;
            }
            continue;
        }
        const uint8_t l = lacing_[seg_];
        if (packet_size + l > max_size) {
            failed_ = true;
            return false;
        }
        if (l > 0) {
            out->resize(packet_size + l);
            if (!reader_.read_at(p.body_offset + static_cast<int64_t>(body_pos_), out->data() + packet_size, l)) {
                failed_ = true;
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
    if (stream.pages.empty()) return LocalStatus::Invalid;
    // RFC 7845: OpusHead must be the only packet on the BOS page.
    if (stream.pages[0].completed_on_page != 1 || stream.pages[0].body_len != 19 ||
        stream.pages[0].seg_count != 1 || stream.pages[0].granule != 0) {
        return LocalStatus::Invalid;
    }
    OggPacketReader pr(reader, stream);
    if (!pr.reset(0)) return LocalStatus::Io;
    int64_t cumulative = 0;
    int64_t final_granule = -1;
    bool saw_audio = false;
    bool first_audio_set = false;
    int64_t first_audio_start = 0;
    int64_t max_pages = static_cast<int64_t>(stream.pages.size());
    for (int64_t pi = 0; pi < max_pages; ++pi) {
        OggPageInfo& pg = stream.pages[static_cast<size_t>(pi)];
        // Cumulative decoded 48 kHz samples before this page (used as the seek anchor for pages that start a
        // fresh packet).
        pg.start_sample = cumulative;
        const int64_t page_before = cumulative;
        int64_t last_dur = 0;
        bool page_has_audio = false;
        for (int64_t k = 0; k < pg.completed_on_page; ++k) {
            bool io = false;
            std::vector<uint8_t> pkt;
            if (!pr.next(&pkt, kMaxAudioPacket, &io)) return io ? LocalStatus::Io : LocalStatus::Invalid;
            const int64_t idx = pr.last_index();
            if (idx < 0) return LocalStatus::Invalid;
            if (idx < 2) continue;
            if (pkt.empty() || pkt.size() > kMaxAudioPacket) return LocalStatus::Invalid;
            const int ns = opus_packet_get_nb_samples(pkt.data(), static_cast<opus_int32>(pkt.size()), 48000);
            if (ns <= 0 || ns > 5760) return LocalStatus::Invalid;
            if (ns != 120 && ns != 240 && ns != 480 && ns != 960 && ns != 1920 && ns != 2880 && ns != 4800 &&
                ns != 5760) {
                return LocalStatus::Invalid;
            }
            if (!first_audio_set) {
                first_audio_set = true;
                first_audio_start = cumulative;
            }
            saw_audio = true;
            page_has_audio = true;
            cumulative += ns;
            last_dur = ns;
        }
        if (pg.eos) {
            if (pg.granule == -1 || !page_has_audio) return LocalStatus::Invalid;
            if (pg.granule > cumulative || pg.granule < page_before) return LocalStatus::Invalid;
            if (cumulative - pg.granule > last_dur) return LocalStatus::Invalid;
            final_granule = pg.granule;
        } else if (page_has_audio) {
            if (pg.granule == -1 || pg.granule != cumulative) return LocalStatus::Invalid;
        } else {
            if (pg.completed_on_page > 0) {
                // Header-only page (OpusHead/OpusTags); granule 0.
                if (pg.granule != 0) return LocalStatus::Invalid;
            } else {
                if (pg.granule != -1) return LocalStatus::Invalid;
            }
        }
    }
    if (!saw_audio || final_granule < 0) return LocalStatus::Invalid;
    if (final_granule <= info.pre_skip) return LocalStatus::Invalid;
    const int64_t length = final_granule - info.pre_skip;
    if (length <= 0 || length > kMaxFrames24h) return LocalStatus::Invalid;
    info.final_granule = final_granule;
    info.length_frames48 = length;
    info.total_decoded_samples = cumulative;
    info.first_audio_start_sample = first_audio_start;
    *out = info;
    return LocalStatus::Ok;
}

LocalStatus ogg_validate_vorbis(const OggStream& stream, OggVorbisInfo* out) {
    if (!out) return LocalStatus::Invalid;
    if (stream.headers.size() < 3) return LocalStatus::Invalid;
    if (stream.pages.empty()) return LocalStatus::Invalid;
    if (stream.pages[0].completed_on_page != 1 || stream.pages[0].body_len != 30 ||
        stream.pages[0].seg_count != 1 || stream.pages[0].granule != 0) {
        return LocalStatus::Invalid;
    }
    const std::vector<uint8_t>& id = stream.headers[0];
    if (id.size() != 30 || id[0] != 1 || std::memcmp(id.data() + 1, "vorbis", 6) != 0) return LocalStatus::Invalid;
    if (rd32(id.data() + 7) != 0) return LocalStatus::Invalid;  // version 0
    const int ch = id[11];
    if (ch != 1 && ch != 2) return LocalStatus::Unsupported;
    const int rate = static_cast<int>(rd32(id.data() + 12));
    if (rate < 8000 || rate > 192000) return LocalStatus::Unsupported;
    if (rd32(id.data() + 16) || rd32(id.data() + 20) || rd32(id.data() + 24)) {
        // bitrate hint fields are informational; accept any value
    }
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
        if ((cm[off] & 1) == 0) return LocalStatus::Invalid;  // framing bit
    }

    const std::vector<uint8_t>& setup = stream.headers[2];
    if (setup.size() < 7 || setup.size() > (16u << 20)) return LocalStatus::Invalid;
    if (setup[0] != 5 || std::memcmp(setup.data() + 1, "vorbis", 6) != 0) return LocalStatus::Invalid;

    if (stream.packet_count < 4) return LocalStatus::Invalid;  // at least one audio packet after 3 headers
    const int64_t final_granule = stream.final_granule;
    if (final_granule <= 0) return LocalStatus::Invalid;
    if (final_granule > 24ll * 3600 * static_cast<int64_t>(rate)) return LocalStatus::Invalid;
    // Header pages must carry granule 0; pages with audio completions must have a granule.
    for (const auto& pg : stream.pages) {
        if (pg.completed_on_page == 0) {
            if (pg.granule != -1) return LocalStatus::Invalid;
        } else {
            const int64_t last_idx = pg.completed_before + pg.completed_on_page - 1;
            if (last_idx < 3) {
                if (pg.granule != 0) return LocalStatus::Invalid;
            } else if (pg.granule == -1) {
                return LocalStatus::Invalid;
            }
        }
    }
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
