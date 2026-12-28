// Ogg container parser (OggS pages, CRC, lacing, continued packets, single logical stream, granules),
// Ogg Opus timeline validation and Ogg Vorbis header validation. Decoder implementations live in
// local_decoder.cpp (Opus via libopus) and vorbis_backend.cpp (reviewed stb_vorbis single header).
#pragma once

#include <cstddef>
#include <cstdint>
#include <vector>

#include "local_decoder.h"

namespace xc {

struct OggPageInfo {
    int64_t offset = 0;
    int64_t body_offset = 0;
    uint32_t body_len = 0;
    uint16_t seg_count = 0;
    uint16_t flags = 0;
    uint32_t seq = 0;
    int64_t granule = -1;           // -1 when unset
    int64_t completed_before = 0;   // packets completed before this page
    int64_t completed_on_page = 0;  // packets completed on this page
    int64_t start_sample = 0;       // Opus: cumulative decoded samples before this page
    bool continued = false;
    bool bos = false;
    bool eos = false;
};

struct OggStream {
    uint32_t serial = 0;
    int64_t final_granule = 0;
    int64_t packet_count = 0;
    std::vector<OggPageInfo> pages;
    std::vector<std::vector<uint8_t>> headers;  // first header_packet_limit packets (bounded)
};

struct OggOpusInfo {
    int channels = 0;
    int pre_skip = 0;
    int output_gain_q8 = 0;
    int64_t final_granule = 0;
    int64_t length_frames48 = 0;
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

LocalStatus ogg_parse_stream(LocalReader& reader, int header_packet_limit, OggStream* out);
uint32_t ogg_crc32(const uint8_t* data, size_t len);

// Forward sequential packet reader over a parsed Ogg stream. reset() must target a page that does not start
// with a continued packet; it positions at the first packet starting on that page.
class OggPacketReader {
public:
    OggPacketReader(LocalReader& reader, const OggStream& stream);
    bool reset(size_t page_index);
    bool next(std::vector<uint8_t>* out, size_t max_size, bool* io_error);
    int64_t packet_index() const { return packet_index_; }
    int64_t last_index() const { return last_index_; }
    bool failed() const { return failed_; }

private:
    bool load_page_lacing(size_t page_index);
    LocalReader& reader_;
    const OggStream& stream_;
    size_t page_ = 0;
    size_t seg_ = 0;
    size_t body_pos_ = 0;
    int64_t packet_index_ = 0;
    int64_t last_index_ = -1;
    bool eof_ = false;
    bool failed_ = false;
    std::vector<uint8_t> lacing_;
};

// Opus timeline/header validation; packet durations via libopus TOC parsing, granule consistency.
// Fills OggPageInfo::start_sample for every page (cumulative decoded 48 kHz samples before the page).
LocalStatus ogg_validate_opus(LocalReader& reader, OggStream& stream, OggOpusInfo* out);
// Vorbis id/comment/setup header structural validation and granule bounds.
LocalStatus ogg_validate_vorbis(const OggStream& stream, OggVorbisInfo* out);

// Vorbis backend (single private stb_vorbis.h include in vorbis_backend.cpp; stubbed off Windows).
struct VorbisHandle;
VorbisHandle* vorbis_open_memory(const uint8_t* data, size_t len, int* out_rate, int* out_channels,
                                 int64_t* out_len, bool* io_fault);
void vorbis_close(VorbisHandle* h);
bool vorbis_seek(VorbisHandle* h, int64_t sample, bool* io_fault);
// Returns frames read interleaved into `interleaved` (channels samples per frame), or -1 on decode/IO fault.
int vorbis_read_s16(VorbisHandle* h, int16_t* interleaved, int frames, int channels, bool* io_fault);

}  // namespace xc
