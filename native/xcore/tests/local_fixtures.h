// W3-G deterministic local fixture builders: WAV (PCM/float), minimal FLAC (16/24-bit verbatim with valid CRCs),
// MPEG-1 Layer III frames (with/without ID3v2, VBR, optional Xing/LAME delay/padding), ADTS (CRC/no-CRC),
// Ogg Opus (real libopus-encoded packets with split pages, pre-skip, EOS trim, gain) and the minimal
// self-authored Ogg Vorbis stream (identification/comment/setup + silent packets + EOS granule).
// No external binaries, downloads or media files; all signals are synthetic nonmusical tones/impulses.
#pragma once

#include <algorithm>
#include <cmath>
#include <cstdint>
#include <cstring>
#include <string>
#include <vector>

#include "opus.h"

namespace localmedia {

using Bytes = std::vector<uint8_t>;

inline void put16le(Bytes& b, uint16_t v) {
    b.push_back(static_cast<uint8_t>(v & 0xFF));
    b.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
}
inline void put32le(Bytes& b, uint32_t v) {
    b.push_back(static_cast<uint8_t>(v & 0xFF));
    b.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    b.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
    b.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
}
inline void put32be(Bytes& b, uint32_t v) {
    b.push_back(static_cast<uint8_t>((v >> 24) & 0xFF));
    b.push_back(static_cast<uint8_t>((v >> 16) & 0xFF));
    b.push_back(static_cast<uint8_t>((v >> 8) & 0xFF));
    b.push_back(static_cast<uint8_t>(v & 0xFF));
}
inline void put64le(Bytes& b, int64_t v) {
    const uint64_t u = static_cast<uint64_t>(v);
    for (int i = 0; i < 8; ++i) b.push_back(static_cast<uint8_t>((u >> (8 * i)) & 0xFF));
}
inline void put_str(Bytes& b, const char* s) {
    while (*s) b.push_back(static_cast<uint8_t>(*s++));
}

inline int64_t floor_frames48(int64_t src_frames, int rate) {
    if (src_frames < 0 || rate <= 0) return 0;
    return (src_frames / rate) * 48000 + ((src_frames % rate) * 48000) / rate;
}

// Deterministic nonmusical test signal: short impulses + low-amplitude different L/R tones.
inline std::vector<int16_t> gen_pcm(int channels, int rate, int frames) {
    std::vector<int16_t> out(static_cast<size_t>(frames) * static_cast<size_t>(channels), 0);
    const int period = std::max(100, rate / 10);
    for (int f = 0; f < frames; ++f) {
        const int ph = f % period;
        double l = 0.0, r = 0.0;
        if (ph < 4) {
            l = (ph == 0 ? 3200.0 : -1400.0);
            r = (ph == 0 ? -2600.0 : 1700.0);
        } else {
            const double tl = 2.0 * 3.14159265358979323846 * 220.0 * static_cast<double>(f) / rate;
            const double tr = 2.0 * 3.14159265358979323846 * 311.0 * static_cast<double>(f) / rate;
            l = 900.0 * std::sin(tl) * (0.6 + 0.4 * std::sin(tl * 0.05));
            r = 700.0 * std::sin(tr + 0.7);
        }
        const int li = static_cast<int>(std::lround(std::max(-30000.0, std::min(30000.0, l))));
        const int ri = static_cast<int>(std::lround(std::max(-30000.0, std::min(30000.0, r))));
        if (channels == 1) {
            out[static_cast<size_t>(f)] = static_cast<int16_t>(li);
        } else {
            out[static_cast<size_t>(f) * 2] = static_cast<int16_t>(li);
            out[static_cast<size_t>(f) * 2 + 1] = static_cast<int16_t>(ri);
        }
    }
    return out;
}

// ---- WAV (RIFF/WAVE PCM 8/16/24/32 or IEEE float32) ----
inline Bytes build_wav(const int16_t* interleaved, int channels, int rate, int frames, int bits, int tag) {
    Bytes data;
    const size_t n = static_cast<size_t>(frames) * static_cast<size_t>(channels);
    data.reserve(n * static_cast<size_t>(bits / 8));
    for (size_t i = 0; i < n; ++i) {
        const int16_t v = interleaved[i];
        if (tag == 3) {
            const float f = static_cast<float>(static_cast<double>(v) / 32768.0);
            uint32_t u = 0;
            std::memcpy(&u, &f, 4);
            put32le(data, u);
        } else if (bits == 8) {
            data.push_back(static_cast<uint8_t>((static_cast<int>(v) >> 8) + 128));
        } else if (bits == 16) {
            put16le(data, static_cast<uint16_t>(v));
        } else if (bits == 24) {
            const int32_t w = static_cast<int32_t>(v) << 8;
            data.push_back(static_cast<uint8_t>(w & 0xFF));
            data.push_back(static_cast<uint8_t>((w >> 8) & 0xFF));
            data.push_back(static_cast<uint8_t>((w >> 16) & 0xFF));
        } else {
            put32le(data, static_cast<uint32_t>(static_cast<int32_t>(v) << 16));
        }
    }
    const uint16_t block = static_cast<uint16_t>(channels * (bits / 8));
    Bytes out;
    put_str(out, "RIFF");
    put32le(out, static_cast<uint32_t>(36 + data.size()));
    put_str(out, "WAVE");
    put_str(out, "fmt ");
    put32le(out, 16);
    put16le(out, static_cast<uint16_t>(tag));
    put16le(out, static_cast<uint16_t>(channels));
    put32le(out, static_cast<uint32_t>(rate));
    put32le(out, static_cast<uint32_t>(rate * block));
    put16le(out, block);
    put16le(out, static_cast<uint16_t>(bits));
    put_str(out, "data");
    put32le(out, static_cast<uint32_t>(data.size()));
    out.insert(out.end(), data.begin(), data.end());
    return out;
}

// ---- FLAC (STREAMINFO + verbatim subframes + CRC8 header + CRC16 frame) ----
inline uint8_t flac_crc8(const uint8_t* p, size_t n) {
    uint8_t crc = 0;
    for (size_t i = 0; i < n; ++i) {
        crc ^= p[i];
        for (int b = 0; b < 8; ++b) crc = (crc & 0x80) ? static_cast<uint8_t>((crc << 1) ^ 0x07) : static_cast<uint8_t>(crc << 1);
    }
    return crc;
}
inline uint16_t flac_crc16(const uint8_t* p, size_t n) {
    uint16_t crc = 0;
    for (size_t i = 0; i < n; ++i) {
        crc ^= static_cast<uint16_t>(p[i]) << 8;
        for (int b = 0; b < 8; ++b) {
            crc = (crc & 0x8000) ? static_cast<uint16_t>((crc << 1) ^ 0x8005) : static_cast<uint16_t>(crc << 1);
        }
    }
    return crc;
}
inline void flac_utf8(Bytes& b, uint32_t v) {
    if (v < 0x80) {
        b.push_back(static_cast<uint8_t>(v));
    } else if (v < 0x800) {
        b.push_back(static_cast<uint8_t>(0xC0 | (v >> 6)));
        b.push_back(static_cast<uint8_t>(0x80 | (v & 0x3F)));
    } else if (v < 0x10000) {
        b.push_back(static_cast<uint8_t>(0xE0 | (v >> 12)));
        b.push_back(static_cast<uint8_t>(0x80 | ((v >> 6) & 0x3F)));
        b.push_back(static_cast<uint8_t>(0x80 | (v & 0x3F)));
    } else {
        b.push_back(static_cast<uint8_t>(0xF0 | (v >> 18)));
        b.push_back(static_cast<uint8_t>(0x80 | ((v >> 12) & 0x3F)));
        b.push_back(static_cast<uint8_t>(0x80 | ((v >> 6) & 0x3F)));
        b.push_back(static_cast<uint8_t>(0x80 | (v & 0x3F)));
    }
}
inline Bytes build_flac(const int16_t* interleaved, int channels, int rate, int frames, int bits) {
    const int kBlock = 1152;
    const int nblocks = (frames + kBlock - 1) / kBlock;
    const int last = frames - (nblocks - 1) * kBlock;
    const int min_bs = nblocks > 1 ? std::min(kBlock, last) : frames;
    const int max_bs = nblocks > 1 ? kBlock : frames;
    Bytes out;
    put_str(out, "fLaC");
    // STREAMINFO metadata block (last-metadata-block=1, type 0, length 34).
    out.push_back(0x80);
    out.push_back(0x00);
    out.push_back(0x00);
    out.push_back(34);
    Bytes si(34, 0);
    si[0] = static_cast<uint8_t>((min_bs >> 8) & 0xFF);
    si[1] = static_cast<uint8_t>(min_bs & 0xFF);
    si[2] = static_cast<uint8_t>((max_bs >> 8) & 0xFF);
    si[3] = static_cast<uint8_t>(max_bs & 0xFF);
    const uint64_t packed = (static_cast<uint64_t>(rate & 0xFFFFF) << 44) |
                            (static_cast<uint64_t>((channels - 1) & 7) << 41) |
                            (static_cast<uint64_t>((bits - 1) & 31) << 36) | static_cast<uint64_t>(frames);
    for (int i = 0; i < 8; ++i) si[10 + i] = static_cast<uint8_t>((packed >> (56 - 8 * i)) & 0xFF);
    out.insert(out.end(), si.begin(), si.end());

    uint32_t frame_num = 0;
    for (int start = 0; start < frames; start += kBlock, ++frame_num) {
        const int n = std::min(kBlock, frames - start);
        Bytes fh;
        fh.push_back(0xFF);
        fh.push_back(0xF8);  // sync 14 bits + reserved 0 + fixed blocking
        fh.push_back(0x70);  // block size code 7 (16-bit at end), sample rate code 0 (STREAMINFO)
        fh.push_back(static_cast<uint8_t>(((channels - 1) << 4) | ((bits == 16 ? 4 : 6) << 1)));
        flac_utf8(fh, frame_num);
        fh.push_back(static_cast<uint8_t>(((n - 1) >> 8) & 0xFF));
        fh.push_back(static_cast<uint8_t>((n - 1) & 0xFF));
        fh.push_back(flac_crc8(fh.data(), fh.size()));
        Bytes frame = fh;
        for (int ch = 0; ch < channels; ++ch) {
            frame.push_back(0x02);  // subframe header: zero pad, verbatim, no wasted bits
            for (int i = 0; i < n; ++i) {
                int32_t v = interleaved[static_cast<size_t>(start + i) * channels + ch];
                if (bits == 24) v <<= 8;
                const int nbytes = bits / 8;
                for (int b = nbytes - 1; b >= 0; --b) frame.push_back(static_cast<uint8_t>((v >> (8 * b)) & 0xFF));
            }
        }
        const uint16_t crc = flac_crc16(frame.data(), frame.size());
        frame.push_back(static_cast<uint8_t>((crc >> 8) & 0xFF));
        frame.push_back(static_cast<uint8_t>(crc & 0xFF));
        out.insert(out.end(), frame.begin(), frame.end());
    }
    return out;
}

// ---- MP3 (MPEG-1 Layer III synthetic frames) ----
struct Mp3Fixture {
    Bytes bytes;
    int rate = 0;
    int channels = 0;
    int spf = 0;
    int audio_frames = 0;
    int delay = 0;
    int padding = 0;
    int trimmed_src = 0;
    int64_t frames48 = 0;
    bool xing = false;
    bool xing_reliable = true;
};

inline Mp3Fixture build_mp3(int channels, int rate, int target_frames, bool with_id3, bool vbr, bool with_xing,
                            int delay, int padding, int xing_count_delta) {
    static const int br_tab[16] = {0, 32, 40, 48, 56, 64, 80, 96, 112, 128, 160, 192, 224, 256, 320, 0};
    int sr_idx = 0;
    if (rate == 44100) sr_idx = 0;
    else if (rate == 48000) sr_idx = 1;
    else if (rate == 32000) sr_idx = 2;
    const int spf = 1152;
    Mp3Fixture f;
    f.rate = rate;
    f.channels = channels;
    f.spf = spf;
    f.delay = delay;
    f.padding = padding;
    const int64_t need = static_cast<int64_t>(target_frames) + delay + padding;
    f.audio_frames = static_cast<int>((need + spf - 1) / spf);
    if (f.audio_frames < 1) f.audio_frames = 1;
    f.trimmed_src = f.audio_frames * spf - delay - padding;
    if (f.trimmed_src < 1) f.trimmed_src = 1;
    f.frames48 = floor_frames48(f.trimmed_src, rate);
    f.xing = with_xing;

    if (with_id3) {
        put_str(f.bytes, "ID3");
        f.bytes.push_back(0x03);
        f.bytes.push_back(0x00);
        f.bytes.push_back(0x00);
        const uint32_t sz = 64;
        f.bytes.push_back(static_cast<uint8_t>((sz >> 21) & 0x7F));
        f.bytes.push_back(static_cast<uint8_t>((sz >> 14) & 0x7F));
        f.bytes.push_back(static_cast<uint8_t>((sz >> 7) & 0x7F));
        f.bytes.push_back(static_cast<uint8_t>(sz & 0x7F));
        f.bytes.insert(f.bytes.end(), sz, 0);
    }

    auto make_frame = [&](int br_idx, bool header_frame, int xing_frames) -> Bytes {
        const int bitrate = br_tab[br_idx] * 1000;
        const int frame_bytes = (144 * bitrate) / rate;
        Bytes fr(static_cast<size_t>(frame_bytes), 0);
        const uint8_t mode = (channels == 1) ? 3 : 0;
        fr[0] = 0xFF;
        fr[1] = 0xFB;  // MPEG-1, Layer III, no CRC
        fr[2] = static_cast<uint8_t>((br_idx << 4) | (sr_idx << 2));  // padding 0, private 0
        fr[3] = static_cast<uint8_t>((mode << 6) | 0x04);             // original bit set
        if (header_frame) {
            const int side_info = (channels == 1) ? 17 : 32;
            const int off = 4 + side_info;
            if (off + 24 + 24 <= frame_bytes) {
                std::memcpy(fr.data() + off, "Xing", 4);
                // flags: frames(1) | bytes(2) | TOC(4) | quality(8)
                fr[off + 4] = 0x00;
                fr[off + 5] = 0x00;
                fr[off + 6] = 0x00;
                fr[off + 7] = 0x0F;
                const uint32_t fc = static_cast<uint32_t>(xing_frames);
                fr[off + 8] = static_cast<uint8_t>((fc >> 24) & 0xFF);
                fr[off + 9] = static_cast<uint8_t>((fc >> 16) & 0xFF);
                fr[off + 10] = static_cast<uint8_t>((fc >> 8) & 0xFF);
                fr[off + 11] = static_cast<uint8_t>(fc & 0xFF);
                // bytes field + TOC (100) + quality (4) stay zero
                const int lame = off + 8 + 4 + 4 + 100 + 4;  // 120 bytes after Xing start
                if (lame + 24 <= frame_bytes) {
                    fr[lame] = 'L';
                    fr[lame + 1] = 'A';
                    fr[lame + 2] = 'M';
                    fr[lame + 3] = 'E';
                    if (delay > 0 || padding > 0) {
                        const int delay_field = std::max(0, std::min(4095, delay - 529));
                        const int pad_field = std::max(0, std::min(4095, padding + 529));
                        fr[lame + 21] = static_cast<uint8_t>((delay_field >> 4) & 0xFF);
                        fr[lame + 22] = static_cast<uint8_t>(((delay_field & 0xF) << 4) | ((pad_field >> 8) & 0xF));
                        fr[lame + 23] = static_cast<uint8_t>(pad_field & 0xFF);
                    }
                }
            }
        }
        return fr;
    };

    if (with_xing) {
        const int xing_count = f.audio_frames + xing_count_delta;
        f.xing_reliable = (xing_count == f.audio_frames);
        Bytes hf = make_frame(9, true, xing_count);
        f.bytes.insert(f.bytes.end(), hf.begin(), hf.end());
    }
    static const int vbr_idx[4] = {7, 9, 10, 8};
    for (int i = 0; i < f.audio_frames; ++i) {
        const int br = vbr ? vbr_idx[i % 4] : 9;
        Bytes fr = make_frame(br, false, 0);
        f.bytes.insert(f.bytes.end(), fr.begin(), fr.end());
    }
    return f;
}

// ---- ADTS ----
inline int adts_sfi(int rate) {
    static const int rates[13] = {96000, 88200, 64000, 48000, 44100, 32000, 24000,
                                  22050, 16000, 12000, 11025, 8000,  7350};
    for (int i = 0; i < 13; ++i) {
        if (rates[i] == rate) return i;
    }
    return -1;
}
inline Bytes build_adts(const std::vector<std::vector<uint8_t>>& aus, int rate, int channels, bool crc,
                        int profile = 1, int raw_blocks = 0, int force_sfi = -1, int force_ch = -1) {
    const int sfi = force_sfi >= 0 ? force_sfi : adts_sfi(rate);
    const int ch = force_ch >= 0 ? force_ch : channels;
    Bytes out;
    for (const auto& au : aus) {
        const int hdr = crc ? 9 : 7;
        const int len = hdr + static_cast<int>(au.size());
        Bytes h;
        h.push_back(0xFF);
        h.push_back(static_cast<uint8_t>(0xF0 | 0x08 | (crc ? 0 : 1)));  // MPEG-4 (ID=0), layer 00
        h.push_back(static_cast<uint8_t>(((profile & 3) << 6) | ((sfi & 15) << 2) | ((ch >> 2) & 1)));
        h.push_back(static_cast<uint8_t>(((ch & 3) << 6) | ((len >> 11) & 3)));
        h.push_back(static_cast<uint8_t>((len >> 3) & 0xFF));
        h.push_back(static_cast<uint8_t>(((len & 7) << 5) | 0x1F));
        h.push_back(static_cast<uint8_t>(0xFC | (raw_blocks & 3)));
        if (crc) {
            h.push_back(0x12);
            h.push_back(0x34);
        }
        out.insert(out.end(), h.begin(), h.end());
        out.insert(out.end(), au.begin(), au.end());
    }
    return out;
}

// ---- Ogg container writers ----
inline uint32_t crc32_ogg(const uint8_t* data, size_t len) {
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
    uint32_t crc = 0;
    for (size_t i = 0; i < len; ++i) crc = (crc << 8) ^ table[((crc >> 24) ^ data[i]) & 0xFF];
    return crc;
}
inline void lacing_for(Bytes& lacing, size_t size) {
    size_t full = size / 255;
    size_t rem = size % 255;
    for (size_t i = 0; i < full; ++i) lacing.push_back(255);
    lacing.push_back(static_cast<uint8_t>(rem));
}
inline Bytes make_ogg_page(uint8_t flags, int64_t granule, uint32_t serial, uint32_t seq, const Bytes& lacing,
                           const Bytes& body) {
    Bytes p;
    put_str(p, "OggS");
    p.push_back(0);
    p.push_back(flags);
    put64le(p, granule);
    put32le(p, serial);
    put32le(p, seq);
    put32le(p, 0);
    p.push_back(static_cast<uint8_t>(lacing.size()));
    p.insert(p.end(), lacing.begin(), lacing.end());
    p.insert(p.end(), body.begin(), body.end());
    const uint32_t crc = crc32_ogg(p.data(), p.size());
    p[22] = static_cast<uint8_t>(crc & 0xFF);
    p[23] = static_cast<uint8_t>((crc >> 8) & 0xFF);
    p[24] = static_cast<uint8_t>((crc >> 16) & 0xFF);
    p[25] = static_cast<uint8_t>((crc >> 24) & 0xFF);
    return p;
}
inline Bytes make_ogg_page_packet(uint8_t flags, int64_t granule, uint32_t serial, uint32_t seq, const Bytes& packet) {
    Bytes lacing;
    lacing_for(lacing, packet.size());
    return make_ogg_page(flags, granule, serial, seq, lacing, packet);
}

// ---- Ogg Opus ----
struct OpusFixture {
    Bytes bytes;
    int channels = 0;
    int pre_skip = 0;
    int gain_q8 = 0;
    int64_t total_decoded = 0;
    int64_t final_granule = 0;
    int64_t frames48 = 0;
    int packets = 0;
};

inline OpusFixture build_ogg_opus(int channels, int pre_skip, int gain_q8, int frame_ms, int seconds, int end_trim,
                                  bool split_first_packet, uint32_t serial, double bitrate = 96000.0) {
    OpusFixture f;
    f.channels = channels;
    f.pre_skip = pre_skip;
    f.gain_q8 = gain_q8;
    int err = OPUS_OK;
    OpusEncoder* enc = opus_encoder_create(48000, channels, OPUS_APPLICATION_AUDIO, &err);
    OpusEncoder* owned = enc;
    if (!enc || err != OPUS_OK) return f;
    opus_encoder_ctl(enc, OPUS_SET_BITRATE(static_cast<opus_int32>(bitrate)));
    opus_encoder_ctl(enc, OPUS_SET_VBR(1));
    const int frame_size = 48000 * frame_ms / 1000;
    const int total_pcm = (seconds * 48000 / frame_size) * frame_size;
    std::vector<Bytes> packets;
    std::vector<int64_t> packet_dur;
    int64_t total_dec = 0;
    std::vector<int16_t> pcm = gen_pcm(channels, 48000, total_pcm + frame_size);
    for (int pos = 0; pos + frame_size <= total_pcm; pos += frame_size) {
        Bytes pkt(4000);
        const int n = opus_encode(enc, pcm.data() + static_cast<size_t>(pos) * channels, frame_size, pkt.data(),
                                  static_cast<opus_int32>(pkt.size()));
        if (n <= 0) {
            opus_encoder_destroy(owned);
            return OpusFixture{};
        }
        pkt.resize(static_cast<size_t>(n));
        const int dur = opus_packet_get_nb_samples(pkt.data(), static_cast<opus_int32>(pkt.size()), 48000);
        if (dur <= 0) {
            opus_encoder_destroy(owned);
            return OpusFixture{};
        }
        total_dec += dur;
        packet_dur.push_back(dur);
        packets.push_back(std::move(pkt));
    }
    opus_encoder_destroy(owned);
    f.packets = static_cast<int>(packets.size());
    f.total_decoded = total_dec;
    if (f.packets == 0 || total_dec <= pre_skip + end_trim) return OpusFixture{};
    f.final_granule = total_dec - end_trim;
    f.frames48 = f.final_granule - pre_skip;

    Bytes head;
    put_str(head, "OpusHead");
    head.push_back(1);
    head.push_back(static_cast<uint8_t>(channels));
    put16le(head, static_cast<uint16_t>(pre_skip));
    put32le(head, 48000);
    put16le(head, static_cast<uint16_t>(static_cast<int16_t>(gain_q8)));
    head.push_back(0);  // mapping family 0
    Bytes tags;
    put_str(tags, "OpusTags");
    const char* vendor = "xmusic-w3g-test";
    put32le(tags, static_cast<uint32_t>(std::strlen(vendor)));
    tags.insert(tags.end(), vendor, vendor + std::strlen(vendor));
    put32le(tags, 0);

    Bytes out;
    uint32_t seq = 0;
    {
        Bytes pg = make_ogg_page_packet(0x02, 0, serial, seq, head);
        out.insert(out.end(), pg.begin(), pg.end());
        ++seq;
    }
    {
        Bytes pg = make_ogg_page_packet(0x00, 0, serial, seq, tags);
        out.insert(out.end(), pg.begin(), pg.end());
        ++seq;
    }
    int64_t cum = 0;
    for (size_t i = 0; i < packets.size(); ++i) {
        const bool last = (i + 1 == packets.size());
        const int64_t after = cum + packet_dur[i];
        const bool split = split_first_packet && i == 0 && packets[i].size() > 255;
        if (split) {
            Bytes lac;
            lac.push_back(255);
            Bytes chunk(packets[i].begin(), packets[i].begin() + 255);
            Bytes pg = make_ogg_page(0x00, -1, serial, seq++, lac, chunk);
            out.insert(out.end(), pg.begin(), pg.end());
            Bytes l2;
            lacing_for(l2, packets[i].size() - 255);
            Bytes rest(packets[i].begin() + 255, packets[i].end());
            const int64_t g = last ? f.final_granule : after;
            pg = make_ogg_page(static_cast<uint8_t>(0x01 | (last ? 0x04 : 0x00)), g, serial, seq++, l2, rest);
            out.insert(out.end(), pg.begin(), pg.end());
        } else {
            const uint8_t flags = static_cast<uint8_t>(last ? 0x04 : 0x00);
            const int64_t g = last ? f.final_granule : after;
            Bytes pg = make_ogg_page_packet(flags, g, serial, seq++, packets[i]);
            out.insert(out.end(), pg.begin(), pg.end());
        }
        cum = after;
    }
    f.bytes = std::move(out);
    return f;
}

// ---- Ogg Vorbis minimal self-authored stream (silent, valid identification/comment/setup) ----
struct LsbWriter {
    Bytes bytes;
    uint8_t cur = 0;
    int n = 0;
    void put(uint32_t v, int bits) {
        for (int i = 0; i < bits; ++i) {
            cur |= static_cast<uint8_t>(((v >> i) & 1u) << n);
            if (++n == 8) {
                bytes.push_back(cur);
                cur = 0;
                n = 0;
            }
        }
    }
    Bytes finish() {
        if (n) {
            bytes.push_back(cur);
            cur = 0;
            n = 0;
        }
        return bytes;
    }
};

inline Bytes build_ogg_vorbis(int channels, int rate, int audio_packets, int final_granule,
                              uint32_t serial = 0x12345678) {
    Bytes id;
    id.push_back(1);
    put_str(id, "vorbis");
    put32le(id, 0);
    id.push_back(static_cast<uint8_t>(channels));
    put32le(id, static_cast<uint32_t>(rate));
    put32le(id, 0);
    put32le(id, 0);
    put32le(id, 0);
    id.push_back(0x88);  // blocksize_0 = blocksize_1 = 256 (log 8)
    id.push_back(1);
    Bytes cm;
    cm.push_back(3);
    put_str(cm, "vorbis");
    put32le(cm, 4);
    put_str(cm, "test");
    put32le(cm, 0);
    cm.push_back(1);

    LsbWriter w;
    w.put(0, 8);  // codebook_count - 1
    w.put(0x42, 8);
    w.put(0x43, 8);
    w.put(0x56, 8);
    w.put(1, 16);  // dimensions
    w.put(1, 24);  // entries
    w.put(0, 1);   // ordered
    w.put(0, 1);   // sparse
    w.put(0, 5);   // length - 1
    w.put(0, 4);   // lookup type 0
    w.put(0, 6);   // time domain transforms - 1
    w.put(0, 16);
    w.put(0, 6);  // floor_count - 1
    w.put(1, 16);  // floor type 1
    w.put(0, 5);   // partitions
    w.put(0, 2);   // multiplier - 1
    w.put(6, 4);   // rangebits
    w.put(0, 6);   // residue_count - 1
    w.put(0, 16);  // residue type
    w.put(0, 24);  // begin
    w.put(0, 24);  // end
    w.put(0, 24);  // part_size - 1
    w.put(0, 6);   // classifications - 1
    w.put(0, 8);   // classbook
    w.put(0, 3);
    w.put(0, 1);   // cascade
    w.put(0, 6);   // mapping_count - 1
    w.put(0, 16);  // mapping type
    w.put(0, 1);   // submaps flag
    w.put(0, 1);   // coupling flag
    w.put(0, 2);   // reserved
    w.put(0, 8);
    w.put(0, 8);
    w.put(0, 8);
    w.put(0, 6);   // mode_count - 1
    w.put(0, 1);   // blockflag
    w.put(0, 16);  // windowtype
    w.put(0, 16);  // transformtype
    w.put(0, 8);   // mapping
    Bytes setup_body = w.finish();
    Bytes setup;
    setup.push_back(5);
    put_str(setup, "vorbis");
    setup.insert(setup.end(), setup_body.begin(), setup_body.end());

    Bytes out;
    uint32_t seq = 0;
    Bytes pg = make_ogg_page_packet(0x02, 0, serial, seq++, id);
    out.insert(out.end(), pg.begin(), pg.end());
    pg = make_ogg_page_packet(0x00, 0, serial, seq++, cm);
    out.insert(out.end(), pg.begin(), pg.end());
    pg = make_ogg_page_packet(0x00, 0, serial, seq++, setup);
    out.insert(out.end(), pg.begin(), pg.end());
    Bytes lac;
    Bytes audio;
    for (int i = 0; i < audio_packets; ++i) {
        lac.push_back(1);
        audio.push_back(0x00);
    }
    pg = make_ogg_page(0x04, final_granule, serial, seq++, lac, audio);
    out.insert(out.end(), pg.begin(), pg.end());
    return out;
}

// Wire OpusHead/OpusTags builders for malformed-header tests.
inline Bytes opus_head_packet(int channels, int pre_skip, int gain_q8, int version = 1, int mapping = 0, int len = 19) {
    Bytes h;
    put_str(h, "OpusHead");
    h.push_back(static_cast<uint8_t>(version));
    h.push_back(static_cast<uint8_t>(channels));
    put16le(h, static_cast<uint16_t>(pre_skip));
    put32le(h, 48000);
    put16le(h, static_cast<uint16_t>(static_cast<int16_t>(gain_q8)));
    h.push_back(static_cast<uint8_t>(mapping));
    while (static_cast<int>(h.size()) < len) h.push_back(0);
    return h;
}
inline Bytes opus_tags_packet() {
    Bytes t;
    put_str(t, "OpusTags");
    put32le(t, 4);
    put_str(t, "test");
    put32le(t, 0);
    return t;
}

}  // namespace localmedia
