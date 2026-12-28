// Bounded in-tree ISO-BMFF (MP4) reader for one AAC audio track over ByteStore.
// Progressive (moov/mdat, co64, elst, iTunSMPB) and fragmented (mvex/trex/sidx/moof/traf/tfhd/tfdt/trun).
// No external data references, no encryption, no playlist assembly, no external segment fetches.
#pragma once

#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace xc {

class ByteStore;

enum class ReadResult { Ready, NeedBytes, End, Invalid, Unsupported };

struct Need {
    int64_t from = 0;
    int64_t to = 0;  // half-open [from, to)
    bool valid() const { return to > from; }
};

struct AccessUnit {
    int64_t offset = 0;    // absolute file offset of the raw AU bytes
    int64_t dts = 0;       // decode timestamp in media timescale ticks
    int64_t duration = 0;  // duration in media timescale ticks
    uint32_t size = 0;     // AU size in bytes
};

struct Mp4Info {
    int sample_rate = 0;
    int channels = 0;
    int object_type = 0;  // 2 = AAC-LC (only supported type in 3a)
    uint32_t timescale = 0;
    int64_t trim_start_ticks = 0;        // first presented media tick (elst media_time / iTunSMPB delay)
    int64_t presentation_end_ticks = 0;  // end of presented media on the media timeline
    int64_t total_duration_ticks = 0;    // total media decode duration (0 until known for fragmented w/o mehd)
    int64_t lead_silence_frames48 = 0;   // leading empty edit delay on the 48 kHz output timeline
    int64_t presentation_frames48 = 0;   // media presentation frames at 48 kHz (excluding lead silence)
    bool fragmented = false;
    bool have_sidx = false;
    uint8_t asc[256] = {};
    uint32_t asc_len = 0;
};

class Mp4Index {
public:
    Mp4Index();
    ~Mp4Index();
    Mp4Index(const Mp4Index&) = delete;
    Mp4Index& operator=(const Mp4Index&) = delete;

    // Sniffs the first bytes. Returns 1 for ISO-BMFF, 0 when not ISO-BMFF/invalid, -1 when more bytes
    // are needed (fills Need). Never consumes a partial EBML magic.
    static int sniff(const ByteStore& store, Need& need);

    // Parses the header (progressive: whole sample map; fragmented: moov + optional flat sidx).
    ReadResult parse(const ByteStore& store, Need& need);

    // Locates the access unit covering presentation frame `frame48` (48 kHz output frames from the first
    // presented media sample). Sets the sequential cursor to that AU (so next() returns the following one).
    ReadResult locate(const ByteStore& store, int64_t frame48, AccessUnit& au, Need& need);

    // Returns the access unit after the one returned by locate()/the previous next().
    ReadResult next(const ByteStore& store, AccessUnit& au, Need& need);

    // Rewinds/sets the sequential cursor so the next next() returns the AU at frame48.
    ReadResult seek_cursor(const ByteStore& store, int64_t frame48, Need& need);

    // Parses every remaining fragment header (skipping mdat payloads) so the full sample map is validated.
    ReadResult validate_all(const ByteStore& store, Need& need);

    // Finds the first AU in the presentation frame window [from_frame48, to_frame48] whose bytes are not
    // present in the store. On Ready with *miss_from < 0 the whole window is present. May return NeedBytes
    // when fragmented metadata (moof/mdat headers) still has to be fetched; it does not move the next()
    // cursor.
    ReadResult first_missing(const ByteStore& store, int64_t from_frame48, int64_t to_frame48,
                             int64_t* miss_from, int64_t* miss_to, Need& need);

    // Conservative compressed byte span covering the AU window; false when unavailable (no eviction).
    bool au_byte_span(const ByteStore& store, int64_t from_frame48, int64_t to_frame48, int64_t* start_byte,
                      int64_t* end_byte);

    bool ready() const;
    const Mp4Info& info() const;
    const std::string& last_error() const;
    int64_t media_frames48() const;  // exact presented media frames (excluding lead silence)
    int64_t total_frames48() const;  // lead silence + presented media
    int64_t au_count() const;        // progressive count, or known count for fragmented (-1 if unknown)
    bool eof() const;

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

// Rational helper: ticks * 48000 / timescale rounded to nearest, checked.
bool mp4_ticks_to_frames48(int64_t ticks, uint32_t timescale, int64_t* out);

}  // namespace xc
