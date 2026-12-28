// Cached-file media probe (desktop): decoder mask and private-file validation.
#pragma once

#include <cstdint>

#include "xcore.h"

namespace xc {

// Decoder capability bits shared by C++ and Kotlin.
constexpr int kDecoderWebmOpus = 1;
constexpr int kDecoderMp4Lc = 2;
constexpr int kDecoderMp4He = 4;  // reserved; never enabled without a separately verified HE fixture
constexpr int kDecoderAdtsLc = 8;
constexpr int kDecoderWav = 16;
constexpr int kDecoderFlac = 32;
constexpr int kDecoderMp3 = 64;
constexpr int kDecoderOggOpus = 128;
constexpr int kDecoderOggVorbis = 256;

enum ProbeError : int {
    kProbeOk = 0,
    kProbeInvalid = 1,
    kProbeUnsupported = 2,
    kProbeRuntimeMissing = 3,
    kProbeIo = 4,
};

}  // namespace xc
