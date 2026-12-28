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
    void close();
    bool is_open() const;
    int64_t size() const;
    // Exact bounded read at absolute offset; false on IO failure or short read.
    bool read_at(int64_t offset, void* dst, size_t len);
    // Maps the complete file read-only once (Vorbis): max 128 MiB, one mapping per active local slot.
    LocalStatus map_readonly(const uint8_t** data, size_t* len);
    void unmap();
    bool mapped() const;
    int64_t mapping_bytes() const;

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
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
}  // namespace local_test
#endif

}  // namespace xc
