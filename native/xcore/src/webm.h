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
constexpr uint32_t kCRC32 = 0xBF;
constexpr uint32_t kVoid = 0xEC;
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
    // Raw CueTime units retained until the final Info.TimecodeScale is known (H10/M8).
    uint64_t cue_time_units = 0;
    bool cue_has_time = false;
    // Authoritative per-cluster presentation metadata (computed by parse_cluster): audible packets are
    // those whose retained interval extends past sample zero after pre-skip clipping.
    bool pres_has_audible = false;
    int64_t pres_first_audible_start = 0;
    int64_t pres_trim_shift = 0;
    std::vector<OpusPacket> packets;
};

inline int64_t webm_packet_keep_frames(const OpusPacket& pk) {
    return pk.frames > pk.trim_end ? static_cast<int64_t>(pk.frames) - pk.trim_end : 0;
}
inline bool webm_packet_audible(const OpusPacket& pk) {
    const int64_t keep = webm_packet_keep_frames(pk);
    return keep > 0 && pk.start + keep > 0;
}
inline int64_t webm_packet_presentation_trim_shift(const OpusPacket& pk) {
    if (!webm_packet_audible(pk)) return 0;
    return (pk.trim_end > 0 && pk.trim_end <= 48) ? pk.trim_end : 0;
}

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
    bool cues_physical_validated = false;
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

// H10/H11 shared bounded cue limits (probe and playback use the same aggregate budgets).
constexpr size_t kWebmMaxCueEntries = 32768;
constexpr size_t kWebmMaxCueDirectChildren = kWebmMaxCueEntries;
constexpr int64_t kWebmMaxCueMetadataBytes = 1ll << 20;
constexpr int64_t kWebmMaxCuesBytes = 4ll << 20;

// Shared cue-metadata charging calculation for playback and strict probe (actual encoded header length).
inline bool webm_cue_element_bytes(int header_len, uint64_t payload_size, int64_t* out) {
    if (!out || header_len <= 0 || payload_size > static_cast<uint64_t>(INT64_MAX - header_len)) return false;
    *out = static_cast<int64_t>(header_len) + static_cast<int64_t>(payload_size);
    return true;
}

// H10/H11/M2: playback and probe share one limit over all direct Cues children (CuePoint plus skipped
// siblings such as Void/CRC) so mixed Cues bodies have identical acceptance.
inline bool webm_cue_direct_child_charge(size_t* count) {
    if (!count || *count >= kWebmMaxCueDirectChildren) return false;
    ++*count;
    return true;
}

// RFC 9559 section 5.1.3.5.7: positive DiscardPadding trims the complete Block. Distribute the rounded
// duration backwards from the final laced packet so every packet carries its own trim_end and a fully
// trimmed trailing packet does not advance the presented endpoint.
inline bool webm_distribute_discard_padding(OpusPacket* packets, size_t count, int64_t discard_ns) {
    if (!packets || count == 0) return false;
    if (discard_ns <= 0) return true;
    const long double tf = static_cast<long double>(discard_ns) * 48000.0L / 1.0e9L;
    if (!std::isfinite(static_cast<double>(tf)) || tf < 0.0L || tf > 1.0e12L) return false;
    int64_t trim = static_cast<int64_t>(std::llround(tf));
    if (trim < 0) return false;
    for (size_t i = count; i > 0 && trim > 0; --i) {
        OpusPacket& pk = packets[i - 1];
        const int64_t avail = pk.frames > 0 ? static_cast<int64_t>(pk.frames) : 0;
        const int64_t take = trim < avail ? trim : avail;
        pk.trim_end = static_cast<int32_t>(take);
        trim -= take;
    }
    return true;
}

// M9 shared bounded laced-cluster/packet limits (strict probe and playback agree).
constexpr size_t kWebmMaxClusterPackets = 4096;
constexpr int64_t kWebmMaxPacketMetaBytes = 512ll * 1024;
constexpr size_t kWebmMaxLacedFrameBytes = 1u << 20;
constexpr int64_t kWebmMaxLacedPayloadBytes = 16ll << 20;

// Strict timeline conversion shared by probe and playback: false when scale/units are out of range.
bool webm_units_to_ms(uint64_t units, uint64_t scale, int64_t* out_ms);

// Shared bounded structural cluster discovery used by both strict probing and playback.
struct WebmClusterGeometry {
    int64_t offset = 0;
    int64_t end = 0;         // exclusive end (next physical Cluster or segment_end for unknown size)
    int64_t time_units = 0;  // Timecode units (0 when absent, matching the shared reader default)
    bool have_time = false;
    bool unknown_size = false;
};
enum class WebmScanResult { Ok, NeedBytes, Invalid };

class WebmScanIo {
public:
    virtual ~WebmScanIo() = default;
    virtual int64_t size() const = 0;
    // 1 = ok (sets *eh and *end_off for known size, -1 for unknown), 0 = NeedBytes, -1 = invalid/error.
    virtual int header(int64_t pos, ebml::Header* eh, int64_t* end_off) = 0;
    // 1 = ok, 0 = NeedBytes, -1 = invalid/error.
    virtual int read(int64_t pos, uint8_t* dst, size_t n) = 0;
};

// Finds the next physical Cluster at or after `from` before `limit`, skipping structurally valid
// top-level metadata elements. Unknown-size non-Cluster elements are rejected.
WebmScanResult webm_find_next_cluster(WebmScanIo& io, int64_t from, int64_t limit, int* guard, int max_guard,
                                      int64_t* found);
// Reads a Cluster's exclusive end (structurally walking children for unknown-size clusters to the next
// physical Cluster or segment end) and its Timecode child when present.
WebmScanResult webm_cluster_geometry(WebmScanIo& io, int64_t cluster_off, int64_t limit, int* guard, int max_guard,
                                     WebmClusterGeometry* out);
// ByteStore-backed wrappers for playback. On NeedBytes, need_from/need_to identify the missing span.
WebmScanResult webm_store_find_next_cluster(const ByteStore& store, int64_t from, int64_t limit, int64_t* found,
                                            int64_t* need_from, int64_t* need_to);
WebmScanResult webm_store_cluster_geometry(const ByteStore& store, int64_t cluster_off, int64_t limit,
                                           WebmClusterGeometry* out, int64_t* need_from, int64_t* need_to);

// H10: validates cue-indexed clusters against the physical cluster chain and Timecodes using the final
// TimecodeScale. Resumable across sparse fills (Incomplete records state + missing range); Valid sets
// h->cues_physical_validated and cluster ends.
enum class WebmCueValidation { Valid, Incomplete, Invalid };
struct WebmCueValidationState {
    bool started = false;
    int64_t pos = 0;
    size_t idx = 0;
};
WebmCueValidation webm_store_validate_cues(const ByteStore& store, WebmHeader* h, WebmCueValidationState* state,
                                           int64_t* need_from = nullptr, int64_t* need_to = nullptr);

// Parses the header from the store. On NeedBytes, *need_from/*need_to tell which bytes are missing.
ParseResult parse_header(const ByteStore& store, WebmHeader* h, int64_t* need_from, int64_t* need_to,
                         std::string* error);

// Parses the cluster at `c.offset` once all its bytes are in `buf` (buf[0] = first byte of the Cluster element).
bool parse_cluster(const uint8_t* buf, size_t n, const WebmHeader& h, Cluster* c);

// Reads only the cluster element header to learn its end. Returns false if bytes are missing.
bool cluster_end_from_store(const ByteStore& store, const WebmHeader& h, Cluster* c);

}  // namespace xc
