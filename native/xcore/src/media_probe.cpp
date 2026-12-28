#include "media_probe.h"

#include <atomic>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <string>
#include <vector>

#include "aac_mf_decoder.h"
#include "bytestore.h"
#include "mp4_demux.h"
#include "webm.h"

namespace xc {
namespace {
std::mutex g_mask_mu;
int g_mask_cache = -1;
}  // namespace
}  // namespace xc

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
namespace xc {
void aac_test_reset_mask_cache() {
    std::lock_guard<std::mutex> lk(g_mask_mu);
    g_mask_cache = -1;
}
}  // namespace xc
#endif

extern "C" uint32_t xc_decoder_mask(void) {
    using namespace xc;
    std::lock_guard<std::mutex> lk(g_mask_mu);
    if (g_mask_cache >= 0) return static_cast<uint32_t>(g_mask_cache);
#if defined(_WIN32)
    int mask = kDecoderWebmOpus;
    // HE (4) stays clear: no separately verified HE fixture/decode has been run.
    if (aac_probe_lc(48000) && aac_probe_lc(44100)) mask |= kDecoderMp4Lc;
    g_mask_cache = mask;
    return static_cast<uint32_t>(mask);
#else
    g_mask_cache = kDecoderWebmOpus;
    return static_cast<uint32_t>(g_mask_cache);
#endif
}

#if defined(_WIN32)

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#include <windows.h>

namespace xc {
namespace {

struct FileHandle {
    HANDLE h = INVALID_HANDLE_VALUE;
    int64_t size = 0;
    ~FileHandle() {
        if (h != INVALID_HANDLE_VALUE) CloseHandle(h);
    }
};

bool read_file_exact(HANDLE h, int64_t size, int64_t off, uint8_t* dst, size_t len) {
    if (h == INVALID_HANDLE_VALUE || off < 0 || len == 0 || off > size ||
        static_cast<int64_t>(len) > size - off) {
        return false;
    }
    size_t done = 0;
    while (done < len) {
        LARGE_INTEGER pos{};
        pos.QuadPart = off + static_cast<int64_t>(done);
        if (!SetFilePointerEx(h, pos, nullptr, FILE_BEGIN)) return false;
        const DWORD want = static_cast<DWORD>(std::min<size_t>(len - done, 1u << 20));
        DWORD got = 0;
        if (!ReadFile(h, dst + done, want, &got, nullptr) || got == 0) return false;
        done += got;
    }
    return true;
}

bool read_into_store(HANDLE h, int64_t size, ByteStore& store, int64_t from, int64_t to) {
    if (from < 0 || to <= from || to > size) return false;
    std::vector<uint8_t> buf(static_cast<size_t>(std::min<int64_t>(to - from, 256 * 1024)));
    int64_t p = from;
    while (p < to) {
        const size_t n = static_cast<size_t>(std::min<int64_t>(to - p, static_cast<int64_t>(buf.size())));
        if (!read_file_exact(h, size, p, buf.data(), n)) return false;
        store.write(p, buf.data(), n);
        p += static_cast<int64_t>(n);
    }
    return true;
}

int probe_webm_file(HANDLE h, int64_t size, xc_media_probe* out) {
    ByteStore store(size);
    WebmHeader wh;
    std::string err;
    int loops = 0;
    int64_t total_read = 0;
    for (;;) {
        int64_t nf = 0, nt = 0;
        ParseResult r = parse_header(store, &wh, &nf, &nt, &err);
        if (r == ParseResult::Done) break;
        if (r == ParseResult::Error) return kProbeInvalid;
        if (++loops > 4096) return kProbeInvalid;
        if (nt <= nf || nf < 0 || nt > size) return kProbeInvalid;
        if (store.has(nf, nt)) return kProbeInvalid;  // zero progress with the requested bytes present
        if (nt - nf > 32ll * 1024 * 1024) return kProbeInvalid;
        total_read += nt - nf;
        if (total_read > 64ll * 1024 * 1024) return kProbeInvalid;
        if (!read_into_store(h, size, store, nf, nt)) return kProbeIo;
    }
    if (wh.channels != 1 && wh.channels != 2) return kProbeUnsupported;
    const int64_t dur_ms = wh.duration_ms();
    out->kind = kDecoderWebmOpus;
    out->rate = 48000;
    out->channels = wh.channels;
    out->frames48 = dur_ms > 0 ? dur_ms * 48 : 0;
    return kProbeOk;
}

int probe_mp4_file(HANDLE h, int64_t size, xc_media_probe* out);

int probe_audio_file(HANDLE h, int64_t size, xc_media_probe* out) {
    if (size < 8) return kProbeInvalid;
    uint8_t magic[16] = {0};
    if (!read_file_exact(h, size, 0, magic, static_cast<size_t>(std::min<int64_t>(16, size)))) return kProbeIo;
    if (magic[0] == 0x1A && magic[1] == 0x45 && magic[2] == 0xDF && magic[3] == 0xA3) {
        return probe_webm_file(h, size, out);
    }
    // ISO-BMFF: a valid first box type must be one of the allowed leading boxes.
    const uint32_t type = (static_cast<uint32_t>(magic[4]) << 24) | (static_cast<uint32_t>(magic[5]) << 16) |
                          (static_cast<uint32_t>(magic[6]) << 8) | magic[7];
    auto allowed = [](uint32_t t) {
        return t == 0x66747970u /*ftyp*/ || t == 0x66726565u /*free*/ || t == 0x736B6970u /*skip*/ ||
               t == 0x73747970u /*styp*/ || t == 0x73696478u /*sidx*/;
    };
    if (!allowed(type)) return kProbeUnsupported;
    return probe_mp4_file(h, size, out);
}

int probe_mp4_file(HANDLE h, int64_t size, xc_media_probe* out) {
    ByteStore store(size);
    Mp4Index idx;
    Need need;
    int steps = 0;
    auto fill = [&](const Need& n) -> int {
        if (n.from < 0 || n.to <= n.from || n.to > size) return kProbeInvalid;
        if (n.to - n.from > 64ll * 1024 * 1024) return kProbeInvalid;
        if (store.has(n.from, n.to)) return kProbeInvalid;  // zero progress state
        return read_into_store(h, size, store, n.from, n.to) ? kProbeOk : kProbeIo;
    };
    for (;;) {
        ReadResult r = idx.parse(store, need);
        if (r == ReadResult::Ready) break;
        if (r == ReadResult::NeedBytes) {
            int e = fill(need);
            if (e != kProbeOk) return e;
            if (++steps > 200000) return kProbeInvalid;
            continue;
        }
        if (r == ReadResult::Unsupported) return kProbeUnsupported;
        return kProbeInvalid;
    }
    // Validate the full sample/fragment map (moof headers only; mdat payloads are skipped by size).
    for (;;) {
        ReadResult r = idx.validate_all(store, need);
        if (r == ReadResult::Ready) break;
        if (r == ReadResult::NeedBytes) {
            int e = fill(need);
            if (e != kProbeOk) return e;
            if (++steps > 200000) return kProbeInvalid;
            continue;
        }
        if (r == ReadResult::Unsupported) return kProbeUnsupported;
        return kProbeInvalid;
    }
    const Mp4Info& info = idx.info();
    if (info.object_type != 2) return kProbeUnsupported;  // HE/ALAC/other stay unsupported in 3a
    if ((xc_decoder_mask() & static_cast<uint32_t>(kDecoderMp4Lc)) == 0) return kProbeRuntimeMissing;
    if (info.presentation_frames48 <= 0) return kProbeInvalid;
    AacConfig cfg;
    cfg.sample_rate = info.sample_rate;
    cfg.channels = info.channels;
    if (info.asc_len < 2 || info.asc_len > 256) return kProbeInvalid;
    std::memcpy(cfg.asc, info.asc, info.asc_len);
    cfg.asc_len = info.asc_len;

    auto read_au = [&](const AccessUnit& au, std::vector<uint8_t>& bytes) -> int {
        if (au.size == 0 || au.size > (1u << 20) || au.offset < 0 ||
            static_cast<int64_t>(au.size) > size - au.offset) {
            return kProbeInvalid;
        }
        bytes.resize(au.size);
        if (!read_file_exact(h, size, au.offset, bytes.data(), bytes.size())) return kProbeIo;
        return kProbeOk;
    };
    auto decode_block = [&](int64_t target_frame, bool first_block) -> int {
        DecoderContext ctx;
        std::string err;
        if (!ctx.configure(cfg, info.trim_start_ticks, info.timescale, info.presentation_frames48, &err)) {
            return kProbeRuntimeMissing;
        }
        AccessUnit au;
        for (;;) {
            ReadResult r = idx.locate(store, target_frame, au, need);
            if (r == ReadResult::NeedBytes) {
                int e = fill(need);
                if (e != kProbeOk) return e;
                continue;
            }
            if (r != ReadResult::Ready) return kProbeInvalid;
            break;
        }
        int64_t produced = 0;
        int fed = 0;
        for (;;) {
            std::vector<uint8_t> ab;
            int e = read_au(au, ab);
            if (e != kProbeOk) return e;
            std::vector<int16_t> pcm;
            int64_t start = 0;
            bool got = false;
            if (!ctx.decode_au(ab.data(), static_cast<uint32_t>(ab.size()), au.dts, au.duration, info.timescale, pcm,
                               &start, &got)) {
                return kProbeInvalid;
            }
            produced += static_cast<int64_t>(pcm.size() / 2);
            ++fed;
            if (!first_block) break;  // decode the single last AU, then drain
            if (produced > 0) break;  // first decoded block produced actual PCM
            if (fed >= 4) break;
            AccessUnit nxt;
            ReadResult r;
            for (;;) {
                r = idx.next(store, nxt, need);
                if (r == ReadResult::NeedBytes) {
                    int fe = fill(need);
                    if (fe != kProbeOk) return fe;
                    continue;
                }
                break;
            }
            if (r != ReadResult::Ready) break;
            au = nxt;
        }
        std::vector<int16_t> tail;
        int64_t ts = 0;
        bool tgot = false;
        if (!ctx.finish(tail, &ts, &tgot)) return kProbeInvalid;
        produced += static_cast<int64_t>(tail.size() / 2);
        return produced > 0 ? kProbeOk : kProbeInvalid;
    };
    int e = decode_block(0, true);
    if (e != kProbeOk) return e;
    e = decode_block(info.presentation_frames48 - 1, false);
    if (e != kProbeOk) return e;
    out->kind = kDecoderMp4Lc;
    out->rate = info.sample_rate;
    out->channels = info.channels;
    out->frames48 = idx.total_frames48();
    return kProbeOk;
}

}  // namespace
}  // namespace xc

extern "C" int xc_probe_cached_audio(const wchar_t* path, int64_t expected_bytes, xc_media_probe* out) {
    using namespace xc;
    if (out) std::memset(out, 0, sizeof(*out));
    if (!path || !out || path[0] == 0) return kProbeInvalid;
    if (expected_bytes <= 0 || expected_bytes > (8ll << 30)) return kProbeInvalid;
    // Reject an over-long path before touching the filesystem (MAX_PATH is not assumed; 32767 is the Windows max).
    size_t plen = 0;
    while (plen <= 32767 && path[plen] != 0) ++plen;
    if (plen == 0 || plen > 32767) return kProbeInvalid;
    try {
        FileHandle f;
        f.h = CreateFileW(path, GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING, FILE_ATTRIBUTE_NORMAL, nullptr);
        if (f.h == INVALID_HANDLE_VALUE) return kProbeIo;
        BY_HANDLE_FILE_INFORMATION info{};
        if (!GetFileInformationByHandle(f.h, &info)) return kProbeIo;
        if (info.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) return kProbeInvalid;
        if (info.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT) return kProbeInvalid;
        LARGE_INTEGER sz{};
        if (!GetFileSizeEx(f.h, &sz)) return kProbeIo;
        f.size = sz.QuadPart;
        if (f.size <= 0 || f.size > (8ll << 30)) return kProbeInvalid;
        if (f.size != expected_bytes) return kProbeInvalid;  // handle size mismatch
        xc_media_probe local{};
        int rc = probe_audio_file(f.h, f.size, &local);
        if (rc != kProbeOk) return rc;
        if (local.kind == 0 || (local.kind & (local.kind - 1)) != 0) return kProbeInvalid;
        if (local.rate <= 0 || (local.channels != 1 && local.channels != 2)) return kProbeInvalid;
        *out = local;
        return kProbeOk;
    } catch (...) {
        return kProbeRuntimeMissing;
    }
}

#endif  // _WIN32
