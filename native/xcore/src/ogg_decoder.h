// Ogg container parser (streaming OggS pages, CRC, lacing, continued packets, single logical stream, granules),
// sparse Opus timeline/seek anchors and Ogg Vorbis header/setup validation. Decoder implementations live in
// local_decoder.cpp (Opus via libopus) and vorbis_backend.cpp (reviewed stb_vorbis single header).
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

#include "local_decoder.h"

namespace xc {

// Sparse binary-searchable seek anchor: a fresh packet start (page start on a non-continued page, or a
// segment start inside a continued page after the continued packet completes), with the exact lacing/body
// offsets of that packet, its page end, the normalized cumulative decoded 48 kHz sample count before that
// packet, and its first packet index. Keeping the offsets avoids rescanning from page zero or backing up over
// continued pages on seek.
struct OggSeekAnchor {
    int64_t page_offset = 0;     // start of the containing Ogg page
    int64_t segment_offset = 0;  // absolute offset of the packet's first lacing byte
    int64_t body_offset = 0;     // absolute offset of the packet's first body byte
    int64_t page_end = 0;        // end of the containing page (body_offset + remaining page body bytes)
    uint16_t segment_count = 0;  // lacing entries from segment_offset to the end of the page
    int64_t sample = 0;
    int64_t packet_index = 0;
};

struct OggStream {
    uint32_t serial = 0;
    int64_t final_granule = 0;
    int64_t packet_count = 0;
    std::vector<std::vector<uint8_t>> headers;  // first header_packet_limit packets (bounded)
    std::vector<OggSeekAnchor> anchors;         // sparse Opus seek map (built by ogg_validate_opus)
    // First page summary needed for header-page rules (page 0 ID header alone).
    int64_t first_page_completed = 0;
    int64_t first_page_granule = 0;
    uint32_t first_page_body_len = 0;
    uint16_t first_page_seg_count = 0;

    size_t index_bytes() const;
};

struct OggOpusInfo {
    int channels = 0;
    int pre_skip = 0;
    int output_gain_q8 = 0;
    int64_t final_granule = 0;             // raw final granule from EOS page
    int64_t granule_origin = 0;            // initial granule offset (cropped/live streams), >= 0
    int64_t normalized_final_granule = 0;  // final_granule - granule_origin
    int64_t length_frames48 = 0;           // normalized_final_granule - pre_skip
    int64_t total_decoded_samples = 0;
    int64_t first_audio_start_sample = 0;
};

struct OggVorbisInfo {
    int channels = 0;
    int sample_rate = 0;
    int blocksize_0 = 0;
    int blocksize_1 = 0;
    int64_t final_granule = 0;
    int64_t length_frames48 = 0;
};

// Streaming parse: validates page capture/version/serial/BOS/EOS/sequence/size/CRC/lacing/continuation,
// single logical stream, bounded assembled packets/headers and kind-specific header/audio granule sanity.
// header_packet_limit is 2 for Opus or 3 for Vorbis (detected by ogg_peek_first_packet before calling); no
// per-page records are retained.
LocalStatus ogg_parse_stream(LocalReader& reader, int header_packet_limit, OggStream* out);
uint32_t ogg_crc32(const uint8_t* data, size_t len);
LocalStatus ogg_peek_first_packet(LocalReader& reader, std::vector<uint8_t>* first_packet);

// Forward streaming packet reader over the file, positioned at a page that starts a fresh packet.
class OggPacketReader {
public:
    OggPacketReader(LocalReader& reader, int64_t file_size);
    bool reset_anchor(const OggSeekAnchor& anchor);
    bool reset_page(int64_t page_offset, int64_t first_packet_index);
    bool next(std::vector<uint8_t>* out, size_t max_size, bool* io_error);
    int64_t packet_index() const { return packet_index_; }
    int64_t last_index() const { return last_index_; }
    bool failed() const { return failed_; }

private:
    bool load_page(int64_t page_offset);
    LocalReader& reader_;
    int64_t file_size_ = 0;
    int64_t page_offset_ = 0;
    int64_t page_end_ = 0;
    int64_t body_offset_ = 0;
    uint32_t body_len_ = 0;
    uint16_t seg_count_ = 0;
    uint16_t seg_ = 0;
    uint32_t body_pos_ = 0;
    uint8_t flags_ = 0;
    std::vector<uint8_t> lacing_;
    int64_t packet_index_ = 0;
    int64_t last_index_ = -1;
    bool eof_ = false;
    bool failed_ = false;
    bool io_failed_ = false;
    int pages_in_call_ = 0;
    int64_t bytes_in_call_ = 0;
};

// Opus timeline/header validation and sparse seek-anchor construction; packet framing via libopus,
// cropped granule origin normalization, pre-skip applied once.
LocalStatus ogg_validate_opus(LocalReader& reader, OggStream& stream, OggOpusInfo* out);
// Vorbis id/comment/setup header + bounded setup framing validation and granule bounds.
LocalStatus ogg_validate_vorbis(const OggStream& stream, OggVorbisInfo* out);

// Vorbis backend (single private stb_vorbis.h include in vorbis_backend.cpp; stubbed off Windows).
// Explicit result classification: malformed data is Invalid, mapped in-page failure is Io, and only
// allocation/runtime failures are Runtime. All stb_vorbis leaf calls are serialized by the backend mutex so
// the vendored header's global CRC table cannot race across concurrent opens/seeks/probes/self-tests.
enum class VorbisResult : int { Ok = 0, Invalid = 1, Io = 2, Runtime = 3 };
struct VorbisHandle;
VorbisHandle* vorbis_open_memory(const uint8_t* data, size_t len, int* out_rate, int* out_channels,
                                 int64_t* out_len, VorbisResult* status);
void vorbis_close(VorbisHandle* h);
VorbisResult vorbis_seek(VorbisHandle* h, int64_t sample);
// Returns frames read interleaved into `interleaved` (channels samples per frame), or -1 on error; *status set.
int vorbis_read_s16(VorbisHandle* h, int16_t* interleaved, int frames, int channels, VorbisResult* status);

}  // namespace xc
