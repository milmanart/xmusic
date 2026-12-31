#include "track.h"

#include <algorithm>
#include <chrono>
#include <climits>
#include <cmath>
#include <cstring>
#include <thread>
#include <atomic>

#include "opus.h"
#include "aac_mf_decoder.h"
#include "adts_index.h"
#include "local_decoder.h"

namespace xc {

struct LocalTrackState {
    std::wstring path;
    int64_t expected_bytes = 0;
    int64_t content_length = 0;
    int expected_kind = 0;
    std::unique_ptr<LocalReader> reader;
    std::thread prepare_thread;
    // Published metadata / rendering decoder (written by the preparation worker before ready release).
    int local_kind = 0;
    int rate = 0;
    int channels = 0;
    int64_t length48 = 0;
    std::unique_ptr<LocalDecoder> decoder;
    std::shared_ptr<AdtsIndex> adts_index;
    // Decoder-thread state is worker-owned and serialized only by decode_mu. info()/next_fetch() never take
    // decode_mu; they only take the short Track::mu_ snapshot lock, so seeks/long local reads cannot stall
    // control calls or current playback.
    std::mutex decode_mu;
    bool dec_valid = false;
    int64_t next_out48 = 0;
    std::vector<int16_t> pcm_chunk;
    bool ctx_bound = false;
    uint64_t ctx_instance = 0;
};

namespace {
constexpr int64_t kHeaderGuess = 64 * 1024;
constexpr int64_t kFetchBack = 4800;                 // fetch from the cluster 100 ms before the playhead
constexpr int64_t kKeepBehind = 30 * 48000;          // decoded original kept behind the playhead
constexpr int64_t kKeepAhead = 60 * 48000;           // ... and ahead (after backward seeks)
constexpr int64_t kInstBehind = 1 * 48000;           // instrumental: played audio is dropped
constexpr int64_t kInstAhead = 20 * 48000;
constexpr int64_t kMaxResidentBytes = 48ll << 20;    // long streams keep only a window of compressed bytes
constexpr int64_t kLongWindowBehind = 60 * 48000;
constexpr int64_t kLongWindowAhead = 300 * 48000;
constexpr int kMaxFrame = 5760;                      // 120 ms at 48 kHz
constexpr int64_t kMaxResourceBytes = 8ll << 30;     // MP4-enabled addressable stream resource cap
constexpr int64_t kMaxFrames24h = 24ll * 3600 * 48000;
constexpr int64_t kMaxAacAuPin = (1ll << 20) + ByteStore::kPage;  // max AU size plus partial-page slack

int64_t safe_mp4_resource_length(int64_t len) {
    // Must run before ByteStore construction: avoids length+page overflow and page-table allocation for an
    // oversized MP4-enabled resource.
    if (len <= 0 || len > kMaxResourceBytes) return 0;
    return len;
}

bool track_checked_add(int64_t a, int64_t b, int64_t* out) {
    if ((b > 0 && a > INT64_MAX - b) || (b < 0 && a < INT64_MIN - b)) return false;
    *out = a + b;
    return true;
}

int local_status_to_err(LocalStatus st) {
    switch (st) {
        case LocalStatus::Io:
            return XC_ERR_IO;
        case LocalStatus::Runtime:
        case LocalStatus::Cancelled:
            return XC_ERR_STATE;
        case LocalStatus::Unsupported:
            return XC_ERR_UNSUPPORTED;
        default:
            return XC_ERR_FORMAT;
    }
}

// Converts a source-frame count to media ticks (nearest) with checked quotient/remainder arithmetic.
bool track_src_to_ticks(int64_t src_frames, uint32_t timescale, int64_t rate, int64_t* out) {
    if (!out || timescale == 0 || rate <= 0 || src_frames < 0) return false;
    const int64_t q = src_frames / rate;
    const int64_t r = src_frames % rate;
    if (q > INT64_MAX / static_cast<int64_t>(timescale)) return false;
    const int64_t qv = q * static_cast<int64_t>(timescale);
    const int64_t rv = r * static_cast<int64_t>(timescale);
    int64_t add = rv / rate;
    if ((rv % rate) * 2 >= rate) ++add;
    if (qv > INT64_MAX - add) return false;
    *out = qv + add;
    return true;
}
struct SnapValidateCtx {
    const Track* track = nullptr;
    const DecodeSnapshot* snap = nullptr;
};

bool snap_validate_cb(void* p) {
    auto* c = static_cast<SnapValidateCtx*>(p);
    return c && c->track && c->snap && c->track->op_reserve_snapshot(*c->snap);
}
}  // namespace

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
namespace {
std::atomic<int64_t> g_track_test_peak_resident{0};
std::atomic<bool> g_track_op_commit_gate_armed{false};
std::atomic<bool> g_track_op_commit_gate_entered{false};
std::atomic<bool> g_track_op_commit_gate_release{true};
std::atomic<bool> g_track_cb_commit_gate_armed{false};
std::atomic<bool> g_track_cb_commit_gate_entered{false};
std::atomic<bool> g_track_cb_commit_gate_release{true};
std::atomic<bool> g_track_ctrl_publish_gate_armed{false};
std::atomic<bool> g_track_ctrl_publish_gate_entered{false};
std::atomic<bool> g_track_ctrl_publish_gate_release{true};
std::atomic<bool> g_track_cb_precommit_gate_armed{false};
std::atomic<bool> g_track_cb_precommit_gate_entered{false};
std::atomic<bool> g_track_cb_precommit_gate_release{true};
thread_local bool t_track_test_decoder_thread = false;
std::atomic<int> g_track_test_decoder_destroyed{0};
std::atomic<int> g_track_test_invalidate_au{0};
std::atomic<int> g_track_test_stale_pcm_rejects{0};
std::atomic<int> g_track_test_stale_aac_resets{0};
}  // namespace
void track_test_reset_peak() {
    g_track_test_peak_resident.store(0, std::memory_order_relaxed);
}
int64_t track_test_peak_resident() {
    return g_track_test_peak_resident.load(std::memory_order_relaxed);
}
void track_test_reset_aac_observability() {
    g_track_test_stale_pcm_rejects.store(0, std::memory_order_release);
    g_track_test_stale_aac_resets.store(0, std::memory_order_release);
}
int track_test_stale_pcm_rejects() { return g_track_test_stale_pcm_rejects.load(std::memory_order_acquire); }
int track_test_stale_aac_resets() { return g_track_test_stale_aac_resets.load(std::memory_order_acquire); }
void track_cb_commit_test_arm(bool on) {
    g_track_cb_commit_gate_entered.store(false, std::memory_order_relaxed);
    g_track_cb_commit_gate_release.store(!on, std::memory_order_release);
    g_track_cb_commit_gate_armed.store(on, std::memory_order_release);
}
bool track_cb_commit_test_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_track_cb_commit_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
void track_cb_commit_test_release() {
    g_track_cb_commit_gate_release.store(true, std::memory_order_release);
}
void track_cb_commit_test_reach() {
    if (!g_track_cb_commit_gate_armed.exchange(false, std::memory_order_acq_rel)) return;
    g_track_cb_commit_gate_entered.store(true, std::memory_order_release);
    while (!g_track_cb_commit_gate_release.load(std::memory_order_acquire)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    g_track_cb_commit_gate_entered.store(false, std::memory_order_release);
}
void track_ctrl_publish_test_arm(bool on) {
    g_track_ctrl_publish_gate_entered.store(false, std::memory_order_relaxed);
    g_track_ctrl_publish_gate_release.store(!on, std::memory_order_release);
    g_track_ctrl_publish_gate_armed.store(on, std::memory_order_release);
}
bool track_ctrl_publish_test_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_track_ctrl_publish_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
void track_ctrl_publish_test_release() {
    g_track_ctrl_publish_gate_release.store(true, std::memory_order_release);
}
void track_ctrl_publish_test_reach() {
    if (!g_track_ctrl_publish_gate_armed.exchange(false, std::memory_order_acq_rel)) return;
    g_track_ctrl_publish_gate_entered.store(true, std::memory_order_release);
    while (!g_track_ctrl_publish_gate_release.load(std::memory_order_acquire)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    g_track_ctrl_publish_gate_entered.store(false, std::memory_order_release);
}
void track_cb_precommit_test_arm(bool on) {
    g_track_cb_precommit_gate_entered.store(false, std::memory_order_relaxed);
    g_track_cb_precommit_gate_release.store(!on, std::memory_order_release);
    g_track_cb_precommit_gate_armed.store(on, std::memory_order_release);
}
bool track_cb_precommit_test_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_track_cb_precommit_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
void track_cb_precommit_test_release() {
    g_track_cb_precommit_gate_release.store(true, std::memory_order_release);
}
void track_cb_precommit_test_reach() {
    if (!g_track_cb_precommit_gate_armed.exchange(false, std::memory_order_acq_rel)) return;
    g_track_cb_precommit_gate_entered.store(true, std::memory_order_release);
    while (!g_track_cb_precommit_gate_release.load(std::memory_order_acquire)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    g_track_cb_precommit_gate_entered.store(false, std::memory_order_release);
}
void track_test_set_decoder_thread(bool on) { t_track_test_decoder_thread = on; }
void track_test_reset_decoder_destroy_count() {
    g_track_test_decoder_destroyed.store(0, std::memory_order_release);
}
int track_test_decoder_destroy_count() {
    return g_track_test_decoder_destroyed.load(std::memory_order_acquire);
}
void track_test_invalidate_after_decoded_aus(int count) {
    g_track_test_invalidate_au.store(count > 0 ? count : 0, std::memory_order_release);
}
void track_op_commit_test_arm(bool on) {
    g_track_op_commit_gate_entered.store(false, std::memory_order_relaxed);
    g_track_op_commit_gate_release.store(!on, std::memory_order_release);
    g_track_op_commit_gate_armed.store(on, std::memory_order_release);
}
bool track_op_commit_test_wait_entered(int timeout_ms) {
    const auto deadline = std::chrono::steady_clock::now() + std::chrono::milliseconds(timeout_ms);
    while (!g_track_op_commit_gate_entered.load(std::memory_order_acquire)) {
        if (std::chrono::steady_clock::now() >= deadline) return false;
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    return true;
}
void track_op_commit_test_release() {
    g_track_op_commit_gate_release.store(true, std::memory_order_release);
}
void track_op_commit_test_reach() {
    if (!g_track_op_commit_gate_armed.exchange(false, std::memory_order_acq_rel)) return;
    g_track_op_commit_gate_entered.store(true, std::memory_order_release);
    while (!g_track_op_commit_gate_release.load(std::memory_order_acquire)) {
        std::this_thread::sleep_for(std::chrono::milliseconds(1));
    }
    g_track_op_commit_gate_entered.store(false, std::memory_order_release);
}
#endif

uint64_t Track::op_generation() const {
    return (op_state_.load(std::memory_order_acquire) >> kOpGenShift) & kOpGenMask;
}

uint64_t Track::op_token() const { return op_state_.load(std::memory_order_acquire); }

int Track::op_role() const {
    return static_cast<int>((op_state_.load(std::memory_order_acquire) & kOpRoleMask) >> 32);
}

int64_t Track::op_position() const {
    return static_cast<int64_t>(op_state_.load(std::memory_order_acquire) & kOpPosMask);
}

bool Track::op_pending() const {
    return (op_state_.load(std::memory_order_acquire) & kOpPendingBit) != 0;
}

int64_t Track::op_clamp_position(int64_t position) {
    if (position < 0) return 0;
    if (position > static_cast<int64_t>(kOpPosMask)) return static_cast<int64_t>(kOpPosMask);
    return position;
}

uint64_t Track::op_make_next(uint64_t cur, int role, int64_t position, bool pending) {
    const uint64_t gen = (((cur >> kOpGenShift) & kOpGenMask) + 1) & kOpGenMask;
    const uint64_t toggle = (cur ^ kOpToggleBit) & kOpToggleBit;
    const uint64_t pos = static_cast<uint64_t>(op_clamp_position(position)) & kOpPosMask;
    return (gen << kOpGenShift) | toggle | (pending ? kOpPendingBit : 0ull) |
           ((static_cast<uint64_t>(role) & 3ull) << 32) | pos;
}

DecodeSnapshot Track::op_snapshot() const {
    const uint64_t st = op_state_.load(std::memory_order_acquire);
    DecodeSnapshot s;
    s.gen = (st >> kOpGenShift) & kOpGenMask;
    s.role = static_cast<int>((st & kOpRoleMask) >> 32);
    s.playhead = static_cast<int64_t>(st & kOpPosMask);
    return s;
}

bool Track::op_matches(const DecodeSnapshot& snap) const {
    const uint64_t st = op_state_.load(std::memory_order_acquire);
    return static_cast<int>((st & kOpRoleMask) >> 32) == snap.role &&
           ((st >> kOpGenShift) & kOpGenMask) == snap.gen;
}

// Direct lock-free mutators (host/test side, no ordered command identity).
void Track::bump_op_generation() {
    for (;;) {
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        const int role = static_cast<int>((cur & kOpRoleMask) >> 32);
        const int64_t pos = static_cast<int64_t>(cur & kOpPosMask);
        const bool pending = (cur & kOpPendingBit) != 0;
        const uint64_t next = op_make_next(cur, role, pos, pending);
        if (op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) break;
    }
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    track_op_commit_test_reach();
#endif
}

void Track::set_role_and_bump(int new_role) {
    for (;;) {
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        const int64_t pos = static_cast<int64_t>(cur & kOpPosMask);
        bool pending = (cur & kOpPendingBit) != 0;
        if (new_role == kRoleNone) pending = false;
        const uint64_t next = op_make_next(cur, new_role, pos, pending);
        if (op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) break;
    }
    seek_seq_.store(0, std::memory_order_release);
    assign_epoch_.fetch_add(1, std::memory_order_acq_rel);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    track_op_commit_test_reach();
#endif
}

void Track::set_role_position_and_bump(int new_role, int64_t position) {
    position = op_clamp_position(position);
    for (;;) {
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        const uint64_t next = op_make_next(cur, new_role, position, false);
        if (op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) break;
    }
    seek_seq_.store(0, std::memory_order_release);
    assign_epoch_.fetch_add(1, std::memory_order_acq_rel);
    playhead.store(position, std::memory_order_release);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    track_op_commit_test_reach();
#endif
}

uint64_t Track::ctrl_set_role_position_and_bump(int new_role, int64_t position, uint64_t seq) {
    ctrl_seq_.store(seq, std::memory_order_release);
    // A slot assignment supersedes any pending current-slot seek; assignment pending ownership is then
    // distinguished from seek pending ownership by seek_seq_ == 0.
    seek_seq_.store(0, std::memory_order_release);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    track_ctrl_publish_test_reach();
#endif
    position = op_clamp_position(position);
    const bool pending = (new_role == kRoleCurrent);
    uint64_t published = 0;
    for (;;) {
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        const uint64_t next = op_make_next(cur, new_role, position, pending);
        if (op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) {
            published = next;
            break;
        }
    }
    assign_epoch_.fetch_add(1, std::memory_order_acq_rel);
    playhead.store(position, std::memory_order_release);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    track_op_commit_test_reach();
#endif
    return published;
}

void Track::ctrl_bump_op_generation() {
    // Cancellation-only invalidation: advances the generation (invalidating every in-flight decode/validation
    // snapshot) without advancing ctrl_seq_, so it never supersedes a queued seek/assignment command.
    for (;;) {
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        const int role = static_cast<int>((cur & kOpRoleMask) >> 32);
        const int64_t pos = static_cast<int64_t>(cur & kOpPosMask);
        const bool pending = (cur & kOpPendingBit) != 0;
        const uint64_t next = op_make_next(cur, role, pos, pending);
        if (op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) break;
    }
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    track_op_commit_test_reach();
#endif
}

uint64_t Track::ctrl_clear_role(int expected_role, uint64_t seq) {
    ctrl_seq_.store(seq, std::memory_order_release);
    seek_seq_.store(0, std::memory_order_release);
    uint64_t published = 0;
    bool mutated = false;
    for (;;) {
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        const int role = static_cast<int>((cur & kOpRoleMask) >> 32);
        const int64_t pos = static_cast<int64_t>(cur & kOpPosMask);
        if (role == expected_role) {
            const uint64_t next = op_make_next(cur, kRoleNone, pos, false);
            if (op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel,
                                                std::memory_order_acquire)) {
                published = next;
                mutated = true;
                break;
            }
            continue;
        }
        if (role == kRoleNone) {
            if (cur & kOpPendingBit) {
                const uint64_t next = op_make_next(cur, kRoleNone, pos, false);
                if (op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel,
                                                    std::memory_order_acquire)) {
                    published = next;
                    mutated = true;
                    break;
                }
                continue;
            }
            published = cur;
            break;
        }
        // The role changed concurrently (for example a gapless promotion promoted this next slot to
        // current): do not clear the new assignment; it now owns its own role/position.
        published = cur;
        break;
    }
    if (mutated) assign_epoch_.fetch_add(1, std::memory_order_acq_rel);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    track_op_commit_test_reach();
#endif
    return published;
}

uint64_t Track::ctrl_request_seek_current(int64_t position, uint64_t seq, bool* published_ok) {
    if (published_ok) *published_ok = false;
    // Validate role before publishing any seek ownership: if promotion/detach won, the caller retries
    // routing against the new current slot instead of landing the seek on a detached track.
    if (op_role() != kRoleCurrent) return 0;
    ctrl_seq_.store(seq, std::memory_order_release);
    seek_seq_.store(seq, std::memory_order_release);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    track_ctrl_publish_test_reach();
#endif
    position = op_clamp_position(position);
    uint64_t published = 0;
    for (;;) {
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        const int role = static_cast<int>((cur & kOpRoleMask) >> 32);
        if (role != kRoleCurrent) return 0;  // promotion detached this slot; caller re-routes
        const uint64_t next = op_make_next(cur, kRoleCurrent, position, true);
        if (op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) {
            published = next;
            break;
        }
    }
    if (published_ok) *published_ok = true;
    playhead.store(position, std::memory_order_release);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    track_op_commit_test_reach();
#endif
    return published;
}

uint64_t Track::ctrl_request_seek(int64_t position, uint64_t seq) {
    bool ok = false;
    return ctrl_request_seek_current(position, seq, &ok);
}

// Callback-side CAS commits: command ownership is validated against the control sequence and the token that
// control published for that command before the CAS; a concurrent control update is never undone by restoring
// an older token (which could reuse a generation already observed by a worker). Bounded CAS retries only.
namespace {
// Command ownership is carried by role+position+pending semantics. Generation/toggle differences are
// explicitly permitted only for cancellation-only bumps and reservation toggles; newer semantic commands
// change the command-sequence ownership fields and are rejected by revalidating those fields after the
// candidate token load and before the CAS commit.
inline bool op_semantic_match(uint64_t token, uint64_t expected, uint64_t role_mask, uint64_t pos_mask,
                              uint64_t pending_bit) {
    const uint64_t mask = role_mask | pos_mask | pending_bit;
    return (token & mask) == (expected & mask);
}
}  // namespace

TrackOpResult Track::cb_clear_role(int expected_role, int new_role, uint64_t cmd_seq) noexcept {
    for (int attempt = 0; attempt < kCbCasAttempts; ++attempt) {
        const uint64_t seq_before = ctrl_seq_.load(std::memory_order_acquire);
        if (seq_before > cmd_seq) return TrackOpResult::Skipped;
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        if (ctrl_seq_.load(std::memory_order_acquire) > cmd_seq) return TrackOpResult::Skipped;
        const int old_role = static_cast<int>((cur & kOpRoleMask) >> 32);
        if (old_role == kRoleNone) return TrackOpResult::Applied;
        if (expected_role != 0 && old_role != expected_role) return TrackOpResult::Skipped;
        const int64_t pos = static_cast<int64_t>(cur & kOpPosMask);
        const uint64_t next = op_make_next(cur, new_role, pos, false);
        if (!op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) {
            continue;
        }
        seek_seq_.store(0, std::memory_order_release);
        assign_epoch_.fetch_add(1, std::memory_order_acq_rel);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        track_cb_commit_test_reach();
#endif
        const uint64_t seq_after = ctrl_seq_.load(std::memory_order_acquire);
        if (seq_after != seq_before) return TrackOpResult::Skipped;
        return TrackOpResult::Applied;
    }
    return TrackOpResult::Retry;
}

TrackOpResult Track::cb_set_role_position(int new_role, int64_t position, uint64_t cmd_seq,
                                          uint64_t expected_token) noexcept {
    position = op_clamp_position(position);
    for (int attempt = 0; attempt < kCbCasAttempts; ++attempt) {
        const uint64_t seq_before = ctrl_seq_.load(std::memory_order_acquire);
        if (seq_before != cmd_seq) return TrackOpResult::Skipped;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        track_cb_precommit_test_reach();
#endif
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        // Revalidate ownership after loading the candidate token and before committing.
        if (ctrl_seq_.load(std::memory_order_acquire) != cmd_seq) return TrackOpResult::Skipped;
        if (!op_semantic_match(cur, expected_token, kOpRoleMask, kOpPosMask, kOpPendingBit)) {
            return TrackOpResult::Skipped;
        }
        const uint64_t next = op_make_next(cur, new_role, position, false);
        if (!op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) {
            continue;
        }
        assign_epoch_.fetch_add(1, std::memory_order_acq_rel);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        track_cb_commit_test_reach();
#endif
        const uint64_t seq_after = ctrl_seq_.load(std::memory_order_acquire);
        if (seq_after != seq_before) return TrackOpResult::Skipped;
        return TrackOpResult::Applied;
    }
    return TrackOpResult::Retry;
}

TrackOpResult Track::cb_assign_current(uint64_t cmd_seq, uint64_t expected_token, int64_t fallback,
                                       int64_t* cursor_out) noexcept {
    const int64_t end = end_samples.load(std::memory_order_acquire);
    auto clamp_end = [end](int64_t p) {
        p = op_clamp_position(p);
        if (end > 0 && p > end) p = end;
        return p;
    };
    int64_t target = clamp_end(fallback);
    for (int attempt = 0; attempt < kCbCasAttempts; ++attempt) {
        const uint64_t seq_before = ctrl_seq_.load(std::memory_order_acquire);
        if (seq_before != cmd_seq) {
            const uint64_t st = op_state_.load(std::memory_order_acquire);
            if (cursor_out) *cursor_out = clamp_end(static_cast<int64_t>(st & kOpPosMask));
            return TrackOpResult::Skipped;
        }
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        track_cb_precommit_test_reach();
#endif
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        const uint64_t seq_loaded = ctrl_seq_.load(std::memory_order_acquire);
        if (seq_loaded != cmd_seq) {
            if (cursor_out) *cursor_out = clamp_end(static_cast<int64_t>(cur & kOpPosMask));
            return TrackOpResult::Skipped;
        }
        if (!op_semantic_match(cur, expected_token, kOpRoleMask, kOpPosMask, kOpPendingBit)) {
            if (cursor_out) *cursor_out = clamp_end(static_cast<int64_t>(cur & kOpPosMask));
            return TrackOpResult::Skipped;
        }
        const uint64_t next = op_make_next(cur, kRoleCurrent, target, false);
        if (!op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) {
            continue;
        }
        assign_epoch_.fetch_add(1, std::memory_order_acq_rel);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        track_cb_commit_test_reach();
#endif
        const uint64_t seq_after = ctrl_seq_.load(std::memory_order_acquire);
        if (seq_after != seq_before) {
            const uint64_t st = op_state_.load(std::memory_order_acquire);
            if (cursor_out) *cursor_out = clamp_end(static_cast<int64_t>(st & kOpPosMask));
            return TrackOpResult::Skipped;
        }
        if (cursor_out) *cursor_out = target;
        return TrackOpResult::Applied;
    }
    return TrackOpResult::Retry;
}

TrackOpResult Track::cb_apply_seek(uint64_t cmd_seq, uint64_t expected_token, int64_t target,
                                   int64_t* cursor_out) noexcept {
    const int64_t end = end_samples.load(std::memory_order_acquire);
    target = op_clamp_position(target);
    if (end > 0 && target > end) target = end;
    for (int attempt = 0; attempt < kCbCasAttempts; ++attempt) {
        const uint64_t seq_before = seek_seq_.load(std::memory_order_acquire);
        if (seq_before != cmd_seq) return TrackOpResult::Skipped;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        track_cb_precommit_test_reach();
#endif
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        // Revalidate seek ownership and token semantics after loading the candidate token, before CAS.
        if (seek_seq_.load(std::memory_order_acquire) != cmd_seq) return TrackOpResult::Skipped;
        if (!op_semantic_match(cur, expected_token, kOpRoleMask, kOpPosMask, kOpPendingBit)) {
            return TrackOpResult::Skipped;
        }
        const int role = static_cast<int>((cur & kOpRoleMask) >> 32);
        if (role != kRoleCurrent) return TrackOpResult::Skipped;
        const uint64_t next = op_make_next(cur, kRoleCurrent, target, false);
        if (!op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) {
            continue;
        }
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        track_cb_commit_test_reach();
#endif
        // Post-publication ownership check: never roll back the observable generation.
        if (seek_seq_.load(std::memory_order_acquire) != seq_before) return TrackOpResult::Skipped;
        uint64_t owner = cmd_seq;
        seek_seq_.compare_exchange_strong(owner, 0, std::memory_order_acq_rel, std::memory_order_acquire);
        if (cursor_out) *cursor_out = target;
        return TrackOpResult::Applied;
    }
    return TrackOpResult::Retry;
}

TrackOpResult Track::cb_promote_current(bool inherit_seek, int64_t inherit_pos, uint64_t inherit_seq,
                                       int64_t* cursor_out) noexcept {
    for (int attempt = 0; attempt < kCbCasAttempts; ++attempt) {
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        const int role = static_cast<int>((cur & kOpRoleMask) >> 32);
        if (role != kRoleNext) return TrackOpResult::Skipped;
        const int64_t pos = inherit_seek ? op_clamp_position(inherit_pos) : 0;
        // Publish pending-seek ownership before the role token so any queued Seek command observes it and a
        // later control seek (which validates role before writing) wins if it runs after promotion.
        seek_seq_.store(inherit_seek ? inherit_seq : 0, std::memory_order_release);
        const uint64_t next = op_make_next(cur, kRoleCurrent, pos, inherit_seek);
        if (!op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) {
            continue;
        }
        assign_epoch_.fetch_add(1, std::memory_order_acq_rel);
        // The inherited target is consumed once by its queued Seek command on a later callback; this
        // callback starts the promoted slot at cursor 0 and stops before rendering the inherited target.
        if (cursor_out) *cursor_out = 0;
        return TrackOpResult::Applied;
    }
    return TrackOpResult::Retry;
}

TrackOpResult Track::cb_detach_promoted(uint64_t expected_assign_epoch, int64_t* pending_pos_out,
                                        uint64_t* pending_seek_out) noexcept {
    if (pending_pos_out) *pending_pos_out = 0;
    if (pending_seek_out) *pending_seek_out = 0;
    for (int attempt = 0; attempt < kCbCasAttempts; ++attempt) {
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        const int role = static_cast<int>((cur & kOpRoleMask) >> 32);
        if (role != kRoleCurrent) return TrackOpResult::Skipped;
        if (assign_epoch_.load(std::memory_order_acquire) != expected_assign_epoch) {
            return TrackOpResult::Skipped;
        }
        const bool pending = (cur & kOpPendingBit) != 0;
        const uint64_t pseq = pending ? seek_seq_.load(std::memory_order_acquire) : 0;
        if (pending && pseq == 0) {
            // Pending ownership belongs to a newer slot assignment, not a seek: never supersede/inherit it.
            return TrackOpResult::Skipped;
        }
        const int64_t pos = static_cast<int64_t>(cur & kOpPosMask);
        const uint64_t next = op_make_next(cur, kRoleNone, pos, false);
        if (!op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) {
            continue;
        }
        seek_seq_.store(0, std::memory_order_release);
        assign_epoch_.fetch_add(1, std::memory_order_acq_rel);
        if (pending_pos_out) *pending_pos_out = pending ? pos : 0;
        if (pending_seek_out) *pending_seek_out = pseq;
        return TrackOpResult::Applied;
    }
    return TrackOpResult::Retry;
}

TrackOpResult Track::cb_restore_promoted(uint64_t detached_assign_epoch, int64_t old_pos, bool old_pending,
                                         uint64_t old_seek_seq) noexcept {
    for (int attempt = 0; attempt < kCbCasAttempts; ++attempt) {
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        const int role = static_cast<int>((cur & kOpRoleMask) >> 32);
        if (role != kRoleNone) return TrackOpResult::Skipped;
        if (assign_epoch_.load(std::memory_order_acquire) != detached_assign_epoch) {
            return TrackOpResult::Skipped;
        }
        const uint64_t next = op_make_next(cur, kRoleCurrent, old_pos, old_pending);
        if (!op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) {
            continue;
        }
        seek_seq_.store(old_pending ? old_seek_seq : 0, std::memory_order_release);
        assign_epoch_.fetch_add(1, std::memory_order_acq_rel);
        return TrackOpResult::Applied;
    }
    return TrackOpResult::Retry;
}

bool Track::update_render_progress(uint64_t expected_gen, int64_t cursor) noexcept {
    cursor = op_clamp_position(cursor);
    for (int attempt = 0; attempt < kCbCasAttempts; ++attempt) {
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        if (((cur >> kOpGenShift) & kOpGenMask) != expected_gen) return false;
        if (cur & kOpPendingBit) return false;
        const uint64_t next = (cur & ~kOpPosMask) | (static_cast<uint64_t>(cursor) & kOpPosMask);
        if (op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) {
            return true;
        }
    }
    return false;
}

bool Track::op_reserve_snapshot(const DecodeSnapshot& snap) const {
    for (;;) {
        uint64_t cur = op_state_.load(std::memory_order_acquire);
        if (static_cast<int>((cur & kOpRoleMask) >> 32) != snap.role ||
            ((cur >> kOpGenShift) & kOpGenMask) != snap.gen) {
            return false;
        }
        const uint64_t next = cur ^ kOpToggleBit;
        if (op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel, std::memory_order_acquire)) {
            return true;
        }
    }
}

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
void Track::test_bind_reader_work(LocalReader& reader, const DecodeSnapshot& snap) const {
    reader.set_work_snapshot(&op_state_, kOpWorkMask,
                             (snap.gen << kOpGenShift) |
                                 ((static_cast<uint64_t>(snap.role) & 3ull) << 32));
}
#endif

Track::Track(int64_t id_, std::shared_ptr<Shared> sh, int64_t content_length, int64_t index_end, bool allow_mp4)
    : id(id_),
      sh_(std::move(sh)),
      bytes_(allow_mp4 ? safe_mp4_resource_length(content_length) : content_length),
      index_end_(index_end),
      allow_mp4_(allow_mp4) {
    if (allow_mp4 && (content_length <= 0 || content_length > kMaxResourceBytes)) {
        error_ = true;
        error_code_ = XC_ERR_FORMAT;
        error_msg_ = "MP4 stream resource exceeds 8 GiB";
    }
    need_from_ = 0;
    need_to_ = std::min(bytes_.length(), std::max(index_end_, kHeaderGuess));
    pcm_.resize(kMaxFrame * 2);
}

Track::Track(int64_t id_, std::shared_ptr<Shared> sh, const std::wstring& local_path, int64_t expected_bytes,
             int expected_kind)
    : id(id_),
      sh_(std::move(sh)),
      bytes_(0),
      index_end_(0),
      allow_mp4_(false),
      local_(new LocalTrackState()) {
    kind_.store(kKindLocal, std::memory_order_release);
    local_->path = local_path;
    local_->expected_bytes = expected_bytes;
    local_->content_length = expected_bytes;
    local_->expected_kind = expected_kind;
    need_from_ = 0;
    need_to_ = 0;
    pcm_.resize(kMaxFrame * 2);
    // The preparation worker owns all file IO, handle opening, container validation and index building;
    // it hands a bounded immutable index/decoder to decoder_main before publishing ready.
    local_->prepare_thread = std::thread(&Track::local_prepare_main, this);
}

Track::~Track() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    if (t_track_test_decoder_thread) {
        g_track_test_decoder_destroyed.fetch_add(1, std::memory_order_acq_rel);
    }
#endif
    if (local_) {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        local_test::count_track_destroy_started();
#endif
        cancel_prepare_.store(true, std::memory_order_release);
        if (local_->prepare_thread.joinable()) {
            try {
                local_->prepare_thread.join();
            } catch (...) {
            }
        }
        if (local_->decoder) {
            try {
                local_->decoder->release_backend();
            } catch (...) {
            }
            local_->decoder.reset();
        }
        local_->adts_index.reset();
        local_->reader.reset();
        local_.reset();
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        local_test::count_track_destroyed();
#endif
    }
    if (dec_) opus_decoder_destroy(dec_);
}

void Track::mark_error_locked(int code, const char* msg) {
    if (!error_) {
        // Set the scalar state first; the message copy is best-effort and never allowed to escape a worker
        // thread or turn a terminal error into a new allocation failure.
        error_ = true;
        error_code_ = code;
        try {
            error_msg_ = msg ? msg : "track error";
        } catch (...) {
        }
    }
}

void Track::mark_worker_error(int code, const char* msg) noexcept {
    try {
        std::lock_guard<std::mutex> lk(mu_);
        mark_error_locked(code, msg);
    } catch (...) {
        error_ = true;
        error_code_ = code;
    }
}

bool Track::fits_pages_locked(int64_t a, int64_t b) const {
    const int64_t L = bytes_.length();
    if (L <= 0 || b <= a) return false;
    if (a < 0) a = 0;
    if (b > L) b = L;
    if (b <= a) return false;
    const int64_t P = ByteStore::kPage;
    const int64_t pa = a / P;
    const int64_t pb = (b - 1) / P;
    int64_t total = std::min<int64_t>(L, (pb + 1) * P) - pa * P;
    if (pa > 0) total += std::min<int64_t>(L, P);  // page 0 (header) is never evicted but counts
    return total <= kMaxResidentBytes;
}

void Track::set_fetch_pin_locked(int64_t a, int64_t b) {
    clear_fetch_pin_locked();
    const int64_t L = bytes_.length();
    if (L <= 0) return;
    if (a < 0) a = 0;
    if (b > L) b = L;
    if (b <= a || !fits_pages_locked(a, b)) return;
    fetch_pin_from_ = a;
    fetch_pin_to_ = b;
    fetch_pin_valid_ = true;
}

void Track::set_dec_pin_locked(int64_t a, int64_t b) {
    clear_dec_pin_locked();
    const int64_t L = bytes_.length();
    if (L <= 0) return;
    if (a < 0) a = 0;
    if (b > L) b = L;
    if (b <= a || !fits_pages_locked(a, b)) return;
    dec_pin_from_ = a;
    dec_pin_to_ = b;
    dec_pin_valid_ = true;
}

void Track::clear_fetch_pin_locked() {
    fetch_pin_valid_ = false;
    fetch_pin_from_ = fetch_pin_to_ = 0;
}

void Track::clear_dec_pin_locked() {
    dec_pin_valid_ = false;
    dec_pin_from_ = dec_pin_to_ = 0;
}

bool Track::current_pins_locked(int64_t* a, int64_t* b) const {
    const int64_t L = bytes_.length();
    if (L <= 0 || !a || !b) return false;
    auto clamp = [&](bool valid, int64_t in_a, int64_t in_b, int64_t* oa, int64_t* ob) -> bool {
        if (!valid) return false;
        int64_t x = in_a < 0 ? 0 : in_a;
        int64_t y = in_b > L ? L : in_b;
        if (y <= x || !fits_pages_locked(x, y)) return false;
        *oa = x;
        *ob = y;
        return true;
    };
    int64_t fa = 0, fb = 0, da = 0, db = 0;
    const bool fv = clamp(fetch_pin_valid_, fetch_pin_from_, fetch_pin_to_, &fa, &fb);
    const bool dv = clamp(dec_pin_valid_, dec_pin_from_, dec_pin_to_, &da, &db);
    if (fv && dv) {
        const int64_t ua = std::min(fa, da);
        const int64_t ub = std::max(fb, db);
        if (fits_pages_locked(ua, ub)) {
            *a = ua;
            *b = ub;
        } else {
            *a = da;  // active decoder pin takes priority over speculative fetch pin
            *b = db;
        }
        return true;
    }
    if (fv) {
        *a = fa;
        *b = fb;
        return true;
    }
    if (dv) {
        *a = da;
        *b = db;
        return true;
    }
    return false;
}

void Track::note_fetch_need_locked(const Need& n) {
    if (n.valid()) {
        fetch_need_from_ = n.from;
        fetch_need_to_ = n.to;
    }
    int64_t a = 0, b = 0;
    if (mp4_.active_pin(&a, &b)) {
        set_fetch_pin_locked(a, b);
    } else if (n.valid()) {
        set_fetch_pin_locked(n.from, n.to);
    }
}

void Track::note_dec_need_locked(const Need& n) {
    if (n.valid()) {
        dec_need_from_ = n.from;
        dec_need_to_ = n.to;
    }
    int64_t a = 0, b = 0;
    if (mp4_.active_pin(&a, &b)) {
        set_dec_pin_locked(a, b);
    } else if (n.valid()) {
        set_dec_pin_locked(n.from, n.to);
    }
}

bool Track::mp4_playhead_window_span_locked(int64_t cursor, int64_t* a, int64_t* b) {
    if (!header_done_.load(std::memory_order_acquire) || kind_.load(std::memory_order_acquire) != kKindMp4) {
        return false;
    }
    if (!a || !b) return false;
    if (cursor < 0) cursor = 0;
    if (cursor > kMaxFrames24h) cursor = kMaxFrames24h;
    const Mp4Info& mi = mp4_.info();
    const int64_t lead = mi.lead_silence_frames48;
    const int64_t mediaP = cursor > lead ? cursor - lead : 0;
    const int64_t rate = mi.sample_rate > 0 ? mi.sample_rate : 48000;
    const int64_t preroll = (4 * 1024 * 48000 + rate - 1) / rate + 1088;
    const int64_t lookahead = (3 * 1024 * 48000 + rate - 1) / rate + 512;
    auto try_span = [&](int64_t from_f, int64_t to_f, int64_t* oa, int64_t* ob) -> bool {
        if (from_f < 0) from_f = 0;
        if (to_f > kMaxFrames24h) to_f = kMaxFrames24h;
        if (to_f <= from_f) return false;
        if (!mp4_.au_byte_span(bytes_, from_f, to_f, oa, ob) || *ob <= *oa) return false;
        return fits_pages_locked(*oa, *ob);
    };
    // Broad 60 s behind / 300 s ahead window first; shrink toward the playhead until the rounded page
    // interval (including page 0) fits the 48 MiB resident budget.
    int64_t ahead = std::min<int64_t>(kMaxFrames24h - mediaP, kLongWindowAhead);
    const int64_t back = mediaP > kLongWindowBehind ? mediaP - kLongWindowBehind : 0;
    for (int i = 0; i < 14 && ahead > 0; ++i) {
        if (try_span(back, mediaP + ahead, a, b)) return true;
        if (ahead <= 960) break;
        ahead /= 2;
    }
    const int64_t pre_from = mediaP > preroll ? mediaP - preroll : 0;
    ahead = std::min<int64_t>(kMaxFrames24h - mediaP, lookahead);
    for (int i = 0; i < 14 && ahead > 0; ++i) {
        if (try_span(pre_from, mediaP + ahead, a, b)) return true;
        if (ahead <= 960) break;
        ahead /= 2;
    }
    if (try_span(mediaP, std::min<int64_t>(kMaxFrames24h, mediaP + 1024), a, b)) return true;
    return false;
}

void Track::apply_feed_retention_locked(int64_t fed_a, int64_t fed_b) {
    const int64_t L = bytes_.length();
    if (L <= 0) return;
    if (fed_a < 0) fed_a = 0;
    if (fed_b > L) fed_b = L;
    const bool have_fed = fed_b > fed_a && fits_pages_locked(fed_a, fed_b);

    // H3/M1: reserve the page-rounded incoming allocation before writing; keep unrelated resident pages
    // while there is room, and trim even when a later header parse fails.
    int64_t new_page_bytes = 0;
    if (fed_b > fed_a) {
        const int64_t P = ByteStore::kPage;
        const int64_t p0 = fed_a / P;
        const int64_t p1 = (fed_b - 1) / P;
        for (int64_t pi = p0; pi <= p1; ++pi) {
            const int64_t pa = pi * P;
            const int64_t pb = std::min<int64_t>(L, pa + P);
            if (pb > pa && !bytes_.has(pa, pb)) new_page_bytes += (pb - pa);
        }
    }
    if (bytes_.resident() + new_page_bytes <= kMaxResidentBytes) return;

    int64_t wa = 0, wb = 0;
    const bool have_win = mp4_playhead_window_span_locked(op_position(), &wa, &wb);
    int64_t pin_a = 0, pin_b = 0;
    const bool have_pin = current_pins_locked(&pin_a, &pin_b);

    int64_t keep_a = 0, keep_b = 0;
    bool have_keep = false;
    auto add_range = [&](int64_t a, int64_t b) {
        if (a < 0) a = 0;
        if (b > L) b = L;
        if (b <= a || !fits_pages_locked(a, b)) return;
        if (!have_keep) {
            keep_a = a;
            keep_b = b;
            have_keep = true;
            return;
        }
        const int64_t na = std::min(keep_a, a);
        const int64_t nb = std::max(keep_b, b);
        if (fits_pages_locked(na, nb)) {
            keep_a = na;
            keep_b = nb;
        }
    };
    if (have_fed) add_range(fed_a, fed_b);
    if (have_pin) add_range(pin_a, pin_b);
    if (have_win) add_range(wa, wb);
    if (have_keep) {
        bytes_.evict_outside(keep_a, keep_b);
    } else {
        // Nothing retainable: page 0 stays as the header/anchor; content pages are dropped until fetched.
        bytes_.evict_outside(L, L);
    }
}

void Track::apply_mp4_eviction_locked(int64_t cursor) {
    const int64_t L = bytes_.length();
    if (L <= 0) return;
    int64_t wa = 0, wb = 0;
    const bool have_win = mp4_playhead_window_span_locked(cursor, &wa, &wb);
    int64_t pin_a = 0, pin_b = 0;
    const bool have_pin = current_pins_locked(&pin_a, &pin_b);
    if (have_pin) {
        int64_t ka = pin_a, kb = pin_b;
        if (have_win) {
            const int64_t na = std::min(ka, wa);
            const int64_t nb = std::max(kb, wb);
            if (fits_pages_locked(na, nb)) {
                ka = na;
                kb = nb;
            }
        }
        bytes_.evict_outside(ka, kb);
    } else if (have_win) {
        bytes_.evict_outside(wa, wb);
    } else {
        bytes_.evict_outside(L, L);
    }
}

int Track::feed_preflight(int64_t offset, size_t len) {
    if (offset < 0) return XC_ERR_ARG;
    if (len > static_cast<size_t>(INT64_MAX)) return XC_ERR_ARG;
    if (kind_.load(std::memory_order_acquire) == kKindLocal) return XC_ERR_STATE;
    const int64_t file_len = bytes_.length();
    const int64_t len64 = static_cast<int64_t>(len);
    if (offset > file_len || (len64 > 0 && len64 > file_len - offset)) return XC_ERR_ARG;
    std::lock_guard<std::mutex> lk(mu_);
    if (error_) return error_code_ ? error_code_ : XC_ERR_FORMAT;
    return XC_OK;
}

int Track::feed(int64_t offset, const uint8_t* data, size_t len) {
    if (offset < 0 || (len > 0 && !data)) return XC_ERR_ARG;
    if (len > static_cast<size_t>(INT64_MAX)) return XC_ERR_ARG;
    // Local cached-file tracks own their private RAII file reader; online range feeding is restricted to the
    // WebM/MP4 sparse loader paths.
    if (kind_.load(std::memory_order_acquire) == kKindLocal) return XC_ERR_STATE;
    const int64_t file_len = bytes_.length();
    const int64_t len64 = static_cast<int64_t>(len);
    if (offset > file_len || (len64 > 0 && len64 > file_len - offset)) return XC_ERR_ARG;
    int rc = XC_OK;
    {
        std::lock_guard<std::mutex> lk(mu_);
        if (!error_) {
            int64_t cur = offset;
            const int64_t end = offset + len64;
            auto sample_peak = [&]() {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
                const int64_t r = bytes_.resident();
                int64_t prev = g_track_test_peak_resident.load(std::memory_order_relaxed);
                while (r > prev && !g_track_test_peak_resident.compare_exchange_weak(
                                       prev, r, std::memory_order_relaxed, std::memory_order_relaxed)) {
                }
#endif
            };
            while (cur < end && !error_) {
                const int kind = kind_.load(std::memory_order_acquire);
                if (kind == kKindUnknown && allow_mp4_) {
                    // R5: before sniffing, an MP4-enabled unknown track only ingests the sniff prefix
                    // (page 0). Sparse bytes in far pages are dropped rather than allocated/pinned; once
                    // the magic is known the loader's next_fetch will ask for the real holes.
                    const int64_t keep_end = std::min<int64_t>(end, ByteStore::kPage);
                    if (cur >= keep_end) {
                        cur = end;
                        break;
                    }
                    const int64_t n = keep_end - cur;
                    bytes_.write(cur, data + (cur - offset), static_cast<size_t>(n));
                    sample_peak();
                    cur += n;
                    if (!header_done_.load(std::memory_order_acquire)) try_header_locked();
                    if (kind_.load(std::memory_order_acquire) == kKindMp4) {
                        apply_feed_retention_locked(cur - n, cur);
                    } else if (kind_.load(std::memory_order_acquire) == kKindWebm) {
                        maybe_validate_webm_cues_locked(cur - n, cur);
                    }
                    continue;
                }
                // Bound individual writes so a huge feed cannot copy an unbounded batch before enforcing
                // retention/error checks (R5). Reserve page-rounded room BEFORE allocation (M1).
                const int64_t n = std::min<int64_t>(end - cur, ByteStore::kPage);
                if (kind == kKindMp4) apply_feed_retention_locked(cur, cur + n);
                bytes_.write(cur, data + (cur - offset), static_cast<size_t>(n));
                sample_peak();
                cur += n;
                if (!header_done_.load(std::memory_order_acquire)) try_header_locked();
                if (kind_.load(std::memory_order_acquire) == kKindMp4) {
                    // Always re-trim on MP4 even if header parsing just failed, so peak residency is bounded.
                    apply_feed_retention_locked(cur - n, cur);
                } else if (kind_.load(std::memory_order_acquire) == kKindWebm) {
                    maybe_validate_webm_cues_locked(cur - n, cur);
                }
            }
        }
        rc = error_ ? (error_code_ ? error_code_ : XC_ERR_FORMAT) : XC_OK;
    }
    sh_->wake();
    return rc;
}

void Track::try_header_locked() {
    if (header_done_.load(std::memory_order_relaxed) || error_) return;
    const int64_t L = bytes_.length();
    if (L <= 0) {
        mark_error_locked(XC_ERR_FORMAT, "stream too short");
        return;
    }
    if (L < 4) {
        // R5: a fully supplied 1-3 byte stream can never form a WebM or MP4 header; it must become a
        // typed format failure instead of leaving an unfinishable no-hole state.
        mark_error_locked(XC_ERR_FORMAT, "stream too short");
        return;
    }
    if (!bytes_.has(0, 4)) {
        need_from_ = 0;
        need_to_ = std::min(L, std::max<int64_t>(index_end_, kHeaderGuess));
        if (need_to_ <= 0) need_to_ = L;
        return;
    }
    uint8_t magic[4];
    if (!bytes_.read(0, magic, 4)) {
        need_from_ = 0;
        need_to_ = std::min(L, std::max<int64_t>(index_end_, kHeaderGuess));
        return;
    }
    const bool ebml = magic[0] == 0x1A && magic[1] == 0x45 && magic[2] == 0xDF && magic[3] == 0xA3;
    if (!ebml && allow_mp4_) {
        Need sn;
        int s = Mp4Index::sniff(bytes_, sn);
        if (s < 0) {
            if (sn.valid()) {
                need_from_ = sn.from;
                need_to_ = sn.to;
            } else {
                mark_error_locked(XC_ERR_FORMAT, "mp4 sniff");
            }
            return;
        }
        if (s == 0) {
            mark_error_locked(XC_ERR_FORMAT, "not WebM or MP4");
            return;
        }
        kind_.store(kKindMp4, std::memory_order_release);
        try_header_mp4_locked();
        return;
    }
    // WebM path (also used for host-only tracks where MP4 is disabled).
    kind_.store(kKindWebm, std::memory_order_release);
    WebmHeader h;
    int64_t nf = 0, nt = 0;
    std::string err;
    ParseResult r = parse_header(bytes_, &h, &nf, &nt, &err);
    if (r == ParseResult::NeedBytes) {
        need_from_ = nf;
        need_to_ = nt;
        return;
    }
    if (r == ParseResult::Error) {
        mark_error_locked(XC_ERR_FORMAT, err.c_str());
        return;
    }
    int e = 0;
    dec_ = opus_decoder_create(48000, h.channels, &e);
    if (!dec_ || e != OPUS_OK) {
        mark_error_locked(XC_ERR_FORMAT, "opus_decoder_create failed");
        return;
    }
    h_ = std::move(h);
    webm_no_more_clusters_ = false;
    webm_cue_val_state_ = WebmCueValidationState{};
    webm_cue_val_need_from_ = webm_cue_val_need_to_ = 0;
    webm_scan_need_from_ = webm_scan_need_to_ = 0;
    webm_scan_need_owner_ = -1;
    webm_pending_discovery_origin_ = kNoCluster;
    webm_trim_pending_ = false;
    webm_trim_offset_ = 0;
    webm_audible_started_ = false;
    webm_seq_active_ = false;
    webm_seq_need_ = 0;
    if (h_.have_cues && !h_.cues_physical_validated) validate_webm_cues_locked();
    int64_t dur_ms = h_.duration_ms();
    if (dur_ms <= 0 && h_.have_cues && !h_.clusters.empty()) {
        int64_t t = h_.clusters.back().time_ms;
        if (t > kMaxFrames24h / 48) t = kMaxFrames24h / 48;
        dur_ms = t + 60000;
    }
    if (dur_ms > kMaxFrames24h / 48) dur_ms = kMaxFrames24h / 48;
    // Upper bound for the page table: Info duration + 10 s, or the file at >= 24 kbit/s (checked, capped).
    int64_t cap = 0;
    if (dur_ms > 0) {
        cap = (dur_ms + 10000) * 48;
    } else if (bytes_.length() > kMaxFrames24h / 16) {
        cap = kMaxFrames24h + 10 * 48000;
    } else {
        cap = bytes_.length() * 16 + 48000;
    }
    if (cap > kMaxFrames24h + 10 * 48000) cap = kMaxFrames24h + 10 * 48000;
    orig.init(cap);
    inst.init(cap);
    host_inst.init(cap);
    int64_t est = dur_ms > 0 ? dur_ms * 48 - h_.pre_skip : cap;
    // Round the estimated end up to a whole 20 ms mixer block. Otherwise a track whose duration is not block
    // aligned leaves its last block without all 960 samples, PcmStore never marks it ready, and playback
    // stalls at the end instead of firing TRACK_ENDED (Neon, 30.11.2026).
    if (est > 0) est = (est + 959) / 960 * 960;
    end_samples.store(std::max<int64_t>(est, 1), std::memory_order_release);
    clear_fetch_pin_locked();
    clear_dec_pin_locked();
    header_done_.store(true, std::memory_order_release);
    ready.store(true, std::memory_order_release);
}

bool Track::try_header_mp4_locked() {
    Need need;
    for (;;) {
        need = Need{};
        ReadResult r = mp4_.parse(bytes_, need);
        if (r == ReadResult::Yield) {
            // CPU-only continuation (per-call work ceiling): never a format error or a fabricated byte
            // request. Schedule the next attempt for the next feed/next_fetch call.
            header_retry_pending_ = true;
            return false;
        }
        header_retry_pending_ = false;
        if (r == ReadResult::NeedBytes) {
            if (!need.valid()) {
                mark_error_locked(XC_ERR_FORMAT, "mp4 need");
                clear_fetch_pin_locked();
                clear_dec_pin_locked();
                return false;
            }
            need_from_ = need.from;
            need_to_ = need.to;
            // H3: carry the demuxer's whole-box header pin (tail moov / large sidx) through every sparse
            // NeedBytes so feed retention does not drop earlier pages of the in-progress box.
            note_fetch_need_locked(need);
            return false;
        }
        if (r == ReadResult::Ready) break;
        mark_error_locked(XC_ERR_FORMAT, (r == ReadResult::Unsupported) ? "unsupported MP4 audio" : "invalid MP4 audio");
        clear_fetch_pin_locked();
        clear_dec_pin_locked();
        return false;
    }
    const Mp4Info& mi = mp4_.info();
    if (mi.object_type != 2 || mi.sample_rate < 8000 || mi.sample_rate > 48000 ||
        (mi.channels != 1 && mi.channels != 2) || mi.asc_len < 2 || mi.asc_len > 256 || mi.timescale == 0) {
        mark_error_locked(XC_ERR_FORMAT, "unsupported AAC configuration");
        return false;
    }
    aac_lead_frames_ = mi.lead_silence_frames48;
    const bool exact = mp4_.presentation_length_exact();
    const int64_t exact_media = mp4_.media_frames48();
    aac_length_proven_ = exact && exact_media > 0;
    aac_media_frames_ = aac_length_proven_ ? exact_media : 0;
    aac_deferred_itun_ = mp4_.has_deferred_itun_trim();
    aac_eof_metadata_done_ = false;
    int64_t cap = 0;
    if (aac_length_proven_) {
        if (aac_lead_frames_ > kMaxFrames24h - aac_media_frames_) {
            mark_error_locked(XC_ERR_FORMAT, "presentation too long");
            return false;
        }
        const int64_t exact_total = aac_lead_frames_ + aac_media_frames_;
        cap = exact_total + 10 * 48000;
    } else {
        // R12: prove the capacity upper bound from the supported AU ceiling and the input rate instead of
        // guessing a minimum bitrate from file bytes. Every LC AU is 1024 source frames; 44.1 kHz mono can
        // expand to ~1115 output frames per 4-byte AU, which a byte-proportional bound under-estimates.
        // The bound is capped at the 24 h timeline ceiling; TrackInfo reports unknown separately.
        const int64_t rate = mi.sample_rate > 0 ? mi.sample_rate : 8000;
        const int64_t per_au = (1024LL * 48000 + rate - 1) / rate + 2;  // ceiling + resampler boundary margin
        int64_t bound = kMaxFrames24h;
        if (per_au < (kMaxFrames24h + 999999LL) / 1000000LL) {
            bound = per_au * 1000000LL;  // kMaxAuEntries; checked above by the ceiling comparison
            if (bound > kMaxFrames24h) bound = kMaxFrames24h;
        }
        if (bound < PcmStore::kBlock * 2) bound = PcmStore::kBlock * 2;
        cap = bound;
    }
    if (cap > kMaxFrames24h) cap = kMaxFrames24h;
    if (cap < PcmStore::kBlock * 2) cap = PcmStore::kBlock * 2;
    orig.init(cap);
    inst.init(cap);
    host_inst.init(cap);
    int64_t est = aac_length_proven_ ? aac_lead_frames_ + aac_media_frames_ : cap;
    if (est > cap) est = cap;
    if (est > 0) est = (est + 959) / 960 * 960;
    end_samples.store(std::max<int64_t>(est, 1), std::memory_order_release);
    clear_fetch_pin_locked();
    clear_dec_pin_locked();
    // H3/H12: a header-stage NeedBytes populate fetch_need_ for sparse pin propagation; once the header
    // is Ready that request is consumed and must not stay queued as a stale refetch request.
    fetch_need_from_ = fetch_need_to_ = 0;
    dec_need_from_ = dec_need_to_ = 0;
    header_done_.store(true, std::memory_order_release);
    ready.store(true, std::memory_order_release);
    return true;
}

int64_t Track::cluster_start_locked(size_t i) const {
    const Cluster& c = h_.clusters[i];
    if (c.parsed && !c.packets.empty()) return c.packets.front().start;
    return sample_start(c.time_ms, 48.0L, h_.pre_skip);
}

size_t Track::cluster_for_sample_locked(int64_t s) const {
    const auto& cl = h_.clusters;
    if (cl.empty()) return 0;
    size_t lo = 0, hi = cl.size();
    while (hi - lo > 1) {
        size_t mid = (lo + hi) / 2;
        if (cluster_start_locked(mid) <= s) lo = mid;
        else hi = mid;
    }
    // H2: provisional starts of short Opus clusters can tie around pre-skip. Always choose the first
    // physical cluster among equal starts so initial fetch, retention and offload lookup agree.
    const int64_t sel_start = cluster_start_locked(lo);
    while (lo > 0 && cluster_start_locked(lo - 1) == sel_start) --lo;
    return lo;
}

bool Track::ensure_parsed_locked(size_t i) {
    if (i >= h_.clusters.size()) return false;
    Cluster& c = h_.clusters[i];
    if (c.parsed) {
        if (c.offset == webm_scan_need_owner_) webm_clear_scan_need_locked();
        return true;
    }
    if (c.end == 0) {
        WebmClusterGeometry geo;
        int64_t nf = 0, nt = 0;
        WebmScanResult sr = webm_store_cluster_geometry(bytes_, c.offset, h_.segment_end, &geo, &nf, &nt);
        if (sr == WebmScanResult::NeedBytes) {
            webm_scan_need_from_ = nf;
            webm_scan_need_to_ = nt;
            webm_scan_need_owner_ = c.offset;
            return false;
        }
        if (sr != WebmScanResult::Ok || geo.end <= c.offset || geo.end > h_.segment_end) {
            mark_error_locked(XC_ERR_FORMAT, "WebM cluster structure");
            return false;
        }
        c.end = geo.end;
        {
            int64_t ms = 0;
            if (!webm_units_to_ms(geo.have_time ? static_cast<uint64_t>(geo.time_units) : 0, h_.timecode_scale,
                                  &ms)) {
                mark_error_locked(XC_ERR_FORMAT, "WebM cluster timecode");
                return false;
            }
            if (h_.have_cues) {
                if (ms != c.time_ms) {
                    mark_error_locked(XC_ERR_FORMAT, "WebM cue timestamp mismatch");
                    return false;
                }
            } else {
                c.time_ms = ms;
            }
        }
    }
    if (c.end <= c.offset) {
        c.parsed = true;
        if (c.offset == webm_scan_need_owner_) webm_clear_scan_need_locked();
        return true;
    }
    if (!bytes_.has(c.offset, c.end)) return false;
    std::vector<uint8_t> buf(static_cast<size_t>(c.end - c.offset));
    if (!bytes_.read(c.offset, buf.data(), buf.size())) return false;
    if (!parse_cluster(buf.data(), buf.size(), h_, &c)) {
        mark_error_locked(XC_ERR_FORMAT, "WebM corrupt cluster");
        return false;
    }
    if (c.offset == webm_scan_need_owner_) webm_clear_scan_need_locked();
    return true;
}

void Track::webm_clear_scan_need_locked() {
    webm_scan_need_from_ = webm_scan_need_to_ = 0;
    webm_scan_need_owner_ = -1;
}

void Track::webm_schedule_cluster_fetch_locked(size_t index) {
    if (index >= h_.clusters.size()) return;
    const Cluster& c = h_.clusters[index];
    if (c.end > c.offset && c.end <= h_.segment_end) {
        webm_scan_need_from_ = c.offset;
        webm_scan_need_to_ = c.end;
        webm_scan_need_owner_ = c.offset;
        return;
    }
    if (webm_scan_need_to_ > webm_scan_need_from_ && webm_scan_need_owner_ == c.offset) return;
    webm_scan_need_from_ = c.offset;
    int64_t end = c.offset;
    if (end <= h_.segment_end - 12) end += 12;
    else end = h_.segment_end;
    webm_scan_need_to_ = std::min(h_.segment_end, end);
    webm_scan_need_owner_ = c.offset;
}

bool Track::webm_scan_need_owner_allowed_locked(int64_t owner, int64_t limit_end) const {
    if (owner < 0) return false;
    if (owner < limit_end) return true;
    // H5 hardening: only an unresolved physical geometry of the current frontier cluster may match at
    // exactly limit_end; an out-of-window cluster starting at limit_end is never serviced.
    return !h_.have_cues && !h_.clusters.empty() && h_.clusters.back().end == 0 &&
           owner == h_.clusters.back().offset;
}

bool Track::webm_scan_need_serviceable_locked(int64_t owner, int64_t nf, int64_t nt) const {
    if (owner < 0 || nt <= nf) return false;
    const int64_t L = bytes_.length();
    if (L <= 0) return false;
    const int64_t Lseg = h_.segment_end > 0 ? std::min(L, h_.segment_end) : L;
    const int64_t a = std::max<int64_t>(0, nf);
    const int64_t b = std::min<int64_t>(Lseg, nt);
    if (b <= a) return false;
    auto g = bytes_.first_gap(a, b);
    if (g.first >= g.second) return false;  // already resident: next_fetch clears instead of requesting
    const int64_t P = op_position();
    int64_t limit_end = h_.segment_end > 0 ? std::min(L, h_.segment_end) : L;
    const int64_t lim_ms = fetch_limit_ms_.load(std::memory_order_relaxed);
    const bool long_stream = L > kMaxResidentBytes;
    if (lim_ms > 0 || long_stream) {
        int64_t lim_frames = kMaxFrames24h;
        if (lim_ms > 0 && lim_ms <= kMaxFrames24h / 48) lim_frames = lim_ms * 48;
        int64_t until = 0;
        if (!track_checked_add(lim_ms > 0 ? lim_frames : P, lim_ms > 0 ? 0 : kLongWindowAhead, &until)) {
            until = kMaxFrames24h;
        }
        size_t cj = cluster_for_sample_locked(until);
        while (cj + 1 < h_.clusters.size() && cluster_start_locked(cj + 1) <= until) ++cj;
        if (cj + 1 < h_.clusters.size()) {
            limit_end = std::min(limit_end, h_.clusters[cj + 1].offset);
        } else if (!h_.have_cues && !h_.clusters.empty()) {
            const Cluster& last = h_.clusters.back();
            const int64_t frontier = last.end > last.offset ? std::min(L, last.end) : last.offset;
            limit_end = std::min(limit_end, frontier);
        }
    }
    return webm_scan_need_owner_allowed_locked(owner, limit_end);
}

Track::WebmDiscoverResult Track::webm_discover_successor_locked(size_t origin) {
    if (h_.have_cues || webm_no_more_clusters_) return WebmDiscoverResult::Resolved;
    if (origin >= h_.clusters.size()) return WebmDiscoverResult::Error;
    if (origin + 1 < h_.clusters.size()) return WebmDiscoverResult::Resolved;
    if (!h_.clusters[origin].parsed) return WebmDiscoverResult::NeedBytes;
    const int64_t origin_offset = h_.clusters[origin].offset;
    const int64_t last_end = h_.clusters[origin].end;
    if (last_end >= h_.segment_end) {
        webm_clear_scan_need_locked();
        webm_no_more_clusters_ = true;
        return WebmDiscoverResult::Resolved;
    }
    int64_t found = -1, nf = 0, nt = 0;
    WebmScanResult sr = webm_store_find_next_cluster(bytes_, last_end, h_.segment_end, &found, &nf, &nt);
    if (sr == WebmScanResult::NeedBytes) {
        webm_scan_need_from_ = nf;
        webm_scan_need_to_ = nt;
        // H6: retain ownership of the originating in-window cluster while structurally traversing any
        // intervening metadata (e.g. a legal Void) before the successor Cluster.
        webm_scan_need_owner_ = origin_offset;
        return WebmDiscoverResult::NeedBytes;
    }
    webm_clear_scan_need_locked();
    if (sr != WebmScanResult::Ok) {
        mark_error_locked(XC_ERR_FORMAT, "WebM cluster structure");
        return WebmDiscoverResult::Error;
    }
    if (found < 0) {
        webm_no_more_clusters_ = true;
        return WebmDiscoverResult::Resolved;
    }
    WebmClusterGeometry geo;
    sr = webm_store_cluster_geometry(bytes_, found, h_.segment_end, &geo, &nf, &nt);
    if (sr == WebmScanResult::NeedBytes) {
        webm_scan_need_from_ = nf;
        webm_scan_need_to_ = nt;
        webm_scan_need_owner_ = origin_offset;
        return WebmDiscoverResult::NeedBytes;
    }
    webm_clear_scan_need_locked();
    if (sr != WebmScanResult::Ok || geo.end <= found || geo.end > h_.segment_end) {
        mark_error_locked(XC_ERR_FORMAT, "WebM cluster structure");
        return WebmDiscoverResult::Error;
    }
    int64_t ms = 0;
    if (!webm_units_to_ms(geo.have_time ? static_cast<uint64_t>(geo.time_units) : 0, h_.timecode_scale, &ms)) {
        mark_error_locked(XC_ERR_FORMAT, "WebM cluster timecode");
        return WebmDiscoverResult::Error;
    }
    Cluster n;
    n.offset = found;
    n.end = geo.end;
    n.time_ms = ms;
    h_.clusters.push_back(n);
    return WebmDiscoverResult::Resolved;
}

bool Track::webm_try_parse_cluster_locked(size_t i) {
    if (i >= h_.clusters.size()) return false;
    Cluster& c = h_.clusters[i];
    if (c.parsed) return true;
    if (c.end > h_.segment_end) return false;
    if (c.end > 0 && c.end <= c.offset) {
        c.parsed = true;
        return true;
    }
    if (c.end > c.offset && !bytes_.has(c.offset, c.end)) return false;
    return ensure_parsed_locked(i);
}

bool Track::webm_prefix_offset_locked(size_t ci, size_t pi, bool include_target_lead, int64_t* offset,
                                      bool* audible_started, size_t* missing_cluster) {
    if (missing_cluster) *missing_cluster = kNoCluster;
    int64_t lead = 0;
    int64_t sum = 0;
    bool lead_seen = false;
    bool seen_audible = false;
    auto norm_lead = [](int64_t start) -> int64_t {
        return (start > 0 && start <= 48) ? start : 0;
    };
    auto accept_first_audible = [&](int64_t start) -> bool {
        if (!lead_seen) {
            // Hardening: malformed first audible packets beyond the 48-sample leading tolerance must fail
            // even when a cold seek lands directly on that packet or after it.
            if (start > 48) {
                mark_error_locked(XC_ERR_FORMAT, "unfillable timeline gap");
                return false;
            }
            lead_seen = true;
            lead = norm_lead(start);
        }
        return true;
    };
    const size_t upto = std::min(ci, h_.clusters.size());
    for (size_t j = 0; j < upto; ++j) {
        if (!webm_try_parse_cluster_locked(j)) {
            if (missing_cluster) *missing_cluster = j;
            return false;
        }
        const Cluster& c = h_.clusters[j];
        if (!c.pres_has_audible) continue;
        if (!accept_first_audible(c.pres_first_audible_start)) return false;
        sum += c.pres_trim_shift;
        seen_audible = true;
    }
    bool target_audible = false;
    if (ci < h_.clusters.size()) {
        if (!webm_try_parse_cluster_locked(ci)) {
            if (missing_cluster) *missing_cluster = ci;
            return false;
        }
        const auto& pk = h_.clusters[ci].packets;
        const size_t lim = std::min(pi, pk.size());
        for (size_t k = 0; k < lim; ++k) {
            const OpusPacket& p = pk[k];
            if (!webm_packet_audible(p)) continue;
            if (!accept_first_audible(p.start)) return false;
            sum += webm_packet_presentation_trim_shift(p);
            seen_audible = true;
        }
        if (include_target_lead && pi < pk.size()) {
            const OpusPacket& t = pk[pi];
            if (webm_packet_audible(t)) {
                target_audible = true;
                if (!accept_first_audible(t.start)) return false;
            }
        }
    }
    if (offset) *offset = lead + sum;
    if (audible_started) *audible_started = seen_audible || target_audible;
    if (webm_scan_need_owner_ >= 0) {
        for (size_t j = 0; j <= ci && j < h_.clusters.size(); ++j) {
            if (h_.clusters[j].offset == webm_scan_need_owner_) {
                webm_clear_scan_need_locked();
                break;
            }
        }
    }
    return true;
}

Track::WebmEndResult Track::webm_compute_exact_end_locked(int64_t* exact, size_t* missing_cluster) {
    if (missing_cluster) *missing_cluster = kNoCluster;
    if (!exact || h_.clusters.empty()) return WebmEndResult::Invalid;
    for (size_t rev = 0; rev < h_.clusters.size(); ++rev) {
        const size_t ci = h_.clusters.size() - 1 - rev;
        if (!webm_try_parse_cluster_locked(ci)) {
            if (missing_cluster) *missing_cluster = ci;
            return WebmEndResult::Missing;
        }
        const auto& pk = h_.clusters[ci].packets;
        for (size_t k = pk.size(); k > 0; --k) {
            const OpusPacket& p = pk[k - 1];
            const int64_t keep = webm_packet_keep_frames(p);
            if (!webm_packet_audible(p)) continue;  // trailing discarded / pre-skip-only packet
            int64_t off = 0;
            bool dummy = false;
            size_t miss = kNoCluster;
            if (!webm_prefix_offset_locked(ci, k - 1, true, &off, &dummy, &miss)) {
                if (missing_cluster) *missing_cluster = miss;
                return WebmEndResult::Missing;
            }
            const int64_t end = p.start - off + keep;
            if (end <= 0) return WebmEndResult::Invalid;
            *exact = end;
            return WebmEndResult::Proven;
        }
    }
    return WebmEndResult::Invalid;
}

void Track::publish_webm_exact_end_locked() {
    if (exact_end_) return;
    int64_t computed = 0;
    size_t missing = kNoCluster;
    const WebmEndResult res = webm_compute_exact_end_locked(&computed, &missing);
    if (res == WebmEndResult::Proven) {
        exact_end_ = true;
        webm_seq_active_ = false;
        webm_clear_scan_need_locked();
        const int64_t exact = std::max<int64_t>(1, computed);
        end_samples.store(exact, std::memory_order_release);
        orig.set_end(exact);
        inst.set_end(exact);
        host_inst.set_end(exact);
        return;
    }
    webm_seq_active_ = false;
    if (res == WebmEndResult::Missing) {
        // H3: schedule bounded backward discovery of the unavailable cluster; never latch a historical
        // decoder high-water mark as the exact endpoint without proof through physical EOF.
        webm_schedule_cluster_fetch_locked(missing);
        return;
    }
    // M2: complete presentation metadata exists and physical EOF was reached, but no audible sample does.
    webm_clear_scan_need_locked();
    mark_error_locked(XC_ERR_FORMAT, "no audible presentation");
}

void Track::validate_webm_cues_locked() {
    if (error_ || h_.cues_physical_validated) return;
    int64_t nf = 0, nt = 0;
    const WebmCueValidation v = webm_store_validate_cues(bytes_, &h_, &webm_cue_val_state_, &nf, &nt);
    if (v == WebmCueValidation::Invalid) {
        mark_error_locked(XC_ERR_FORMAT, "WebM cues disagree with physical Clusters");
        return;
    }
    if (v == WebmCueValidation::Incomplete) {
        webm_cue_val_need_from_ = nf;
        webm_cue_val_need_to_ = nt;
        return;
    }
    webm_cue_val_need_from_ = webm_cue_val_need_to_ = 0;
}

void Track::maybe_validate_webm_cues_locked(int64_t fed_a, int64_t fed_b) {
    if (error_ || !header_done_.load(std::memory_order_relaxed) ||
        kind_.load(std::memory_order_relaxed) != kKindWebm || !h_.have_cues || h_.cues_physical_validated) {
        return;
    }
    if (fed_b <= fed_a) return;
    if (webm_cue_val_state_.started) {
        const int64_t nfa = webm_cue_val_need_from_;
        const int64_t ntb = webm_cue_val_need_to_;
        if (ntb > nfa && !(fed_a < ntb && fed_b > nfa)) return;
    }
    validate_webm_cues_locked();
}

bool Track::next_fetch_mp4_locked(int32_t max_len, int64_t* from, int64_t* to) {
    const int64_t L = bytes_.length();
    const int64_t maxl = max_len > 0 ? max_len : 256 * 1024;
    auto emit_gap = [&](int64_t a, int64_t b) -> bool {
        if (a < 0 || b > L || a >= b) return false;
        auto g = bytes_.first_gap(a, b);
        if (g.first >= g.second) return false;
        *from = g.first;
        int64_t cap = std::min<int64_t>(L, std::min<int64_t>(g.second, g.first + maxl));
        if (cap <= *from) cap = std::min<int64_t>(L, *from + 1);
        *to = cap;
        return *to > *from;
    };
    // 1. Explicit missing parse/AU ranges with independent owner lifetimes (H12): decoder consumption
    // need first, then the fetch/parser read-ahead need (full range checked for the real first gap, so a
    // prefilled AU prefix longer than max_len still exposes the missing suffix).
    if (dec_need_to_ > dec_need_from_) {
        if (emit_gap(dec_need_from_, std::min<int64_t>(L, dec_need_to_))) return true;
        dec_need_from_ = dec_need_to_ = 0;
    }
    if (fetch_need_to_ > fetch_need_from_) {
        if (emit_gap(fetch_need_from_, std::min<int64_t>(L, fetch_need_to_))) return true;
        fetch_need_from_ = fetch_need_to_ = 0;
    }
    // H12/R4: if the decoder already owns a resident pinned range, defer speculative read-ahead until the
    // decoder thread consumes it. Otherwise probe_window prefetch and the decoder pin can repeatedly evict
    // each other across a forced gap on a >48 MiB resource (one redundant fetch per decoded AU).
    if (dec_pin_valid_) {
        const int64_t da = std::max<int64_t>(0, dec_pin_from_);
        const int64_t db = std::min<int64_t>(L, dec_pin_to_);
        if (db > da && bytes_.has(da, db)) return false;
    }
    const Mp4Info& mi = mp4_.info();
    int64_t P = op_position();
    if (P < 0) P = 0;
    if (P > kMaxFrames24h) P = kMaxFrames24h;
    const int64_t lead = mi.lead_silence_frames48;
    const int64_t mediaP = P > lead ? P - lead : 0;
    const int64_t rate = mi.sample_rate > 0 ? mi.sample_rate : 48000;
    const int64_t preroll = (4 * 1024 * 48000 + rate - 1) / rate + 1088;
    const int64_t lookahead = (3 * 1024 * 48000 + rate - 1) / rate + 512;
    const bool proven = aac_length_proven_;
    const int64_t proven_end = aac_media_frames_;
    const int64_t lim_ms = fetch_limit_ms_.load(std::memory_order_relaxed);
    const bool long_stream = L > kMaxResidentBytes;
    auto clamp_limit = [&](int64_t f) -> int64_t {
        if (f < 0) f = 0;
        if (proven && f > proven_end + lookahead) f = proven_end + lookahead;
        if (f > kMaxFrames24h) f = kMaxFrames24h;
        return f;
    };
    int64_t cur_from = 0, cur_to = 0;
    if (lim_ms > 0) {
        cur_from = 0;
        int64_t lim_frames = kMaxFrames24h;
        if (lim_ms <= kMaxFrames24h / 48) lim_frames = lim_ms * 48;
        cur_to = lim_frames;
        // Never use an unproven mvhd/sidx estimate as a hard fetch ceiling (H11): only a proven edit/table
        // length bounds the preload window.
        if (proven) cur_to = std::min(cur_to, proven_end + lookahead);
    } else if (long_stream) {
        cur_from = std::max<int64_t>(0, mediaP - preroll);
        cur_to = mediaP + kLongWindowAhead;
        if (proven) cur_to = std::min(cur_to, proven_end + lookahead);
    } else {
        cur_from = std::max<int64_t>(0, mediaP - preroll);
        if (proven) cur_to = proven_end + lookahead;
        else cur_to = mediaP + kLongWindowAhead;
    }
    cur_to = clamp_limit(cur_to);
    if (cur_to < cur_from) cur_to = cur_from;
    if (cur_to > cur_from) {
        // R4: shrink the prefetch window using the same page-aware rounded interval budget (including
        // page zero), not a raw byte delta that can keep 192 pages plus pinned page zero.
        for (int iter = 0; iter < 32 && cur_to > cur_from; ++iter) {
            int64_t a = 0, b = 0;
            if (!mp4_.au_byte_span(bytes_, cur_from, cur_to, &a, &b)) break;
            if (fits_pages_locked(a, b)) break;
            const int64_t mid = cur_from + (cur_to - cur_from) / 2;
            if (mid <= cur_from) break;
            cur_to = mid;
        }
    }
    auto probe_window = [&](int64_t from_f, int64_t to_f, bool optional, bool* terminal) -> bool {
        *terminal = false;
        if (to_f <= from_f) return false;
        if (optional) {
            // Defer optional backfill unless its interval (and any active pin) fits the page budget
            // together with the current window; no speculative fetch that cannot be retained.
            int64_t sa = 0, sb = 0;
            if (!mp4_.au_byte_span(bytes_, from_f, to_f, &sa, &sb) || sb <= sa) return false;
            if (!fits_pages_locked(sa, sb)) return false;
            int64_t pa = 0, pb = 0;
            if (current_pins_locked(&pa, &pb) && !fits_pages_locked(std::min(sa, pa), std::max(sb, pb))) {
                return false;
            }
        }
        int64_t mo = -1, me = -1;
        Need n;
        ReadResult r = ReadResult::Invalid;
        // Yield is a CPU-only continuation: retry a small bounded number of times, never fabricate a byte
        // request and never close the track. If the ceiling is still active defer to the next scheduler call.
        for (int yield_retries = 0; yield_retries < 8; ++yield_retries) {
            n = Need{};
            r = mp4_.first_missing(bytes_, from_f, to_f, &mo, &me, n);
            if (r != ReadResult::Yield) break;
        }
        if (r == ReadResult::Yield) return false;
        if (r == ReadResult::NeedBytes) {
            note_fetch_need_locked(n);
            if (n.valid() && n.to > n.from && n.to <= L) {
                if (emit_gap(n.from, n.to)) return true;
            }
            return false;
        }
        if (r == ReadResult::Invalid || r == ReadResult::Unsupported) {
            // R29: terminal demux/map errors are format failures in both fetch and decode paths; state
            // errors are reserved for runtime/session loss.
            mark_error_locked(XC_ERR_FORMAT, "MP4 read-ahead failed");
            *terminal = true;
            return false;
        }
        if (r != ReadResult::Ready) return false;
        if (mo >= 0) {
            if (!optional) {
                // Pin at least the first missing AU's bytes (bounded by max AU + partial page) so feed()
                // retention cannot evict them before decode uses them.
                set_fetch_pin_locked(mo, std::min<int64_t>(me, mo + kMaxAacAuPin));
            }
            return emit_gap(mo, me);
        }
        // Fetch/parser consumed its window with no missing range; clear only the fetch pin (never the
        // decoder pin owned by decode_some).
        clear_fetch_pin_locked();
        return false;
    };
    // 2. Current preroll/decode window first.
    bool terminal = false;
    if (probe_window(cur_from, cur_to, false, &terminal)) return true;
    if (terminal) return false;
    // 3. For long streams, backfill the 60 s behind window only after the current preroll window is present.
    if (long_stream && lim_ms <= 0) {
        const int64_t back_from = mediaP > kLongWindowBehind ? mediaP - kLongWindowBehind : 0;
        const int64_t back_to = cur_from;
        if (back_to > back_from) {
            int64_t ua = 0, ub = 0;
            bool fit = mp4_.au_byte_span(bytes_, back_from, cur_to, &ua, &ub) && ub > ua &&
                       fits_pages_locked(ua, ub);
            int64_t pa = 0, pb = 0;
            if (fit && current_pins_locked(&pa, &pb)) {
                fit = fits_pages_locked(std::min(ua, pa), std::max(ub, pb));
            }
            if (fit && probe_window(back_from, back_to, true, &terminal)) return true;
        }
    }
    return false;
}

bool Track::next_fetch(int32_t max_len, int64_t* from, int64_t* to) {
    if (max_len <= 0) max_len = 256 * 1024;
    std::lock_guard<std::mutex> lk(mu_);
    if (error_) return false;
    // Local mode: no byte range is ever requested (no HTTP / Java refeeding); the loader polls info().error.
    if (kind_.load(std::memory_order_acquire) == kKindLocal) return false;
    const int64_t L = bytes_.length();
    auto emit = [&](IntervalSet::Range g) {
        *from = g.first;
        *to = std::min(g.second, g.first + max_len);
        return true;
    };
    if (!header_done_.load(std::memory_order_relaxed)) {
        if (header_retry_pending_) {
            // A previous MP4 header parse yielded at the CPU work ceiling; resume it on this wake without
            // consuming or fabricating a byte request.
            header_retry_pending_ = false;
            try_header_locked();
            if (error_) return false;
            if (header_retry_pending_) return false;  // still CPU-suspended: defer, never request bytes
        }
        if (!header_done_.load(std::memory_order_relaxed)) {
            int64_t range_to = std::max(need_to_, need_from_ + 1);
            if (range_to > L) range_to = L;
            if (range_to <= need_from_) return false;
            auto g = bytes_.first_gap(need_from_, range_to);
            if (g.first < g.second) {
                *from = g.first;
                int64_t cap = std::min<int64_t>(L, std::min<int64_t>(g.second, g.first + max_len));
                if (cap <= *from) cap = std::min<int64_t>(L, *from + 1);
                *to = cap;
                return *to > *from;
            }
            return false;
        }
    }
    if (kind_.load(std::memory_order_acquire) == kKindMp4) return next_fetch_mp4_locked(max_len, from, to);
    // H10/M8/H1: only the bounded structural bytes required by the active decoder boundary (e.g. the
    // next cluster header that terminates an unknown-size cluster, or trailing metadata) may be requested
    // outside the audio preload window. Cue validation is opportunistic on fed bytes and never pulls
    // unrelated future clusters ahead of audio.
    auto emit_webm_need = [&](int64_t& nf, int64_t& nt) -> bool {
        if (nt <= nf) return false;
        const int64_t Lseg = h_.segment_end > 0 ? std::min<int64_t>(L, h_.segment_end) : L;
        const int64_t a = std::max<int64_t>(0, nf);
        const int64_t b = std::min<int64_t>(Lseg, nt);
        if (b <= a) {
            nf = nt = 0;
            webm_scan_need_owner_ = -1;
            return false;
        }
        auto g = bytes_.first_gap(a, b);
        if (g.first < g.second) {
            *from = g.first;
            int64_t cap = std::min<int64_t>(L, std::min<int64_t>(g.second, g.first + max_len));
            if (cap <= *from) cap = std::min<int64_t>(L, *from + 1);
            *to = cap;
            return *to > *from;
        }
        nf = nt = 0;
        webm_scan_need_owner_ = -1;
        return false;
    };
    if (h_.clusters.empty()) return false;
    const int64_t P = op_position();
    // H10/M8: initial playback must fetch the physical first cluster even when short Opus clusters share
    // the same provisional start time around pre-skip.
    size_t ci = P <= kFetchBack ? 0 : cluster_for_sample_locked(P - kFetchBack);
    int64_t start = h_.clusters[ci].offset;
    int64_t limit_end = h_.segment_end > 0 ? std::min(L, h_.segment_end) : L;
    const int64_t lim_ms = fetch_limit_ms_.load(std::memory_order_relaxed);
    const bool long_stream = L > kMaxResidentBytes;
    if (lim_ms > 0 || long_stream) {
        int64_t lim_frames = kMaxFrames24h;
        if (lim_ms > 0 && lim_ms <= kMaxFrames24h / 48) lim_frames = lim_ms * 48;
        int64_t until = 0;
        if (!track_checked_add(lim_ms > 0 ? lim_frames : P, lim_ms > 0 ? 0 : kLongWindowAhead, &until)) {
            until = kMaxFrames24h;
        }
        // H4/H5/H6: without Cues the cluster list is discovered incrementally. Parse/discover only resident
        // clusters up to (and one past) the preload limit, then bound fetch requests to the discovered
        // frontier. While the physical boundary of the next cluster is unresolved, service its bounded
        // structural scan request instead of speculating across the rest of the file.
        if (!h_.have_cues) {
            for (int guard = 0; guard < 8192; ++guard) {
                if (h_.clusters.empty()) break;
                const size_t last = h_.clusters.size() - 1;
                if (cluster_start_locked(last) > until) break;
                if (!h_.clusters[last].parsed && !ensure_parsed_locked(last)) break;
                if (webm_no_more_clusters_) break;
                if (h_.clusters[last].end >= h_.segment_end) {
                    webm_clear_scan_need_locked();
                    webm_no_more_clusters_ = true;
                    break;
                }
                const size_t before = h_.clusters.size();
                const WebmDiscoverResult dr = webm_discover_successor_locked(last);
                if (dr == WebmDiscoverResult::Error) return false;
                if (dr != WebmDiscoverResult::Resolved) break;
                if (h_.clusters.size() == before) break;
            }
        }
        size_t cj = cluster_for_sample_locked(until);
        // The limit endpoint still covers every following cluster whose (possibly provisional) start is
        // inside the window, including tied short clusters around pre-skip.
        while (cj + 1 < h_.clusters.size() && cluster_start_locked(cj + 1) <= until) ++cj;
        if (cj + 1 < h_.clusters.size()) {
            limit_end = std::min(limit_end, h_.clusters[cj + 1].offset);
        } else if (!h_.have_cues) {
            const Cluster& last = h_.clusters.back();
            // Unresolved geometry (end == 0) has no proven physical frontier: cap at the cluster header start
            // and rely on the bounded structural request below.
            const int64_t frontier = last.end > last.offset ? std::min(L, last.end) : last.offset;
            limit_end = std::min(limit_end, frontier);
        }
    }
    // H1: explicit decoder-required structural/prefix metadata has priority over speculative payload fill,
    // matching next_fetch_mp4_locked's dec_need_ priority. The owner guard still bounds uncued streams.
    if (webm_scan_need_owner_ >= 0 &&
        webm_scan_need_owner_allowed_locked(webm_scan_need_owner_, limit_end) &&
        emit_webm_need(webm_scan_need_from_, webm_scan_need_to_)) {
        return true;
    }
    auto g = bytes_.first_gap(start, limit_end);
    if (g.first < g.second) return emit(g);
    // The in-window audio is resident: now service a bounded active-boundary structural header request
    // only when its owning cluster is inside the preload window. A boundary header just past limit_end
    // (terminating an in-window unknown-size cluster) is still owned by that in-window cluster.
    if (webm_scan_need_owner_ >= 0 &&
        webm_scan_need_owner_allowed_locked(webm_scan_need_owner_, limit_end) &&
        emit_webm_need(webm_scan_need_from_, webm_scan_need_to_)) {
        return true;
    }
    if (lim_ms > 0) return false;
    // Everything from the playhead on is here: fill in the beginning (whole song in RAM, a few MB).
    int64_t back_from = long_stream ? h_.clusters[cluster_for_sample_locked(std::max<int64_t>(0, P - kLongWindowBehind))].offset : 0;
    g = bytes_.first_gap(back_from, start);
    if (g.first < g.second) return emit(g);
    // Trailing bytes after the last cluster (Tags etc.) are not needed.
    return false;
}

void Track::publish_aac_end_locked(int64_t exact) {
    if (exact_end_) return;
    exact_end_ = true;
    if (exact < 1) exact = 1;
    orig.set_end(exact);
    inst.set_end(exact);
    host_inst.set_end(exact);
    end_samples.store(exact, std::memory_order_release);
}

// A consumed AAC access unit whose PCM publication was rejected as stale must invalidate decoder
// continuation state; otherwise the next pass submits the same AU twice to the MF decoder. Clearing
// aac_dec_valid_ forces the next pass through ctx->reset() and relocation from media preroll.
void Track::invalidate_aac_continuation_locked() {
    aac_pending_au_ = false;
    aac_dec_valid_ = false;
    aac_stream_done_ = false;
    aac_next_out48_ = -1;
}

bool Track::ensure_silence_locked(int64_t from, int64_t to, int64_t lead, bool* done,
                                  const DecodeSnapshot* snap) {
    // Fills leading empty-edit silence from the containing mixer block boundary so the block across the
    // lead/media join is complete after a cold non-grid seek (H12).
    if (done) *done = false;
    if (lead <= 0 || from >= lead) return true;
    int64_t need = orig.first_missing(from, to);
    if (need >= to) {
        if (done) *done = true;
        return true;
    }
    if (need >= lead) return true;
    const int64_t block_start = (need / PcmStore::kBlock) * PcmStore::kBlock;
    int64_t rounded_to = to;
    if (to <= INT64_MAX - PcmStore::kBlock) {
        rounded_to = ((to + PcmStore::kBlock - 1) / PcmStore::kBlock) * PcmStore::kBlock;
    }
    const int64_t e = std::min<int64_t>(lead, rounded_to);
    int64_t s = block_start;
    std::vector<int16_t> zeros(48000 * 2, 0);
    while (s < e) {
        const int64_t n = std::min<int64_t>(e - s, 48000);
        bool wrote = false;
        if (snap) {
            SnapValidateCtx ctx{this, snap};
            wrote = orig.write_if(s, zeros.data(), n, &snap_validate_cb, &ctx);
            if (!wrote && !op_matches(*snap)) return false;
        } else {
            wrote = orig.write(s, zeros.data(), n);
        }
        if (!wrote) break;
        s += n;
    }
    if (done) *done = (orig.first_missing(from, to) >= to);
    return true;
}

bool Track::decode_some_mp4_locked(int64_t from, int64_t to, int max_packets, DecoderContext* ctx,
                                   const DecodeSnapshot* snap) {
    bool hit_need = false;
    bool stale_write = false;
    auto finish_pass = [&](bool result) -> bool {
        if (!hit_need) {
            // Decoder owns and clears only its own pin; never touch the fetch/parser read-ahead pin (H12).
            clear_dec_pin_locked();
            if (dec_need_to_ > dec_need_from_ && bytes_.has(dec_need_from_, dec_need_to_)) {
                dec_need_from_ = dec_need_to_ = 0;
            }
        }
        return result;
    };
    try {
        if (!ctx) {
            // Worker failure / missing context is a late typed track error, never silence-ready or a crash.
            mark_error_locked(XC_ERR_STATE, "decoder context unavailable");
            return finish_pass(false);
        }
        const Mp4Info& mi = mp4_.info();
        const int64_t end = end_samples.load(std::memory_order_relaxed);
        to = std::min(to, end);
        from = std::max<int64_t>(0, from);
        if (from >= to) return finish_pass(false);
        const int64_t lead = mi.lead_silence_frames48;
        // R27: a request ending inside the mixed leading-silence/media join block still expects that
        // mixer block to become ready; extend the effective work target to the block end (real media,
        // never post-lead silence; clamped to the final end).
        if (lead > 0) {
            const int64_t join_start = (lead / PcmStore::kBlock) * PcmStore::kBlock;
            if (lead > join_start) {
                const int64_t join_end = join_start + PcmStore::kBlock;
                if (from < join_end && to > join_start && to < join_end) {
                    to = std::min<int64_t>(end, join_end);
                }
            }
        }
        int64_t need = orig.first_missing(from, to);
        if (need >= to) return finish_pass(false);
        if (lead > 0 && need < lead) {
            bool done = false;
            if (!ensure_silence_locked(from, to, lead, &done, snap)) {
                if (snap && !op_matches(*snap)) return finish_pass(false);
                return finish_pass(false);
            }
            if (done) return finish_pass(true);
            need = orig.first_missing(from, to);
            if (need >= to) return finish_pass(true);
        }
        if (need < lead) return finish_pass(false);
        const int64_t block_start_track = (need / PcmStore::kBlock) * PcmStore::kBlock;
        const int64_t media_target = block_start_track > lead ? block_start_track - lead : 0;
        // If the target block crosses the lead/media join, fill the silence prefix from its block start.
        if (lead > 0 && block_start_track < lead) {
            int64_t s = block_start_track;
            std::vector<int16_t> zeros(static_cast<size_t>(std::min<int64_t>(lead - s, 48000)) * 2, 0);
            while (s < lead) {
                const int64_t n = std::min<int64_t>(lead - s, 48000);
                bool wrote = false;
                if (snap) {
                    SnapValidateCtx ctx{this, snap};
                    wrote = orig.write_if(s, zeros.data(), n, &snap_validate_cb, &ctx);
                    if (!wrote && !op_matches(*snap)) return finish_pass(false);
                } else {
                    wrote = orig.write(s, zeros.data(), n);
                }
                if (!wrote) break;
                s += n;
            }
        }
        AacConfig cfg;
        cfg.sample_rate = mi.sample_rate;
        cfg.channels = mi.channels;
        std::memcpy(cfg.asc, mi.asc, mi.asc_len);
        cfg.asc_len = mi.asc_len;
        const bool exact_length = aac_length_proven_ && aac_media_frames_ > 0;
        const int64_t ctx_presentation_frames = exact_length ? aac_media_frames_ : 0;
        if (!ctx->configured()) {
            std::string err;
            const int64_t origin_src = mp4_.trim_origin_source_frames();
            const double origin_override = origin_src >= 0 ? static_cast<double>(origin_src) : -1.0;
            if (!ctx->configure(cfg, mi.trim_start_ticks, mi.timescale, ctx_presentation_frames, &err,
                                origin_override)) {
                mark_error_locked(ctx->error_kind() == DecoderErrorKind::Runtime ? XC_ERR_STATE : XC_ERR_FORMAT,
                                  err.empty() ? "AAC configure failed" : err.c_str());
                return finish_pass(false);
            }
        }
        bool need_reset = false;
        bool backward_reset = false;
        if (ctx->instance_id() != aac_ctx_instance_) {
            // M4: a newly bound/recreated context must reset and relocate from preroll.
            aac_ctx_instance_ = ctx->instance_id();
            need_reset = true;
        }
        if (!aac_dec_valid_ || aac_stream_done_) {
            need_reset = true;
        } else if (aac_next_out48_ < 0) {
            if (block_start_track != aac_discard_below_) need_reset = true;
        } else if (need < aac_next_out48_ || need > aac_next_out48_ + 2 * kSampleRate) {
            // orig.first_missing reports exact written frames (not block-rounded readiness), so any need
            // before the produced cursor is a real backward hole and must reset immediately (L-D).
            need_reset = true;
            backward_reset = need < aac_next_out48_;
        }
        if (backward_reset) {
            // H5: terminate a repeated reset that fails to fill the same leading gap instead of spinning.
            if (mp4_gap_need_ == need) {
                if (++mp4_gap_repeats_ >= 2) {
                    mark_error_locked(XC_ERR_FORMAT, "unfillable presentation gap");
                    return finish_pass(false);
                }
            } else {
                mp4_gap_need_ = need;
                mp4_gap_repeats_ = 1;
            }
        } else if (!need_reset) {
            mp4_gap_need_ = -1;
            mp4_gap_repeats_ = 0;
        }
        if (need_reset) {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            if (aac_stale_reset_pending_) {
                g_track_test_stale_aac_resets.fetch_add(1, std::memory_order_acq_rel);
                aac_stale_reset_pending_ = false;
            }
#endif
            ctx->reset();
            aac_dec_valid_ = false;
            aac_stream_done_ = false;
            aac_pending_au_ = false;
            aac_next_out48_ = -1;
            aac_discard_below_ = block_start_track;
            const int64_t rate = mi.sample_rate;
            // Preroll before the presentation target on the absolute media timeline (retains pre-trim AUs and
            // filter/MFT history, H13).
            int64_t preroll_ticks = 0;
            if (!track_src_to_ticks(4 * 1024 + 128, mi.timescale, rate, &preroll_ticks)) {
                mark_error_locked(XC_ERR_FORMAT, "preroll overflow");
                return finish_pass(false);
            }
            int64_t media_block_ticks = 0;
            if (!mp4_frames48_to_ticks(media_target, mi.timescale, &media_block_ticks)) {
                mark_error_locked(XC_ERR_FORMAT, "tick overflow");
                return finish_pass(false);
            }
            int64_t target_tick = 0;
            if (!track_checked_add(mi.trim_start_ticks, media_block_ticks, &target_tick)) {
                mark_error_locked(XC_ERR_FORMAT, "tick overflow");
                return finish_pass(false);
            }
            const int64_t start_tick = target_tick > preroll_ticks ? target_tick - preroll_ticks : 0;
            AccessUnit au;
            Need n;
            for (int yield_retries = 0;;) {
                n = Need{};
                ReadResult r = mp4_.locate_media_tick(bytes_, start_tick, au, n);
                if (r == ReadResult::Yield) {
                    // CPU-only continuation (per-call work ceiling): bounded retry loop, never an error.
                    if (++yield_retries <= 8) continue;
                    return finish_pass(false);
                }
                if (r == ReadResult::NeedBytes) {
                    note_dec_need_locked(n);
                    hit_need = true;
                    return finish_pass(false);
                }
                if (r != ReadResult::Ready) {
                    const int code = (r == ReadResult::Unsupported || r == ReadResult::Invalid) ? XC_ERR_FORMAT
                                                                                               : XC_ERR_STATE;
                    mark_error_locked(code, mp4_.last_error().empty() ? "mp4 locate failed" : mp4_.last_error().c_str());
                    return finish_pass(false);
                }
                break;
            }
            // H5: locate_media_tick() proves the first physical fragment and may establish an exact
            // source-frame edit origin that was only a rounded tick at configure() time. Anchor the decoder
            // before the first decode_au().
            const int64_t proven_origin = mp4_.trim_origin_source_frames();
            if (proven_origin >= 0) ctx->set_origin_source_frames(proven_origin);
            aac_au_ = au;
            const int64_t src_pos = mp4_.last_au_source_pos();
            aac_au_src_pos_ = src_pos >= 0 ? src_pos : -1;
            aac_pending_au_ = true;
            aac_dec_valid_ = true;
        }
        const bool reset_this_pass = need_reset;
        bool saw_first_chunk = false;
        bool leading_gap_unfillable = false;
        int done = 0;
        bool wrote = false;
        bool write_failed = false;
        if (max_packets <= 0) max_packets = 1;
        const int64_t rate = mi.sample_rate;
        bool force_finish = false;
        int64_t stop_tick = 0;
        if (exact_length) {
            int64_t media_ticks = 0;
            int64_t end_tick = 0;
            if (!mp4_frames48_to_ticks(aac_media_frames_, mi.timescale, &media_ticks) ||
                !track_checked_add(mi.trim_start_ticks, media_ticks, &end_tick)) {
                mark_error_locked(XC_ERR_FORMAT, "edit boundary overflow");
                return finish_pass(false);
            }
            int64_t lookahead_ticks = 0;
            if (!track_src_to_ticks(3 * 1024 + 256, mi.timescale, rate, &lookahead_ticks) ||
                !track_checked_add(end_tick, lookahead_ticks, &stop_tick)) {
                mark_error_locked(XC_ERR_FORMAT, "edit boundary overflow");
                return finish_pass(false);
            }
        }
        int64_t deferred_tail_limit = -1;
        if (!exact_length && mp4_.has_deferred_itun_trim()) {
            const int64_t cand = mp4_.deferred_itun_frames48();
            if (cand > 0) {
                if (cand > kMaxFrames24h - lead) {
                    mark_error_locked(XC_ERR_FORMAT, "iTunSMPB presentation too long");
                    return finish_pass(false);
                }
                deferred_tail_limit = lead + cand;
                if (deferred_tail_limit > orig.capacity()) deferred_tail_limit = orig.capacity();
            }
        }
        auto write_chunk = [&](const std::vector<int16_t>& chunk, int64_t start_frame) -> bool {
            if (chunk.empty()) return false;
            const int64_t track_start = lead + start_frame;
            const int64_t frames = static_cast<int64_t>(chunk.size() / 2);
            if (reset_this_pass && !saw_first_chunk) {
                saw_first_chunk = true;
                // H5: after a reset the very first decoder output must start at or before the first
                // missing presentation frame; otherwise the leading gap is permanently unfillable.
                if (track_start > need) leading_gap_unfillable = true;
            }
            int64_t ws = std::max(track_start, aac_discard_below_);
            const int64_t cap = orig.capacity();
            if (deferred_tail_limit >= 0 && track_start >= deferred_tail_limit) {
                // H7: withhold unproven trailing padding beyond the candidate iTunSMPB end until EOF proves it.
                return false;
            }
            if (track_start + frames > cap) write_failed = true;  // unproven presentation exceeded safe capacity
            int64_t we = std::min<int64_t>(track_start + frames, cap);
            if (deferred_tail_limit >= 0 && we > deferred_tail_limit) we = deferred_tail_limit;
            if (ws < 0) ws = 0;
            bool w = false;
            if (we > ws) {
                if (snap) {
                    SnapValidateCtx ctx{this, snap};
                    w = orig.write_if(ws, chunk.data() + (ws - track_start) * 2, we - ws, &snap_validate_cb,
                                      &ctx);
                    if (!w && !op_matches(*snap)) {
                        stale_write = true;
                        aac_stale_reset_pending_ = true;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
                        g_track_test_stale_pcm_rejects.fetch_add(1, std::memory_order_acq_rel);
#endif
                        invalidate_aac_continuation_locked();
                        return false;
                    }
                } else {
                    w = orig.write(ws, chunk.data() + (ws - track_start) * 2, we - ws);
                }
                if (!w) write_failed = true;
            }
            int64_t next_end = track_start + frames;
            if (deferred_tail_limit >= 0 && next_end > deferred_tail_limit) next_end = deferred_tail_limit;
            if (next_end > aac_next_out48_) aac_next_out48_ = next_end;
            return w;
        };
        auto finish_decode = [&](bool* ok) -> bool {
            *ok = false;
            if (!aac_stream_done_) {
                aac_pcm_chunk_.clear();
                int64_t start = 0;
                bool got = false;
                if (!ctx->finish(aac_pcm_chunk_, &start, &got)) {
                    mark_error_locked(ctx->error_kind() == DecoderErrorKind::Runtime ? XC_ERR_STATE : XC_ERR_FORMAT,
                                      ctx->error().empty() ? "MF drain failed" : ctx->error().c_str());
                    return false;
                }
                aac_stream_done_ = true;
                if (got) wrote = write_chunk(aac_pcm_chunk_, start) || wrote;
                if (stale_write) return false;
                if (leading_gap_unfillable) {
                    mark_error_locked(XC_ERR_FORMAT, "unfillable presentation gap");
                    return false;
                }
                if (write_failed) {
                    mark_error_locked(XC_ERR_STATE, "decoded presentation exceeds PCM capacity");
                    return false;
                }
                int64_t exact = 0;
                if (exact_length) {
                    const int64_t expected = lead + aac_media_frames_;
                    if (aac_next_out48_ < expected) {
                        mark_error_locked(XC_ERR_FORMAT, "media shorter than presentation/edit length");
                        return false;
                    }
                    exact = expected;
                } else if (aac_deferred_itun_) {
                    // R11/H6: reconcile the deferred fragmented iTunSMPB only after complete physical
                    // metadata validation (all fragments, not just discovered/cold-seek slots) proved the
                    // full sample total; playback and cached probe now both trim or both reject.
                    if (!aac_eof_metadata_done_) {
                        mark_error_locked(XC_ERR_FORMAT, "iTunSMPB metadata validation incomplete");
                        return false;
                    }
                    const int64_t total_end = mp4_.fragmented_total_end_ticks();
                    if (total_end <= 0) {
                        mark_error_locked(XC_ERR_FORMAT, "iTunSMPB media end unknown");
                        return false;
                    }
                    int64_t pf48 = 0, pend = 0;
                    ReadResult rr = mp4_.reconcile_fragmented_eof(total_end, &pf48, &pend);
                    if (rr != ReadResult::Ready) {
                        mark_error_locked(XC_ERR_FORMAT, mp4_.last_error().empty()
                                                               ? "iTunSMPB inconsistent media length"
                                                               : mp4_.last_error().c_str());
                        return false;
                    }
                    if (pf48 <= 0) {
                        mark_error_locked(XC_ERR_FORMAT, "empty iTunSMPB presentation");
                        return false;
                    }
                    const int64_t expected = lead + pf48;
                    if (expected > orig.capacity()) {
                        mark_error_locked(XC_ERR_STATE, "iTunSMPB presentation exceeds PCM capacity");
                        return false;
                    }
                    if (aac_next_out48_ < expected) {
                        mark_error_locked(XC_ERR_FORMAT, "media shorter than iTunSMPB presentation length");
                        return false;
                    }
                    exact = expected;
                } else {
                    if (aac_next_out48_ <= 0) {
                        mark_error_locked(XC_ERR_FORMAT, "no decoded audio at EOF");
                        return false;
                    }
                    if (aac_next_out48_ > orig.capacity()) {
                        mark_error_locked(XC_ERR_STATE, "decoded presentation exceeds PCM capacity");
                        return false;
                    }
                    exact = aac_next_out48_;
                }
                if (exact <= 0) {
                    mark_error_locked(XC_ERR_FORMAT, "empty presentation");
                    return false;
                }
                publish_aac_end_locked(exact);
            }
            *ok = true;
            return true;
        };
        int next_yield_retries = 0;
        while (done < max_packets && !force_finish) {
            if (!aac_pending_au_) {
                AccessUnit au_next;
                Need n;
                ReadResult r = ReadResult::Invalid;
                for (;;) {
                    n = Need{};
                    r = mp4_.next(bytes_, au_next, n);
                    if (r == ReadResult::Yield && ++next_yield_retries <= 8) continue;
                    break;
                }
                if (r == ReadResult::Yield) return finish_pass(done > 0 || wrote);
                if (r == ReadResult::NeedBytes) {
                    note_dec_need_locked(n);
                    hit_need = true;
                    break;
                }
                if (r == ReadResult::End) {
                    if (aac_deferred_itun_ && !aac_eof_metadata_done_) {
                        // H6/H7: prove the complete physical fragment timeline before committing deferred
                        // trim or draining the MFT. NeedBytes/Yield leave the decoder context untouched so
                        // the next pass resumes exactly here once metadata bytes/CPU are available.
                        for (int meta_yields = 0; meta_yields < 8; ++meta_yields) {
                            Need vn{};
                            ReadResult vr = mp4_.validate_all(bytes_, vn);
                            if (vr == ReadResult::Yield) continue;
                            if (vr == ReadResult::NeedBytes) {
                                note_dec_need_locked(vn);
                                hit_need = true;
                                return finish_pass(false);
                            }
                            if (vr != ReadResult::Ready) {
                                mark_error_locked(XC_ERR_FORMAT,
                                                  mp4_.last_error().empty() ? "MP4 metadata validation failed"
                                                                            : mp4_.last_error().c_str());
                                return finish_pass(false);
                            }
                            aac_eof_metadata_done_ = true;
                            if (mp4_.presentation_length_exact() && mp4_.media_frames48() > 0) {
                                aac_length_proven_ = true;
                                aac_media_frames_ = mp4_.media_frames48();
                            }
                            break;
                        }
                        if (!aac_eof_metadata_done_) return finish_pass(done > 0 || wrote);  // CPU-only deferral
                    }
                    bool ok = false;
                    finish_decode(&ok);
                    if (!ok) return finish_pass(false);
                    break;
                }
                if (r != ReadResult::Ready) {
                    const int code = (r == ReadResult::Unsupported || r == ReadResult::Invalid) ? XC_ERR_FORMAT
                                                                                               : XC_ERR_STATE;
                    mark_error_locked(code, mp4_.last_error().empty() ? "mp4 next failed" : mp4_.last_error().c_str());
                    return finish_pass(false);
                }
                aac_au_ = au_next;
                const int64_t src_pos = mp4_.last_au_source_pos();
                aac_au_src_pos_ = src_pos >= 0 ? src_pos : -1;
                aac_pending_au_ = true;
            }
            const AccessUnit& au = aac_au_;
            if (exact_length && au.dts > stop_tick) {
                // Stop at the proven edit boundary with bounded filter/MFT lookahead, drain once, publish end.
                force_finish = true;
                break;
            }
            if (!bytes_.has(au.offset, au.offset + static_cast<int64_t>(au.size))) {
                dec_need_from_ = au.offset;
                dec_need_to_ = au.offset + static_cast<int64_t>(au.size);
                set_dec_pin_locked(au.offset, au.offset + static_cast<int64_t>(au.size));
                hit_need = true;
                break;
            }
            aac_au_bytes_.resize(au.size);
            if (!bytes_.read(au.offset, aac_au_bytes_.data(), au.size)) {
                dec_need_from_ = au.offset;
                dec_need_to_ = au.offset + static_cast<int64_t>(au.size);
                set_dec_pin_locked(au.offset, au.offset + static_cast<int64_t>(au.size));
                hit_need = true;
                break;
            }
            aac_pcm_chunk_.clear();
            int64_t start = 0;
            bool got = false;
            if (!ctx->decode_au(aac_au_bytes_.data(), au.size, au.dts, au.duration, mi.timescale, aac_au_src_pos_,
                                aac_pcm_chunk_, &start, &got)) {
                mark_error_locked(ctx->error_kind() == DecoderErrorKind::Runtime ? XC_ERR_STATE : XC_ERR_FORMAT,
                                  ctx->error().empty() ? "AAC decode failed" : ctx->error().c_str());
                return finish_pass(false);
            }
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            {
                int left = g_track_test_invalidate_au.load(std::memory_order_acquire);
                if (left > 0 && g_track_test_invalidate_au.compare_exchange_strong(left, left - 1,
                                                                                    std::memory_order_acq_rel)) {
                    if (left == 1) {
                        // Invalidate this snapshot between AU consumption and PCM publication.
                        for (;;) {
                            uint64_t cur = op_state_.load(std::memory_order_acquire);
                            const int role = static_cast<int>((cur & kOpRoleMask) >> 32);
                            const int64_t pos = static_cast<int64_t>(cur & kOpPosMask);
                            const bool pending = (cur & kOpPendingBit) != 0;
                            const uint64_t next = op_make_next(cur, role, pos, pending);
                            if (op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel,
                                                                std::memory_order_acquire)) {
                                break;
                            }
                        }
                    }
                }
            }
#endif
            if (got && !aac_pcm_chunk_.empty()) {
                wrote = write_chunk(aac_pcm_chunk_, start) || wrote;
            }
            if (stale_write) return finish_pass(false);
            if (leading_gap_unfillable) {
                mark_error_locked(XC_ERR_FORMAT, "unfillable presentation gap");
                return finish_pass(false);
            }
            if (write_failed) {
                mark_error_locked(XC_ERR_STATE, "decoded presentation exceeds PCM capacity");
                return finish_pass(false);
            }
            aac_pending_au_ = false;
            ++done;
            if (exact_length) {
                const int64_t expected = lead + aac_media_frames_;
                if (aac_next_out48_ >= expected) {
                    force_finish = true;
                    break;
                }
            } else if (aac_next_out48_ >= 0 && aac_next_out48_ >= to + 2 * PcmStore::kBlock) {
                break;
            }
        }
        if (force_finish) {
            bool ok = false;
            finish_decode(&ok);
            if (!ok) return finish_pass(false);
        }
        return finish_pass(done > 0 || wrote);
    } catch (const std::bad_alloc&) {
        mark_error_locked(XC_ERR_STATE, "allocation failure in decoder");
        return finish_pass(false);
    } catch (...) {
        mark_error_locked(XC_ERR_STATE, "exception in decoder");
        return finish_pass(false);
    }
}
bool Track::decode_some_snapshot(const DecodeSnapshot& snap, int max_packets, DecoderContext* ctx) {
    if (!ready.load(std::memory_order_acquire)) return false;
    if (kind_.load(std::memory_order_acquire) == kKindLocal) {
        // Local decoding uses worker-owned state (LocalTrackState::decode_mu); only a short snapshot check is
        // taken under the control mutex so info()/next_fetch() never wait on seeks or long local reads.
        {
            std::lock_guard<std::mutex> short_lk(mu_);
            if (error_) return false;
        }
        return decode_some_local_locked(snap, max_packets, ctx);
    }
    std::lock_guard<std::mutex> lk(mu_);
    if (error_) return false;
    // Validate again under the sparse-track mutation lock: a worker can pass an earlier check, pause, and
    // resume after promotion/seek changed the role or generation.
    if (!op_matches(snap)) return false;
    return decode_some_locked_impl(snap.from, snap.to, max_packets, ctx, &snap);
}

bool Track::decode_some(int64_t from, int64_t to, int max_packets, DecoderContext* ctx) {
    if (!ready.load(std::memory_order_acquire)) return false;
    if (kind_.load(std::memory_order_acquire) == kKindLocal) {
        DecodeSnapshot snap = op_snapshot();
        snap.from = from;
        snap.to = to;
        return decode_some_snapshot(snap, max_packets, ctx);
    }
    std::lock_guard<std::mutex> lk(mu_);
    if (error_) return false;
    return decode_some_locked_impl(from, to, max_packets, ctx, nullptr);
}

bool Track::decode_some_locked_impl(int64_t from, int64_t to, int max_packets, DecoderContext* ctx,
                                    const DecodeSnapshot* snap) {
    const int kind = kind_.load(std::memory_order_acquire);
    if (kind == kKindMp4) {
        return decode_some_mp4_locked(from, to, max_packets, ctx, snap);
    }
    if (!dec_ || h_.clusters.empty()) return false;
    const int64_t end = end_samples.load(std::memory_order_relaxed);
    to = std::min(to, end);
    from = std::max<int64_t>(0, from);
    if (from >= to) return false;
    int64_t need = orig.first_missing(from, to);
    // H6: pending uncued successor discovery belongs to the originating cluster, not whichever newest
    // cluster a concurrent loader may have appended. Resolve or clear it before continuing the cursor.
    if (webm_pending_discovery_origin_ != kNoCluster) {
        const size_t origin = webm_pending_discovery_origin_;
        const bool sequential_continuation =
            dec_valid_ && ((webm_seq_active_ && need == webm_seq_need_) ||
                           (dec_next_ <= need && need - dec_next_ <= 2 * kSampleRate));
        if (need < to && !sequential_continuation) {
            // Astra final H2: decoder continuity changed (for example a discontinuous backward seek with
            // missing PCM). The old frontier discovery and its structural request belong to the previous
            // decoder path and may point outside the new fetch window; defer them so the active seek
            // requirement can reset/reposition the decoder and schedule its own metadata.
            webm_pending_discovery_origin_ = kNoCluster;
            webm_clear_scan_need_locked();
        } else if (h_.have_cues || origin >= h_.clusters.size()) {
            webm_pending_discovery_origin_ = kNoCluster;
        } else if (origin + 1 < h_.clusters.size() || webm_no_more_clusters_) {
            webm_pending_discovery_origin_ = kNoCluster;
        } else {
            if (!h_.clusters[origin].parsed && !ensure_parsed_locked(origin)) return false;
            const WebmDiscoverResult dr = webm_discover_successor_locked(origin);
            if (dr == WebmDiscoverResult::NeedBytes) return false;
            if (dr == WebmDiscoverResult::Error) return false;
            if (origin + 1 < h_.clusters.size() || webm_no_more_clusters_) {
                webm_pending_discovery_origin_ = kNoCluster;
            } else {
                return false;
            }
        }
    }
    if (need >= to) return false;

    // H1/H2/H3b/M2: retain the anchored sequential cursor only while the original missing sample remains
    // unresolved. Coverage progress/EOF/invalidation clear it; a newly missing sample behind the
    // presentation frontier always resets the decoder.
    if (dec_valid_ && webm_seq_active_ &&
        (need != webm_seq_need_ || (dec_has_output_ && need < dec_next_) || exact_end_)) {
        webm_seq_active_ = false;
    }
    const bool same_need_continuation = dec_valid_ && webm_seq_active_ && need == webm_seq_need_;
    const bool normal_sequential = dec_valid_ && dec_next_ <= need && need - dec_next_ <= 2 * kSampleRate;
    const bool sequential = dec_valid_ && (same_need_continuation || normal_sequential);
    if (!sequential) {
        // The mixer reads whole 20 ms blocks, so output must start at (or before) the start of the block that
        // holds `need`; the pre-roll is counted back from there.
        dec_valid_ = false;
        webm_seq_active_ = false;
        const int64_t block_start = need / PcmStore::kBlock * PcmStore::kBlock;
        int64_t target = block_start - kPreroll;
        size_t ci = 0, pi = 0;
        int64_t discard = INT64_MIN;
        if (target > 0) {
            ci = cluster_for_sample_locked(target);
            if (!ensure_parsed_locked(ci)) return false;
            // Cue times are only a hint: if this cluster is empty (e.g. video-only) or its first packet starts
            // after the target, the pre-roll begins in the previous cluster (step back until a packet covers
            // the target).
            while (ci > 0 &&
                   (h_.clusters[ci].packets.empty() || h_.clusters[ci].packets.front().start > target)) {
                --ci;
                if (!ensure_parsed_locked(ci)) return false;
            }
            const auto& pk = h_.clusters[ci].packets;
            if (!pk.empty()) {
                auto it = std::upper_bound(pk.begin(), pk.end(), target,
                                           [](int64_t v, const OpusPacket& p) { return v < p.start; });
                pi = it == pk.begin() ? 0 : static_cast<size_t>(it - pk.begin()) - 1;
                discard = std::min(block_start, pk[pi].start + kPreroll);
            }
        } else if (!ensure_parsed_locked(0)) {
            return false;
        }
        int64_t offset = 0;
        bool audible_started = false;
        size_t missing = kNoCluster;
        // H2: never commit PCM/exact duration from an unproven prefix offset; schedule the missing
        // per-cluster trim metadata and wait for it instead.
        if (!webm_prefix_offset_locked(ci, pi, true, &offset, &audible_started, &missing)) {
            webm_schedule_cluster_fetch_locked(missing);
            return false;
        }
        opus_decoder_ctl(dec_, OPUS_RESET_STATE);
        dec_valid_ = true;
        dec_has_output_ = false;
        dec_cluster_ = ci;
        dec_packet_ = pi;
        webm_trim_offset_ = offset;
        webm_audible_started_ = audible_started;
        const auto& pk0 = h_.clusters[ci].packets;
        dec_next_ = (pk0.empty() ? cluster_start_locked(ci) : pk0[pi].start) - offset;
        discard_until_ = discard;
        webm_trim_pending_ = false;
        webm_seq_active_ = true;
        webm_seq_need_ = need;
    } else {
        if (!same_need_continuation) {
            webm_seq_active_ = false;
            webm_seq_need_ = need;
        }
    }

    int done = 0;
    const int ch = h_.channels;
    while (done < max_packets) {
        if (dec_cluster_ >= h_.clusters.size()) {
            if (!h_.have_cues && !h_.clusters.empty() && !webm_no_more_clusters_) {
                size_t origin = dec_cluster_ > 0 ? dec_cluster_ - 1 : h_.clusters.size() - 1;
                if (origin >= h_.clusters.size()) origin = h_.clusters.size() - 1;
                if (!h_.clusters[origin].parsed && !ensure_parsed_locked(origin)) {
                    webm_pending_discovery_origin_ = origin;
                    break;
                }
                const WebmDiscoverResult dr = webm_discover_successor_locked(origin);
                if (dr == WebmDiscoverResult::NeedBytes) {
                    webm_pending_discovery_origin_ = origin;
                    break;
                }
                if (dr == WebmDiscoverResult::Error) return false;
                if (dec_cluster_ < h_.clusters.size()) continue;
            }
            if (!exact_end_ && (h_.have_cues || webm_no_more_clusters_ || h_.clusters.empty())) {
                publish_webm_exact_end_locked();
            }
            break;
        }
        if (!ensure_parsed_locked(dec_cluster_)) break;  // bytes not here yet
        Cluster& cl = h_.clusters[dec_cluster_];
        if (dec_packet_ >= cl.packets.size()) {
            if (!h_.have_cues && dec_cluster_ + 1 == h_.clusters.size() && !webm_no_more_clusters_) {
                const WebmDiscoverResult dr = webm_discover_successor_locked(dec_cluster_);
                if (dr == WebmDiscoverResult::NeedBytes) {
                    webm_pending_discovery_origin_ = dec_cluster_;
                    break;
                }
                if (dr == WebmDiscoverResult::Error) return false;
                if (dec_cluster_ + 1 < h_.clusters.size()) {
                    ++dec_cluster_;
                    dec_packet_ = 0;
                    continue;
                }
            }
            ++dec_cluster_;
            dec_packet_ = 0;
            continue;
        }
        const OpusPacket& pk = cl.packets[dec_packet_];
        // Bytes evicted (long streams) or not fetched yet: wait for the loader instead of decoding silence.
        if (pk.size > 0 && !bytes_.has(pk.offset, pk.offset + pk.size)) break;
        pkt_.resize(pk.size);
        int n = -1;
        if (pk.size > 0 && bytes_.read(pk.offset, pkt_.data(), pk.size))
            n = opus_decode(dec_, pkt_.data(), static_cast<opus_int32>(pk.size), pcm_.data(), kMaxFrame, 0);
        if (n < 0) {  // corrupt packet: keep the timeline moving with silence
            n = std::min(pk.frames, kMaxFrame);
            std::memset(pcm_.data(), 0, static_cast<size_t>(n) * 2 * sizeof(int16_t));
        } else if (ch == 1) {
            for (int i = n - 1; i >= 0; --i) {
                pcm_[2 * i + 1] = pcm_[i];
                pcm_[2 * i] = pcm_[i];
            }
        }
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        {
            // H7 deterministic hook: invalidate this worker snapshot between Opus consumption and PCM
            // publication.
            int left = g_track_test_invalidate_au.load(std::memory_order_acquire);
            if (left > 0 && g_track_test_invalidate_au.compare_exchange_strong(left, left - 1,
                                                                               std::memory_order_acq_rel)) {
                if (left == 1) {
                    for (;;) {
                        uint64_t cur = op_state_.load(std::memory_order_acquire);
                        const int role = static_cast<int>((cur & kOpRoleMask) >> 32);
                        const int64_t pos = static_cast<int64_t>(cur & kOpPosMask);
                        const bool pending = (cur & kOpPendingBit) != 0;
                        const uint64_t next = op_make_next(cur, role, pos, pending);
                        if (op_state_.compare_exchange_weak(cur, next, std::memory_order_acq_rel,
                                                            std::memory_order_acquire)) {
                            break;
                        }
                    }
                }
            }
        }
#endif
        const int64_t keep = std::max<int64_t>(0, n - pk.trim_end);
        const bool audible = keep > 0 && pk.start + keep > 0;
        if (audible) {
            // H4: normalize the first audible packet against canonical sample zero after clipping pre-skip,
            // independently of the requested `need`.
            if (!webm_audible_started_) {
                if (pk.start > 48) {
                    mark_error_locked(XC_ERR_FORMAT, "unfillable timeline gap");
                    return false;
                }
                if (pk.start > 0) webm_trim_offset_ += pk.start;
                webm_audible_started_ = true;
            }
            // H1/H2: separate physical packet positions from the presentation timeline. `webm_trim_offset_`
            // carries the deterministic prefix displacement (leading snap + small DiscardPadding trims).
            int64_t s = pk.start - webm_trim_offset_;
            if (!dec_has_output_) {
                if (s > need + 48) {
                    mark_error_locked(XC_ERR_FORMAT, "unfillable timeline gap");
                    return false;
                }
            } else {
                if (s > dec_next_ + 48) {
                    mark_error_locked(XC_ERR_FORMAT, "unfillable timeline gap");
                    return false;
                }
                if (std::llabs(s - dec_next_) <= 48) {
                    webm_trim_offset_ = pk.start - dec_next_;
                    s = dec_next_;
                }
            }
            int64_t ws = std::max<int64_t>(s, std::max<int64_t>(discard_until_, 0));
            bool wrote_ok = true;
            if (ws < s + keep) {
                if (snap) {
                    SnapValidateCtx vctx{this, snap};
                    const bool wrote = orig.write_if(ws, pcm_.data() + (ws - s) * 2, s + keep - ws,
                                                     &snap_validate_cb, &vctx);
                    if (!wrote && !op_matches(*snap)) {
                        // H7: a rejected stale publication invalidates the decoder cursor and sequential
                        // anchor so the next pass resets instead of continuing mutated Opus state.
                        dec_valid_ = false;
                        dec_has_output_ = false;
                        webm_seq_active_ = false;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
                        g_track_test_stale_pcm_rejects.fetch_add(1, std::memory_order_acq_rel);
#endif
                        return false;
                    }
                    wrote_ok = wrote;
                } else {
                    wrote_ok = orig.write(ws, pcm_.data() + (ws - s) * 2, s + keep - ws);
                }
            }
            dec_next_ = s + keep;
            dec_has_output_ = true;
            if (wrote_ok && ws <= need && s + keep > need) webm_seq_active_ = false;
            if (pk.trim_end > 0 && pk.trim_end <= 48) webm_trim_offset_ += pk.trim_end;
            webm_trim_pending_ = (pk.trim_end > 0);
        } else {
            // Fully discarded or pre-skip-only packet: advance decoder state only, never presentation.
            if (keep <= 0 && pk.trim_end > 0 && dec_has_output_) webm_trim_pending_ = true;
        }
        ++dec_packet_;
        ++done;

        const size_t packet_count = cl.packets.size();
        const bool last_known_cluster = dec_cluster_ + 1 == h_.clusters.size();
        if (packet_count > 0 && dec_packet_ == packet_count && !exact_end_) {
            bool at_physical_end = false;
            if (h_.have_cues) {
                at_physical_end = last_known_cluster;
            } else if (last_known_cluster) {
                if (webm_no_more_clusters_) {
                    at_physical_end = true;
                } else {
                    const WebmDiscoverResult dr = webm_discover_successor_locked(dec_cluster_);
                    if (dr == WebmDiscoverResult::NeedBytes) {
                        webm_pending_discovery_origin_ = dec_cluster_;
                        break;
                    }
                    if (dr == WebmDiscoverResult::Error) return false;
                    if (dec_cluster_ + 1 == h_.clusters.size() && webm_no_more_clusters_) {
                        at_physical_end = true;
                    }
                }
            }
            if (at_physical_end) publish_webm_exact_end_locked();
        }
        if (audible && dec_next_ >= to && !webm_trim_pending_) break;
    }
    if (!exact_end_ && dec_cluster_ >= h_.clusters.size() &&
        (h_.have_cues || webm_no_more_clusters_)) {
        publish_webm_exact_end_locked();
    }
    return done > 0;
}

void Track::forget_bytes_for_test(int64_t a, int64_t b) { bytes_.forget(a, b); }

bool Track::has_error() const {
    std::lock_guard<std::mutex> lk(mu_);
    return error_;
}

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
bool Track::test_webm_scan_need_active() const {
    std::lock_guard<std::mutex> lk(mu_);
    return webm_scan_need_to_ > webm_scan_need_from_ || webm_scan_need_owner_ >= 0;
}
bool Track::test_webm_pending_discovery_active() const {
    std::lock_guard<std::mutex> lk(mu_);
    return webm_pending_discovery_origin_ != kNoCluster;
}
#endif

int64_t Track::host_decode(int64_t from, int64_t to, int max_packets) {
    if (from < 0) from = 0;
    if (to <= from) return to;
    if (!ready.load(std::memory_order_acquire)) return from;
    if (max_packets <= 0) max_packets = 64;
    int64_t end = end_samples.load(std::memory_order_acquire);
    if (from >= end) return to;
    // decode_some stops by itself when the needed bytes are missing (it never writes silence over a hole).
    // H3a/H3b: legitimate sequential catch-up/pre-roll advances the decoder cursor without immediately
    // filling [from, to); only stop after the cursor stalls or a bounded number of no-miss-progress steps.
    struct HostCursor {
        bool valid = false;
        size_t cluster = 0;
        size_t packet = 0;
        int64_t next = 0;
    };
    auto cursor_snapshot = [&]() {
        HostCursor c;
        std::lock_guard<std::mutex> lk(mu_);
        c.valid = dec_valid_;
        c.cluster = dec_cluster_;
        c.packet = dec_packet_;
        c.next = dec_next_;
        return c;
    };
    auto cursor_advanced = [](const HostCursor& a, const HostCursor& b) {
        if (!b.valid) return false;
        if (!a.valid) return true;
        // A legitimate cold-seek pre-roll may reset the cursor backward once before continuing forward;
        // any real position change counts as work, while the bounded no-miss budget below prevents a
        // pathological reset cycle from spinning forever.
        return b.cluster != a.cluster || b.packet != a.packet || b.next != a.next;
    };
    constexpr int kHostNoMissProgressBudget = 4096;
    int64_t prev_miss = orig.first_missing(from, std::min(to, end));
    HostCursor prev_cursor = cursor_snapshot();
    int no_miss_progress = 0;
    for (;;) {
        const bool worked = decode_some(from, to, max_packets);
        end = end_samples.load(std::memory_order_acquire);
        if (from >= end || !worked) break;
        const int64_t bound = std::min(to, end);
        const int64_t miss = orig.first_missing(from, bound);
        if (miss >= bound) break;
        const HostCursor cur_cursor = cursor_snapshot();
        if (miss > prev_miss) {
            prev_miss = miss;
            prev_cursor = cur_cursor;
            no_miss_progress = 0;
            continue;
        }
        const bool progressed = cursor_advanced(prev_cursor, cur_cursor);
        prev_cursor = cur_cursor;
        if (!progressed) break;
        if (++no_miss_progress > kHostNoMissProgressBudget) break;
    }
    end = end_samples.load(std::memory_order_acquire);  // may have become exact while decoding
    if (from >= end) return to;
    return orig.first_missing(from, std::min(to, end));
}

void Track::evict_range(int64_t keep_from, int64_t keep_to) {
    if (!ready.load(std::memory_order_acquire)) return;
    if (keep_to < keep_from) std::swap(keep_from, keep_to);
    orig.evict_outside(keep_from, keep_to, &sh_->retirer, &sh_->gen);
    inst.evict_outside(keep_from, keep_to, &sh_->retirer, &sh_->gen);
    host_inst.evict_outside(keep_from, keep_to, &sh_->retirer, &sh_->gen);
    // A host track has no audio callback that could still hold a page pointer: free them right away.
    sh_->retirer.collect(sh_->gen.load(std::memory_order_acquire), true);
}

bool Track::publish_local_pcm(int64_t start, const int16_t* pcm, int64_t frames, const DecodeSnapshot& snap,
                              bool* stale) {
    if (stale) *stale = false;
    SnapValidateCtx ctx{this, &snap};
    const bool ok = orig.write_if(start, pcm, frames, &snap_validate_cb, &ctx);
    if (ok) return true;
    if (!op_matches(snap)) {
        if (stale) *stale = true;
        return false;
    }
    return false;
}

bool Track::evict_pcm_if_snapshot(int64_t cursor, const DecodeSnapshot& snap) {
    SnapValidateCtx ctx{this, &snap};
    if (snap.role == kRoleNext) {
        return orig.evict_outside_if(0, 15 * kSampleRate, &sh_->retirer, &sh_->gen, &snap_validate_cb, &ctx);
    }
    if (!orig.evict_outside_if(cursor - kKeepBehind, cursor + kKeepAhead, &sh_->retirer, &sh_->gen,
                               &snap_validate_cb, &ctx)) {
        return false;
    }
    if (!inst.evict_outside_if(cursor - kInstBehind, cursor + kInstAhead, &sh_->retirer, &sh_->gen,
                               &snap_validate_cb, &ctx)) {
        return false;
    }
    return host_inst.evict_outside_if(cursor - kInstBehind, cursor + kInstAhead, &sh_->retirer, &sh_->gen,
                                      &snap_validate_cb, &ctx);
}

bool Track::evict_if_snapshot(int64_t cursor, const DecodeSnapshot& snap) {
    if (!ready.load(std::memory_order_acquire)) return false;
    if (!op_matches(snap)) return false;
    auto finish = [&](bool result) {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        local_test::decode_evict_gate_done_reach(sh_->cancel);
#endif
        return result;
    };
    if (kind_.load(std::memory_order_acquire) == kKindLocal) {
        if (!local_) return false;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        if (!local_test::decode_evict_gate_reach(sh_->cancel, snap.role)) return false;
#endif
        if (cursor < 0) cursor = 0;
        if (cursor > kMaxFrames24h) cursor = kMaxFrames24h;
        return finish(evict_pcm_if_snapshot(cursor, snap));
    }
    // Sparse WebM/MP4: the worker may have validated its snapshot before pausing; validate again at the
    // store writer locks during PCM eviction and under the track mutation lock before compressed-byte eviction.
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    if (!local_test::decode_evict_gate_reach(sh_->cancel, snap.role)) return false;
#endif
    if (cursor < 0) cursor = 0;
    if (cursor > kMaxFrames24h) cursor = kMaxFrames24h;
    if (!evict_pcm_if_snapshot(cursor, snap)) return finish(false);
    if (snap.role == kRoleNext) return finish(true);
    if (bytes_.length() > kMaxResidentBytes) {
        std::lock_guard<std::mutex> lk(mu_);
        if (!op_matches(snap)) return finish(false);
        if (kind_.load(std::memory_order_acquire) == kKindMp4) {
            // R4: one page-aware retention policy; active parse/AU pins take priority over the playhead
            // window and backfill so worker eviction after NeedBytes never drops an in-progress box.
            apply_mp4_eviction_locked(cursor);
            return finish(true);
        }
        if (h_.clusters.empty()) return finish(true);
        apply_webm_eviction_locked(cursor);
    }
    return finish(true);
}

void Track::apply_webm_eviction_locked(int64_t cursor) {
    if (h_.clusters.empty()) return;
    const int64_t L = bytes_.length();
    int64_t a = h_.clusters[cluster_for_sample_locked(std::max<int64_t>(0, cursor - kLongWindowBehind))].offset;
    // H2/M1: match next_fetch() lookahead endpoint behavior: checked addition and advance past tied
    // (possibly provisional) cluster starts so eviction never drops the cluster the fetcher requests.
    int64_t ahead = 0;
    if (!track_checked_add(cursor, kLongWindowAhead, &ahead)) ahead = kMaxFrames24h;
    size_t cj = cluster_for_sample_locked(ahead);
    while (cj + 1 < h_.clusters.size() && cluster_start_locked(cj + 1) <= ahead) ++cj;
    int64_t b = cj + 1 < h_.clusters.size() ? h_.clusters[cj + 1].offset : L;
    auto cluster_span_end = [&](size_t i) -> int64_t {
        const Cluster& c = h_.clusters[i];
        if (c.end > c.offset) return std::min(L, c.end);
        if (i + 1 < h_.clusters.size()) return std::min(L, h_.clusters[i + 1].offset);
        return h_.segment_end > 0 ? std::min(L, h_.segment_end) : L;
    };
    auto include = [&](int64_t x, int64_t y) {
        if (x < 0) x = 0;
        if (y > L) y = L;
        if (y <= x || (x >= a && y <= b)) return;
        const int64_t na = std::min(a, x);
        const int64_t nb = std::max(b, y);
        if (fits_pages_locked(na, nb)) {
            a = na;
            b = nb;
            return;
        }
        // Preserve a partially fetched active cluster even when the broad look-ahead span does not fit.
        if (x < a) {
            a = x;
            if (b > a && b - a > kMaxResidentBytes) b = a + kMaxResidentBytes;
        } else if (y - a <= kMaxResidentBytes) {
            b = y;
        }
    };
    auto include_pin = [&](int64_t x, int64_t y, bool may_displace) {
        if (x < 0) x = 0;
        if (y > L) y = L;
        if (y <= x || (x >= a && y <= b)) return;
        if (may_displace) {
            include(x, y);
            return;
        }
        // Remote opportunistic pins must not displace the active playhead window unless the combined
        // page-rounded span still fits the resident budget.
        const int64_t na = std::min(a, x);
        const int64_t nb = std::max(b, y);
        if (fits_pages_locked(na, nb)) {
            a = na;
            b = nb;
        }
    };
    if (dec_valid_ && dec_cluster_ < h_.clusters.size()) {
        include(h_.clusters[dec_cluster_].offset, cluster_span_end(dec_cluster_));
    }
    if (webm_pending_discovery_origin_ < h_.clusters.size()) {
        include(h_.clusters[webm_pending_discovery_origin_].offset,
                cluster_span_end(webm_pending_discovery_origin_));
    }
    int64_t P = op_position();
    if (P < 0) P = 0;
    if (P > kMaxFrames24h) P = kMaxFrames24h;
    const size_t fetch_ci = P <= kFetchBack ? 0 : cluster_for_sample_locked(P - kFetchBack);
    if (fetch_ci < h_.clusters.size()) include(h_.clusters[fetch_ci].offset, cluster_span_end(fetch_ci));
    const bool scan_may_displace =
        webm_scan_need_to_ > webm_scan_need_from_ &&
        webm_scan_need_serviceable_locked(webm_scan_need_owner_, webm_scan_need_from_, webm_scan_need_to_);
    if (webm_scan_need_to_ > webm_scan_need_from_) {
        include_pin(webm_scan_need_from_, webm_scan_need_to_, scan_may_displace);
    }
    // Cue-validation metadata is opportunistic and never the next explicit next_fetch range.
    if (webm_cue_val_need_to_ > webm_cue_val_need_from_) {
        include_pin(webm_cue_val_need_from_, webm_cue_val_need_to_, false);
    }
    if (webm_scan_need_owner_ >= 0) {
        for (size_t i = 0; i < h_.clusters.size(); ++i) {
            if (h_.clusters[i].offset == webm_scan_need_owner_) {
                include_pin(h_.clusters[i].offset, cluster_span_end(i), scan_may_displace);
                break;
            }
        }
    }
    bytes_.evict_outside(a, b);  // never drops page 0 (header)
}

void Track::evict(int64_t cursor) {
    if (!ready.load(std::memory_order_acquire)) return;
    if (cursor < 0) cursor = 0;
    if (cursor > kMaxFrames24h) cursor = kMaxFrames24h;
    if (op_role() == kRoleNext) {
        orig.evict_outside(0, 15 * kSampleRate, &sh_->retirer, &sh_->gen);
        return;
    }
    orig.evict_outside(cursor - kKeepBehind, cursor + kKeepAhead, &sh_->retirer, &sh_->gen);
    inst.evict_outside(cursor - kInstBehind, cursor + kInstAhead, &sh_->retirer, &sh_->gen);
    host_inst.evict_outside(cursor - kInstBehind, cursor + kInstAhead, &sh_->retirer, &sh_->gen);
    if (bytes_.length() > kMaxResidentBytes) {
        std::lock_guard<std::mutex> lk(mu_);
        if (kind_.load(std::memory_order_acquire) == kKindMp4) {
            // R4: one page-aware retention policy; active parse/AU pins take priority over the playhead
            // window and backfill so worker eviction after NeedBytes never drops an in-progress box.
            apply_mp4_eviction_locked(cursor);
            return;
        }
        apply_webm_eviction_locked(cursor);
    }
}

void Track::info(xc_track_info* out) {
    std::memset(out, 0, sizeof(*out));
    std::lock_guard<std::mutex> lk(mu_);
    out->header_ready = header_done_.load(std::memory_order_relaxed) ? 1 : 0;
    out->error = error_ ? (error_code_ ? error_code_ : XC_ERR_FORMAT) : 0;
    out->sample_rate = 48000;
    const int kind = kind_.load(std::memory_order_acquire);
    if (kind == kKindMp4) {
        out->channels = mp4_.info().channels;
        out->pre_skip = 0;
        out->clusters = 0;
    } else if (kind == kKindLocal) {
        out->channels = local_ ? local_->channels : 0;
        out->pre_skip = 0;
        out->clusters = 0;
    } else {
        out->channels = h_.channels;
        out->pre_skip = h_.pre_skip;
        out->clusters = static_cast<int32_t>(h_.clusters.size());
    }
    int64_t reported_end = out->header_ready ? end_samples.load(std::memory_order_relaxed) : 0;
    if (out->header_ready && kind == kKindMp4 && !aac_length_proven_ &&
        !exact_end_) {
        // R12: report the provisional mvhd/mehd/sidx duration while capacity end_samples remains a safe
        // internal sentinel for decode/mixer completion. Without an estimate, report 0 (unknown) rather
        // than exposing the PCM capacity as the track duration.
        const Mp4Info& mi = mp4_.info();
        reported_end = 0;
        if (mi.presentation_frames48 > 0) {
            const int64_t provisional = mi.lead_silence_frames48 + mi.presentation_frames48;
            if (provisional > 0 && provisional <= kMaxFrames24h) reported_end = provisional;
        }
    }
    out->duration_samples = reported_end;
    out->content_length = (kind == kKindLocal && local_) ? local_->content_length : bytes_.length();
    out->bytes_resident = bytes_.resident();
    out->pcm_bytes = orig.bytes() + inst.bytes() + host_inst.bytes();
    int64_t p = op_position();
    out->decoded_until = out->header_ready ? orig.first_missing(p, end_samples.load()) : p;
}

size_t Track::read_bytes(int64_t offset, uint8_t* dst, size_t len) const {
    return bytes_.read(offset, dst, len) ? len : 0;
}

int Track::cluster_at(int64_t sample, int64_t* offset, int64_t* cluster_sample, int64_t* cluster_end) {
    std::lock_guard<std::mutex> lk(mu_);
    const int kind = kind_.load(std::memory_order_acquire);
    if (kind == kKindMp4 || kind == kKindLocal) return XC_ERR_STATE;
    if (!header_done_.load(std::memory_order_relaxed) || h_.clusters.empty()) return XC_ERR_STATE;
    size_t i = cluster_for_sample_locked(sample);
    *offset = h_.clusters[i].offset;
    *cluster_sample = cluster_start_locked(i);
    *cluster_end = i + 1 < h_.clusters.size() ? h_.clusters[i + 1].offset : h_.segment_end;
    return XC_OK;
}

int64_t Track::init_size() {
    std::lock_guard<std::mutex> lk(mu_);
    const int kind = kind_.load(std::memory_order_acquire);
    if (kind == kKindMp4 || kind == kKindLocal) return 0;
    return header_done_.load(std::memory_order_relaxed) ? h_.first_cluster : 0;
}

int Track::inst_write(uint32_t epoch, int64_t first, const int16_t* pcm, size_t frames, bool host) {
    if (first < 0 || frames == 0 || pcm == nullptr || frames > static_cast<size_t>(INT64_MAX)) return XC_ERR_ARG;
    int64_t count = static_cast<int64_t>(frames);
    if (first > INT64_MAX - count) return XC_ERR_ARG;
    std::lock_guard<std::mutex> lk(inst_mu_);
    if (epoch != (host ? host_inst_epoch_ : inst_epoch_)) return XC_ERR_STATE;
    if (!ready.load(std::memory_order_acquire)) return XC_ERR_STATE;
    auto& store = host ? host_inst : inst;
    const int64_t end = end_samples.load(std::memory_order_acquire);
    const int64_t cap = store.capacity();
    const int64_t bound = (end > 0 && end < cap) ? end : cap;
    if (bound <= 0 || first >= bound) return XC_ERR_ARG;
    if (count > bound - first) count = bound - first;
    return store.write(first, pcm, count) ? XC_OK : XC_ERR_ARG;
}

uint32_t Track::inst_reset(bool host) {
    std::lock_guard<std::mutex> lk(inst_mu_);
    auto& epoch = host ? host_inst_epoch_ : inst_epoch_;
    auto& store = host ? host_inst : inst;
    if (ready.load(std::memory_order_acquire)) store.clear(&sh_->retirer, &sh_->gen);
    if (host) host_inst_selected.store(false, std::memory_order_relaxed);
    return ++epoch;
}

int64_t Track::inst_ready_until(int64_t from, bool host) {
    if (!ready.load(std::memory_order_acquire)) return from;
    auto& store = host ? host_inst : inst;
    return store.first_missing(from, end_samples.load(std::memory_order_acquire));
}

size_t Track::orig_read(int64_t first, int16_t* dst, size_t frames) {
    if (!ready.load(std::memory_order_acquire) || !dst || frames == 0) return 0;
    return orig.read_if_ready(first, static_cast<int64_t>(frames), dst) ? frames : 0;
}

void Track::local_prepare_main() {
    if (!local_) return;
    LocalTrackState& ls = *local_;
    LocalStatus st = LocalStatus::Invalid;
    int kind = 0, rate = 0, ch = 0;
    int64_t frames48 = 0;
    std::unique_ptr<LocalDecoder> prepared;
    std::shared_ptr<AdtsIndex> adts;
    int code = XC_ERR_FORMAT;
    const char* msg = "invalid local audio";
    bool stores_ready = false;
    const auto track_cancelled = [&] { return cancel_prepare_.load(std::memory_order_acquire); };
    const auto engine_cancelled = [&] { return sh_->cancel.load(std::memory_order_acquire); };
    const auto cancelled = [&] { return track_cancelled() || engine_cancelled(); };
    const auto cleanup_resources = [&] {
        if (prepared) {
            try {
                prepared->release_backend();
            } catch (...) {
            }
            prepared.reset();
        }
        adts.reset();
        if (local_) {
            if (local_->decoder) {
                try {
                    local_->decoder->release_backend();
                } catch (...) {
                }
                local_->decoder.reset();
            }
            local_->adts_index.reset();
            if (local_->reader) {
                try {
                    local_->reader->close();
                } catch (...) {
                }
                local_->reader.reset();
            }
        }
    };
    try {
#ifdef _WIN32
        ls.reader = std::make_unique<LocalReader>();
        ls.reader->set_cancel_flags(&cancel_prepare_, &sh_->cancel);
        st = ls.reader->open_private(ls.path.c_str(), ls.expected_bytes);
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
        if (st == LocalStatus::Ok && !local_test::prepare_gate_reach(cancel_prepare_, sh_->cancel)) {
            st = LocalStatus::Cancelled;
        }
#endif
        if (st == LocalStatus::Ok && !cancelled()) {
            if (ls.expected_kind == kDecoderAdtsLc) {
                st = adts_parse_reader(*ls.reader, &adts);
                if (st == LocalStatus::Ok && adts) {
                    kind = kDecoderAdtsLc;
                    rate = adts->sample_rate;
                    ch = adts->channels;
                    frames48 = adts->frames48;
                    if (!cancelled()) {
                        // Bounded endpoint verification on this preparation worker inside its own checked MTA
                        // scope; the temporary decoder (and its MF session) is destroyed before the scope exits.
                        // The rendering decoder is created lazily on decoder_main with the immutable index and
                        // decoder_main's per-track AAC context.
                        MtaThreadScope scope;
                        if (!scope.ok()) {
                            st = LocalStatus::Runtime;
                        } else {
                            LocalDecoder tmp;
                            st = tmp.open_adts_with_index(*ls.reader, adts);
                            if (st == LocalStatus::Ok) st = local_validate_decoder(tmp);
                        }
                    } else {
                        st = LocalStatus::Cancelled;
                    }
                }
            } else {
                prepared = std::make_unique<LocalDecoder>();
                st = prepared->open(*ls.reader, ls.expected_kind);
                if (st == LocalStatus::Ok && !cancelled()) {
                    st = local_validate_decoder(*prepared);
                    if (st == LocalStatus::Ok) {
                        kind = prepared->kind();
                        rate = prepared->rate();
                        ch = prepared->channels();
                        frames48 = prepared->length_frames48();
                    }
                } else if (st == LocalStatus::Ok) {
                    st = LocalStatus::Cancelled;
                }
            }
        } else if (st == LocalStatus::Ok) {
            st = LocalStatus::Cancelled;
        }
#else
        st = LocalStatus::Unsupported;
#endif
        if (prepared && st != LocalStatus::Ok) {
            try {
                prepared->release_backend();
            } catch (...) {
            }
            prepared.reset();
        }
        if (cancelled()) {
            st = LocalStatus::Cancelled;
        } else {
            switch (st) {
                case LocalStatus::Ok:
                    code = 0;
                    msg = nullptr;
                    break;
                case LocalStatus::Unsupported:
                    code = XC_ERR_UNSUPPORTED;
                    msg = "unsupported local audio";
                    break;
                case LocalStatus::Runtime:
                    code = XC_ERR_STATE;
                    msg = "local decoder runtime unavailable";
                    break;
                case LocalStatus::Io:
                    code = XC_ERR_IO;
                    msg = "local file I/O error";
                    break;
                case LocalStatus::Cancelled:
                    code = XC_ERR_STATE;
                    msg = "local preparation cancelled";
                    break;
                case LocalStatus::Invalid:
                case LocalStatus::Error:
                case LocalStatus::Eof:
                default:
                    code = XC_ERR_FORMAT;
                    msg = "invalid local audio";
                    break;
            }
            if (st == LocalStatus::Ok && (frames48 <= 0 || frames48 > kMaxFrames24h)) {
                st = LocalStatus::Invalid;
                code = XC_ERR_FORMAT;
                msg = "invalid local duration";
            }
            if (st == LocalStatus::Ok) {
                try {
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
                    if (local_test_take_track_store_failure()) throw std::bad_alloc();
#endif
                    orig.init(frames48);
                    inst.init(frames48);
                    host_inst.init(frames48);
                    orig.set_end(frames48);
                    inst.set_end(frames48);
                    host_inst.set_end(frames48);
                    stores_ready = true;
                } catch (...) {
                    st = LocalStatus::Runtime;
                    code = XC_ERR_STATE;
                    msg = "local PCM store allocation failed";
                }
            }
        }
    } catch (const std::bad_alloc&) {
        st = LocalStatus::Runtime;
        code = XC_ERR_STATE;
        msg = "local prepare allocation failure";
    } catch (...) {
        st = LocalStatus::Invalid;
        code = XC_ERR_FORMAT;
        msg = "local prepare exception";
    }
    // Distinguish track destruction (no publication needed) from engine shutdown / cancellation: an
    // unfinished preparation unwinds its reader/decoder and publishes a terminal typed error for surviving
    // handles instead of leaving header_ready=0/error=0 forever.
    if (track_cancelled()) {
        cleanup_resources();
        return;
    }
    if (engine_cancelled() || st == LocalStatus::Cancelled) {
        cleanup_resources();
        if (track_cancelled()) return;
        bool mark_failed = false;
        try {
            std::lock_guard<std::mutex> lk(mu_);
            if (!cancel_prepare_.load(std::memory_order_acquire)) {
                mark_error_locked(XC_ERR_STATE, "local preparation cancelled");
                mark_failed = true;
            }
        } catch (...) {
            mark_worker_error(XC_ERR_STATE, "local preparation cancelled");
            mark_failed = true;
        }
        (void)mark_failed;
        try {
            sh_->wake();
        } catch (...) {
        }
        return;
    }
    const bool failed = (st != LocalStatus::Ok || !stores_ready);
    if (failed) {
        if (prepared) {
            try {
                prepared->release_backend();
            } catch (...) {
            }
            prepared.reset();
        }
        adts.reset();
        if (ls.reader) {
            try {
                ls.reader->close();
            } catch (...) {
            }
            ls.reader.reset();
        }
    }
    bool cleanup_after = false;
    bool publish_ok = false;
    try {
        std::lock_guard<std::mutex> lk(mu_);
        if (cancel_prepare_.load(std::memory_order_acquire)) {
            cleanup_after = true;
        } else if (sh_->cancel.load(std::memory_order_acquire)) {
            mark_error_locked(XC_ERR_STATE, "local preparation cancelled");
            cleanup_after = true;
        } else if (failed) {
            mark_error_locked(code ? code : XC_ERR_FORMAT, msg ? msg : "invalid local audio");
        } else {
            ls.local_kind = kind;
            ls.rate = rate;
            ls.channels = ch;
            ls.length48 = frames48;
            ls.adts_index = std::move(adts);
            if (prepared) ls.decoder = std::move(prepared);
            ls.dec_valid = false;
            ls.next_out48 = 0;
            local_is_adts_.store(kind == kDecoderAdtsLc, std::memory_order_release);
            end_samples.store(frames48, std::memory_order_release);
            clear_fetch_pin_locked();
            clear_dec_pin_locked();
            header_done_.store(true, std::memory_order_release);
            ready.store(true, std::memory_order_release);
            publish_ok = true;
        }
    } catch (...) {
        mark_worker_error(XC_ERR_STATE, "local prepare publish failure");
        cleanup_after = true;
    }
    if (cleanup_after && !publish_ok) cleanup_resources();
    try {
        sh_->wake();
    } catch (...) {
    }
}

bool Track::decode_some_local_locked(const DecodeSnapshot& snap, int max_packets, DecoderContext* ctx) {
    if (!local_) return false;
    LocalTrackState& ls = *local_;
    try {
        std::lock_guard<std::mutex> dlk(ls.decode_mu);
        // Carry the single dispatch snapshot (generation + role + requested window) through seek, decode,
        // publication and eviction. No independent generation/role/window reload is performed here.
        const uint64_t gen = snap.gen;
        const int role_snapshot = snap.role;
        int64_t from = snap.from;
        int64_t to = snap.to;
        const auto t0 = std::chrono::steady_clock::now();
        const auto stop_requested = [&]() -> bool {
            if (sh_->cancel.load(std::memory_order_acquire) || cancel_prepare_.load(std::memory_order_acquire)) {
                return true;
            }
            return !op_matches(snap);
        };
        const auto obsolete = [&]() -> bool {
            ls.dec_valid = false;
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
            if (!op_matches(snap)) local_test_stale_discard();
#endif
            return false;
        };
        if (ls.reader) {
            // Cancellation derives directly from the authoritative packed operation state (role + generation),
            // ignoring only the reservation toggle bit.
            ls.reader->set_work_snapshot(&op_state_, kOpWorkMask,
                                         (gen << kOpGenShift) |
                                             ((static_cast<uint64_t>(role_snapshot) & 3ull) << 32));
        }
        if (stop_requested()) return obsolete();
        if (ls.local_kind == kDecoderAdtsLc) {
            if (!ctx) {
                // Rendering requires decoder_main's per-track context; never create a private MF context here
                // (probes/preparation validation own contexts only inside their checked MTA scopes).
                mark_worker_error(XC_ERR_STATE, "decoder context unavailable");
                return false;
            }
            if (!ls.decoder) {
                if (!ls.reader || !ls.adts_index) {
                    mark_worker_error(XC_ERR_STATE, "ADTS decoder source missing");
                    return false;
                }
                auto dec = std::make_unique<LocalDecoder>();
                LocalStatus ost = dec->open_adts_with_index(*ls.reader, ls.adts_index, true);
                if (ost != LocalStatus::Ok) {
                    if (stop_requested()) return obsolete();
                    mark_worker_error(local_status_to_err(ost), "ADTS decoder init failed");
                    return false;
                }
                ls.decoder = std::move(dec);
                ls.dec_valid = false;
            }
            if (ls.decoder->bind_external_aac_context(ctx)) ls.dec_valid = false;
        }
        if (stop_requested()) return obsolete();
        if (!ls.decoder) return false;
        const int64_t end = end_samples.load(std::memory_order_relaxed);
        to = std::min(to, end);
        from = std::max<int64_t>(0, from);
        if (from >= to) return false;
        int64_t need = orig.first_missing(from, to);
        if (need >= to) return false;
        const int64_t block_start = (need / PcmStore::kBlock) * PcmStore::kBlock;
        bool need_seek = !ls.dec_valid;
        if (!need_seek) {
            if (need < ls.next_out48) need_seek = true;  // backward hole / seek / eviction
            else if (need > ls.next_out48 + 2 * kSampleRate) need_seek = true;  // far forward jump
        }
        const bool next_slot = (role_snapshot == kRoleNext);
        if (need_seek) {
            if (stop_requested()) return obsolete();
            const LocalStatus st = ls.decoder->seek(block_start);
            if (stop_requested()) return obsolete();
            if (st != LocalStatus::Ok) {
                if (st == LocalStatus::Cancelled) return obsolete();
                mark_worker_error(local_status_to_err(st), "local seek failed");
                return false;
            }
            ls.dec_valid = true;
            ls.next_out48 = block_start;
        }
        if (max_packets <= 0) max_packets = 1;
        // Next-slot work is also isolated on its own decoder worker; keep tighter chunks as a second guard.
        const int64_t chunk_frames = next_slot ? 960 : 4800;
        const int max_chunks = next_slot ? std::min<int>(max_packets, 4) : max_packets;
        const int64_t budget_ms = next_slot ? 4 : 8;
        if (ls.pcm_chunk.size() < static_cast<size_t>(chunk_frames) * 2) {
            ls.pcm_chunk.assign(static_cast<size_t>(chunk_frames) * 2, 0);
        }
        int done = 0;
        bool wrote = false;
        while (done < max_chunks) {
            if (stop_requested()) return obsolete();
            if (done > 0 || need_seek) {
                const auto ms_elapsed = std::chrono::duration_cast<std::chrono::milliseconds>(
                                            std::chrono::steady_clock::now() - t0)
                                            .count();
                if (ms_elapsed >= budget_ms) break;
            }
            if (ls.next_out48 >= end) break;
            if (ls.next_out48 >= to && orig.first_missing(from, to) >= to) break;
            size_t want = static_cast<size_t>(std::min<int64_t>(chunk_frames, end - ls.next_out48));
            size_t produced = 0;
            const LocalStatus st = ls.decoder->read(ls.pcm_chunk.data(), want, &produced);
            ++done;
            if (stop_requested()) return obsolete();
            if (st == LocalStatus::Cancelled) return obsolete();
            if (st == LocalStatus::Ok && produced > 0) {
                if (produced > want) {
                    mark_worker_error(XC_ERR_STATE, "local decoder overproduced");
                    return false;
                }
                bool stale = false;
                if (!publish_local_pcm(ls.next_out48, ls.pcm_chunk.data(), static_cast<int64_t>(produced), snap,
                                       &stale)) {
                    if (stale) return obsolete();
                    mark_worker_error(XC_ERR_STATE, "PCM store write failed");
                    return false;
                }
                ls.next_out48 += static_cast<int64_t>(produced);
                wrote = true;
                if (ls.next_out48 >= to && orig.first_missing(from, to) >= to) break;
                continue;
            }
            if (st == LocalStatus::Eof || (st == LocalStatus::Ok && produced == 0)) {
                // A valid declared interval shorter than the index length is corruption, never a silent spin.
                if (ls.next_out48 < end) {
                    mark_worker_error(XC_ERR_FORMAT, "local audio shorter than declared length");
                    return false;
                }
                break;
            }
            mark_worker_error(local_status_to_err(st), "local decode failed");
            return false;
        }
        return done > 0 || wrote || need_seek;
    } catch (const std::bad_alloc&) {
        mark_worker_error(XC_ERR_STATE, "local decode allocation failure");
        return false;
    } catch (...) {
        mark_worker_error(XC_ERR_FORMAT, "local decode exception");
        return false;
    }
}
}  // namespace xc
