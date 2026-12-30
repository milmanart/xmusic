// Windows local cached-file decoders (W3-G): bounded seekable private-file reader, unified decoder
// interface used by both probe verification and Track rendering, and Ogg Vorbis backend declarations.
#pragma once

#include <atomic>
#include <cstddef>
#include <cstdint>
#include <memory>
#include <string>

#include "media_probe.h"

namespace xc {

class DecoderContext;
struct AdtsIndex;

// Explicit local decoder statuses: OK (progress / frames produced), EOF (clean end at the exact
// declared presentation length), or a typed failure. Unsupported/Invalid/Io/Runtime are also used by
// open() and probe mapping.
enum class LocalStatus : int {
    Ok = 0,
    Eof = 1,
    Error = 2,
    Unsupported = 3,
    Invalid = 4,
    Io = 5,
    Runtime = 6,
    Cancelled = 7,  // obsolete/aborted work due to a new seek/assignment or engine shutdown
};

// Bounded seekable reader on a complete private regular file. On Windows the path is opened read-only with
// delete sharing and write sharing denied; the RAII handle is independent of any Kotlin channel closure and
// owns at most one read-only mapping (Vorbis, <= 128 MiB) released on unmap()/close().
class LocalReader {
public:
    LocalReader();
    ~LocalReader();
    LocalReader(const LocalReader&) = delete;
    LocalReader& operator=(const LocalReader&) = delete;

    // Windows: rejects non-regular, reparse/cloud, hardlinked, mutable, wrong-size and non-local-drive paths.
    LocalStatus open_private(const wchar_t* path, int64_t expected_bytes);
    // Probe/test: borrow an already validated OS handle (never owned/closed here) with a known size.
    void adopt_borrowed(void* os_handle, int64_t size);
    // Cancellation: while either flag is set, bounded reads fail quickly so a preparation worker can be joined
    // without waiting for a long index/CRC scan, and engine shutdown/seek cancellation interrupts decoder reads.
    void set_cancel_flags(const std::atomic<bool>* prepare, const std::atomic<bool>* shared);
    // Per-operation cancellation: abort blocking seeks/reads as soon as the authoritative packed
    // operation state no longer matches the snapshot token ((state & mask) != expected). This derives
    // directly from the track's operation state with no separately published generation/role mirrors.
    void set_work_snapshot(const std::atomic<uint64_t>* state, uint64_t mask, uint64_t expected);
    bool cancelled() const;
    void close();
#ifdef XCORE_ENABLE_TEST_NO_DEVICE
    void arm_test_fail_next_read();
#endif
    bool is_open() const;
    int64_t size() const;
    // Exact bounded read at absolute offset; false on IO failure or short read.
    bool read_at(int64_t offset, void* dst, size_t len);
    // Maps the complete file read-only once (Vorbis): max 128 MiB, one mapping per active local slot.
    LocalStatus map_readonly(const uint8_t** data, size_t* len);
    void unmap();
    bool mapped() const;
    int64_t mapping_bytes() const;
    struct Impl;  // internal state shared with the overlapped completion reaper

private:
    std::shared_ptr<Impl> impl_;
};

// Single local decoder implementation for verification (probe) and rendering (Track).
// seek()/read() use the exact 48 kHz stereo signed 16-bit presentation grid; original rate/channels/length
// are reported by the accessors after open().
class LocalDecoder {
public:
    LocalDecoder();
    ~LocalDecoder();
    LocalDecoder(const LocalDecoder&) = delete;
    LocalDecoder& operator=(const LocalDecoder&) = delete;

    // expected_kind: 0 = detect by magic/validated structure, otherwise requires that exact kind bit.
    LocalStatus open(LocalReader& reader, int expected_kind);
    // Track ADTS rendering: hand over the already parsed bounded index and bind decoder_main's
    // per-track AAC DecoderContext (MF is configured lazily on first seek/read on the decoder thread).
    // external_context_only=true forbids creating a private context on the rendering path (probes and
    // preparation validation use the default owned context inside a checked MTA scope).
    LocalStatus open_adts_with_index(LocalReader& reader, std::shared_ptr<AdtsIndex> index,
                                     bool external_context_only = false);
    // Returns true when the binding or DecoderContext instance id changed; the caller must invalidate cached
    // seek/stream state because the previous context/stream position is no longer valid.
    bool bind_external_aac_context(DecoderContext* ctx);
    LocalStatus seek(int64_t frame48);
    LocalStatus read(int16_t* stereo, size_t frames, size_t* produced);
    int kind() const;
    int rate() const;
    int channels() const;
    int64_t length_frames48() const;
    int preroll_frames() const;
    std::shared_ptr<AdtsIndex> adts_index() const;
    void release_backend();  // drop decoder state/mapping early on prepare failure/cancel

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

// Parse a complete ADTS extent into a bounded immutable frame index (pure, no COM/MF).
LocalStatus adts_parse_reader(LocalReader& reader, std::shared_ptr<AdtsIndex>* out);

// Detect one supported local kind by magic (never by suffix). Returns a single kind bit or 0.
int local_sniff_kind(LocalReader& reader);

// True when this build can initialize the local kind (Windows only; ADTS/MF and Vorbis self-test runtime
// checks run fresh on capability probes and the preparation worker, never cached permanently).
bool local_kind_supported(int kind);

// Fresh capability probes used by xc_decoder_mask (worker thread, no cached results).
bool local_miniaudio_backend_probe(int kind);  // WAV/FLAC/MP3 tiny forced-format decode
bool local_ogg_opus_probe();                   // libopus encode/decode round-trip

// Bounded verification used by probe and Track preparation: requires a nonempty first block and a
// valid end/seek sample on the declared presentation interval.
LocalStatus local_validate_decoder(LocalDecoder& dec);

// Vorbis backend (single stb_vorbis.h include lives only in vorbis_backend.cpp; Windows only).
bool vorbis_compiled();
bool vorbis_self_test();

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
void local_test_vorbis_opened();
void local_test_vorbis_closed();
void local_test_vorbis_read();
void local_test_ogg_page_loaded();
void local_test_stale_discard();
// Bounded allocation/index diagnostics (separate from mappings and PCM stores).
void local_test_index_add(int64_t bytes);
void local_test_index_sub(int64_t bytes);
bool local_test_take_track_store_failure();
bool local_test_take_playback_failure();
namespace local_test {
void reset_stats();
int active_readers();
int active_mappings();
int64_t mapping_bytes();
int active_opus_decoders();
int active_vorbis_decoders();
int total_readers_opened();
int64_t active_index_bytes();
int64_t peak_index_bytes();
void set_vorbis_fault_after(int calls);       // inject a mapped leaf failure on the Nth backend call (0 = off)
void set_vorbis_selftest_failure(bool on);    // simulate a transient capability self-test failure
void set_miniaudio_backend_failure(int kind, bool on);  // independently disable WAV/FLAC/MP3 probing
void fail_next_track_store_init(bool on);     // inject one store-initialization allocation failure
void fail_next_local_playback(bool on);       // inject one playback allocation failure
void fail_next_miniaudio_alloc(bool on);      // inject one miniaudio decoder allocation failure
// Inject MP3 init-phase failures at a specific allocation callback (1-based within the next open) or
// read_cb invocation (1-based within the next open).
void fail_miniaudio_alloc_on_call(int call);
void fail_miniaudio_read_on_call(int call);
// Deterministic worker acknowledgements (replace fixed sleeps in lifecycle/G6/G16 tests).
void fail_next_read_after_open(bool on);      // make the first LocalReader read after a successful open fail (Io)
void fail_next_miniaudio_alloc(bool on);      // make the next miniaudio decoder allocation fail (Runtime)
int64_t vorbis_reads();
int64_t ogg_pages_loaded();
int64_t stale_discards();
int64_t miniaudio_hidden_failures();
void count_track_destroy_started();
int64_t tracks_destroy_started();
void count_track_destroyed();
int64_t tracks_destroyed();
void prepare_gate_arm(bool on);
bool prepare_gate_wait_entered(int timeout_ms);
void prepare_gate_release();
bool prepare_gate_entered();
// Called by the preparation worker at the chosen boundary; returns false when a cancel flag was observed.
bool prepare_gate_reach(const std::atomic<bool>& cancel_prepare, const std::atomic<bool>& cancel_shared);
void read_gate_arm(bool on);
bool read_gate_wait_entered(int timeout_ms);
void read_gate_release();
bool read_gate_entered();
// Uninterruptible pending-read simulation (ignores cancellation until explicitly released) used to prove
// next-slot isolation while an I/O operation remains outstanding.
void sticky_read_gate_arm(bool on);
bool sticky_read_gate_wait_entered(int timeout_ms);
void sticky_read_gate_release();
bool sticky_read_gate_entered();
// Pending overlapped-I/O notification: entered only when ReadFile genuinely returns
// ERROR_IO_PENDING (never after immediate completion); production wait/cancellation loop handles it.
void pending_io_gate_arm(bool on);
bool pending_io_gate_wait_entered(int timeout_ms);
bool pending_io_gate_entered();
// Test-only: route the next overlapped ReadFile through a borrowed overlapped pipe handle so the
// pending operation is genuinely kernel-pending and cancellable through production CancelIoEx/GetOverlappedResult.
void pending_io_pipe_arm(void* os_handle);
// Test-only: suppress the next production CancelIoEx so a genuinely pending kernel operation remains
// outstanding (event unsignalled) across engine teardown until the test completes the pipe.
void pending_io_suppress_cancel_arm(bool on);
// Test-only: inject allocation/reaper-startup failures before an overlapped ReadFile is issued
// (stage 1 = OverlappedOp, 2 = buffer, 3 = event, 4 = reaper thread startup).
void fail_next_overlapped_io_stage(int stage);
void fail_next_reaper_startup(bool on);
// Test-only: hold the reaper before it finalizes a cancelled operation so teardown/resource retention can
// be measured while completion/reaping is still outstanding.
void pending_io_reap_gate_arm(bool on);
bool pending_io_reap_gate_wait_entered(int timeout_ms);
void pending_io_reap_gate_release();
bool pending_io_reap_gate_entered();
// Test-only: Vorbis mapped-read gate (does not observe cancellation until released, modelling a stalled
// mapped page fault) used to prove current-slot Vorbis decoding is isolated from a blocked next slot.
void vorbis_mapped_gate_arm(bool on);
bool vorbis_mapped_gate_wait_entered(int timeout_ms);
void vorbis_mapped_gate_release();
bool vorbis_mapped_gate_entered();
// Test-only: block a Vorbis open in mapped header/length parsing (ignores cancellation until released)
// used to prove current-track seek/decode is not starved by a blocked next-slot prep open.
void vorbis_open_gate_arm(bool on);
bool vorbis_open_gate_wait_entered(int timeout_ms);
void vorbis_open_gate_release();
bool vorbis_open_gate_entered();
// Deterministic barriers around decode dispatch and local eviction commit (generation snapshot coherence).
void decode_dispatch_gate_arm(bool on, int role);
bool decode_dispatch_gate_wait_entered(int timeout_ms);
void decode_dispatch_gate_release();
bool decode_dispatch_gate_entered();
bool decode_dispatch_gate_reach(const std::atomic<bool>& quit, const std::atomic<bool>& cancel, int role);
void decode_evict_gate_arm(bool on, int role);
bool decode_evict_gate_wait_entered(int timeout_ms);
void decode_evict_gate_release();
bool decode_evict_gate_entered();
bool decode_evict_gate_reach(const std::atomic<bool>& cancel, int role);
// Specific gated-eviction completion acknowledgement: after the eviction attempt for a gate-armed call
// finishes (e.g. stale snapshot rejected), signal completion and optionally hold that worker before its
// next pass until released.
void decode_evict_done_arm(bool on);
bool decode_evict_done_wait_entered(int timeout_ms);
void decode_evict_done_release();
bool decode_evict_done_entered();
void decode_evict_gate_done_reach(const std::atomic<bool>& cancel);
}  // namespace local_test
#endif

}  // namespace xc
