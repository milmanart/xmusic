// Exact 5120-point STFT/iSTFT and 48 kHz <-> 44.1 kHz windowed-sinc resampler for on-device MDX-Net Inst HQ 4.
#pragma once

#include <cstddef>
#include <cstdint>

namespace xc::mdx {

constexpr int kMdxSr = 44100;
constexpr int kTrackSr = 48000;
constexpr int kNfft = 5120;      // 5 * 1024
constexpr int kHop = 1024;
constexpr int kDimF = 2560;
constexpr int kDimT = 256;
constexpr int kChunk44 = kHop * (kDimT - 1);          // 261120 samples at 44.1 kHz
constexpr int kTrim44 = kNfft / 2;                    // 2560 samples on each edge
constexpr int kStep44 = kChunk44 - 2 * kTrim44;       // 256000 samples (~5.805 s)
constexpr int kSpecFloats = 4 * kDimF * kDimT;        // 2621440 floats
constexpr int kTrim48 = 2787;                         // ceil(2560 * 48000 / 44100)
constexpr int kStep48 = 278640;                       // round(256000 * 48000 / 44100)
constexpr int kChunk48 = kTrim48 + kStep48 + kTrim48; // 284214 frames (trim48 = start48)

// Resamples `pcm48` (`n48` stereo s16 frames, expected kChunk48 with index kTrim48 == 44.1k index kTrim44)
// into 261120 samples at 44.1 kHz, runs 5120-pt center=True reflect STFT, zeros DC/sub bins 0..2,
// and fills `spec_out` (`[4, 2560, 256]` float32: L.re, L.im, R.re, R.im). Returns true on success.
bool forward(const int16_t* pcm48, size_t n48, float* spec_out);

// Runs inverse 5120-pt iSTFT over `spec_in` (`[4, 2560, 256]`), scales by `compensate`, and resamples the
// trimmed core `[kTrim44, kTrim44 + kStep44)` onto `n48_out` stereo s16 frames (expected kStep48). Returns true.
bool inverse(const float* spec_in, float compensate, int16_t* pcm48_out, size_t n48_out);

}  // namespace xc::mdx
