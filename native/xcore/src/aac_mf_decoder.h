// Windows Media Foundation AAC-LC decoder (dynamically loaded mfplat.dll, no static MF runtime imports)
// and the per-track DecoderContext owned by Engine::decoder_main.
//
// Portable builds provide stubs: aac_probe_lc() returns false and DecoderContext::configure() fails.
#pragma once

#include <cstdint>
#include <memory>
#include <string>
#include <vector>

namespace xc {

struct AacConfig {
    int sample_rate = 0;
    int channels = 0;
    uint8_t asc[256] = {};
    uint32_t asc_len = 0;
};

enum class DecoderErrorKind { None, Runtime, Unsupported, Invalid };

// One checked MTA COM scope per native decoder/probe thread. Nested scopes on the same thread reuse the
// outer CoInitializeEx; CoUninitialize is called only when CoInitializeEx returned S_OK or S_FALSE.
class MtaThreadScope {
public:
    MtaThreadScope();
    ~MtaThreadScope();
    MtaThreadScope(const MtaThreadScope&) = delete;
    MtaThreadScope& operator=(const MtaThreadScope&) = delete;
    bool ok() const { return ok_; }

private:
    bool ok_ = false;
    bool owner_ = false;
};

bool mta_thread_active();

// Short-lived capability probe: decodes in-tree silent AAC-LC access units on an owned MTA thread through
// the Windows AAC decoder MFT and requires actual PCM after drain. Returns false on non-Windows or when
// Media Foundation / the AAC transform is unavailable.
bool aac_probe_lc(int rate);

// Per-track AAC decode context (MFT session + resampler + source buffer). Owned on the decoder thread;
// Track never stores a COM pointer.
class DecoderContext {
public:
    DecoderContext();
    ~DecoderContext();
    DecoderContext(const DecoderContext&) = delete;
    DecoderContext& operator=(const DecoderContext&) = delete;

    bool configure(const AacConfig& cfg, int64_t trim_origin_ticks, uint32_t timescale,
                   int64_t presentation_frames48, std::string* err, double origin_src_override = -1.0);
    bool configured() const;
    const AacConfig& config() const;
    void reset();
    // H5: anchor presentation frame zero at an exact proven source-frame position (for example the
    // demuxer's Mp4Index::trim_origin_source_frames() after the first physical fragment is proven).
    // Call before decoding (or after reset) when the edit origin was only known as a rounded tick at
    // configure() time.
    void set_origin_source_frames(int64_t source_frames);

    // Decode one raw AAC access unit at absolute media decode time dts_ticks/timescale with duration
    // duration_ticks. `source_frame_pos` is the AU's source-frame position on the media timeline anchored to
    // cumulative decoded frame counts (or <0 to derive it from dts_ticks). Appends produced 48 kHz stereo s16
    // frames (starting at absolute presentation frame *out_start48) to `out`.
    bool decode_au(const uint8_t* data, uint32_t len, int64_t dts_ticks, int64_t duration_ticks,
                   uint32_t timescale, int64_t source_frame_pos, std::vector<int16_t>& out, int64_t* out_start48,
                   bool* got);

    // End of stream: EOS -> DRAIN -> pull -> END_STREAMING, emit final partial block up to the presentation
    // length and real drained samples. Call once after the last AU.
    bool finish(std::vector<int16_t>& out, int64_t* out_start48, bool* got);

    const std::string& error() const;
    DecoderErrorKind error_kind() const;
    bool finished() const;
    uint64_t instance_id() const;

private:
    struct Impl;
    std::unique_ptr<Impl> impl_;
};

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
// Test-only hooks compiled into the static test core, never into the production shared DLL.
void aac_test_set_factory_failure(bool on);
void aac_test_reset_mask_cache();
void aac_test_set_com_failure(bool on);
int aac_test_lease_count();
int aac_test_com_count();
int aac_test_mf_module_loaded();
int aac_test_active_transforms();
int aac_test_active_samples();
int aac_test_active_buffers();
int aac_test_context_creations();
void aac_test_set_negotiated_rate_delta(int delta);
bool aac_test_normalize_alignment(uint32_t cb_alignment, uint32_t* out_flags);
int aac_test_input_info_calls();
int aac_test_last_input_alignment();
// One-shot fault-injection hooks for initial negotiation, renegotiation, processing and stream-change
// paths. aac_test_reset_hooks clears every one-shot flag (including an unconsumed stream-change flag)
// and the negotiated-rate delta; call it at scenario cleanup.
void aac_test_set_fail_after_media_type(bool on);
void aac_test_set_process_output_failure(int64_t hr);
void aac_test_set_process_input_failure(int64_t hr);
void aac_test_force_stream_change_once();
void aac_test_set_enum_output_failure(int64_t hr);
void aac_test_set_input_type_failure(int64_t hr);
void aac_test_set_output_type_failure(int64_t hr);
void aac_test_set_negotiated_attr_failure(int64_t hr);
int aac_test_stream_change_branch_count();
void aac_test_reset_hooks();
#endif

}  // namespace xc
