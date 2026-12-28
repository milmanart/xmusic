// ADTS AAC-LC extent parser and bounded immutable frame index (Windows local .aac decoder).
// Pure structure parsing shared by the cached-file probe and Track rendering; stripped payloads are
// passed through A's raw Media Foundation DecoderContext path.
#pragma once

#include <cstdint>
#include <vector>

#include "local_decoder.h"

namespace xc {

struct AdtsFrame {
    uint32_t payload_offset = 0;  // absolute file offset of the raw AAC access unit
    uint16_t payload_size = 0;    // frame length minus 7/9-byte ADTS header
    uint8_t header_size = 0;      // 7 (no CRC) or 9 (CRC present)
};

struct AdtsIndex {
    int sample_rate = 0;
    int sample_rate_index = 0;
    int channels = 0;
    uint8_t asc[2] = {0, 0};  // ASC constructed from the ADTS header (LC, 16 bits)
    int asc_len = 0;
    int64_t frame_count = 0;
    int64_t source_frames = 0;  // frame_count * 1024
    int64_t frames48 = 0;       // exact presentation frames at 48 kHz
    std::vector<AdtsFrame> frames;
};

// Parses the complete ADTS extent into a bounded immutable frame index (pure structure parsing).
LocalStatus adts_parse_index(LocalReader& reader, AdtsIndex* out);

}  // namespace xc
