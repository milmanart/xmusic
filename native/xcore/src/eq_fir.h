// 10-band FIR equalizer DSP: linear-phase impulse responses (<= 4096 taps) applied with an 8192-point
// radix-2 FFT overlap-add convolution and 50 ms time-aligned crossfades between curves.
// process_block() performs no dynamic allocation, takes no locks and makes no system calls.
#pragma once

#include <cstdint>
#include <vector>

namespace xc {

class EqFir {
public:
    static constexpr int32_t kBlock = 2048;
    static constexpr int32_t kMaxTaps = 4096;
    // kBlock + kMaxTaps - 1 = 6143 <= 8192.
    static constexpr int32_t kFftSize = 8192;

    EqFir();

    // Validates an impulse response: count == 0 (disable) is valid, otherwise count must be a power of two
    // in [64, kMaxTaps], taps non-null and every tap finite.
    static bool valid_ir(const float* taps, int32_t count);

    // Installs a new impulse response (count == 0 disables the EQ) and starts a 50 ms time-aligned
    // crossfade. Returns false and leaves the current filter untouched when the taps are invalid.
    bool set_ir(const float* taps, int32_t count, int32_t sample_rate);

    // Zeroes the overlap-add buffers and input history and finishes any pending crossfade.
    void reset();

    // Processes exactly kBlock interleaved stereo frames.
    void process_block(const float* in_interleaved, float* out_interleaved);

    bool active() const { return active_; }
    int32_t group_delay_frames() const { return active_ ? (taps_ - 1) / 2 : 0; }

private:
    static constexpr int32_t kHalf = kFftSize / 2;
    static constexpr int32_t kTail = kFftSize - kBlock;  // 6144: overlap tail length

    void fft(float* re, float* im, bool inverse) const;
    void delta_spectrum(int32_t delay, float* re, float* im) const;
    void build_ir_spectrum(const float* taps, int32_t count, float* re, float* im) const;
    void init_tail_from_history(const float* h_re, const float* h_im, float* tail_l, float* tail_r);
    void run_path_channel(const float* h_re, const float* h_im, const float* in, int32_t channel,
                          float* tail, float* out_channel);
    void update_history(const float* in_interleaved);
    void finish_crossfade();
    void collapse_crossfade();

    // Precomputed radix-2 tables.
    std::vector<int32_t> bitrev_;
    std::vector<float> tw_re_;
    std::vector<float> tw_im_;

    // Full complex spectra of the current and target filters.
    std::vector<float> h_cur_re_, h_cur_im_;
    std::vector<float> h_target_re_, h_target_im_;
    // Scratch buffers for one channel / path.
    std::vector<float> work_re_, work_im_;
    std::vector<float> aux_re_, aux_im_;
    // Overlap-add tails: path A (current), path B (target while crossfading).
    std::vector<float> ola_l_, ola_r_;
    std::vector<float> ola_prev_l_, ola_prev_r_;
    // Output blocks of both paths (interleaving happens after mixing).
    std::vector<float> out_a_l_, out_a_r_;
    std::vector<float> out_b_l_, out_b_r_;
    // Last kMaxTaps input frames (two blocks) so a filter change starts from the exact steady-state tail.
    std::vector<float> hist_l_, hist_r_;

    bool active_ = false;
    bool xfading_ = false;
    int32_t taps_ = 0;         // current FIR length (0 while bypassed)
    int32_t target_taps_ = 0;  // target FIR length (0 = bypass)
    int32_t cur_half_ = 0;     // delay of the current path, samples
    int32_t target_half_ = 0;  // delay of the target path, samples
    int32_t xfade_len_ = 0;
    int32_t xfade_pos_ = 0;
};

}  // namespace xc
