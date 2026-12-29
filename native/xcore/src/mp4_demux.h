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

// Yield is a CPU-only continuation result: it requests no bytes and the caller should call the same
// operation again to resume from the parser's saved progress. Existing callers that only understand
// NeedBytes may treat it as a deferral (never as invalid media); integration schedulers retry it.
enum class ReadResult { Ready, NeedBytes, End, Invalid, Unsupported, Yield };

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

    // Locates the AU covering an absolute media decode-time tick (no presentation trim is added); used by the
    // track decoder to retain pre-trim/presentation-overlap history before the first presented sample.
    ReadResult locate_media_tick(const ByteStore& store, int64_t media_tick, AccessUnit& au, Need& need);

    // Parses every remaining fragment header (skipping mdat payloads) and proves the full sample/fragment map
    // and continuous timeline before cached success. Resumable across sparse fills.
    ReadResult validate_all(const ByteStore& store, Need& need);

    // Finds the first missing AU byte range in the presentation frame window [from_frame48, to_frame48] whose
    // bytes are not present in the store. On Ready with *miss_from < 0 the whole window is present. *miss_to
    // extends over eligible contiguous missing AUs (capped). May return NeedBytes for fragmented metadata; it
    // does not move the next() cursor.
    ReadResult first_missing(const ByteStore& store, int64_t from_frame48, int64_t to_frame48,
                             int64_t* miss_from, int64_t* miss_to, Need& need);

    // Conservative compressed byte span covering the AU window from already parsed metadata only; never
    // mutates the index or fails it. False when the span is not currently known.
    bool au_byte_span(const ByteStore& store, int64_t from_frame48, int64_t to_frame48, int64_t* start_byte,
                      int64_t* end_byte);

    bool ready() const;
    const Mp4Info& info() const;
    const std::string& last_error() const;

    // True when the presentation length is proven (progressive sample table, or a valid edit/iTunSMPB trim);
    // false for fragmented files whose total/final edit consistency is only known once fragments are validated.
    bool presentation_length_exact() const;
    bool has_edit_trim() const;
    int64_t trim_origin_ticks() const;
    // Exact source-frame presentation origin when proven by iTunSMPB sample counts, or -1.
    int64_t trim_origin_source_frames() const;
    // Candidate presented media frames at 48 kHz from a deferred fragmented iTunSMPB tag, or -1.
    int64_t deferred_itun_frames48() const;
    // Ordinal (0-based AU index on the LC 1024-sample grid from media tick 0) of the last returned AU,
    // or -1 when unknown.
    int64_t last_au_ordinal() const;
    // Absolute source frame position of the last returned AU on the stable LC grid, or -1 when unknown.
    int64_t last_au_source_pos() const;
    // Current in-progress box/AU byte extent that must stay resident until parsed/consumed.
    bool active_pin(int64_t* from, int64_t* to) const;
    // Reconciles a deferred fragmented iTunSMPB candidate against the proven end after a sequential EOF
    // decode. Returns Invalid when delay+original+padding disagrees with the media length.
    ReadResult reconcile_fragmented_eof(int64_t total_end_ticks, int64_t* out_frames48, int64_t* out_end_ticks);
    bool has_deferred_itun_trim() const;
    int64_t fragmented_total_end_ticks() const;
    int64_t media_frames48() const;  // exact presented media frames (excluding lead silence)
    int64_t total_frames48() const;  // lead silence + presented media
    int64_t au_count() const;        // progressive count, or known count for fragmented (-1 if unknown)
    // True once fragment discovery/validation (or sequential next) has reached the physical end.
    bool eof() const;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    // Current charged retained-index bytes, including live pending fragment allocations.
    int64_t retained_index_bytes_for_test() const;
#endif

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

// Rational helpers: ticks * 48000 / timescale rounded to nearest, checked; and inverse floor.
bool mp4_ticks_to_frames48(int64_t ticks, uint32_t timescale, int64_t* out);
bool mp4_frames48_to_ticks(int64_t frames, uint32_t timescale, int64_t* out);

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
// Test-only: lower the retained index budget to exercise LRU eviction without multi-hundred-thousand-AU
// fixtures. Never compiled into the JNI shared library.
void mp4_test_set_index_budget(int64_t bytes);
// Test-only: override the per-call CPU work ceiling (0 restores the production ceiling of 4,000,000).
// Values below 1,500,000 are clamped; bounded fragment phases/eviction yield with ReadResult::Yield and
// resume from saved state without requesting bytes.
void mp4_test_set_work_ceiling(uint64_t ops);
// Test-only counters for parser work/box/allocation bounds. Never compiled into the JNI shared library.
// reset_counters clears the work/box/reserve counters (not the index-budget/work-ceiling overrides).
uint64_t mp4_test_reset_counters();
uint64_t mp4_test_last_work_ops();       // work ops consumed by the most recent public parser call
uint64_t mp4_test_total_work_ops();      // cumulative work ops across public calls since reset
uint64_t mp4_test_peak_call_work_ops();  // maximum per-call work ops observed since reset
uint64_t mp4_test_work_yield_count();    // number of ReadResult::Yield continuations since reset
int64_t mp4_test_box_count();
int64_t mp4_test_last_trun_reserve_bytes();
uint64_t mp4_test_default_work_ceiling();
#endif

}  // namespace xc
