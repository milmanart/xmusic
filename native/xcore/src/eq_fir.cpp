#include "eq_fir.h"

#include <algorithm>
#include <cmath>
#include <cstring>

namespace xc {

namespace {
constexpr double kTwoPi = 6.283185307179586476925286766559;
}

EqFir::EqFir()
    : bitrev_(kFftSize, 0),
      tw_re_(kHalf, 0.f),
      tw_im_(kHalf, 0.f),
      h_cur_re_(kFftSize, 0.f),
      h_cur_im_(kFftSize, 0.f),
      h_target_re_(kFftSize, 0.f),
      h_target_im_(kFftSize, 0.f),
      work_re_(kFftSize, 0.f),
      work_im_(kFftSize, 0.f),
      aux_re_(kFftSize, 0.f),
      aux_im_(kFftSize, 0.f),
      ola_l_(kTail, 0.f),
      ola_r_(kTail, 0.f),
      ola_prev_l_(kTail, 0.f),
      ola_prev_r_(kTail, 0.f),
      out_a_l_(kBlock, 0.f),
      out_a_r_(kBlock, 0.f),
      out_b_l_(kBlock, 0.f),
      out_b_r_(kBlock, 0.f),
      hist_l_(kMaxTaps, 0.f),
      hist_r_(kMaxTaps, 0.f) {
    int32_t bits = 0;
    while ((1 << bits) < kFftSize) ++bits;
    for (int32_t i = 0; i < kFftSize; ++i) {
        int32_t r = 0;
        for (int32_t b = 0; b < bits; ++b) {
            if (i & (1 << b)) r |= 1 << (bits - 1 - b);
        }
        bitrev_[i] = r;
    }
    for (int32_t k = 0; k < kHalf; ++k) {
        const double angle = -kTwoPi * static_cast<double>(k) / static_cast<double>(kFftSize);
        tw_re_[k] = static_cast<float>(std::cos(angle));
        tw_im_[k] = static_cast<float>(std::sin(angle));
    }
}

bool EqFir::valid_ir(const float* taps, int32_t count) {
    if (count < 0) return false;
    if (count == 0) return true;
    if (taps == nullptr) return false;
    if (count < 64 || count > kMaxTaps) return false;
    if ((count & (count - 1)) != 0) return false;
    for (int32_t i = 0; i < count; ++i) {
        if (!std::isfinite(taps[i])) return false;
    }
    return true;
}

void EqFir::fft(float* re, float* im, bool inverse) const {
    for (int32_t i = 0; i < kFftSize; ++i) {
        const int32_t j = bitrev_[i];
        if (i < j) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }
    for (int32_t len = 2; len <= kFftSize; len <<= 1) {
        const int32_t half = len >> 1;
        const int32_t step = kFftSize / len;
        for (int32_t start = 0; start < kFftSize; start += len) {
            for (int32_t m = 0, k = 0; m < half; ++m, k += step) {
                const float wr = tw_re_[k];
                const float wi = inverse ? -tw_im_[k] : tw_im_[k];
                const int32_t i0 = start + m;
                const int32_t i1 = i0 + half;
                const float tr = re[i1] * wr - im[i1] * wi;
                const float ti = re[i1] * wi + im[i1] * wr;
                re[i1] = re[i0] - tr;
                im[i1] = im[i0] - ti;
                re[i0] += tr;
                im[i0] += ti;
            }
        }
    }
    if (inverse) {
        const float inv_n = 1.f / static_cast<float>(kFftSize);
        for (int32_t i = 0; i < kFftSize; ++i) {
            re[i] *= inv_n;
            im[i] *= inv_n;
        }
    }
}

void EqFir::delta_spectrum(int32_t delay, float* re, float* im) const {
    std::fill(re, re + kFftSize, 0.f);
    std::fill(im, im + kFftSize, 0.f);
    if (delay >= 0 && delay < kFftSize) re[delay] = 1.f;
    fft(re, im, false);
}

void EqFir::build_ir_spectrum(const float* taps, int32_t count, float* re, float* im) const {
    std::fill(re, re + kFftSize, 0.f);
    std::fill(im, im + kFftSize, 0.f);
    for (int32_t i = 0; i < count; ++i) re[i] = taps[i];
    fft(re, im, false);
}

void EqFir::init_tail_from_history(const float* h_re, const float* h_im, float* tail_l, float* tail_r) {
    // History holds the previous two input blocks (4096 frames); convolving it with a <= 4096-tap FIR
    // fits into 8192 samples, and slice [kMaxTaps, ...) is exactly the overlap-add tail for the next block.
    for (int32_t ch = 0; ch < 2; ++ch) {
        const std::vector<float>& hist = ch == 0 ? hist_l_ : hist_r_;
        float* tail = ch == 0 ? tail_l : tail_r;
        for (int32_t i = 0; i < kFftSize; ++i) {
            work_re_[i] = i < kMaxTaps ? hist[i] : 0.f;
            work_im_[i] = 0.f;
        }
        fft(work_re_.data(), work_im_.data(), false);
        for (int32_t i = 0; i < kFftSize; ++i) {
            const float xr = work_re_[i], xi = work_im_[i];
            aux_re_[i] = xr * h_re[i] - xi * h_im[i];
            aux_im_[i] = xr * h_im[i] + xi * h_re[i];
        }
        fft(aux_re_.data(), aux_im_.data(), true);
        for (int32_t n = 0; n < kTail; ++n) {
            const int32_t src = kMaxTaps + n;
            tail[n] = src < kFftSize ? aux_re_[src] : 0.f;
        }
    }
}

void EqFir::run_path_channel(const float* h_re, const float* h_im, const float* in, int32_t channel,
                             float* tail, float* out_channel) {
    for (int32_t i = 0; i < kBlock; ++i) work_re_[i] = in[2 * i + channel];
    for (int32_t i = kBlock; i < kFftSize; ++i) work_re_[i] = 0.f;
    std::fill(work_im_.begin(), work_im_.end(), 0.f);
    fft(work_re_.data(), work_im_.data(), false);
    for (int32_t i = 0; i < kFftSize; ++i) {
        const float xr = work_re_[i], xi = work_im_[i];
        work_re_[i] = xr * h_re[i] - xi * h_im[i];
        work_im_[i] = xr * h_im[i] + xi * h_re[i];
    }
    fft(work_re_.data(), work_im_.data(), true);
    for (int32_t n = 0; n < kBlock; ++n) out_channel[n] = work_re_[n] + tail[n];
    // Advance the accumulated overlap tail in place; tail[kBlock + n] is read before it is overwritten
    // because kBlock + n > n for every n.
    for (int32_t n = 0; n < kTail; ++n) {
        float v = work_re_[kBlock + n];
        if (kBlock + n < kTail) v += tail[kBlock + n];
        tail[n] = v;
    }
}

void EqFir::update_history(const float* in_interleaved) {
    const int32_t keep = kMaxTaps - kBlock;
    if (keep > 0) {
        std::memmove(hist_l_.data(), hist_l_.data() + kBlock, static_cast<size_t>(keep) * sizeof(float));
        std::memmove(hist_r_.data(), hist_r_.data() + kBlock, static_cast<size_t>(keep) * sizeof(float));
    }
    for (int32_t i = 0; i < kBlock; ++i) {
        hist_l_[keep + i] = in_interleaved[2 * i];
        hist_r_[keep + i] = in_interleaved[2 * i + 1];
    }
}

void EqFir::finish_crossfade() {
    h_cur_re_.swap(h_target_re_);
    h_cur_im_.swap(h_target_im_);
    ola_l_.swap(ola_prev_l_);
    ola_r_.swap(ola_prev_r_);
    std::fill(ola_prev_l_.begin(), ola_prev_l_.end(), 0.f);
    std::fill(ola_prev_r_.begin(), ola_prev_r_.end(), 0.f);
    taps_ = target_taps_;
    cur_half_ = target_half_;
    xfading_ = false;
    xfade_pos_ = 0;
    if (target_taps_ == 0) {
        active_ = false;
        taps_ = 0;
        cur_half_ = 0;
    }
}

void EqFir::collapse_crossfade() {
    if (!xfading_) return;
    float w = xfade_len_ > 0 ? static_cast<float>(xfade_pos_) / static_cast<float>(xfade_len_) : 1.f;
    w = std::clamp(w, 0.f, 1.f);
    const float a = 1.f - w;
    for (int32_t i = 0; i < kFftSize; ++i) {
        h_cur_re_[i] = a * h_cur_re_[i] + w * h_target_re_[i];
        h_cur_im_[i] = a * h_cur_im_[i] + w * h_target_im_[i];
    }
    for (int32_t n = 0; n < kTail; ++n) {
        ola_l_[n] = a * ola_l_[n] + w * ola_prev_l_[n];
        ola_r_[n] = a * ola_r_[n] + w * ola_prev_r_[n];
    }
    xfading_ = false;
    xfade_pos_ = 0;
    if (target_taps_ == 0) {
        // Fading from a real FIR to the time-aligned delay: only complete at weight 1 is pure bypass.
        if (w >= 1.f) {
            active_ = false;
            taps_ = 0;
            cur_half_ = 0;
            std::fill(ola_l_.begin(), ola_l_.end(), 0.f);
            std::fill(ola_r_.begin(), ola_r_.end(), 0.f);
        } else {
            // Keep the old tap count/centre: the blended spectrum is still a real FIR around that delay.
            active_ = true;
        }
    } else {
        taps_ = target_taps_;
        cur_half_ = target_half_;
        active_ = true;
    }
}

bool EqFir::set_ir(const float* taps, int32_t count, int32_t sample_rate) {
    if (sample_rate <= 0) return false;
    if (count < 0) return false;
    if (count > 0 && !valid_ir(taps, count)) return false;

    if (xfading_) collapse_crossfade();

    const int32_t xf_len = std::max(1, sample_rate * 50 / 1000);

    if (count == 0) {
        if (!active_) return true;
        target_taps_ = 0;
        target_half_ = taps_ > 0 ? taps_ / 2 : 0;
        // Bypass is a pure delay aligned with the current filter so the crossfade never comb-filters.
        delta_spectrum(target_half_, h_target_re_.data(), h_target_im_.data());
        init_tail_from_history(h_target_re_.data(), h_target_im_.data(), ola_prev_l_.data(), ola_prev_r_.data());
        xfade_len_ = xf_len;
        xfade_pos_ = 0;
        xfading_ = true;
        return true;
    }

    build_ir_spectrum(taps, count, h_target_re_.data(), h_target_im_.data());
    target_taps_ = count;
    target_half_ = count / 2;

    if (!active_) {
        // Transitioning from bypass: the "current" filter is a unit impulse at half, matching the new
        // filter's group delay, so the ramp mixes two time-aligned signals.
        taps_ = count;
        cur_half_ = target_half_;
        delta_spectrum(cur_half_, h_cur_re_.data(), h_cur_im_.data());
        init_tail_from_history(h_cur_re_.data(), h_cur_im_.data(), ola_l_.data(), ola_r_.data());
        active_ = true;
    }
    init_tail_from_history(h_target_re_.data(), h_target_im_.data(), ola_prev_l_.data(), ola_prev_r_.data());
    xfade_len_ = xf_len;
    xfade_pos_ = 0;
    xfading_ = true;
    return true;
}

void EqFir::reset() {
    if (xfading_) {
        h_cur_re_ = h_target_re_;
        h_cur_im_ = h_target_im_;
        taps_ = target_taps_;
        cur_half_ = target_half_;
        xfading_ = false;
        xfade_pos_ = 0;
        active_ = target_taps_ > 0;
        if (!active_) {
            taps_ = 0;
            cur_half_ = 0;
        }
    }
    std::fill(ola_l_.begin(), ola_l_.end(), 0.f);
    std::fill(ola_r_.begin(), ola_r_.end(), 0.f);
    std::fill(ola_prev_l_.begin(), ola_prev_l_.end(), 0.f);
    std::fill(ola_prev_r_.begin(), ola_prev_r_.end(), 0.f);
    std::fill(hist_l_.begin(), hist_l_.end(), 0.f);
    std::fill(hist_r_.begin(), hist_r_.end(), 0.f);
}

void EqFir::process_block(const float* in_interleaved, float* out_interleaved) {
    if (!active_ && !xfading_) {
        update_history(in_interleaved);
        std::memcpy(out_interleaved, in_interleaved, static_cast<size_t>(kBlock) * 2 * sizeof(float));
        return;
    }

    run_path_channel(h_cur_re_.data(), h_cur_im_.data(), in_interleaved, 0, ola_l_.data(), out_a_l_.data());
    run_path_channel(h_cur_re_.data(), h_cur_im_.data(), in_interleaved, 1, ola_r_.data(), out_a_r_.data());

    if (xfading_) {
        run_path_channel(h_target_re_.data(), h_target_im_.data(), in_interleaved, 0, ola_prev_l_.data(),
                         out_b_l_.data());
        run_path_channel(h_target_re_.data(), h_target_im_.data(), in_interleaved, 1, ola_prev_r_.data(),
                         out_b_r_.data());
        const int32_t len = xfade_len_ > 0 ? xfade_len_ : 1;
        for (int32_t n = 0; n < kBlock; ++n) {
            const int64_t wp = static_cast<int64_t>(xfade_pos_) + n;
            float w;
            if (wp <= 0) w = 0.f;
            else if (wp >= len) w = 1.f;
            else w = static_cast<float>(wp) / static_cast<float>(len);
            out_interleaved[2 * n] = out_a_l_[n] + (out_b_l_[n] - out_a_l_[n]) * w;
            out_interleaved[2 * n + 1] = out_a_r_[n] + (out_b_r_[n] - out_a_r_[n]) * w;
        }
        xfade_pos_ += kBlock;
        if (xfade_pos_ >= len) finish_crossfade();
    } else {
        for (int32_t n = 0; n < kBlock; ++n) {
            out_interleaved[2 * n] = out_a_l_[n];
            out_interleaved[2 * n + 1] = out_a_r_[n];
        }
    }
    update_history(in_interleaved);
}

}  // namespace xc
