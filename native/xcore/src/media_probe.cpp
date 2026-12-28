#include "media_probe.h"

#include <algorithm>
#include <atomic>
#include <climits>
#include <condition_variable>
#include <cstdint>
#include <cstring>
#include <mutex>
#include <new>
#include <string>
#include <thread>
#include <vector>

#include "aac_mf_decoder.h"
#include "bytestore.h"
#include "mp4_demux.h"
#include "opus.h"
#include "pcm_convert.h"
#include "webm.h"

#if defined(_WIN32)
namespace xc {
namespace {
std::mutex g_probe_mu;
std::condition_variable g_probe_cv;
bool g_probe_in_progress = false;
uint64_t g_probe_running_seq = 0;
uint64_t g_probe_completed_seq = 0;
int g_last_mask = kDecoderWebmOpus;

int compute_mask_fresh() {
    int mask = kDecoderWebmOpus;
    try {
        // Fresh MTA verification on both target rates; no permanent latch.
        if (aac_probe_lc(48000) && aac_probe_lc(44100)) mask |= kDecoderMp4Lc;
    } catch (...) {
    }
    return mask;
}
}  // namespace
}  // namespace xc
#endif

#ifdef XCORE_ENABLE_TEST_NO_DEVICE
namespace xc {
void aac_test_reset_mask_cache() {
    // Capability verification is intentionally fresh per call; retained as a no-op test hook.
}
}  // namespace xc
#endif

extern "C" uint32_t xc_decoder_mask(void) {
    using namespace xc;
#if defined(_WIN32)
    std::unique_lock<std::mutex> lk(g_probe_mu);
    if (g_probe_in_progress) {
        const uint64_t target = g_probe_running_seq;
        g_probe_cv.wait(lk, [&] { return g_probe_completed_seq >= target; });
        return static_cast<uint32_t>(g_last_mask);
    }
    g_probe_in_progress = true;
    const uint64_t seq = ++g_probe_running_seq;
    lk.unlock();
    const int mask = compute_mask_fresh();
    lk.lock();
    g_last_mask = mask;
    g_probe_completed_seq = seq;
    g_probe_in_progress = false;
    g_probe_cv.notify_all();
    return static_cast<uint32_t>(mask);
#else
    return static_cast<uint32_t>(kDecoderWebmOpus);
#endif
}

#if defined(_WIN32)

#ifndef WIN32_LEAN_AND_MEAN
#define WIN32_LEAN_AND_MEAN
#endif
#ifndef NOMINMAX
#define NOMINMAX
#endif
#include <windows.h>

namespace xc {
namespace {

constexpr int64_t kProbeResidentCap = 48ll << 20;
constexpr int64_t kProbeMaxWebmCluster = 16ll << 20;

bool add_i64(int64_t a, int64_t b, int64_t* out) {
    if ((b > 0 && a > INT64_MAX - b) || (b < 0 && a < INT64_MIN - b)) return false;
    *out = a + b;
    return true;
}

bool mp4_ticks_from_src(int64_t src_frames, uint32_t timescale, uint32_t sample_rate, int64_t* out) {
    if (!out || timescale == 0 || sample_rate == 0 || src_frames < 0) return false;
    const int64_t q = src_frames / sample_rate;
    const int64_t r = src_frames % sample_rate;
    if (q > INT64_MAX / timescale) return false;
    const int64_t qv = q * static_cast<int64_t>(timescale);
    const int64_t rv = r * static_cast<int64_t>(timescale);
    int64_t add = rv / static_cast<int64_t>(sample_rate);
    if ((rv % static_cast<int64_t>(sample_rate)) * 2 >= static_cast<int64_t>(sample_rate)) ++add;
    if (qv > INT64_MAX - add) return false;
    *out = qv + add;
    return true;
}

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

void cap_probe_store(ByteStore& store, int64_t size, int64_t near_from, int64_t near_to) {
    if (store.resident() <= kProbeResidentCap) return;
    const int64_t keep_from = std::max<int64_t>(0, near_from - (8ll << 20));
    const int64_t keep_to = std::min<int64_t>(size, near_to + (8ll << 20));
    store.evict_outside(keep_from, keep_to);
}

// ---- H16 path / handle contract ----
bool is_reserved_component(const std::wstring& comp) {
    if (comp.empty()) return true;
    if (comp.back() == L' ' || comp.back() == L'.') return true;  // Win32 strips these into an alias
    std::wstring base = comp.substr(0, comp.find(L'.'));
    while (!base.empty() && base.back() == L' ') base.pop_back();
    if (base.empty()) return true;
    for (auto& c : base) {
        if (c >= L'a' && c <= L'z') c = static_cast<wchar_t>(c - L'a' + L'A');
    }
    if (base == L"CON" || base == L"PRN" || base == L"AUX" || base == L"NUL" || base == L"CONIN$" ||
        base == L"CONOUT$") {
        return true;
    }
    if (base.size() == 4 && (base.rfind(L"COM", 0) == 0 || base.rfind(L"LPT", 0) == 0) && base[3] >= L'1' &&
        base[3] <= L'9') {
        return true;
    }
    return false;
}

bool path_form_allowed(const wchar_t* path, size_t len, std::wstring* normalized_out) {
    if (len == 0 || len > 32767) return false;
    // Reject UNC, device namespaces, root-relative and drive-relative forms before touching the filesystem.
    if (!((path[0] >= L'A' && path[0] <= L'Z') || (path[0] >= L'a' && path[0] <= L'z'))) return false;
    if (path[1] != L':' || (path[2] != L'\\' && path[2] != L'/')) return false;
    if (len <= 3) return false;  // drive root is not a file path
    std::wstring norm;
    norm.reserve(len);
    norm.push_back(path[0]);
    norm.push_back(L':');
    norm.push_back(L'\\');
    size_t i = 3;
    bool last_sep = true;
    while (i < len) {
        wchar_t c = path[i++];
        if (c == L'/') c = L'\\';
        if (c < 0x20) return false;
        if (c == L':' || c == L'*' || c == L'?' || c == L'"' || c == L'<' || c == L'>' || c == L'|') return false;
        if (c == L'\\') {
            if (last_sep) return false;  // empty component / double separator
            norm.push_back(c);
            last_sep = true;
            continue;
        }
        last_sep = false;
        norm.push_back(c);
    }
    if (last_sep) return false;  // trailing separator
    // Reject "." / ".." components (traversal / alias).
    size_t seg = 3;
    while (seg <= norm.size()) {
        size_t slash = norm.find(L'\\', seg);
        std::wstring comp = norm.substr(seg, (slash == std::wstring::npos ? norm.size() : slash) - seg);
        if (comp == L"." || comp == L".." || is_reserved_component(comp)) return false;
        if (slash == std::wstring::npos) break;
        seg = slash + 1;
    }
    *normalized_out = norm;
    return true;
}

bool same_path_ci(const std::wstring& a, const std::wstring& b) {
    if (a.size() != b.size()) return false;
    return CompareStringOrdinal(a.c_str(), static_cast<int>(a.size()), b.c_str(), static_cast<int>(b.size()),
                                TRUE) == CSTR_EQUAL;
}

std::wstring final_path_of(HANDLE h) {
    DWORD need = GetFinalPathNameByHandleW(h, nullptr, 0, FILE_NAME_NORMALIZED | VOLUME_NAME_DOS);
    if (need == 0) return {};
    std::vector<wchar_t> buf(need + 1, 0);
    const DWORD n = GetFinalPathNameByHandleW(h, buf.data(), need + 1, FILE_NAME_NORMALIZED | VOLUME_NAME_DOS);
    if (n == 0 || n > need) return {};
    std::wstring s(buf.data(), n);
    if (s.rfind(L"\\\\?\\", 0) == 0) s = s.substr(4);
    for (auto& ch : s) {
        if (ch == L'/') ch = L'\\';
    }
    return s;
}

// ---- WebM probe: excludes non-audio tracks and decodes first/last cluster packets ----
struct TrackScanResult {
    int rc = kProbeOk;  // 0 ok, 2 unsupported, 1 invalid
    int track_count = 0;
};

bool ebml_header_at_store(const ByteStore& store, int64_t pos, ebml::Header* eh, int64_t* end_off) {
    uint8_t hb[12];
    const int64_t L = store.length();
    if (pos >= L) return false;
    const size_t n = static_cast<size_t>(std::min<int64_t>(static_cast<int64_t>(sizeof(hb)), L - pos));
    if (!store.read(pos, hb, n)) return false;
    bool invalid = false;
    if (!ebml::read_header(hb, n, eh, &invalid)) return false;
    if (eh->size == ebml::kUnknownSize) {
        *end_off = L;
    } else {
        int64_t body = 0;
        if (pos + eh->len > L || eh->size > static_cast<uint64_t>(L - pos - eh->len)) return false;
        body = static_cast<int64_t>(eh->size);
        *end_off = pos + eh->len + body;
    }
    return true;
}

TrackScanResult scan_webm_tracks(const ByteStore& store, const WebmHeader& h) {
    TrackScanResult res;
    ebml::Header ebml_h{}, seg_h{};
    int64_t end = 0;
    if (!ebml_header_at_store(store, 0, &ebml_h, &end) || ebml_h.id != ebml::kEBML) {
        res.rc = kProbeInvalid;
        return res;
    }
    int64_t seg_pos = end;
    if (!ebml_header_at_store(store, seg_pos, &seg_h, &end) || seg_h.id != ebml::kSegment) {
        res.rc = kProbeInvalid;
        return res;
    }
    int64_t pos = seg_pos + seg_h.len;
    const int64_t stop = h.first_cluster > 0 ? h.first_cluster : h.segment_end;
    while (pos < stop) {
        ebml::Header eh{};
        int64_t el_end = 0;
        if (!ebml_header_at_store(store, pos, &eh, &el_end)) {
            res.rc = kProbeInvalid;
            return res;
        }
        if (eh.id == ebml::kTracks) {
            const int64_t body_off = pos + eh.len;
            const int64_t body_len = el_end - body_off;
            if (body_len <= 0 || body_len > (4ll << 20)) {
                res.rc = kProbeInvalid;
                return res;
            }
            std::vector<uint8_t> body(static_cast<size_t>(body_len));
            if (!store.read(body_off, body.data(), body.size())) {
                res.rc = kProbeInvalid;
                return res;
            }
            // Iterate TrackEntry (0xAE) children.
            size_t p = 0;
            while (p < body.size()) {
                ebml::Header th{};
                bool inv = false;
                if (!ebml::read_header(body.data() + p, body.size() - p, &th, &inv)) {
                    res.rc = kProbeInvalid;
                    return res;
                }
                if (th.size == ebml::kUnknownSize || th.len > body.size() - p ||
                    th.size > body.size() - p - th.len) {
                    res.rc = kProbeInvalid;
                    return res;
                }
                const size_t th_end = p + static_cast<size_t>(th.len + th.size);
                if (th.id == 0xAE) {  // TrackEntry
                    ++res.track_count;
                    int track_type = -1;
                    std::string codec;
                    size_t q = p + static_cast<size_t>(th.len);
                    while (q < th_end) {
                        ebml::Header ch{};
                        bool cinv = false;
                        if (!ebml::read_header(body.data() + q, th_end - q, &ch, &cinv)) {
                            res.rc = kProbeInvalid;
                            return res;
                        }
                        if (ch.size == ebml::kUnknownSize || ch.len > th_end - q ||
                            ch.size > th_end - q - ch.len) {
                            res.rc = kProbeInvalid;
                            return res;
                        }
                        const size_t cend = q + static_cast<size_t>(ch.len + ch.size);
                        if (ch.id == 0x83) {  // TrackType
                            if (ch.size == 0 || ch.size > 8) {
                                res.rc = kProbeInvalid;
                                return res;
                            }
                            track_type = static_cast<int>(ebml::read_uint(body.data() + q + ch.len, static_cast<size_t>(ch.size)));
                        } else if (ch.id == 0x86) {  // CodecID (trailing NUL padding tolerated like webm.cpp)
                            size_t cn = static_cast<size_t>(ch.size);
                            const char* cp = reinterpret_cast<const char*>(body.data() + q + ch.len);
                            while (cn > 0 && cp[cn - 1] == '\0') --cn;
                            codec.assign(cp, cn);
                        }
                        q = cend;
                    }
                    if (track_type != 2 || codec != "A_OPUS") {
                        res.rc = kProbeUnsupported;  // video/subtitle/other codec tracks fail closed
                        return res;
                    }
                }
                p = th_end;
            }
            if (res.track_count != 1) {
                res.rc = kProbeUnsupported;
                return res;
            }
            return res;
        }
        if (el_end <= pos) {
            res.rc = kProbeInvalid;
            return res;
        }
        pos = el_end;
    }
    res.rc = kProbeInvalid;  // Tracks must occur before first Cluster
    return res;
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
        if (store.has(nf, nt)) return kProbeInvalid;
        if (nt - nf > 32ll * 1024 * 1024) return kProbeInvalid;
        total_read += nt - nf;
        if (total_read > 64ll * 1024 * 1024) return kProbeInvalid;
        if (!read_into_store(h, size, store, nf, nt)) return kProbeIo;
        cap_probe_store(store, size, nf, nt);
    }
    if (wh.channels != 1 && wh.channels != 2) return kProbeUnsupported;
    TrackScanResult scan = scan_webm_tracks(store, wh);
    if (scan.rc != kProbeOk) return scan.rc;

    // Determine cluster offsets; cues give them directly, otherwise scan top-level Segment children from the
    // first cluster to locate the final cluster.
    std::vector<int64_t> cluster_offsets;
    for (const auto& cl : wh.clusters) {
        if (cl.offset >= 0 && cl.offset < size) cluster_offsets.push_back(cl.offset);
    }
    if (cluster_offsets.empty() && wh.first_cluster > 0) cluster_offsets.push_back(wh.first_cluster);
    if (wh.have_cues && !cluster_offsets.empty()) {
        // Cue list may omit the last cluster? The last cue still identifies a valid endpoint region.
    } else {
        // Linear walk from the first cluster header (sizes; unknown-size clusters are bounded by the next
        // Cluster ID scanned forward).
        int64_t pos = wh.first_cluster > 0 ? wh.first_cluster : 0;
        int guard = 0;
        std::vector<int64_t> found;
        while (pos < size && pos < wh.segment_end && ++guard < 4096) {
            ebml::Header eh{};
            int64_t el_end = 0;
            if (!ebml_header_at_store(store, pos, &eh, &el_end)) {
                // Header bytes may not be in the header store yet; read a small header window from the file.
                int64_t chunk_end = std::min<int64_t>(size, pos + 4096);
                if (!read_into_store(h, size, store, pos, chunk_end)) return kProbeIo;
                if (!ebml_header_at_store(store, pos, &eh, &el_end)) return kProbeInvalid;
            }
            if (eh.id != ebml::kCluster) {
                // Valid top-level Segment children after the last cluster (Cues/Tags/Void/SeekHead) are
                // skipped; only malformed/truncated elements fail.
                if (eh.size == ebml::kUnknownSize || el_end <= pos || el_end > size) return kProbeInvalid;
                pos = el_end;
                continue;
            }
            found.push_back(pos);
            if (eh.size == ebml::kUnknownSize) break;
            if (el_end <= pos) return kProbeInvalid;
            pos = el_end;
        }
        if (!found.empty()) cluster_offsets = std::move(found);
    }
    if (cluster_offsets.empty()) return kProbeInvalid;
    const int64_t first_cluster = cluster_offsets.front();
    const int64_t last_cluster = cluster_offsets.back();

    auto load_cluster = [&](int64_t offset, Cluster* cl, bool* ok) -> int {
        *ok = false;
        if (offset < 0 || offset >= size) return kProbeInvalid;
        ebml::Header eh{};
        int64_t el_end = 0;
        int64_t header_end = std::min<int64_t>(size, offset + 4096);
        if (!store.has(offset, header_end)) {
            auto g = store.first_gap(offset, header_end);
            if (g.first < g.second) {
                if (!read_into_store(h, size, store, g.first, g.second)) return kProbeIo;
                cap_probe_store(store, size, g.first, g.second);
            }
        }
        if (!ebml_header_at_store(store, offset, &eh, &el_end)) return kProbeInvalid;
        if (eh.id != ebml::kCluster) return kProbeInvalid;
        int64_t cend = el_end;
        if (eh.size == ebml::kUnknownSize) {
            // Find next Cluster header by scanning forward for EBML ID 1A 45 DF A3? Cluster ID is 1F43B675;
            // bounded scan of small windows.
            cend = wh.segment_end > el_end ? wh.segment_end : size;
            if (cend - offset > kProbeMaxWebmCluster) {
                cend = offset + kProbeMaxWebmCluster;  // bound probe work on huge unknown-size cluster
            }
        } else {
            if (cend - offset > kProbeMaxWebmCluster) {
                cend = offset + kProbeMaxWebmCluster;
            }
        }
        if (cend <= offset) return kProbeInvalid;
        auto g = store.first_gap(offset, cend);
        while (g.first < g.second) {
            if (!read_into_store(h, size, store, g.first, g.second)) return kProbeIo;
            cap_probe_store(store, size, offset, cend);
            g = store.first_gap(offset, cend);
        }
        std::vector<uint8_t> buf(static_cast<size_t>(cend - offset));
        if (!store.read(offset, buf.data(), buf.size())) return kProbeInvalid;
        Cluster c;
        c.offset = offset;
        c.time_ms = 0;
        bool parsed = parse_cluster(buf.data(), buf.size(), wh, &c);
        if (!parsed || c.packets.empty()) return kProbeInvalid;
        *cl = std::move(c);
        *ok = true;
        return kProbeOk;
    };

    Cluster first_c, last_c;
    bool ok = false;
    int rc = load_cluster(first_cluster, &first_c, &ok);
    if (rc != kProbeOk) return rc;
    if (!ok || first_c.packets.empty()) return kProbeInvalid;
    rc = load_cluster(last_cluster, &last_c, &ok);
    if (rc != kProbeOk) return rc;
    if (!ok || last_c.packets.empty()) return kProbeInvalid;

    // Actual Opus endpoint decode: first packets through the first presentation block, and the last packet
    // must decode with non-discarded presentation frames.
    int opus_err = 0;
    OpusDecoder* dec = opus_decoder_create(48000, wh.channels, &opus_err);
    if (!dec || opus_err != OPUS_OK) {
        if (dec) opus_decoder_destroy(dec);
        return kProbeRuntimeMissing;
    }
    bool decode_ok = false;
    std::vector<int16_t> pcm(5760 * 2);
    std::vector<uint8_t> pkt;
    try {
        // Decode first-block packets across up to 16 leading clusters until presentation frames cover block 0
        // (pre_skip removed); a valid first cluster may hold fewer than 960 post-skip frames (M-E).
        int64_t decoded = 0;
        for (size_t ci = 0; ci < cluster_offsets.size() && ci < 16 && !decode_ok; ++ci) {
            Cluster cl;
            if (ci == 0) {
                cl = first_c;
            } else {
                bool cok = false;
                const int crc = load_cluster(cluster_offsets[ci], &cl, &cok);
                if (crc != kProbeOk) {
                    opus_decoder_destroy(dec);
                    return crc;
                }
                if (!cok || cl.packets.empty()) break;
            }
            for (const auto& pk : cl.packets) {
                if (pk.size == 0 || pk.size > (1u << 20) || pk.offset < 0 ||
                    static_cast<int64_t>(pk.size) > size - pk.offset) {
                    decode_ok = false;
                    break;
                }
                pkt.resize(pk.size);
                if (!read_file_exact(h, size, pk.offset, pkt.data(), pkt.size())) {
                    decode_ok = false;
                    break;
                }
                const int n = opus_decode(dec, pkt.data(), static_cast<opus_int32>(pk.size), pcm.data(), 5760, 0);
                if (n <= 0) {
                    decode_ok = false;
                    break;
                }
                decoded += n;
                if (decoded - wh.pre_skip >= 960) {
                    decode_ok = true;
                    break;
                }
            }
        }
        if (!decode_ok) {
            opus_decoder_destroy(dec);
            return kProbeInvalid;
        }
        // Decode the last cluster packets sequentially; require the last packet to produce non-discarded PCM.
        opus_decoder_ctl(dec, OPUS_RESET_STATE);
        bool last_present = false;
        for (const auto& pk : last_c.packets) {
            if (pk.size == 0 || pk.size > (1u << 20) || pk.offset < 0 ||
                static_cast<int64_t>(pk.size) > size - pk.offset) {
                last_present = false;
                break;
            }
            pkt.resize(pk.size);
            if (!read_file_exact(h, size, pk.offset, pkt.data(), pkt.size())) {
                last_present = false;
                break;
            }
            const int n = opus_decode(dec, pkt.data(), static_cast<opus_int32>(pk.size), pcm.data(), 5760, 0);
            if (n <= 0) {
                last_present = false;
                break;
            }
            last_present = (n - pk.trim_end) > 0;
        }
        if (!last_present) {
            opus_decoder_destroy(dec);
            return kProbeInvalid;
        }
    } catch (...) {
        opus_decoder_destroy(dec);
        throw;
    }
    opus_decoder_destroy(dec);
    const int64_t dur_ms = wh.duration_ms();
    out->kind = kDecoderWebmOpus;
    out->rate = 48000;
    out->channels = wh.channels;
    out->frames48 = dur_ms > 0 ? dur_ms * 48 : 0;
    return kProbeOk;
}

int probe_mp4_verify(HANDLE h, int64_t size, xc_media_probe* out);

int probe_mp4_file(HANDLE h, int64_t size, xc_media_probe* out) {
    struct ThreadResult {
        int rc = kProbeRuntimeMissing;
        xc_media_probe probe{};
    };
    ThreadResult result;
    try {
        std::thread th([&] {
            try {
                MtaThreadScope scope;
                if (!scope.ok()) {
                    result.rc = kProbeRuntimeMissing;
                    return;
                }
                result.probe = xc_media_probe{};
                result.rc = probe_mp4_verify(h, size, &result.probe);
            } catch (const std::bad_alloc&) {
                result.rc = kProbeRuntimeMissing;
            } catch (...) {
                result.rc = kProbeInvalid;
            }
        });
        th.join();
    } catch (...) {
        return kProbeRuntimeMissing;
    }
    if (result.rc == kProbeOk) *out = result.probe;
    return result.rc;
}

int probe_mp4_verify(HANDLE h, int64_t size, xc_media_probe* out) {
    ByteStore store(size);
    Mp4Index idx;
    Need need;
    int steps = 0;
    int64_t total_read = 0;
    auto fill = [&](const Need& n, int64_t* total_out) -> int {
        if (n.from < 0 || n.to <= n.from || n.to > size) return kProbeInvalid;
        if (n.to - n.from > 64ll * 1024 * 1024) return kProbeInvalid;
        if (store.has(n.from, n.to)) return kProbeInvalid;
        if (*total_out > (512ll << 20) - (n.to - n.from)) return kProbeInvalid;
        if (!read_into_store(h, size, store, n.from, n.to)) return kProbeIo;
        *total_out += n.to - n.from;
        cap_probe_store(store, size, n.from, n.to);
        return kProbeOk;
    };
    for (;;) {
        ReadResult r = idx.parse(store, need);
        if (r == ReadResult::Ready) break;
        if (r == ReadResult::NeedBytes) {
            int e = fill(need, &total_read);
            if (e != kProbeOk) return e;
            if (++steps > 200000) return kProbeInvalid;
            continue;
        }
        if (r == ReadResult::Unsupported) return kProbeUnsupported;
        return kProbeInvalid;
    }
    for (;;) {
        ReadResult r = idx.validate_all(store, need);
        if (r == ReadResult::Ready) break;
        if (r == ReadResult::NeedBytes) {
            int e = fill(need, &total_read);
            if (e != kProbeOk) return e;
            if (++steps > 200000) return kProbeInvalid;
            continue;
        }
        if (r == ReadResult::Unsupported) return kProbeUnsupported;
        return kProbeInvalid;
    }
    const Mp4Info& info = idx.info();
    if (info.object_type != 2) return kProbeUnsupported;
    if (!idx.presentation_length_exact()) return kProbeInvalid;
    const int64_t media_frames = idx.media_frames48();
    if (media_frames <= 0) return kProbeInvalid;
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

    auto decode_coverage = [&](int64_t need_from, int64_t need_to) -> int {
        if (need_to <= need_from) return kProbeOk;
        DecoderContext ctx;
        std::string err;
        if (!ctx.configure(cfg, info.trim_start_ticks, info.timescale, media_frames, &err)) {
            const DecoderErrorKind k = ctx.error_kind();
            if (k == DecoderErrorKind::Unsupported) return kProbeUnsupported;
            if (k == DecoderErrorKind::Invalid) return kProbeInvalid;
            return kProbeRuntimeMissing;
        }
        // Preroll before the presentation window (including pre-trim history) so the decoder/filter are
        // primed before the actual first/last presentation block.
        const int64_t preroll_src = 4 * 1024 + 128;
        int64_t preroll_ticks = 0;
        if (!mp4_ticks_from_src(preroll_src, info.timescale, static_cast<uint32_t>(info.sample_rate),
                                &preroll_ticks)) {
            return kProbeInvalid;
        }
        int64_t media_ticks = 0;
        if (!mp4_frames48_to_ticks(need_from, info.timescale, &media_ticks)) return kProbeInvalid;
        int64_t target_tick = 0;
        if (!add_i64(info.trim_start_ticks, media_ticks, &target_tick)) return kProbeInvalid;
        const int64_t start_tick = std::max<int64_t>(0, target_tick - preroll_ticks);
        AccessUnit au;
        for (;;) {
            ReadResult r = idx.locate_media_tick(store, start_tick, au, need);
            if (r == ReadResult::NeedBytes) {
                int e = fill(need, &total_read);
                if (e != kProbeOk) return e;
                continue;
            }
            if (r == ReadResult::Unsupported) return kProbeUnsupported;
            if (r != ReadResult::Ready) return kProbeInvalid;
            break;
        }
        int64_t end_ticks = 0;
        if (!mp4_frames48_to_ticks(need_to, info.timescale, &end_ticks)) return kProbeInvalid;
        int64_t end_tick = 0;
        if (!add_i64(info.trim_start_ticks, end_ticks, &end_tick)) return kProbeInvalid;
        int64_t lookahead_ticks = 0;
        if (!mp4_ticks_from_src(3 * 1024 + 256, info.timescale, static_cast<uint32_t>(info.sample_rate),
                                &lookahead_ticks)) {
            return kProbeInvalid;
        }
        bool got_any = false;
        int64_t first_out = 0;
        int64_t last_out_end = 0;
        int fed = 0;
        for (;;) {
            if (fed > 512) break;
            if (au.dts > end_tick + lookahead_ticks && got_any) break;
            std::vector<uint8_t> ab;
            int e = read_au(au, ab);
            if (e != kProbeOk) return e;
            std::vector<int16_t> pcm;
            int64_t start = 0;
            bool got = false;
            const int64_t ordinal = idx.last_au_ordinal();
            const int64_t src_pos = ordinal >= 0 ? ordinal * 1024 : -1;
            if (!ctx.decode_au(ab.data(), static_cast<uint32_t>(ab.size()), au.dts, au.duration, info.timescale,
                               src_pos, pcm, &start, &got)) {
                const DecoderErrorKind k = ctx.error_kind();
                if (k == DecoderErrorKind::Runtime) return kProbeRuntimeMissing;
                if (k == DecoderErrorKind::Unsupported) return kProbeUnsupported;
                return kProbeInvalid;
            }
            if (got && !pcm.empty()) {
                if (!got_any) {
                    got_any = true;
                    first_out = start;
                }
                const int64_t frames = static_cast<int64_t>(pcm.size() / 2);
                if (start < first_out) first_out = start;
                if (start + frames > last_out_end) last_out_end = start + frames;
                if (last_out_end >= need_to && au.dts >= end_tick) break;
            }
            ++fed;
            AccessUnit nxt;
            for (;;) {
                ReadResult r = idx.next(store, nxt, need);
                if (r == ReadResult::NeedBytes) {
                    int fe = fill(need, &total_read);
                    if (fe != kProbeOk) return fe;
                    continue;
                }
                if (r == ReadResult::End) { nxt.size = 0; nxt.offset = -1; break; }
                if (r == ReadResult::Unsupported) return kProbeUnsupported;
                if (r != ReadResult::Ready) return kProbeInvalid;
                break;
            }
            if (nxt.offset < 0) {
                // EOS: finish drain once.
                break;
            }
            au = nxt;
        }
        std::vector<int16_t> tail;
        int64_t tail_start = 0;
        bool tail_got = false;
        if (!ctx.finish(tail, &tail_start, &tail_got)) {
            const DecoderErrorKind k = ctx.error_kind();
            if (k == DecoderErrorKind::Runtime) return kProbeRuntimeMissing;
            if (k == DecoderErrorKind::Unsupported) return kProbeUnsupported;
            return kProbeInvalid;
        }
        if (tail_got && !tail.empty()) {
            if (!got_any) {
                got_any = true;
                first_out = tail_start;
            }
            const int64_t frames = static_cast<int64_t>(tail.size() / 2);
            if (tail_start < first_out) first_out = tail_start;
            if (tail_start + frames > last_out_end) last_out_end = tail_start + frames;
        }
        // Require contiguous coverage of the exact presentation block interval.
        if (!got_any || first_out > need_from || last_out_end < need_to) return kProbeInvalid;
        return kProbeOk;
    };

    // First actual presentation block [0, min(960, media_frames)).
    int e = decode_coverage(0, std::min<int64_t>(960, media_frames));
    if (e != kProbeOk) return e;
    // Last actual presentation block (including a partial final block).
    const int64_t last_block_start = ((media_frames - 1) / 960) * 960;
    e = decode_coverage(last_block_start, media_frames);
    if (e != kProbeOk) return e;
    // M5/M-E: verify the first and last presented AUs standalone in fresh decoder contexts. A decoder may
    // conceal a damaged AU in the middle/end of a sequential stream and still emit frame-count-sized output;
    // starting a fresh context directly on a corrupt endpoint AU fails the frame-count consistency check.
    auto verify_endpoint_alone = [&](int64_t media_tick) -> int {
        AccessUnit eau;
        for (;;) {
            ReadResult r = idx.locate_media_tick(store, media_tick, eau, need);
            if (r == ReadResult::NeedBytes) {
                int fe = fill(need, &total_read);
                if (fe != kProbeOk) return fe;
                continue;
            }
            if (r == ReadResult::Unsupported) return kProbeUnsupported;
            if (r != ReadResult::Ready) return kProbeInvalid;
            break;
        }
        std::vector<uint8_t> eb;
        int re = read_au(eau, eb);
        if (re != kProbeOk) return re;
        DecoderContext ectx;
        std::string eerr;
        if (!ectx.configure(cfg, info.trim_start_ticks, info.timescale, 0, &eerr)) {
            const DecoderErrorKind k = ectx.error_kind();
            if (k == DecoderErrorKind::Unsupported) return kProbeUnsupported;
            if (k == DecoderErrorKind::Invalid) return kProbeInvalid;
            return kProbeRuntimeMissing;
        }
        const int64_t eord = idx.last_au_ordinal();
        const int64_t esrc = eord >= 0 ? eord * 1024 : -1;
        std::vector<int16_t> epcm;
        int64_t estart = 0;
        bool egot = false;
        if (!ectx.decode_au(eb.data(), static_cast<uint32_t>(eb.size()), eau.dts, eau.duration, info.timescale,
                            esrc, epcm, &estart, &egot)) {
            const DecoderErrorKind k = ectx.error_kind();
            if (k == DecoderErrorKind::Runtime) return kProbeRuntimeMissing;
            if (k == DecoderErrorKind::Unsupported) return kProbeUnsupported;
            return kProbeInvalid;
        }
        std::vector<int16_t> etail;
        int64_t etstart = 0;
        bool etgot = false;
        if (!ectx.finish(etail, &etstart, &etgot)) {
            const DecoderErrorKind k = ectx.error_kind();
            if (k == DecoderErrorKind::Runtime) return kProbeRuntimeMissing;
            if (k == DecoderErrorKind::Unsupported) return kProbeUnsupported;
            return kProbeInvalid;
        }
        const int64_t produced = static_cast<int64_t>((epcm.size() + etail.size()) / 2);
        return produced > 0 ? kProbeOk : kProbeInvalid;
    };
    e = verify_endpoint_alone(info.trim_start_ticks);
    if (e != kProbeOk) return e;
    const int64_t last_presented_tick =
        info.presentation_end_ticks > info.trim_start_ticks ? info.presentation_end_ticks - 1 : info.trim_start_ticks;
    e = verify_endpoint_alone(last_presented_tick);
    if (e != kProbeOk) return e;

    out->kind = kDecoderMp4Lc;
    out->rate = info.sample_rate;
    out->channels = info.channels;
    out->frames48 = idx.total_frames48();
    return kProbeOk;
}

int probe_audio_file_impl(HANDLE h, int64_t size, xc_media_probe* out) {
    if (size < 8) return kProbeInvalid;
    uint8_t magic[16] = {0};
    if (!read_file_exact(h, size, 0, magic, static_cast<size_t>(std::min<int64_t>(16, size)))) return kProbeIo;
    if (magic[0] == 0x1A && magic[1] == 0x45 && magic[2] == 0xDF && magic[3] == 0xA3) {
        try {
            return probe_webm_file(h, size, out);
        } catch (const std::bad_alloc&) {
            return kProbeRuntimeMissing;
        } catch (...) {
            return kProbeInvalid;
        }
    }
    const uint32_t type = (static_cast<uint32_t>(magic[4]) << 24) | (static_cast<uint32_t>(magic[5]) << 16) |
                          (static_cast<uint32_t>(magic[6]) << 8) | magic[7];
    auto allowed = [](uint32_t t) {
        return t == 0x66747970u || t == 0x66726565u || t == 0x736B6970u || t == 0x73747970u ||
               t == 0x73696478u;
    };
    if (!allowed(type)) return kProbeUnsupported;
    return probe_mp4_file(h, size, out);
}

}  // namespace
}  // namespace xc

extern "C" int xc_probe_cached_audio(const wchar_t* path, int64_t expected_bytes, xc_media_probe* out) {
    using namespace xc;
    if (out) std::memset(out, 0, sizeof(*out));
    if (!path || !out || expected_bytes <= 0 || expected_bytes > (8ll << 30)) return kProbeInvalid;
    size_t len = 0;
    while (len <= 32767 && path[len] != 0) ++len;
    if (len == 0 || len > 32767) return kProbeInvalid;
    std::wstring norm;
    if (!path_form_allowed(path, len, &norm)) return kProbeInvalid;
    // Local disk only (reject network/remote drives before opening).
    const DWORD drive_type = GetDriveTypeW(norm.substr(0, 3).c_str());
    if (drive_type != DRIVE_FIXED && drive_type != DRIVE_REMOVABLE) return kProbeInvalid;
    // Split parent directory from the normalized path.
    const size_t slash = norm.find_last_of(L'\\');
    if (slash == std::wstring::npos || slash < 2) return kProbeInvalid;
    const std::wstring parent = slash == 2 ? norm.substr(0, 3) : norm.substr(0, slash);
    try {
        FileHandle parent_h;
        parent_h.h = CreateFileW(parent.c_str(), FILE_READ_ATTRIBUTES, FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE,
                                 nullptr, OPEN_EXISTING,
                                 FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
        if (parent_h.h == INVALID_HANDLE_VALUE) return kProbeIo;
        BY_HANDLE_FILE_INFORMATION pinfo{};
        if (!GetFileInformationByHandle(parent_h.h, &pinfo)) return kProbeIo;
        if (!(pinfo.dwFileAttributes & FILE_ATTRIBUTE_DIRECTORY) ||
            (pinfo.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT)) {
            return kProbeInvalid;
        }
        FileHandle f;
        f.h = CreateFileW(norm.c_str(), GENERIC_READ, FILE_SHARE_READ, nullptr, OPEN_EXISTING,
                          FILE_ATTRIBUTE_NORMAL | FILE_FLAG_OPEN_REPARSE_POINT | FILE_FLAG_BACKUP_SEMANTICS, nullptr);
        if (f.h == INVALID_HANDLE_VALUE) return kProbeIo;
        if (GetFileType(f.h) != FILE_TYPE_DISK) return kProbeInvalid;
        BY_HANDLE_FILE_INFORMATION finfo{};
        if (!GetFileInformationByHandle(f.h, &finfo)) return kProbeIo;
        constexpr DWORD kCloudRecallAttrs = FILE_ATTRIBUTE_OFFLINE | 0x00400000u | 0x00040000u;
        if (finfo.dwFileAttributes & (FILE_ATTRIBUTE_DIRECTORY | FILE_ATTRIBUTE_REPARSE_POINT | kCloudRecallAttrs)) {
            return kProbeInvalid;
        }
        if (finfo.nNumberOfLinks != 1) return kProbeInvalid;  // reject hardlinks aliasing files outside staging
        if (finfo.dwVolumeSerialNumber != pinfo.dwVolumeSerialNumber) return kProbeInvalid;
        // Open without following the final reparse point and prove the handle resolves to the exact requested
        // normalized path (no intermediate junction/symlink alias) under the same parent identity.
        const std::wstring final_path = final_path_of(f.h);
        if (final_path.empty() || !same_path_ci(final_path, norm)) return kProbeInvalid;
        const std::wstring final_parent = final_path.substr(0, final_path.find_last_of(L'\\'));
        FileHandle canonical_parent;
        canonical_parent.h = CreateFileW(final_parent.c_str(), FILE_READ_ATTRIBUTES,
                                         FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr,
                                         OPEN_EXISTING,
                                         FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
        if (canonical_parent.h == INVALID_HANDLE_VALUE) return kProbeIo;
        BY_HANDLE_FILE_INFORMATION cinfo{};
        if (!GetFileInformationByHandle(canonical_parent.h, &cinfo)) return kProbeIo;
        if (cinfo.dwVolumeSerialNumber != pinfo.dwVolumeSerialNumber ||
            cinfo.nFileIndexHigh != pinfo.nFileIndexHigh || cinfo.nFileIndexLow != pinfo.nFileIndexLow) {
            return kProbeInvalid;
        }
        LARGE_INTEGER sz{};
        if (!GetFileSizeEx(f.h, &sz)) return kProbeIo;
        f.size = sz.QuadPart;
        if (f.size <= 0 || f.size > (8ll << 30)) return kProbeInvalid;
        if (f.size != expected_bytes) return kProbeInvalid;
        xc_media_probe local{};
        int rc = probe_audio_file_impl(f.h, f.size, &local);
        if (rc != kProbeOk) return rc;
        if (local.kind == 0 || (local.kind & (local.kind - 1)) != 0) return kProbeInvalid;
        if (local.rate <= 0 || (local.channels != 1 && local.channels != 2)) return kProbeInvalid;
        // Parent directory identity must still be the same handle path at the end (detect parent swap during
        // probing); all file handles are released before this function returns (rename-after-close safe).
        FileHandle recheck_parent;
        recheck_parent.h = CreateFileW(parent.c_str(), FILE_READ_ATTRIBUTES,
                                       FILE_SHARE_READ | FILE_SHARE_WRITE | FILE_SHARE_DELETE, nullptr,
                                       OPEN_EXISTING,
                                       FILE_FLAG_BACKUP_SEMANTICS | FILE_FLAG_OPEN_REPARSE_POINT, nullptr);
        if (recheck_parent.h == INVALID_HANDLE_VALUE) return kProbeInvalid;
        BY_HANDLE_FILE_INFORMATION rinfo{};
        if (!GetFileInformationByHandle(recheck_parent.h, &rinfo)) return kProbeInvalid;
        if (rinfo.nFileIndexHigh != pinfo.nFileIndexHigh || rinfo.nFileIndexLow != pinfo.nFileIndexLow ||
            rinfo.dwVolumeSerialNumber != pinfo.dwVolumeSerialNumber ||
            (rinfo.dwFileAttributes & FILE_ATTRIBUTE_REPARSE_POINT)) {
            return kProbeInvalid;
        }
        *out = local;
        return kProbeOk;
    } catch (const std::bad_alloc&) {
        return kProbeRuntimeMissing;
    } catch (...) {
        return kProbeInvalid;
    }
}

#endif  // _WIN32
