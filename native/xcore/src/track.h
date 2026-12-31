// One stream: compressed bytes (ByteStore), WebM index, Opus decoder and decoded PCM (original + instrumental).
#pragma once

#include <atomic>
#include <cstdint>
#include <functional>
#include <memory>
#include <mutex>
#include <string>
#include <vector>

#include "bytestore.h"
#include "mp4_demux.h"
#include "pcmstore.h"
#include "webm.h"
#include "xcore.h"

struct OpusDecoder;

namespace xc {

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
void track_test_reset_peak();
int64_t track_test_peak_resident();
#endif

class DecoderContext;
struct LocalTrackState;

// State shared by an engine and its tracks (tracks may outlive the engine through API handles).
struct Shared {
    Retirer retirer;
    std::atomic<uint64_t> gen{0};          // audio callback generation
    std::atomic<bool> callback_idle{true}; // no audio callback can be running
    std::atomic<bool> cancel{false};       // engine shutdown / teardown cancellation for local reads

    // Wakes the decoder thread (no-op once the engine is gone).
    void wake() {
        std::lock_guard<std::mutex> lk(wake_mu);
        if (wake_fn) wake_fn();
    }
    void set_wake(std::function<void()> fn) {
        std::lock_guard<std::mutex> lk(wake_mu);
        wake_fn = std::move(fn);
    }

private:
    std::mutex wake_mu;
    std::function<void()> wake_fn;
};

enum TrackRole : int { kRoleNone = 0, kRoleCurrent = 1, kRoleNext = 2 };

class LocalReader;

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
// Deterministic test hook invoked after an operation-state CAS commit and before the writer returns, so the
// concurrent-writer/cancellation regression can deliberately reorder two writers.
void track_op_commit_test_arm(bool on);
bool track_op_commit_test_wait_entered(int timeout_ms);
void track_op_commit_test_release();
void track_op_commit_test_reach();
// Arm a one-shot invalidation after the Nth AAC access unit is consumed and before its PCM publication,
// exercising the stale-publication continuation reset path (Windows MF regression).
void track_test_invalidate_after_decoded_aus(int count);
// Stale-publication / continuation-reset observability for the injected AAC generation-change regression.
void track_test_reset_aac_observability();
int track_test_stale_pcm_rejects();
int track_test_stale_aac_resets();
// Deterministic pause points in the callback command path: after token publication and before control-sequence
// revalidation, and inside a control mutation after sequence publication and before token mutation.
void track_cb_commit_test_arm(bool on);
bool track_cb_commit_test_wait_entered(int timeout_ms);
void track_cb_commit_test_release();
void track_cb_commit_test_reach();
void track_ctrl_publish_test_arm(bool on);
bool track_ctrl_publish_test_wait_entered(int timeout_ms);
void track_ctrl_publish_test_release();
void track_ctrl_publish_test_reach();
// Deterministic pause in a callback command after its ownership check and before loading the candidate token.
void track_cb_precommit_test_arm(bool on);
bool track_cb_precommit_test_wait_entered(int timeout_ms);
void track_cb_precommit_test_release();
void track_cb_precommit_test_reach();
// Test-only decoder-worker marker/counter proving final Track destruction never runs on a decoder worker.
void track_test_set_decoder_thread(bool on);
void track_test_reset_decoder_destroy_count();
int track_test_decoder_destroy_count();
#endif

// Result of a callback-side operation-state mutation. Retry means the bounded atomic sequence could not
// commit because of concurrent writer contention and the command will be retried on a later callback pass.
enum class TrackOpResult : int { Applied = 0, Skipped = 1, Retry = 2 };

// Coherent dispatch snapshot: generation + role + requested position from one atomic token, plus the
// requested decode window.
struct DecodeSnapshot {
    uint64_t gen = 0;
    int role = kRoleNone;
    int64_t playhead = 0;
    int64_t from = 0;
    int64_t to = 0;
};

class Track {
public:
    static constexpr int64_t kSampleRate = 48000;
    static constexpr int64_t kPreroll = 3840;  // 80 ms of decoder pre-roll after a reset (RFC 7845)

    Track(int64_t id, std::shared_ptr<Shared> sh, int64_t content_length, int64_t index_end,
          bool allow_mp4 = false);
    // Local cached private-file track (Windows local decoders): opens/validates/indexes on a separate
    // cancellable preparation worker; header readiness and typed errors are published through info().
    Track(int64_t id, std::shared_ptr<Shared> sh, const std::wstring& local_path, int64_t expected_bytes,
          int expected_kind);
    ~Track();
    Track(const Track&) = delete;
    Track& operator=(const Track&) = delete;

    const int64_t id;
    // True once an ISO-BMFF/AAC track header has been accepted (engine-created tracks only).
    bool is_mp4() const { return kind_.load(std::memory_order_acquire) == kKindMp4; }
    bool is_local() const { return kind_.load(std::memory_order_acquire) == kKindLocal; }
    bool is_adts_local() const { return is_local() && local_is_adts_.load(std::memory_order_acquire); }
    bool needs_aac_context() const { return is_mp4() || is_adts_local(); }
    bool belongs_to(const std::shared_ptr<Shared>& sh) const { return sh_.get() == sh.get(); }
    // Seek/assignment generation, role, pending-request bit and requested position share one 64-bit atomic
    // token: snapshots never mix fields and writers never take a lock. Publication/eviction validate and
    // reserve the same token.
    uint64_t op_generation() const;
    uint64_t op_token() const;
    int op_role() const;
    int64_t op_position() const;
    bool op_pending() const;
    uint64_t ctrl_owner_seq() const { return ctrl_seq_.load(std::memory_order_acquire); }
    uint64_t assignment_epoch() const { return assign_epoch_.load(std::memory_order_acquire); }
    uint64_t pending_seek_seq() const { return seek_seq_.load(std::memory_order_acquire); }
    DecodeSnapshot op_snapshot() const;
    // Direct lock-free mutators retained for host/tests (no command ordering identity).
    void bump_op_generation();
    void set_role_and_bump(int new_role);
    void set_role_position_and_bump(int new_role, int64_t position);
    // ---- control-side ordered mutations (Engine mu_ held, seq strictly increasing) ----
    // Cancellation-only generation invalidation never advances ctrl_seq_ (it cancels in-flight worker
    // snapshots without superseding a queued semantic command).
    void ctrl_bump_op_generation();
    // Semantic control mutations publish the command seq first and return the exact token they published so
    // callback commands can validate ownership against their expected token.
    uint64_t ctrl_clear_role(int expected_role, uint64_t seq);
    uint64_t ctrl_set_role_position_and_bump(int new_role, int64_t position, uint64_t seq);
    uint64_t ctrl_request_seek_current(int64_t position, uint64_t seq, bool* published);
    uint64_t ctrl_request_seek(int64_t position, uint64_t seq);
    // ---- callback-side command application (lock-free, bounded CAS; never blocks) ----
    TrackOpResult cb_clear_role(int expected_role, int new_role, uint64_t cmd_seq) noexcept;
    TrackOpResult cb_set_role_position(int new_role, int64_t position, uint64_t cmd_seq,
                                       uint64_t expected_token) noexcept;
    TrackOpResult cb_assign_current(uint64_t cmd_seq, uint64_t expected_token, int64_t fallback,
                                    int64_t* cursor_out) noexcept;
    TrackOpResult cb_apply_seek(uint64_t cmd_seq, uint64_t expected_token, int64_t target,
                                int64_t* cursor_out) noexcept;
    TrackOpResult cb_promote_current(bool inherit_seek, int64_t inherit_pos, uint64_t inherit_seq,
                                     int64_t* cursor_out) noexcept;
    TrackOpResult cb_detach_promoted(uint64_t expected_assign_epoch, int64_t* pending_pos_out,
                                     uint64_t* pending_seek_out) noexcept;
    TrackOpResult cb_restore_promoted(uint64_t detached_assign_epoch, int64_t old_pos, bool old_pending,
                                      uint64_t old_seek_seq) noexcept;
    // Callback progress publication: lock-free CAS succeeds only when no pending request exists and the
    // track's generation still matches the generation captured when this render began.
    bool update_render_progress(uint64_t expected_gen, int64_t cursor) noexcept;
    bool op_matches(const DecodeSnapshot& snap) const;
    bool op_reserve_snapshot(const DecodeSnapshot& snap) const;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    void test_bind_reader_work(LocalReader& reader, const DecodeSnapshot& snap) const;
#endif

    // ---- network / control side (any thread) ----
    int feed(int64_t offset, const uint8_t* data, size_t len);
    // Non-mutating preflight matching feed()'s argument/kind/extent/error ordering (JNI chunked feed).
    int feed_preflight(int64_t offset, size_t len);
    bool next_fetch(int32_t max_len, int64_t* from, int64_t* to);
    void set_fetch_limit_ms(int64_t ms) { fetch_limit_ms_.store(ms, std::memory_order_relaxed); }
    void info(xc_track_info* out);
    size_t read_bytes(int64_t offset, uint8_t* dst, size_t len) const;
    int cluster_at(int64_t sample, int64_t* offset, int64_t* cluster_sample, int64_t* cluster_end);
    int64_t init_size();
    int inst_write(uint32_t epoch, int64_t first, const int16_t* pcm, size_t frames, bool host = false);
    uint32_t inst_reset(bool host = false);
    int64_t inst_ready_until(int64_t from, bool host = false);
    size_t orig_read(int64_t first, int16_t* dst, size_t frames);

    // ---- decoder thread ----
    // Decodes up to max_packets toward having [from, to) ready. Returns true if it did any work.
    // The original WebM path uses the null-context default; AAC/MP4 requires the per-track context
    // owned by Engine::decoder_main (Track never stores a COM pointer).
    bool decode_some(int64_t from, int64_t to, int max_packets, DecoderContext* ctx = nullptr);
    // Decode exactly the supplied generation/role/window snapshot (no independent reload of generation/role).
    bool decode_some_snapshot(const DecodeSnapshot& snap, int max_packets, DecoderContext* ctx = nullptr);
    void evict(int64_t cursor);
    // Coherent role/generation snapshot validation + eviction commit (local stores use validation-gated mutation).
    bool evict_if_snapshot(int64_t cursor, const DecodeSnapshot& snap);

    // ---- Focus host: no engine and no audio callback ----
    // Decodes toward [from, to) on the calling thread; returns the first sample in [from, to) still missing
    // (clipped to the track end once known; `to` when the range is complete or starts at/after the end).
    int64_t host_decode(int64_t from, int64_t to, int max_packets);
    // Frees decoded PCM outside [keep_from, keep_to); with no audio callback the pages are freed at once.
    void evict_range(int64_t keep_from, int64_t keep_to);
    // Test hook: marks a byte range as missing, as eviction of a long stream does.
    void forget_bytes_for_test(int64_t a, int64_t b);
    bool has_error() const;
    // Nonallocating terminal error publication from any worker thread (used by local prepare/decode catches).
    void mark_worker_error(int code, const char* msg) noexcept;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    bool test_webm_scan_need_active() const;
    bool test_webm_pending_discovery_active() const;
#endif

    // ---- shared with the audio callback ----
    std::atomic<bool> ready{false};        // header parsed, stores initialized
    std::atomic<int64_t> end_samples{0};   // estimate until the last packet is decoded, then exact
    // Legacy requested-position mirror; production fetch/retention/progress paths read the packed token
    // position directly (op_position()) so a late callback mirror store can never mask a newer seek.
    std::atomic<int64_t> playhead{0};
    PcmStore orig;
    PcmStore inst;
    PcmStore host_inst;
    std::atomic<bool> host_inst_selected{false};

private:
    static constexpr int kKindUnknown = 0;
    static constexpr int kKindWebm = 1;
    static constexpr int kKindMp4 = 2;
    static constexpr int kKindLocal = 3;

    void try_header_locked();
    bool try_header_mp4_locked();
    bool next_fetch_mp4_locked(int32_t max_len, int64_t* from, int64_t* to);
    bool decode_some_mp4_locked(int64_t from, int64_t to, int max_packets, DecoderContext* ctx,
                                const DecodeSnapshot* snap);
    bool decode_some_locked_impl(int64_t from, int64_t to, int max_packets, DecoderContext* ctx,
                                 const DecodeSnapshot* snap);
    void local_prepare_main();
    bool decode_some_local_locked(const DecodeSnapshot& snap, int max_packets, DecoderContext* ctx);
    bool evict_pcm_if_snapshot(int64_t cursor, const DecodeSnapshot& snap);
    bool publish_local_pcm(int64_t start, const int16_t* pcm, int64_t frames, const DecodeSnapshot& snap,
                           bool* stale);
    void publish_aac_end_locked(int64_t exact);
    void invalidate_aac_continuation_locked();
    void mark_error_locked(int code, const char* msg);
    bool ensure_silence_locked(int64_t from, int64_t to, int64_t lead, bool* done, const DecodeSnapshot* snap);
    // Page-aware retention policy shared by feed, fetch, worker eviction and probe (R4/R5).
    bool fits_pages_locked(int64_t a, int64_t b) const;
    bool mp4_playhead_window_span_locked(int64_t cursor, int64_t* a, int64_t* b);
    void apply_feed_retention_locked(int64_t fed_a, int64_t fed_b);
    void apply_mp4_eviction_locked(int64_t cursor);
    void set_fetch_pin_locked(int64_t a, int64_t b);
    void set_dec_pin_locked(int64_t a, int64_t b);
    void clear_fetch_pin_locked();
    void clear_dec_pin_locked();
    void note_fetch_need_locked(const Need& n);
    void note_dec_need_locked(const Need& n);
    bool current_pins_locked(int64_t* a, int64_t* b) const;
    static constexpr size_t kNoCluster = static_cast<size_t>(-1);
    enum class WebmDiscoverResult { Resolved, NeedBytes, Error };
    enum class WebmEndResult { Proven, Missing, Invalid };
    size_t cluster_for_sample_locked(int64_t s) const;
    int64_t cluster_start_locked(size_t i) const;
    bool ensure_parsed_locked(size_t i);
    bool webm_try_parse_cluster_locked(size_t i);
    void webm_clear_scan_need_locked();
    void webm_schedule_cluster_fetch_locked(size_t index);
    bool webm_scan_need_owner_allowed_locked(int64_t owner, int64_t limit_end) const;
    bool webm_scan_need_serviceable_locked(int64_t owner, int64_t nf, int64_t nt) const;
    bool webm_prefix_offset_locked(size_t ci, size_t pi, bool include_target_lead, int64_t* offset,
                                   bool* audible_started, size_t* missing_cluster);
    WebmEndResult webm_compute_exact_end_locked(int64_t* exact, size_t* missing_cluster);
    WebmDiscoverResult webm_discover_successor_locked(size_t origin);
    void publish_webm_exact_end_locked();
    void apply_webm_eviction_locked(int64_t cursor);
    void validate_webm_cues_locked();
    void maybe_validate_webm_cues_locked(int64_t fed_a, int64_t fed_b);

    std::shared_ptr<Shared> sh_;
    ByteStore bytes_;
    const int64_t index_end_;
    const bool allow_mp4_;
    mutable std::mutex mu_;
    std::atomic<int> kind_{kKindUnknown};
    WebmHeader h_;
    bool webm_no_more_clusters_ = false;
    WebmCueValidationState webm_cue_val_state_;
    int64_t webm_cue_val_need_from_ = 0;
    int64_t webm_cue_val_need_to_ = 0;
    int64_t webm_scan_need_from_ = 0;
    int64_t webm_scan_need_to_ = 0;
    int64_t webm_scan_need_owner_ = -1;  // owning cluster start offset (< limit_end = in-window)
    size_t webm_pending_discovery_origin_ = kNoCluster;  // uncued successor discovery anchor
    Mp4Index mp4_;
    std::atomic<bool> header_done_{false};
    bool error_ = false;
    int error_code_ = 0;
    std::string error_msg_;
    int64_t need_from_ = 0;
    int64_t need_to_ = 0;
    bool exact_end_ = false;
    std::atomic<int64_t> fetch_limit_ms_{0};
    std::mutex inst_mu_;
    uint32_t inst_epoch_ = 1;
    uint32_t host_inst_epoch_ = 1;

    // MP4/AAC state (decoder thread, under mu_)
    int64_t fetch_need_from_ = 0;
    int64_t fetch_need_to_ = 0;
    bool fetch_pin_valid_ = false;
    int64_t fetch_pin_from_ = 0;
    int64_t fetch_pin_to_ = 0;
    int64_t dec_need_from_ = 0;
    int64_t dec_need_to_ = 0;
    bool dec_pin_valid_ = false;
    int64_t dec_pin_from_ = 0;
    int64_t dec_pin_to_ = 0;
    int64_t mp4_gap_need_ = -1;
    int mp4_gap_repeats_ = 0;
    bool header_retry_pending_ = false;  // CPU-only MP4 parse Yield: retry on next feed/next_fetch
    bool aac_dec_valid_ = false;
    bool aac_stream_done_ = false;
    bool aac_pending_au_ = false;
    bool aac_length_proven_ = false;
    bool aac_deferred_itun_ = false;       // fragmented deferred iTunSMPB candidate (validate full timeline at EOF)
    bool aac_eof_metadata_done_ = false;   // complete validate_all() succeeded before deferred trim commit
    int64_t aac_lead_frames_ = 0;
    int64_t aac_media_frames_ = 0;  // proven presented media frames at 48 kHz (when aac_length_proven_)
    uint64_t aac_ctx_instance_ = 0;
    AccessUnit aac_au_;
    int64_t aac_au_src_pos_ = -1;
    int64_t aac_next_out48_ = -1;   // next track-timeline frame after the last decoder output chunk
    int64_t aac_discard_below_ = 0; // preroll discard boundary on the track timeline
    bool aac_stale_reset_pending_ = false; // stale AAC publication requires a continuation reset
    std::vector<uint8_t> aac_au_bytes_;
    std::vector<int16_t> aac_pcm_chunk_;

    // decoder state (decoder thread, under mu_)
    OpusDecoder* dec_ = nullptr;
    bool dec_valid_ = false;
    bool dec_has_output_ = false;
    size_t dec_cluster_ = 0;
    size_t dec_packet_ = 0;
    int64_t dec_next_ = 0;
    int64_t discard_until_ = 0;
    bool webm_trim_pending_ = false;  // a DiscardPadding trim left an unpresented gap
    int64_t webm_trim_offset_ = 0;    // physical->presentation displacement for the current run
    bool webm_audible_started_ = false;  // first audible packet normalization applied
    bool webm_seq_active_ = false;    // decoder cursor belongs to the anchored sequential request
    int64_t webm_seq_need_ = 0;       // missing sample position that anchored the current run
    std::vector<uint8_t> pkt_;
    std::vector<int16_t> pcm_;

    // Local cached-file state (opaque; keeps Track header light and Engine layout unchanged).
    std::unique_ptr<LocalTrackState> local_;
    std::atomic<bool> local_is_adts_{false};
    std::atomic<bool> cancel_prepare_{false};
    // Packed operation token layout (single 64-bit atomic, lock-free reads everywhere):
    //   bits 0..31  requested/reported playhead (clamped to 32-bit timeline)
    //   bits 32..33 role (kRoleNone / kRoleCurrent / kRoleNext)
    //   bit  34     pending control assignment/seek awaiting callback command application
    //   bit  35     reservation toggle bit (every gen/role mutation toggles it)
    //   bits 36..63 generation (28-bit, incremented on every operation-state mutation)
    static constexpr int kOpRoleBits = 2;
    static constexpr uint64_t kOpRoleMask = ((1ull << kOpRoleBits) - 1) << 32;
    static constexpr uint64_t kOpPosMask = (1ull << 32) - 1;
    static constexpr uint64_t kOpPendingBit = 1ull << 34;
    static constexpr uint64_t kOpToggleBit = 1ull << 35;
    static constexpr int kOpGenShift = 36;
    static constexpr uint64_t kOpGenMask = (1ull << (64 - kOpGenShift)) - 1;
    // LocalReader work snapshot compares role+generation only (position progress and reservation toggle do
    // not cancel in-flight decoding).
    static constexpr uint64_t kOpWorkMask = kOpRoleMask | (kOpGenMask << kOpGenShift);
    static constexpr int kCbCasAttempts = 256;
    static int64_t op_clamp_position(int64_t position);
    static uint64_t op_make_next(uint64_t cur, int role, int64_t position, bool pending);
    mutable std::atomic<uint64_t> op_state_{0};  // role None, pos 0, no pending, toggle 0, gen 0
    mutable std::atomic<uint64_t> ctrl_seq_{0};  // latest semantic control command identity on this track
    // Assignment/role transition identity (changes only on role/assignment commits, not seeks/cancellation/
    // progress/reservation) used to bind gapless promotion to the outgoing assignment captured before render.
    std::atomic<uint64_t> assign_epoch_{0};
    // Owner command sequence of a pending current-slot seek (0 = no pending seek; pending then is an assignment).
    std::atomic<uint64_t> seek_seq_{0};
};

}  // namespace xc
