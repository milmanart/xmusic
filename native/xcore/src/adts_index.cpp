#include "adts_index.h"

#include <algorithm>
#include <cstring>

namespace xc {

namespace {
constexpr int64_t kMaxAdtsFrames = 1000000;          // shared AU ceiling
constexpr int64_t kMaxFrames24h = 24ll * 3600 * 48000;
constexpr int kAdtsRates[13] = {96000, 88200, 64000, 48000, 44100, 32000, 24000,
                                22050, 16000, 12000, 11025, 8000,  7350};

bool is_loas_sync(const uint8_t* b, size_t n) {
    // LOAS/LATM syncword is 11 bits 0x2B7: 0x56 0xE0.. (second byte top three bits set).
    return n >= 2 && b[0] == 0x56 && (b[1] & 0xE0) == 0xE0;
}
}  // namespace

LocalStatus adts_parse_index(LocalReader& reader, AdtsIndex* out) {
    if (!out) return LocalStatus::Invalid;
    if (!reader.is_open()) return LocalStatus::Invalid;
    const int64_t size = reader.size();
    if (size < 7) return LocalStatus::Invalid;
    uint8_t head[8] = {};
    if (!reader.read_at(0, head, static_cast<size_t>(std::min<int64_t>(8, size)))) return LocalStatus::Io;
    if (size >= 4 && std::memcmp(head, "ADIF", 4) == 0) return LocalStatus::Unsupported;
    if (is_loas_sync(head, static_cast<size_t>(std::min<int64_t>(2, size)))) return LocalStatus::Unsupported;

    AdtsIndex local;
    AdtsIndex* idx = &local;
    int first_id = -1, first_sfi = -1, first_ch = -1;
    int64_t pos = 0;
    uint8_t h[9];
    while (pos < size) {
        if (size - pos < 7) return LocalStatus::Invalid;
        if (!reader.read_at(pos, h, 7)) return LocalStatus::Io;
        if (h[0] != 0xFF || (h[1] & 0xF0) != 0xF0) return LocalStatus::Invalid;  // 12-bit sync
        if (((h[1] >> 1) & 0x03) != 0) return LocalStatus::Invalid;             // layer must be 00
        const int id = (h[1] >> 3) & 1;
        const int protection_absent = h[1] & 1;
        const int profile = (h[2] >> 6) & 0x03;
        const int sfi = (h[2] >> 2) & 0x0F;
        const int ch = ((h[2] & 1) << 2) | ((h[3] >> 6) & 0x03);
        const int frame_len = ((h[3] & 0x03) << 11) | (h[4] << 3) | ((h[5] >> 5) & 0x07);
        const int raw_blocks = h[6] & 0x03;
        if (profile != 1) return LocalStatus::Unsupported;  // AAC-LC only (reject Main/SSR/LTP)
        if (sfi > 12) return LocalStatus::Invalid;
        if (sfi < 3 || sfi > 11) return LocalStatus::Unsupported;  // MF LC accepts 8..48 kHz
        if (ch != 1 && ch != 2) return LocalStatus::Unsupported;   // mono/stereo, no PCE
        if (raw_blocks != 0) return LocalStatus::Unsupported;      // zero extra raw data blocks required
        const int header_len = protection_absent ? 7 : 9;
        if (!protection_absent) {
            if (size - pos < 9) return LocalStatus::Invalid;
            if (!reader.read_at(pos, h, 9)) return LocalStatus::Io;
        }
        if (frame_len < header_len + 1) return LocalStatus::Invalid;
        if (static_cast<int64_t>(frame_len) > size - pos) return LocalStatus::Invalid;  // truncated extent
        if (first_sfi < 0) {
            first_sfi = sfi;
            first_ch = ch;
            first_id = id;
        } else if (sfi != first_sfi || ch != first_ch || id != first_id) {
            return LocalStatus::Invalid;  // changing headers inside one stream
        }
        if (static_cast<int64_t>(idx->frames.size()) >= kMaxAdtsFrames) return LocalStatus::Invalid;
        AdtsFrame f;
        f.header_size = static_cast<uint8_t>(header_len);
        f.payload_offset = static_cast<uint32_t>(pos + header_len);
        f.payload_size = static_cast<uint16_t>(frame_len - header_len);
        idx->frames.push_back(f);
        pos += frame_len;
    }
    if (pos != size || idx->frames.empty()) return LocalStatus::Invalid;

    const int rate = kAdtsRates[first_sfi];
    const int64_t source_frames = static_cast<int64_t>(idx->frames.size()) * 1024;
    // Rational floor of source frames at the 48 kHz presentation rate (same grid as A's converter).
    const int64_t q = source_frames / rate;
    const int64_t r = source_frames % rate;
    const int64_t frames48 = q * 48000 + (r * 48000) / rate;
    if (frames48 <= 0 || frames48 > kMaxFrames24h) return LocalStatus::Invalid;

    idx->sample_rate = rate;
    idx->sample_rate_index = first_sfi;
    idx->channels = first_ch;
    // AudioSpecificConfig from the ADTS fixed header: AAC-LC (2), samplingFrequencyIndex, channelConfig, GASpecific 000.
    idx->asc[0] = static_cast<uint8_t>((2 << 3) | (first_sfi >> 1));
    idx->asc[1] = static_cast<uint8_t>(((first_sfi & 1) << 7) | (first_ch << 3));
    idx->asc_len = 2;
    idx->frame_count = static_cast<int64_t>(idx->frames.size());
    idx->source_frames = source_frames;
    idx->frames48 = frames48;
    *out = std::move(local);
    return LocalStatus::Ok;
}

}  // namespace xc
