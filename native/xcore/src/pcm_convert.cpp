#include "pcm_convert.h"

#include <algorithm>
#include <climits>
#include <cmath>
#include <cstring>

#ifndef M_PI
#define M_PI 3.14159265358979323846
#endif

namespace xc {

namespace {
inline int16_t clamp_s16(int32_t v) {
    if (v > 32767) return 32767;
    if (v < -32768) return -32768;
    return static_cast<int16_t>(v);
}
inline int64_t gcd_i64(int64_t a, int64_t b) {
    while (b != 0) {
        int64_t t = a % b;
        a = b;
        b = t;
    }
    return a < 0 ? -a : a;
}
double bessel_i0(double x) {
    double sum = 1.0;
    double term = 1.0;
    const double half = x * 0.5;
    for (int k = 1; k < 40; ++k) {
        term *= (half / k);
        term *= (half / k);
        sum += term;
        if (term < 1e-16 * sum) break;
    }
    return sum;
}
}  // namespace

void pcm_float_to_s16_stereo(const float* in, int channels, size_t frames, std::vector<int16_t>& out) {
    if (!in || frames == 0 || (channels != 1 && channels != 2)) return;
    const size_t base = out.size();
    out.resize(base + frames * 2);
    int16_t* dst = out.data() + base;
    for (size_t i = 0; i < frames; ++i) {
        int16_t l, r;
        float fl = in[i * static_cast<size_t>(channels)];
        if (!std::isfinite(fl)) fl = 0.f;
        if (fl > 1.f) fl = 1.f;
        if (fl < -1.f) fl = -1.f;
        int32_t vl = static_cast<int32_t>(std::lrint(static_cast<double>(fl) * 32767.0));
        l = clamp_s16(vl);
        if (channels == 2) {
            float fr = in[i * 2 + 1];
            if (!std::isfinite(fr)) fr = 0.f;
            if (fr > 1.f) fr = 1.f;
            if (fr < -1.f) fr = -1.f;
            int32_t vr = static_cast<int32_t>(std::lrint(static_cast<double>(fr) * 32767.0));
            r = clamp_s16(vr);
        } else {
            r = l;
        }
        dst[i * 2] = l;
        dst[i * 2 + 1] = r;
    }
}

void pcm_s16_to_stereo(const int16_t* in, int channels, size_t frames, std::vector<int16_t>& out) {
    if (!in || frames == 0 || (channels != 1 && channels != 2)) return;
    const size_t base = out.size();
    out.resize(base + frames * 2);
    int16_t* dst = out.data() + base;
    if (channels == 2) {
        std::memcpy(dst, in, frames * 2 * sizeof(int16_t));
    } else {
        for (size_t i = 0; i < frames; ++i) {
            dst[i * 2] = in[i];
            dst[i * 2 + 1] = in[i];
        }
    }
}

double AbsolutePcmResampler::window_kaiser(double x, double half, double beta) {
    if (x < 0) x = -x;
    if (x >= half) return 0.0;
    const double r = x / half;
    const double arg = beta * std::sqrt(std::max(0.0, 1.0 - r * r));
    return bessel_i0(arg) / bessel_i0(beta);
}

AbsolutePcmResampler::AbsolutePcmResampler() {}
AbsolutePcmResampler::~AbsolutePcmResampler() { uninit(); }

void AbsolutePcmResampler::uninit() {
    in_rate_ = 0;
    direct_ = false;
    direct_origin_ = 0;
    phases_ = 0;
    kernels_.clear();
}

bool AbsolutePcmResampler::configure(int in_rate) {
    uninit();
    // Local decoders accept 8..192 kHz. For rates above 48 kHz the kernel cutoff is lowered to the output
    // Nyquist (ratio 48000/in_rate) so downsampling does not alias; rates <= 48 kHz keep the exact original
    // upsampling kernel (cutoff at the input Nyquist).
    if (in_rate <= 0 || in_rate > 192000) return false;
    in_rate_ = in_rate;
    if (in_rate == 48000) {
        direct_ = true;
        return true;
    }
    direct_ = false;
    const double cutoff = in_rate > 48000 ? 48000.0 / static_cast<double>(in_rate) : 1.0;
    const int64_t g = gcd_i64(in_rate, 48000);
    phases_ = static_cast<int>(48000 / g);
    if (phases_ <= 0 || phases_ > 1024) {
        phases_ = 0;
        return true;  // bounded kernel table; fallback per-frame kernel for odd coprime rates
    }
    kernels_.resize(static_cast<size_t>(phases_) * kTaps);
    for (int p = 0; p < phases_; ++p) {
        const double frac = static_cast<double>(p) / static_cast<double>(phases_);
        float* k = &kernels_[static_cast<size_t>(p) * kTaps];
        double sum = 0.0;
        for (int t = 0; t < kTaps; ++t) {
            const double x = static_cast<double>(t - (kHalfTaps - 1)) - frac;
            double h;
            const double y = cutoff * x;
            if (std::fabs(y) < 1e-12) {
                h = 1.0;
            } else if (std::fabs(x) >= kHalfTaps) {
                h = 0.0;
            } else {
                const double pix = M_PI * y;
                h = (std::sin(pix) / pix) * window_kaiser(x, kHalfTaps, 10.0);
            }
            k[t] = static_cast<float>(h);
            sum += h;
        }
        if (sum != 0.0) {
            for (int t = 0; t < kTaps; ++t) k[t] = static_cast<float>(k[t] / sum);
        }
    }
    return true;
}

void AbsolutePcmResampler::build_kernels() {}

bool AbsolutePcmResampler::frame(int64_t f, double origin_src, const int16_t* src, int64_t src_base,
                                 int64_t src_frames, int16_t out[2]) {
    if (in_rate_ <= 0 || !out) return false;
    if (direct_) {
        // 48 kHz: integer origin expected; fraction handled by the general kernel if origin is fractional.
        const int64_t origin_i = static_cast<int64_t>(std::floor(origin_src + 0.5));
        if (std::fabs(origin_src - static_cast<double>(origin_i)) < 1e-9) {
            int64_t s = f + origin_i;
            int64_t rel = s - src_base;
            if (src && rel >= 0 && rel < src_frames) {
                out[0] = src[static_cast<size_t>(rel) * 2];
                out[1] = src[static_cast<size_t>(rel) * 2 + 1];
            } else {
                out[0] = 0;
                out[1] = 0;
            }
            return true;
        }
    }
    const double u = origin_src + static_cast<double>(f) * static_cast<double>(in_rate_) / 48000.0;
    const double uf = std::floor(u);
    const int64_t i0 = static_cast<int64_t>(uf);
    const double frac = u - uf;
    const float* kernel = nullptr;
    float stack_kernel[kTaps];
    if (phases_ > 0 && std::fabs(origin_src - std::floor(origin_src)) < 1e-9) {
        const int64_t step = in_rate_ / gcd_i64(in_rate_, 48000);
        int64_t phase = (f % phases_) * step % phases_;
        if (phase < 0) phase += phases_;
        kernel = &kernels_[static_cast<size_t>(phase) * kTaps];
    } else {
        double sum = 0.0;
        const double cutoff = in_rate_ > 48000 ? 48000.0 / static_cast<double>(in_rate_) : 1.0;
        for (int t = 0; t < kTaps; ++t) {
            const double x = static_cast<double>(t - (kHalfTaps - 1)) - frac;
            double h;
            const double y = cutoff * x;
            if (std::fabs(y) < 1e-12) h = 1.0;
            else if (std::fabs(x) >= kHalfTaps) h = 0.0;
            else {
                const double pix = M_PI * y;
                h = (std::sin(pix) / pix) * window_kaiser(x, kHalfTaps, 10.0);
            }
            stack_kernel[t] = static_cast<float>(h);
            sum += h;
        }
        if (sum != 0.0) {
            for (int t = 0; t < kTaps; ++t) stack_kernel[t] = static_cast<float>(stack_kernel[t] / sum);
        }
        kernel = stack_kernel;
    }
    double acc_l = 0.0, acc_r = 0.0;
    const int64_t first = i0 - (kHalfTaps - 1);
    if (src) {
        for (int t = 0; t < kTaps; ++t) {
            const int64_t idx = first + t;
            const int64_t rel = idx - src_base;
            if (rel < 0 || rel >= src_frames) continue;
            const size_t o = static_cast<size_t>(rel) * 2;
            const double k = static_cast<double>(kernel[t]);
            acc_l += k * static_cast<double>(src[o]);
            acc_r += k * static_cast<double>(src[o + 1]);
        }
    }
    int32_t vl = static_cast<int32_t>(std::lrint(acc_l));
    int32_t vr = static_cast<int32_t>(std::lrint(acc_r));
    out[0] = clamp_s16(vl);
    out[1] = clamp_s16(vr);
    return true;
}

bool aac_ticks_to_src_frames(int64_t dts_ticks, uint32_t timescale, int in_rate, int64_t* out) {
    if (!out || timescale == 0 || in_rate <= 0 || dts_ticks < 0) return false;
    const int64_t q = dts_ticks / timescale;
    const int64_t r = dts_ticks % timescale;
    if (q > INT64_MAX / in_rate) return false;
    const int64_t qs = q * in_rate;
    const int64_t rs = r * static_cast<int64_t>(in_rate);  // r < timescale <= 2^32-1 -> fits
    const int64_t add = (rs + static_cast<int64_t>(timescale) / 2) / static_cast<int64_t>(timescale);
    if (qs > INT64_MAX - add) return false;
    *out = qs + add;
    return true;
}

int64_t pcm_available_frames48(int64_t src_end_abs, double origin_src, int in_rate) {
    if (in_rate <= 0) return 0;
    const double frames = (static_cast<double>(src_end_abs) - origin_src) * 48000.0 / static_cast<double>(in_rate);
    if (!std::isfinite(frames) || frames <= 0.0) return 0;
    // H6: nearest-round the proven source-frame length to 48 kHz output frames, matching
    // mp4_ticks_to_frames48()'s validated-index conversion (e.g. 10 AUs at 44.1 kHz = 11145.578 -> 11146)
    // instead of flooring and diverging from probe/EOF reconciliation by a frame.
    if (frames >= 9.0e18) return INT64_MAX;
    return static_cast<int64_t>(std::floor(frames + 0.5 + 1e-9));
}

}  // namespace xc
