// Minimal WebM (Matroska) reader for one Opus audio track: header (Info, Tracks, Cues) and clusters.
#pragma once

#include <cmath>
#include <cstdint>
#include <string>
#include <vector>

namespace xc {

class ByteStore;

/**
 * The start sample of a WebM block whose timecode is `ticks`.
 *
 * YouTube's block timecodes already have CodecDelay removed; Opus frames sit on the 20 ms grid that starts at
 * -pre_skip. Snapping to that grid (instead of `round(T * 48) - pre_skip`) is what makes a decode from a mid-file
 * cluster line up exactly with a sequential decode — the old formula drifted by up to half a frame (lead, 30.11.2026).
 */
inline int64_t sample_start(int64_t ticks, long double samples_per_tick, int pre_skip, int64_t frame = 960) {
    if (frame <= 0) frame = 960;
    if (!(samples_per_tick > 0.0L) || !std::isfinite(static_cast<double>(samples_per_tick))) return -pre_skip;
    const long double s = static_cast<long double>(ticks) * samples_per_tick;
    if (!std::isfinite(static_cast<double>(s))) return -pre_skip;
    // floor, not round: a block timecode that lands mid-frame belongs to the frame that is already playing
    // (the tail of its frame), and floor also keeps T=0 at -pre_skip for pre_skip >= 480 (lead/Neon, 30.11.2026).
    const long double q = std::floor((s + pre_skip) / frame);
    if (!std::isfinite(static_cast<double>(q))) return -pre_skip;
    // M8: range-gate before the integer cast/multiply so malformed timestamps cannot invoke float-to-int UB.
    const long double lim = static_cast<long double>((INT64_MAX - 65536) / frame);
    if (q > lim || q < -lim) return -pre_skip;
    return static_cast<int64_t>(q) * frame - pre_skip;
}

namespace ebml {
constexpr uint32_t kEBML = 0x1A45DFA3;
constexpr uint32_t kSegment = 0x18538067;
constexpr uint32_t kSeekHead = 0x114D9B74;
constexpr uint32_t kSeek = 0x4DBB;
constexpr uint32_t kSeekID = 0x53AB;
constexpr uint32_t kSeekPosition = 0x53AC;
constexpr uint32_t kInfo = 0x1549A966;
constexpr uint32_t kTimecodeScale = 0x2AD7B1;
constexpr uint32_t kDuration = 0x4489;
constexpr uint32_t kTracks = 0x1654AE6B;
constexpr uint32_t kTrackEntry = 0xAE;
constexpr uint32_t kTrackNumber = 0xD7;
constexpr uint32_t kTrackType = 0x83;
constexpr uint32_t kCodecID = 0x86;
constexpr uint32_t kCodecPrivate = 0x63A2;
constexpr uint32_t kCodecDelay = 0x56AA;
constexpr uint32_t kAudio = 0xE1;
constexpr uint32_t kSamplingFrequency = 0xB5;
constexpr uint32_t kChannels = 0x9F;
constexpr uint32_t kCues = 0x1C53BB6B;
constexpr uint32_t kCuePoint = 0xBB;
constexpr uint32_t kCueTime = 0xB3;
constexpr uint32_t kCueTrackPositions = 0xB7;
constexpr uint32_t kCueClusterPosition = 0xF1;
constexpr uint32_t kCluster = 0x1F43B675;
constexpr uint32_t kTimecode = 0xE7;
constexpr uint32_t kSimpleBlock = 0xA3;
constexpr uint32_t kBlockGroup = 0xA0;
constexpr uint32_t kBlock = 0xA1;
constexpr uint32_t kDiscardPadding = 0x75A2;
constexpr uint64_t kUnknownSize = ~0ull;

// Element header: id, payload size (kUnknownSize if unknown) and header length.
struct Header {
    uint32_t id = 0;
    uint64_t size = 0;
    int len = 0;
};

// Reads an element header from buf[0..n). Returns false if the bytes are incomplete or invalid.
bool read_header(const uint8_t* buf, size_t n, Header* out, bool* invalid);
uint64_t read_uint(const uint8_t* p, size_t n);
int64_t read_sint(const uint8_t* p, size_t n);
double read_float(const uint8_t* p, size_t n);
}  // namespace ebml

struct OpusPacket {
    int64_t offset = 0;       // absolute file offset of the packet bytes
    uint32_t size = 0;
    int64_t start = 0;        // first output sample on the track timeline (may be < 0 before pre-skip)
    int32_t frames = 0;       // decoded frames at 48 kHz
    int32_t trim_end = 0;     // frames to drop at the end (DiscardPadding)
};

struct Cluster {
    int64_t offset = 0;       // absolute file offset of the Cluster element
    int64_t end = 0;          // absolute end (0 = not known yet)
    int64_t time_ms = -1;     // from Cues or the Timecode element
    bool parsed = false;
    std::vector<OpusPacket> packets;
};

struct WebmHeader {
    int64_t segment_data = 0;     // absolute offset of Segment payload (base for Cues/SeekHead positions)
    int64_t segment_end = 0;
    uint64_t timecode_scale = 1000000;
    double duration_units = 0;    // Info.Duration in TimecodeScale units (0 = absent)
    uint64_t track_number = 0;
    int channels = 0;
    int pre_skip = 0;
    int64_t codec_delay_ns = 0;
    int64_t first_cluster = 0;    // absolute offset of the first Cluster
    int64_t cues_pos = -1;        // absolute offset of Cues from the SeekHead (if any)
    bool have_info = false;
    bool have_tracks = false;
    bool have_cues = false;
    std::vector<Cluster> clusters;  // sorted by offset

    static constexpr int64_t kMaxTimelineMs = 24ll * 3600 * 1000;
    int64_t ms_from_units(int64_t units) const {
        if (units < 0 || timecode_scale == 0) return 0;
        const long double ms = (static_cast<long double>(units) * timecode_scale) / 1000000.0L;
        if (!std::isfinite(static_cast<double>(ms)) || ms < 0.0L) return 0;
        if (ms > static_cast<long double>(kMaxTimelineMs)) return kMaxTimelineMs;
        return static_cast<int64_t>(ms);
    }
    int64_t duration_ms() const {
        if (!std::isfinite(duration_units) || duration_units <= 0.0 || timecode_scale == 0) return 0;
        const double ms = duration_units * static_cast<double>(timecode_scale) / 1.0e6;
        if (!std::isfinite(ms) || ms <= 0.0) return 0;
        if (ms > static_cast<double>(kMaxTimelineMs)) return kMaxTimelineMs;
        return static_cast<int64_t>(ms);
    }
};

enum class ParseResult { Done, NeedBytes, Error };

// Parses the header from the store. On NeedBytes, *need_from/*need_to tell which bytes are missing.
ParseResult parse_header(const ByteStore& store, WebmHeader* h, int64_t* need_from, int64_t* need_to,
                         std::string* error);

// Parses the cluster at `c.offset` once all its bytes are in `buf` (buf[0] = first byte of the Cluster element).
bool parse_cluster(const uint8_t* buf, size_t n, const WebmHeader& h, Cluster* c);

// Reads only the cluster element header to learn its end. Returns false if bytes are missing.
bool cluster_end_from_store(const ByteStore& store, const WebmHeader& h, Cluster* c);

}  // namespace xc
