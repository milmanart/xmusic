#include "mdx_stft.h"

#include <algorithm>
#include <cmath>
#include <mutex>
#include <thread>
#include <vector>

namespace xc::mdx {

namespace {

constexpr double kPi = 3.14159265358979323846;
constexpr int kN1024 = 1024;
constexpr int kRadix5 = 5;
constexpr int kSincHalf = 8;
constexpr int kTaps = 16;
constexpr int kUpDen = 147;
constexpr int kDownDen = 160;

struct Tables {
    float hann[kNfft];
    float envelope[kChunk44 + kNfft];
    float tw1024_re[kN1024 / 2];
    float tw1024_im[kN1024 / 2];
    uint16_t bitrev[kN1024];
    float tw5_re[kRadix5][kN1024];
    float tw5_im[kRadix5][kN1024];
    float dft5_re[kRadix5][kRadix5];
    float dft5_im[kRadix5][kRadix5];
    float res_up[kUpDen][kTaps];
    float res_down[kDownDen][kTaps];
};

static void fill_resampler_lut(float* row, int taps, double frac, double cutoff) {
    double wsum = 0.0;
    double tmp[kTaps];
    for (int t = 0; t < taps; ++t) {
        int m = t - (kSincHalf - 1);  // [-7 .. +8]
        double d = frac - m;
        double s = (std::abs(d) < 1e-12) ? (2.0 * cutoff) : (std::sin(2.0 * kPi * cutoff * d) / (kPi * d));
        double w = 0.5 * (1.0 + std::cos(kPi * d / kSincHalf));
        double kw = s * w;
        tmp[t] = kw;
        wsum += kw;
    }
    double inv = (wsum > 1e-9) ? (1.0 / wsum) : 0.0;
    for (int t = 0; t < taps; ++t) {
        row[t] = static_cast<float>(tmp[t] * inv);
    }
}

const Tables& tables() {
    static std::once_flag once;
    static Tables T;
    std::call_once(once, [] {
        for (int i = 0; i < kNfft; ++i) {
            T.hann[i] = static_cast<float>(0.5 * (1.0 - std::cos(2.0 * kPi * i / kNfft)));
        }
        constexpr int total = kNfft + kHop * (kDimT - 1);
        std::fill_n(T.envelope, total, 0.0f);
        for (int t = 0; t < kDimT; ++t) {
            int s = t * kHop;
            for (int i = 0; i < kNfft; ++i) {
                T.envelope[s + i] += T.hann[i] * T.hann[i];
            }
        }
        for (int i = 0; i < total; ++i) {
            if (T.envelope[i] < 1e-11f) T.envelope[i] = 1.0f;
        }
        for (int i = 0; i < kN1024 / 2; ++i) {
            double ang = -2.0 * kPi * i / kN1024;
            T.tw1024_re[i] = static_cast<float>(std::cos(ang));
            T.tw1024_im[i] = static_cast<float>(std::sin(ang));
        }
        for (int i = 0; i < kN1024; ++i) {
            uint16_t r = 0;
            int x = i;
            for (int b = 0; b < 10; ++b) {
                r = static_cast<uint16_t>((r << 1) | (x & 1));
                x >>= 1;
            }
            T.bitrev[i] = r;
        }
        for (int r = 0; r < kRadix5; ++r) {
            for (int k = 0; k < kN1024; ++k) {
                double ang = -2.0 * kPi * (r * k) / kNfft;
                T.tw5_re[r][k] = static_cast<float>(std::cos(ang));
                T.tw5_im[r][k] = static_cast<float>(std::sin(ang));
            }
        }
        for (int k0 = 0; k0 < kRadix5; ++k0) {
            for (int n0 = 0; n0 < kRadix5; ++n0) {
                double ang = -2.0 * kPi * (k0 * n0) / kRadix5;
                T.dft5_re[k0][n0] = static_cast<float>(std::cos(ang));
                T.dft5_im[k0][n0] = static_cast<float>(std::sin(ang));
            }
        }
        constexpr double kCutoffDown = 0.45 * (static_cast<double>(kMdxSr) / kTrackSr);
        for (int r = 0; r < kUpDen; ++r) {
            fill_resampler_lut(T.res_up[r], kTaps, static_cast<double>(r) / kUpDen, kCutoffDown);
        }
        for (int r = 0; r < kDownDen; ++r) {
            fill_resampler_lut(T.res_down[r], kTaps, static_cast<double>(r) / kDownDen, 0.45);
        }
    });
    return T;
}

inline void fft1024(const Tables& T, float* re, float* im) {
    for (int i = 0; i < kN1024; ++i) {
        int j = T.bitrev[i];
        if (i < j) {
            std::swap(re[i], re[j]);
            std::swap(im[i], im[j]);
        }
    }
    for (int len = 2; len <= kN1024; len <<= 1) {
        int half = len >> 1;
        int stride = kN1024 / len;
        for (int start = 0; start < kN1024; start += len) {
            for (int k = 0; k < half; ++k) {
                float wr = T.tw1024_re[k * stride];
                float wi = T.tw1024_im[k * stride];
                int i0 = start + k;
                int i1 = i0 + half;
                float tr = wr * re[i1] - wi * im[i1];
                float ti = wr * im[i1] + wi * re[i1];
                re[i1] = re[i0] - tr;
                im[i1] = im[i0] - ti;
                re[i0] += tr;
                im[i0] += ti;
            }
        }
    }
}

// 5120-pt complex DFT (Cooley-Tukey 5 x 1024). `in_re`/`in_im` and `out_re`/`out_im` may not alias.
void fft5120(const Tables& T, const float* in_re, const float* in_im, float* out_re, float* out_im) {
    float sub_re[kRadix5][kN1024];
    float sub_im[kRadix5][kN1024];
    for (int n0 = 0; n0 < kRadix5; ++n0) {
        for (int n1 = 0; n1 < kN1024; ++n1) {
            int idx = n0 + kRadix5 * n1;
            sub_re[n0][n1] = in_re[idx];
            sub_im[n0][n1] = in_im[idx];
        }
        fft1024(T, sub_re[n0], sub_im[n0]);
    }
    for (int k1 = 0; k1 < kN1024; ++k1) {
        float vr[kRadix5], vi[kRadix5];
        for (int n0 = 0; n0 < kRadix5; ++n0) {
            float wr = T.tw5_re[n0][k1];
            float wi = T.tw5_im[n0][k1];
            vr[n0] = wr * sub_re[n0][k1] - wi * sub_im[n0][k1];
            vi[n0] = wr * sub_im[n0][k1] + wi * sub_re[n0][k1];
        }
        for (int k0 = 0; k0 < kRadix5; ++k0) {
            float sr = 0.0f, si = 0.0f;
            for (int n0 = 0; n0 < kRadix5; ++n0) {
                float dr = T.dft5_re[k0][n0];
                float di = T.dft5_im[k0][n0];
                sr += dr * vr[n0] - di * vi[n0];
                si += dr * vi[n0] + di * vr[n0];
            }
            int out_idx = k0 * kN1024 + k1;
            out_re[out_idx] = sr;
            out_im[out_idx] = si;
        }
    }
}

inline void sinc_sample(const float* src, int src_len, double pos, double cutoff, float& out_l, float& out_r) {
    int c = static_cast<int>(std::floor(pos));
    double sl = 0.0, sr = 0.0, wsum = 0.0;
    for (int k = c - kSincHalf + 1; k <= c + kSincHalf; ++k) {
        if (k < 0 || k >= src_len) continue;
        double d = pos - k;
        double s = (std::abs(d) < 1e-12)
            ? (2.0 * cutoff)
            : (std::sin(2.0 * kPi * cutoff * d) / (kPi * d));
        double w = 0.5 * (1.0 + std::cos(kPi * d / kSincHalf));
        double kw = s * w;
        sl += src[2 * k] * kw;
        sr += src[2 * k + 1] * kw;
        wsum += kw;
    }
    if (wsum > 1e-9) {
        out_l = static_cast<float>(sl / wsum);
        out_r = static_cast<float>(sr / wsum);
    } else {
        out_l = out_r = 0.0f;
    }
}

inline int reflect_index(int i, int len) {
    while (i < 0 || i >= len) {
        if (i < 0) i = -i;
        if (i >= len) i = 2 * (len - 1) - i;
    }
    return i;
}

}  // namespace

bool forward(const int16_t* pcm48, size_t n48, float* spec_out) {
    if (!pcm48 || !spec_out || n48 == 0) return false;
    const Tables& T = tables();

    std::vector<float> f48(n48 * 2);
    constexpr float kScale = 1.0f / 32768.0f;
    for (size_t i = 0; i < n48 * 2; ++i) {
        f48[i] = static_cast<float>(pcm48[i]) * kScale;
    }

    std::vector<float> chunk44_l(kChunk44);
    std::vector<float> chunk44_r(kChunk44);
    constexpr double kRatioUp = static_cast<double>(kTrackSr) / kMdxSr;  // 160 / 147
    constexpr double kCutoffDown = 0.45 * (static_cast<double>(kMdxSr) / kTrackSr);
    const int src_len = static_cast<int>(n48);
    const float* src = f48.data();
    for (int i = 0; i < kChunk44; ++i) {
        int num = (i - kTrim44) * kDownDen;
        int q = num / kUpDen;
        int r = num % kUpDen;
        if (r < 0) {
            r += kUpDen;
            q -= 1;
        }
        int c = q + kTrim48;
        if (c >= kSincHalf - 1 && c + kSincHalf < src_len) {
            const float* w = T.res_up[r];
            const float* p = src + 2 * (c - (kSincHalf - 1));
            float sl = 0.0f, sr = 0.0f;
            for (int t = 0; t < kTaps; ++t) {
                float wt = w[t];
                sl += p[2 * t] * wt;
                sr += p[2 * t + 1] * wt;
            }
            chunk44_l[i] = sl;
            chunk44_r[i] = sr;
        } else {
            double pos = (i - kTrim44) * kRatioUp + kTrim48;
            sinc_sample(src, src_len, pos, kCutoffDown, chunk44_l[i], chunk44_r[i]);
        }
    }

    std::fill_n(spec_out, kSpecFloats, 0.0f);
    const int plane = kDimF * kDimT;

    auto run_stft_ch = [&](int ch) {
        std::vector<float> win_re(kNfft), win_im(kNfft, 0.0f), out_re(kNfft), out_im(kNfft);
        const float* x = (ch == 0) ? chunk44_l.data() : chunk44_r.data();
        float* dst_re = spec_out + (2 * ch) * plane;
        float* dst_im = spec_out + (2 * ch + 1) * plane;
        for (int t = 0; t < kDimT; ++t) {
            int base = t * kHop - kTrim44;
            for (int i = 0; i < kNfft; ++i) {
                win_re[i] = x[reflect_index(base + i, kChunk44)] * T.hann[i];
                win_im[i] = 0.0f;
            }
            fft5120(T, win_re.data(), win_im.data(), out_re.data(), out_im.data());
            // Zero DC and first 2 bins matching mdx.py (spec[:, :, :3, :] = 0.0).
            for (int f = 3; f < kDimF; ++f) {
                dst_re[f * kDimT + t] = out_re[f];
                dst_im[f * kDimT + t] = out_im[f];
            }
        }
    };
    std::thread ch1(run_stft_ch, 1);
    run_stft_ch(0);
    ch1.join();
    return true;
}

bool inverse(const float* spec_in, float compensate, int16_t* pcm48_out, size_t n48_out) {
    if (!spec_in || !pcm48_out || n48_out == 0) return false;
    const Tables& T = tables();

    constexpr int total = kNfft + kHop * (kDimT - 1);
    std::vector<float> y_full_l(total, 0.0f), y_full_r(total, 0.0f);
    const int plane = kDimF * kDimT;
    constexpr float kInvN = 1.0f / kNfft;

    auto run_istft_ch = [&](int ch) {
        std::vector<float> in_re(kNfft), in_im(kNfft), out_re(kNfft), out_im(kNfft);
        const float* src_re = spec_in + (2 * ch) * plane;
        const float* src_im = spec_in + (2 * ch + 1) * plane;
        float* y = (ch == 0) ? y_full_l.data() : y_full_r.data();
        for (int t = 0; t < kDimT; ++t) {
            std::fill_n(in_re.data(), kNfft, 0.0f);
            std::fill_n(in_im.data(), kNfft, 0.0f);
            in_re[0] = src_re[t];
            in_im[0] = -src_im[t];
            for (int f = 1; f < kDimF; ++f) {
                float r = src_re[f * kDimT + t];
                float im = src_im[f * kDimT + t];
                // Compute IFFT via FFT(conj(X)) -> conj(output) / N. Here real signal skips trailing conj.
                in_re[f] = r;
                in_im[f] = -im;
                in_re[kNfft - f] = r;
                in_im[kNfft - f] = im;
            }
            fft5120(T, in_re.data(), in_im.data(), out_re.data(), out_im.data());
            int s = t * kHop;
            for (int i = 0; i < kNfft; ++i) {
                y[s + i] += out_re[i] * kInvN * T.hann[i];
            }
        }
    };
    std::thread ch1(run_istft_ch, 1);
    run_istft_ch(0);
    ch1.join();

    // Normalize by overlap-add envelope over center [kTrim44, kTrim44 + kChunk44) into interleaved 44.1 kHz buffer.
    std::vector<float> f44(kChunk44 * 2);
    for (int i = 0; i < kChunk44; ++i) {
        int j = kTrim44 + i;
        float norm = compensate / T.envelope[j];
        f44[2 * i] = y_full_l[j] * norm;
        f44[2 * i + 1] = y_full_r[j] * norm;
    }

    // Resample valid core [kTrim44, kTrim44 + kStep44) to 48 kHz stereo int16 via precomputed polyphase LUT.
    constexpr double kRatioDown = static_cast<double>(kMdxSr) / kTrackSr;  // 147 / 160
    const int n_out = static_cast<int>(n48_out);
    const float* src44 = f44.data();
    for (int j = 0; j < n_out; ++j) {
        int num = j * kUpDen;
        int c = kTrim44 + num / kDownDen;
        int r = num % kDownDen;
        float fl = 0.0f, fr = 0.0f;
        if (c >= kSincHalf - 1 && c + kSincHalf < kChunk44) {
            const float* w = T.res_down[r];
            const float* p = src44 + 2 * (c - (kSincHalf - 1));
            for (int t = 0; t < kTaps; ++t) {
                float wt = w[t];
                fl += p[2 * t] * wt;
                fr += p[2 * t + 1] * wt;
            }
        } else {
            double pos = kTrim44 + j * kRatioDown;
            sinc_sample(src44, kChunk44, pos, 0.45, fl, fr);
        }
        long ql = std::lround(fl * 32767.0f);
        long qr = std::lround(fr * 32767.0f);
        pcm48_out[2 * j] = static_cast<int16_t>(std::clamp(ql, -32768L, 32767L));
        pcm48_out[2 * j + 1] = static_cast<int16_t>(std::clamp(qr, -32768L, 32767L));
    }
    return true;
}

}  // namespace xc::mdx
