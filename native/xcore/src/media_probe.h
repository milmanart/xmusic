// Cached-file media probe (desktop): decoder mask and private-file validation.
#pragma once

#include <cstddef>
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

#if defined(_WIN32)
// Opens a private cached file for the local decoders: validates path form/drive/parent-chain/identity,
// regular-file attributes, link count and exact expected size, opens read-only with delete sharing and
// write sharing denied. On success transfers an owned OS HANDLE through *out_handle. Returns ProbeError.
int probe_open_private_readonly(const wchar_t* path, int64_t expected_bytes, void** out_handle);
#endif

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
// Test-only counters for probe peak compressed-store residency and work bound. Never compiled into
// the JNI shared library.
void probe_test_reset_stats();
int64_t probe_test_peak_resident();
int64_t probe_test_ops();
void probe_test_note_peak(int64_t bytes);
bool probe_test_parent_dir(const wchar_t* norm, wchar_t* out, size_t cap);
void probe_test_set_alloc_fail_step(int step);
// H8 deterministic path-race hooks: called from both cached probing and LocalReader's private open.
// Points: 1 = after the share-protected ancestor chain is open, 2 = after canonical leaf resolution
// but before opening the requested leaf spelling, 3 = immediately after the requested leaf opens.
enum ProbeTestPathPoint {
    kProbePathHookNone = 0,
    kProbePathHookParentChainOpen = 1,
    kProbePathHookLeafBeforeOpen = 2,
    kProbePathHookLeafAfterOpen = 3,
};
using ProbeTestPathHook = void (*)(int point, void* ctx);
void probe_test_set_path_hook(ProbeTestPathHook hook, void* ctx);
int probe_test_active_opus_decoders();
#endif

}  // namespace xc
