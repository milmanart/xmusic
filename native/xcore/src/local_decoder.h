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
    // Preparation cancellation: while set, bounded reads fail quickly so a track destructor can join the
    // local preparation worker without waiting for a long index/CRC scan to finish.
    void set_cancel_flag(const std::atomic<bool>* flag);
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
    LocalStatus open_adts_with_index(LocalReader& reader, std::shared_ptr<AdtsIndex> index);
    void bind_external_aac_context(DecoderContext* ctx);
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

// True when this build can initialize the local kind (Windows only; ADTS requires the runtime MF probe later
// and Vorbis requires the reviewed compiled backend self-test).
bool local_kind_supported(int kind);

// Bounded verification used by probe and Track preparation: requires a nonempty first block and a
// valid end/seek sample on the declared presentation interval.
LocalStatus local_validate_decoder(LocalDecoder& dec);

// Vorbis backend (single stb_vorbis.h include lives only in vorbis_backend.cpp; Windows only).
bool vorbis_compiled();
bool vorbis_self_test();

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
void local_test_vorbis_opened();
void local_test_vorbis_closed();
namespace local_test {
void reset_stats();
int active_readers();
int active_mappings();
int64_t mapping_bytes();
int active_opus_decoders();
int active_vorbis_decoders();
int total_readers_opened();
void set_vorbis_fault_after(int calls);  // inject a leaf failure on the Nth Vorbis backend call (0 = off)
}  // namespace local_test
#endif

}  // namespace xc
