// PCM conversion helpers for the AAC/MP4 path: finite float -> stereo s16 and a deterministic,
// absolute-grid bandlimited resampler to 48 kHz stereo s16.
#pragma once

#include <cstdint>
#include <vector>

namespace xc {

// Converts interleaved float PCM (`channels` 1 or 2) into interleaved stereo s16, clipping and replacing
// non-finite samples with zero. Mono is duplicated into both channels. Appends to `out`.
void pcm_float_to_s16_stereo(const float* in, int channels, size_t frames, std::vector<int16_t>& out);

// Converts interleaved int16 PCM (`channels` 1 or 2) into interleaved stereo s16. Appends to `out`.
void pcm_s16_to_stereo(const int16_t* in, int channels, size_t frames, std::vector<int16_t>& out);

// Absolute-grid deterministic resampler.
//
// Output presentation frame f (48 kHz) corresponds to source sample position
//     u(f) = origin_src + f * in_rate / 48000
// on the decoded source timeline (frames at in_rate, where source frame 0 is the first decoded media sample).
// `origin_src` is the source-frame position of presentation frame 0 (presentation trim). For 44.1 kHz it may
// be fractional; for 48 kHz it is usually an integer.
//
// The kernel is a 24-tap Kaiser-windowed sinc (beta 10) evaluated at the exact fractional phase implied by
// u(f), normalized to unit DC gain, so the result is identical regardless of where decoding started as long
// as the source history around the output frame is available. Source positions outside the supplied buffer
// are zero.
class AbsolutePcmResampler {
public:
    static constexpr int kHalfTaps = 12;
    static constexpr int kTaps = 2 * kHalfTaps;

    AbsolutePcmResampler();
    ~AbsolutePcmResampler();
    AbsolutePcmResampler(const AbsolutePcmResampler&) = delete;
    AbsolutePcmResampler& operator=(const AbsolutePcmResampler&) = delete;

    // in_rate 8000..48000; in_channels 1 or 2 (source buffer is always stereo after conversion).
    bool configure(int in_rate);
    void uninit();
    bool configured() const { return in_rate_ > 0; }

    // Produces one output frame for absolute presentation frame f from stereo source frames starting at
    // absolute source index `src_base` (array of `src_frames` stereo frames at in_rate). Missing samples
    // (outside the buffer) are zero. Returns false only if not configured / allocation failure.
    bool frame(int64_t f, double origin_src, const int16_t* src, int64_t src_base, int64_t src_frames,
               int16_t out[2]);

    // Direct copy is used when in_rate == 48000 and origin_src is an integer; exposes that path.
    bool direct() const { return direct_; }
    int64_t direct_origin() const { return direct_origin_; }

    int rate() const { return in_rate_; }
    size_t kernel_bytes() const { return kernels_.capacity() * sizeof(float); }

private:
    int in_rate_ = 0;
    bool direct_ = false;
    int64_t direct_origin_ = 0;
    // Precomputed kernel phases for rational rates: phase p = 0..phases_-1.
    int phases_ = 0;
    std::vector<float> kernels_;  // phases_ * kTaps
    void build_kernels();
    static double window_kaiser(double x, double half, double beta);
};

// Checked source-frame position for a media decode timestamp in media timescale ticks:
//   src = round(dts_ticks * in_rate / timescale)
bool aac_ticks_to_src_frames(int64_t dts_ticks, uint32_t timescale, int in_rate, int64_t* out);

// Checked presentation frame count available for decoded media: `src_end_abs` is the absolute source-frame
// end (exclusive) and origin_src the source-frame position of presentation frame 0. Returns the floored
// number of complete 48 kHz presentation frames. The MP4 index rounds presentation ticks to nearest, so the
// floored tail can be exactly one frame smaller than the declared presentation length; the decoder pumps that
// single boundary frame with zero-extended kernel support and rejects larger shortfalls.
int64_t pcm_available_frames48(int64_t src_end_abs, double origin_src, int in_rate);

}  // namespace xc
